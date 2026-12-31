package com.parampilot.auto

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import org.json.JSONObject
import java.security.interfaces.ECPublicKey
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Android client for the Galaxy Bluetooth bridge. Tunnels Galaxy HTTP API
 * requests over BLE to the comma-side bridge service (starpilot galaxy_bluetooth).
 *
 * Fully supports:
 *  - Automatic pairing claim (ECDH P-256 + HKDF-SHA256 + AES-GCM) with comma
 *    when comma's pairing claim window is open.
 *  - Automatic opening of comma's pairing window over LAN if comma is reachable via Wi-Fi.
 *  - Request fragmentation and flow-controlled read-stream reassembly on TX characteristic.
 *  - Full compatibility with Android 13+ (API 33+) Bluetooth GATT APIs.
 *
 * All public methods BLOCK — call them from a worker thread, never the UI thread.
 */
@Suppress("DEPRECATION")
class BleBridgeClient(
    context: Context,
    private val onStatus: (String) -> Unit = {}
) {
    // Never retain an Activity context in the shared client.
    private val context: Context = context.applicationContext
    companion object {
        private const val TAG = "BleBridgeClient"
        private const val PREFS = "galaxy_ble"
        private const val KEY_PAIRING_HEX = "pairing_key_hex"
        // Last bridge address this phone itself discovered or
        // connected to (runtime-learned, never hard-coded):
        // auto-connect direct-connects to it before scanning,
        // because a filtered scan in a radio-contended car
        // (StarPort + AA) is the unreliable step.
        private const val KEY_DEVICE_ADDRESS = "bridge_device_address"
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        private val clientMutex = Any()

        @Volatile private var sharedClient: BleBridgeClient? = null
        // Atomic, not guarded by clientMutex: startIfPaired runs on
        // the main thread (MainActivity's Bluetooth receiver) and
        // must never wait for that lock — connect()/request() hold
        // it for whole BLE operations (up to 15-30 s), and parking
        // the UI thread behind one froze the app (watchdog report
        // 2026-11-11: main thread blocked 5,991 ms in startIfPaired
        // while driving with the comma link down).
        private val isMaintainerRunning = AtomicBoolean(false)
        // Generation token: a stopping maintainer must never
        // clear the flag of a newer maintainer that started
        // while the old thread was still exiting (review r1).
        private val maintainerGeneration =
            java.util.concurrent.atomic.AtomicInteger(0)
        // Tiny lifecycle lock (never clientMutex): makes
        // flag+generation+thread transitions atomic without
        // ever parking the main thread (review r2).
        private val maintainerLifecycleLock = Any()
        private var maintainerThread: Thread? = null

        @Volatile
        var onConnectionStateChanged: ((Boolean) -> Unit)? = null

        @Synchronized
        fun getSharedClient(context: Context): BleBridgeClient {
            return sharedClient ?: BleBridgeClient(context.applicationContext).also { sharedClient = it }
        }

        fun isSharedClientConnected(): Boolean {
            val mode = NavStateManager.connectionMode
            if (mode == CommaClient.MODE_LOCAL || mode == CommaClient.MODE_CLOUD ||
            mode == CommaClient.MODE_COMMA_CONNECT) return false
            return sharedClient?.isConnected() == true
        }

        fun getConnectedClient(): BleBridgeClient? {
            val mode = NavStateManager.connectionMode
            if (mode == CommaClient.MODE_LOCAL || mode == CommaClient.MODE_CLOUD ||
            mode == CommaClient.MODE_COMMA_CONNECT) return null
            val c = sharedClient
            return if (c?.isConnected() == true) c else null
        }

        fun stopMaintainer() {
            // The flag flips synchronously (atomic): the maintainer
            // loop sees it and exits on its own. The disconnect and
            // client drop run on a worker thread — they wait on
            // clientMutex, which an in-flight connect()/request()
            // can hold for 15-30 s, and stopMaintainer is reached
            // from MainActivity.onStop via CommaClient detach/stop:
            // parking there froze the UI (watchdog report
            // 2026-11-11, vc28: main thread blocked 5,009 ms in
            // onStop -> stopMaintainer).
            synchronized(maintainerLifecycleLock) {
                maintainerGeneration.incrementAndGet()
                isMaintainerRunning.set(false)
                maintainerThread?.interrupt()
                maintainerThread = null
            }
            Thread({
                synchronized(clientMutex) {
                    // A restart may have claimed the maintainer while
                    // this cleanup waited for the lock — then the
                    // shared client belongs to the new maintainer and
                    // must not be disconnected or dropped here.
                    if (!isMaintainerRunning.get()) {
                        try {
                            sharedClient?.disconnect()
                        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                        sharedClient = null
                        NavStateManager.setBleStatus("Off")
                    }
                }
            }, "ble-maintainer-stop").start()
        }

        fun startIfPaired(context: Context) {
            val mode = NavStateManager.connectionMode
            if (mode == CommaClient.MODE_LOCAL || mode == CommaClient.MODE_CLOUD ||
            mode == CommaClient.MODE_COMMA_CONNECT) return
            // Galaxy BLE toggled Off stays off (priority order).
            if (mode == CommaClient.MODE_AUTO &&
                ParallelTransport.GALAXY_BLE !in
                    NavStateManager.parallelTransports) return
            if (!hasPairingKey(context)) return
            if (missingPermissions(context).isNotEmpty()) return
            val appContext = context.applicationContext
            var generation = 0
            synchronized(maintainerLifecycleLock) {
                if (!isMaintainerRunning.compareAndSet(false, true)) return
                generation = maintainerGeneration.incrementAndGet()
            val thread = Thread({
              try {
                Log.i(TAG, "Starting BLE connection maintainer thread")
                ConnectionJournal.record(
                    ConnectionJournal.CAT_BLE,
                    "BLE auto-connect maintainer started " +
                        "(mode=${NavStateManager.connectionMode} " +
                        "cachedAddress=${cachedAddress(appContext) != null})"
                )
                var consecutiveFailures = 0
                var waitingLogged = false
                while (isMaintainerRunning.get() &&
                    maintainerGeneration.get() == generation
                ) {
                    var sleepMs = BleAutoConnect.CONNECTED_POLL_MS
                    try {
                        val mode = NavStateManager.connectionMode
                        if (mode == CommaClient.MODE_LOCAL ||
                            mode == CommaClient.MODE_CLOUD ||
                            mode == CommaClient.MODE_COMMA_CONNECT ||
                            (mode == CommaClient.MODE_AUTO &&
                                ParallelTransport.GALAXY_BLE !in
                                    NavStateManager
                                        .parallelTransports)
                        ) {
                            // Mode pinned away from Bluetooth after
                            // we started: stop instead of zombie-
                            // scanning against the user's pin.
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_BLE,
                                "BLE auto-connect maintainer stopped (mode=$mode)"
                            )
                            break
                        }
                        val paired = hasPairingKey(appContext)
                        val missing = missingPermissions(appContext)
                        if (!paired || missing.isNotEmpty()) {
                            // Waiting on the user (pair/grant) is
                            // not a connect failure: fixed poll,
                            // no backoff escalation, so pairing
                            // connects within seconds (review r1).
                            if (!waitingLogged) {
                                waitingLogged = true
                                ConnectionJournal.record(
                                    ConnectionJournal.CAT_BLE,
                                    "BLE auto-connect waiting: " +
                                        "paired=$paired " +
                                        "missingPermissions=" +
                                        missing.joinToString()
                                )
                            }
                            consecutiveFailures = 0
                            sleepMs = BleAutoConnect.WAITING_POLL_MS
                        } else {
                            waitingLogged = false
                            val client = getSharedClient(appContext)
                            if (!client.isConnected()) {
                                try {
                                    client.connect(
                                        BleAutoConnect.MAINTAINER_CONNECT_TIMEOUT_MS,
                                        verboseJournal =
                                            BleAutoConnect.shouldJournalFailure(
                                                consecutiveFailures + 1
                                            )
                                    )
                                    consecutiveFailures = 0
                                    ConnectionJournal.record(
                                        ConnectionJournal.CAT_BLE,
                                        "BLE auto-connect connected"
                                    )
                                } catch (e: InterruptedException) {
                                    throw e
                                } catch (e: Exception) {
                                    consecutiveFailures++
                                    sleepMs = BleAutoConnect
                                        .maintainerBackoffMs(consecutiveFailures)
                                    // The reason MUST reach the
                                    // journal: Log.w is invisible in
                                    // release, which is how the car
                                    // showed bt=false with no cause
                                    // (2026-12-19).
                                    if (BleAutoConnect.shouldJournalFailure(
                                            consecutiveFailures
                                        )
                                    ) {
                                        ConnectionJournal.record(
                                            ConnectionJournal.CAT_BLE,
                                            "BLE auto-connect attempt " +
                                                "$consecutiveFailures failed: " +
                                                "${e.message} " +
                                                "(next retry in ${sleepMs / 1000}s)"
                                        )
                                    }
                                }
                            } else {
                                consecutiveFailures = 0
                            }
                        }
                    } catch (e: InterruptedException) {
                        break
                    } catch (e: Exception) {
                        Log.w(TAG, "BLE maintainer error: ${e.message}")
                        consecutiveFailures++
                        sleepMs = BleAutoConnect.maintainerBackoffMs(consecutiveFailures)
                    }
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
              } finally {
                // Never wedge the flag true (interrupt/Error),
                // and never clear a newer maintainer's flag.
                synchronized(maintainerLifecycleLock) {
                    if (maintainerGeneration.get() == generation) {
                        isMaintainerRunning.set(false)
                        maintainerThread = null
                    }
                }
                Log.i(TAG, "BLE connection maintainer stopped")
              }
            }, "ble-background-maintainer")
                maintainerThread = thread
                thread.start()
            }
        }

        fun savedKeyHex(context: Context): String? =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PAIRING_HEX, null)

        fun saveKeyHex(context: Context, hex: String?) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (hex.isNullOrBlank()) {
                prefs.edit().remove(KEY_PAIRING_HEX).apply()
            } else {
                prefs.edit().putString(KEY_PAIRING_HEX, hex.lowercase()).apply()
            }
        }

        fun hasPairingKey(context: Context): Boolean = !savedKeyHex(context).isNullOrBlank()

        private fun cachedAddress(context: Context): String? =
            BleAutoConnect.normalizeAddress(
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_DEVICE_ADDRESS, null)
            )

        private fun saveCachedAddress(context: Context, address: String?) {
            val normalized = BleAutoConnect.normalizeAddress(address) ?: return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (prefs.getString(KEY_DEVICE_ADDRESS, null) == normalized) return
            prefs.edit().putString(KEY_DEVICE_ADDRESS, normalized).apply()
            ConnectionJournal.record(
                ConnectionJournal.CAT_BLE,
                "BLE bridge address cached for auto-connect"
            )
        }

        private fun clearCachedAddressIfMatches(context: Context, address: String?) {
            val normalized = BleAutoConnect.normalizeAddress(address) ?: return
            if (cachedAddress(context) == normalized) {
                clearCachedAddress(context)
            }
        }

        private fun clearCachedAddress(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_DEVICE_ADDRESS).apply()
        }

        /**
         * Attempts to pair and configure the 32-byte AES key from Comma:
         * 1. If reachable over Wi-Fi/LAN, opens Comma's 2-minute pairing window.
         * 2. Connects over BLE and claims the pairing key via ECDH.
         * 3. Saves the key in private SharedPreferences.
         */
        fun fetchAndSaveKeyFromComma(context: Context, candidateIp: String? = null): String? {
            val ip = candidateIp?.trim().takeIf { !it.isNullOrEmpty() && !GalaxyCloudHost.isCloudEndpoint(it) }
                ?: context.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
                    .getString("comma_ip", null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
                ?: GalaxyLinks.HOTSPOT_GATEWAY

            // I-18: no personal-LAN fallbacks — only the saved/
            // candidate address and the two generic gateways
            // (comma hotspot, Android tethering).
            val candidates = linkedSetOf(ip, GalaxyLinks.HOTSPOT_GATEWAY, "192.168.43.1")
            for (cand in candidates) {
                try {
                    if (LanPairing.openPairingWindow(cand)) {
                        Log.i(TAG, "Opened pairing window on $cand")
                        break
                    }
                } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            }

            return try {
                val client = getSharedClient(context)
                client.claimAndSaveKey()
            } catch (e: Exception) {
                Log.w(TAG, "fetchAndSaveKeyFromComma failed: ${e.message}")
                null
            }
        }

        /**
         * Checks if a Comma Bluetooth device is bonded or in range. If found and no
         * pairing key is currently saved, launches a background worker to claim and configure it.
         */
        @SuppressLint("MissingPermission")
        fun autoConfigureIfBonded(context: Context, candidateIp: String? = null) {
            val mode = NavStateManager.connectionMode
            if (mode == CommaClient.MODE_LOCAL || mode == CommaClient.MODE_CLOUD ||
            mode == CommaClient.MODE_COMMA_CONNECT) return
            if (hasPairingKey(context)) return
            val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
            val adapter = manager.adapter ?: return
            if (!adapter.isEnabled) return

            val bondedDevices = try { adapter.bondedDevices } catch (_: SecurityException) { null } ?: return
            // I-18: identify by name/service, never a hard-coded
            // personal device MAC.
            val hasComma = bondedDevices.any { dev ->
                CommaDeviceMatcher.isBridge(
                    dev.name,
                    try { dev.uuids?.map { it.uuid.toString() } } catch (_: SecurityException) { null }
                )
            }
            if (hasComma) {
                Thread({
                    fetchAndSaveKeyFromComma(context, candidateIp)
                }, "comma-bt-autoconfig").start()
            }
        }

        /** Runtime permissions the BLE flow needs on this Android version. */
        fun missingPermissions(context: Context): List<String> {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return emptyList()
            val needed = listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            return needed.filter {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }
        }
    }

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var rxChar: BluetoothGattCharacteristic? = null
    @Volatile private var txChar: BluetoothGattCharacteristic? = null
    @Volatile private var infoChar: BluetoothGattCharacteristic? = null

    // Verbose per-attempt journal lines for the in-flight
    // connect() call only (review r3): the maintainer samples
    // it once backoff caps; manual connects journal in full.
    @Volatile private var attemptVerboseJournal = true

    @Volatile private var session: String = ""
    @Volatile private var challenge: ByteArray = ByteArray(0)
    @Volatile private var connected: Boolean = false
    @Volatile private var mtu: Int = 23
    private var counter: Long = 0

    // One-shot latches completed by GATT callbacks.
    @Volatile private var connectLatch: CountDownLatch? = null
    @Volatile private var discoverLatch: CountDownLatch? = null
    @Volatile private var mtuLatch: CountDownLatch? = null
    @Volatile private var descLatch: CountDownLatch? = null
    @Volatile private var readLatch: CountDownLatch? = null
    @Volatile private var readValue: ByteArray? = null
    @Volatile private var writeLatch: CountDownLatch? = null
    @Volatile private var gattError: String? = null
    @Volatile private var readError: String? = null
    @Volatile private var writeError: String? = null

    /** Wake every waiter (disconnect/error) instead of letting each
     * latch run out its full timeout holding clientMutex. */
    private fun failAllLatches() {
        connectLatch?.countDown(); discoverLatch?.countDown()
        mtuLatch?.countDown(); descLatch?.countDown()
        readLatch?.countDown(); writeLatch?.countDown()
    }

    fun isConnected(): Boolean = connected && session.isNotEmpty()

    private fun status(msg: String) {
        NavStateManager.setBleStatus(msg)
        // Connection journal (2026-11-19): every BLE status passes
        // through here; record the connection transitions only.
        when {
            msg == "Connected" || msg.startsWith("Connected (") ->
                ConnectionJournal.record(ConnectionJournal.CAT_BLE, "BLE connected")
            msg == "Disconnected" ->
                ConnectionJournal.record(ConnectionJournal.CAT_BLE, "BLE disconnected")
            msg == "Off" ->
                ConnectionJournal.record(ConnectionJournal.CAT_BLE, "BLE off")
        }
        try { onStatus(msg) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        if (msg == "Connected") {
            try { onConnectionStateChanged?.invoke(true) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        } else if (msg == "Disconnected" || msg == "Off") {
            try { onConnectionStateChanged?.invoke(false) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        }
    }

    private fun pairingKey(): ByteArray? {
        val hex = savedKeyHex(context) ?: return null
        return try {
            GalaxyBle.hexToBytes(hex)
        } catch (e: Exception) {
            // I-31: a corrupt saved key must be visible, not a
            // silent "no key" that loops re-pairing.
            Log.w(TAG, "Saved pairing key is not valid hex: ${e.message}")
            ConnectionJournal.recordError(ConnectionJournal.CAT_BLE, "pairing key decode", e)
            null
        }
    }

    /**
     * I-11 total-deadline accounting: every phase of a BLE
     * operation (scan, GATT connect/discover, MTU/descriptor,
     * claim, per-packet writes, response read) draws from ONE
     * deadline, so [timeoutMs] bounds the whole call — and thus
     * how long the global client mutex is held — instead of each
     * phase getting a fresh full timeout (a request could
     * previously hold the mutex for connect+claim+write+read
     * timeouts stacked, minutes in the worst case).
     */
    private fun remainingMs(deadlineMs: Long, what: String): Long {
        val left = deadlineMs - System.currentTimeMillis()
        if (left <= 0L) throw TimeoutException("$what exceeded its total deadline")
        return left
    }

    /**
     * Executes the ECDH claim protocol to pair with Comma and obtain a new 32-byte AES key.
     */
    fun claimAndSaveKey(timeoutMs: Long = 30000): String = synchronized(clientMutex) {
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        status("Connecting for claim…")
        ensureGattConnection(remainingMs(deadlineMs, "Bluetooth claim"))
        val chal = challenge.takeIf { it.isNotEmpty() }
            ?: throw IllegalStateException("No challenge received from Comma INFO characteristic")

        val keyPair = ClaimPairing.newKeyPair()
        val pubPoint = ClaimPairing.point(keyPair.public as ECPublicKey)
        val devName = Build.MODEL ?: "Pixel"
        val claimReq = ClaimPairing.request(pubPoint, devName)

        val frame = GalaxyBle.uint32be(claimReq.size) + claimReq
        val packets = GalaxyBle.packets(frame, mtu)

        status("Sending claim request…")
        for (p in packets) {
            writeSync(rxChar ?: throw IllegalStateException("Bluetooth disconnected during claim"), p, remainingMs(deadlineMs, "Bluetooth claim"))
        }

        status("Waiting for Comma claim response…")
        val replyFrame = readResponse(
            timeoutMs = minOf(25000L, remainingMs(deadlineMs, "Bluetooth claim"))
        )

        val claim = ClaimPairing.open(replyFrame, keyPair.private, chal)
        val keyHex = GalaxyBle.bytesToHex(claim.key)
        saveKeyHex(context, keyHex)
        NavStateManager.setBleStatus("Paired")
        status("Paired (${claim.adapterName.ifEmpty { "comma" }})")
        Log.i(TAG, "Successfully claimed pairing key (id=${claim.id})")
        return@synchronized keyHex
    }

    /** Blocking connect + bridge health check. Returns the health JSON. */
    fun connectAndHealth(timeoutMs: Long = 30000): JSONObject = synchronized(clientMutex) {
        // I-11: one total deadline (connect budget + health-check
        // budget) instead of each phase stacking a fresh timeout.
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        connect(remainingMs(deadlineMs, "Bluetooth connect+health"))
        val health = try {
            request(
                "GET", "/_bridge/health",
                timeoutMs = minOf(15000L, remainingMs(deadlineMs, "Bluetooth connect+health"))
            )
        } catch (e: Exception) {
            if (e is java.security.GeneralSecurityException || e.message?.contains("auth", true) == true || e.message?.contains("decrypt", true) == true) {
                Log.w(TAG, "Auth failure with current key: ${e.message}. Clearing key and re-claiming from Comma...")
                ConnectionJournal.recordError(ConnectionJournal.CAT_BLE, "BLE health auth (re-claiming)", e)
                saveKeyHex(context, null)
                claimAndSaveKey(remainingMs(deadlineMs, "Bluetooth connect+health"))
                request(
                    "GET", "/_bridge/health",
                    timeoutMs = minOf(15000L, remainingMs(deadlineMs, "Bluetooth connect+health"))
                )
            } else {
                throw e
            }
        }
        if (health.status != 200) {
            resetGatt("health HTTP ${health.status}")
            throw IllegalStateException("Bridge health check returned HTTP ${health.status}")
        }
        val json = health.bodyJson() ?: run {
            resetGatt("health not JSON")
            throw IllegalStateException("Bridge health response was not JSON")
        }
        val streams = buildString {
            append("protocol ").append(json.optInt("protocol", 0))
            if (json.optBoolean("readStream")) append(" · read-stream")
            if (json.optBoolean("notificationStream")) append(" · notify")
        }
        status("Connected ($streams)")
        return@synchronized json
    }

    /** Blocking connect: scan, GATT, MTU, INFO handshake. Auto-claims if no key is saved. */
    @SuppressLint("MissingPermission")
    fun connect(
        timeoutMs: Long = 30000,
        verboseJournal: Boolean = true
    ): Unit = synchronized(clientMutex) {
        attemptVerboseJournal = verboseJournal
        try {
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        if (isConnected() && hasPairingKey(context)) return@synchronized

        // If no pairing key is saved, try to open the claim window via LAN first
        if (!hasPairingKey(context)) {
            val savedIp = context.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
                .getString("comma_ip", null)?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }
            val candidates = linkedSetOf(savedIp, GalaxyLinks.HOTSPOT_GATEWAY, "192.168.43.1").filterNotNull()
            for (cand in candidates) {
                // I-11: LAN pairing attempts share connect()'s
                // total deadline; reserve time for the GATT phase.
                if (remainingMs(deadlineMs, "Bluetooth connect") < 8_000L) break
                if (LanPairing.openPairingWindow(cand)) {
                    Log.i(TAG, "Opened pairing window on $cand")
                    break
                }
            }
        }

        var attempt = 0
        while (true) {
            try {
                ensureGattConnection(remainingMs(deadlineMs, "Bluetooth connect"))
                if (!hasPairingKey(context)) {
                    claimAndSaveKey(remainingMs(deadlineMs, "Bluetooth connect"))
                }
                return@synchronized
            } catch (e: InterruptedException) {
                resetGatt("interrupted")
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                // A wedged GATT (failed/timed-out operation still
                // outstanding) must be torn down, never reused.
                // Reset FIRST: checking remaining time can throw
                // and must never skip teardown or mask e.
                if (BleRecovery.isRecoverable(e.message)) {
                    resetGatt("connect failed: ${e.message}")
                }
                if (attempt >= 1 || !BleRecovery.isRecoverable(e.message) ||
                    deadlineMs - System.currentTimeMillis() < 5_000L
                ) throw e
                ConnectionJournal.record(
                    ConnectionJournal.CAT_BLE,
                    "BLE connect recoverable failure, resetting GATT and retrying: ${e.message}"
                )
                attempt++
                Thread.sleep(BleRecovery.backoffMs(attempt - 1))
            }
        }
        } finally {
            attemptVerboseJournal = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun ensureGattConnection(timeoutMs: Long) {
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        if (isConnected()) return

        val missing = missingPermissions(context)
        if (missing.isNotEmpty()) {
            throw SecurityException("Bluetooth permission not granted: ${missing.joinToString()}")
        }
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            ?: throw IllegalStateException("Bluetooth is not available on this phone")
        val adapter = manager.adapter ?: throw IllegalStateException("Bluetooth is not available on this phone")
        if (!adapter.isEnabled) throw IllegalStateException("Bluetooth is off")

        // Auto-connect in the car (2026-12-19): direct-connect
        // to the last known bridge address first — no scan
        // against StarPort/AA radio contention. Only when that
        // fails (comma off, address changed) fall back to a
        // scan inside the same connect budget.
        val cached = cachedAddress(context)?.let { address ->
            try {
                adapter.getRemoteDevice(address)
            } catch (e: Exception) {
                Log.w(TAG, "Cached bridge address unusable: ${e.message}")
                clearCachedAddress(context)
                null
            }
        }
        if (cached != null) {
            try {
                connectToDevice(
                    cached,
                    BleAutoConnect.cachedAttemptDeadlineMs(
                        System.currentTimeMillis(), deadlineMs
                    ),
                    source = ConnectSource.CACHED
                )
                return
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                val remaining = deadlineMs - System.currentTimeMillis()
                if (attemptVerboseJournal) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_BLE,
                        "BLE cached-address connect failed: ${e.message} " +
                            "(remainingMs=$remaining)"
                    )
                }
                if (!BleAutoConnect.shouldScanAfterCachedFailure(remaining)) throw e
            }
        }

        status("Scanning for Galaxy bridge…")
        val device = scanForBridge(
            adapter,
            minOf(remainingMs(deadlineMs, "Bluetooth connect"), BleAutoConnect.SCAN_WINDOW_MS)
        )
            ?: throw IllegalStateException(
                "Galaxy Bluetooth bridge not found. The comma must be running the Galaxy Bluetooth " +
                    "build with pairing enabled, in range, and not already connected to another phone."
            )
        // Cache only after service/handshake verification in
        // connectToDevice (review r1): a scanned wrong device
        // must not poison the next attempt.
        connectToDevice(device, deadlineMs, source = ConnectSource.SCAN)
    }

    /** GATT connect + discovery + MTU + INFO handshake for one
     *  resolved [device], bounded by [deadlineMs]. */
    @SuppressLint("MissingPermission")
    private fun connectToDevice(
        device: BluetoothDevice,
        deadlineMs: Long,
        source: ConnectSource
    ) {
        if (attemptVerboseJournal) {
            ConnectionJournal.record(
                ConnectionJournal.CAT_BLE,
                "BLE connecting via ${source.label} (bondState=${device.bondState})"
            )
        }
        status("Connecting…")
        var g: BluetoothGatt? = null
        var lastErr: String? = null
        for (attempt in 1..2) {
            try {
                try { gatt?.disconnect() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                try { gatt?.close() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                gatt = null
                gattError = null
                connectLatch = CountDownLatch(1)
                discoverLatch = CountDownLatch(1)
                val transport = BluetoothDevice.TRANSPORT_LE
                Log.i(TAG, "Connecting GATT attempt $attempt to ${device.address} with TRANSPORT_LE (bondState=${device.bondState})")
                g = device.connectGatt(context, false, gattCallback, transport)
                gatt = g
                if (!connectLatch!!.await(
                        minOf(
                            remainingMs(deadlineMs, "Bluetooth connect"),
                            BleAutoConnect.GATT_CONNECT_WAIT_MS
                        ),
                        TimeUnit.MILLISECONDS
                    )) {
                    throw TimeoutException("Timed out connecting to the Galaxy bridge")
                }
                gattError?.let { throw IllegalStateException(it) }
                if (!discoverLatch!!.await(
                        minOf(remainingMs(deadlineMs, "Bluetooth connect"), 12000),
                        TimeUnit.MILLISECONDS
                    )) {
                    throw TimeoutException("Timed out discovering Galaxy bridge services")
                }
                gattError?.let { throw IllegalStateException(it) }
                lastErr = null
                break
            } catch (e: Exception) {
                lastErr = e.message
                Log.w(TAG, "GATT connect attempt $attempt failed: ${e.message}")
                try { g?.disconnect() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                try { g?.close() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
                gatt = null
                gattError = null
                if (attempt < 2) {
                    // Retry only inside the total deadline.
                    remainingMs(deadlineMs, "Bluetooth connect")
                    Thread.sleep(1200)
                }
            }
        }
        if (lastErr != null) {
            resetGatt("connect failed: $lastErr")
            throw IllegalStateException(lastErr)
        }

        val activeGatt = g ?: run {
            resetGatt("connect failed")
            throw IllegalStateException(lastErr ?: "Connection failed")
        }
        val service = activeGatt.getService(UUID.fromString(GalaxyBle.SERVICE_UUID))
            ?: run {
                // Wrong device at the cached address: forget it
                // so the next attempt scans instead of looping.
                clearCachedAddressIfMatches(context, device.address)
                resetGatt("service not found")
                throw IllegalStateException("Galaxy Bluetooth service was not found")
            }
        rxChar = service.getCharacteristic(UUID.fromString(GalaxyBle.RX_UUID))
        txChar = service.getCharacteristic(UUID.fromString(GalaxyBle.TX_UUID))
        infoChar = service.getCharacteristic(UUID.fromString(GalaxyBle.INFO_UUID))
        if (rxChar == null || txChar == null || infoChar == null) {
            clearCachedAddressIfMatches(context, device.address)
            resetGatt("incompatible characteristics")
            throw IllegalStateException("The comma bridge has incompatible Bluetooth characteristics")
        }

        // Request MTU 517 (packet payloads up to 512 bytes)
        try {
            mtuLatch = CountDownLatch(1)
            if (activeGatt.requestMtu(517)) {
                mtuLatch!!.await(
                    minOf(remainingMs(deadlineMs, "Bluetooth connect"), 3000),
                    TimeUnit.MILLISECONDS
                )
            }
        } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }

        // Enable notifications on NOTIFY_UUID if available
        val notifyChar = service.getCharacteristic(UUID.fromString(GalaxyBle.NOTIFY_UUID))
        if (notifyChar != null && (notifyChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            activeGatt.setCharacteristicNotification(notifyChar, true)
            val cccd = notifyChar.getDescriptor(CCCD_UUID)
            if (cccd != null) {
                descLatch = CountDownLatch(1)
                val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activeGatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION")
                    activeGatt.writeDescriptor(cccd)
                }
                if (ok) descLatch!!.await(
                    minOf(remainingMs(deadlineMs, "Bluetooth connect"), 3000),
                    TimeUnit.MILLISECONDS
                )
            }
        }

        // Session handshake: read INFO characteristic [version byte][16-byte session challenge]
        val info = readSync(infoChar ?: throw IllegalStateException("Bluetooth disconnected during handshake"), remainingMs(deadlineMs, "Bluetooth connect"))
        if (info.size < 17 || info[0].toInt() != 1) {
            resetGatt("invalid handshake")
            throw IllegalStateException("Invalid bridge session handshake (size=${info.size})")
        }
        challenge = info.copyOfRange(1, 17)
        session = GalaxyBle.bytesToHex(challenge)
        counter = 0
        connected = true
        saveCachedAddress(context, device.address)
        ConnectionJournal.record(
            ConnectionJournal.CAT_BLE,
            "BLE connected via ${source.label} mtu=$mtu"
        )
        status("Connected")
        // A bridge connection alone does NOT identify the app
        // transport (Param, 2026-11-04): only a heartbeat served over
        // this bridge does — see HeartbeatTransport.
        Log.i(TAG, "BLE connected successfully")
    }

    /** Blocking bridge request. One at a time; call from a worker thread. */
    fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 10000
    ): GalaxyBle.BridgeResponse = synchronized(clientMutex) {
        // I-11: one deadline for connect + claim + writes + read.
        val deadlineMs = System.currentTimeMillis() + timeoutMs
        var attempt = 0
        while (true) {
            var packetsWritten = 0
            var lastFrameBytes = 0
            var lastFramePackets = 0
            try {
                if (!isConnected()) {
                    connect(remainingMs(deadlineMs, "Bluetooth request"))
                }
                var key = pairingKey()
                if (key == null) {
                    claimAndSaveKey(remainingMs(deadlineMs, "Bluetooth request"))
                    key = pairingKey() ?: throw IllegalStateException("Pairing key missing after claim")
                }
                val id = UUID.randomUUID().toString()
                counter += 1
                val myCounter = counter
                val requestJson = GalaxyBle.buildRequest(id, session, myCounter, path, method, headers, body)
                val frame = GalaxyBle.sealRequest(requestJson, key)
                val packets = GalaxyBle.packets(frame, mtu)
                lastFrameBytes = frame.size
                lastFramePackets = packets.size
                // StarPort disconnect evidence (2026-12-18): a nav
                // push is the one moment a huge frame crosses the
                // comma's shared radio; journal its size and radio
                // time so the next report can prove or clear it.
                val frameStartedMs = System.currentTimeMillis()
                for (p in packets) {
                    writeSync(rxChar ?: throw IllegalStateException("Bluetooth disconnected during request"), p, remainingMs(deadlineMs, "Bluetooth request"))
                    packetsWritten++
                }
                if (packets.size > 8 || frame.size > 4096) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_BLE,
                        "BLE large frame $method ${path.substringBefore('?')}: " +
                            "frameBytes=${frame.size} packets=${packets.size} mtu=$mtu " +
                            "writeMs=${System.currentTimeMillis() - frameStartedMs}"
                    )
                }
                val responseFrame = readResponse(remainingMs(deadlineMs, "Bluetooth request"))
                val responseJson = GalaxyBle.openResponse(responseFrame, key)
                return@synchronized GalaxyBle.parseResponse(responseJson, id, session, myCounter)
            } catch (e: InterruptedException) {
                resetGatt("interrupted")
                Thread.currentThread().interrupt()
                throw e
            } catch (e: Exception) {
                val recoverable = BleRecovery.isRecoverable(e.message) || packetsWritten > 0
                if (recoverable) {
                    // Never leave a wedged GATT marked connected:
                    // that was the Galaxy-black-forever bug. Reset
                    // so the maintainer/next request reconnects.
                    ConnectionJournal.recordError(
                        ConnectionJournal.CAT_BLE,
                        "BLE request $method ${path.substringBefore('?')} " +
                            "(packetsWritten=$packetsWritten, attempt=$attempt, " +
                            "frameBytes=${lastFrameBytes}, packets=${lastFramePackets}, mtu=$mtu)",
                        e
                    )
                    resetGatt("request failed: ${e.message}")
                }
                if (!BleRecovery.shouldRetry(method, e.message, packetsWritten, attempt) ||
                    deadlineMs - System.currentTimeMillis() < 4_000L
                ) throw e
                attempt++
                ConnectionJournal.record(
                    ConnectionJournal.CAT_BLE,
                    "BLE request retry after reconnect: $method ${path.substringBefore('?')}"
                )
                Thread.sleep(BleRecovery.backoffMs(attempt - 1))
            }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException("unreachable")
    }

    /**
     * Reads TX characteristic in a polling loop, assembling incoming packets
     * and acknowledging with [2][seq] upon reassembly completion.
     */
    private fun readResponse(timeoutMs: Long): ByteArray {
        val assembler = GalaxyBle.FrameAssembler()
        val deadline = System.currentTimeMillis() + timeoutMs
        var emptyPollMs = 5L

        while (System.currentTimeMillis() < deadline) {
            val tx = txChar ?: throw IllegalStateException("Bluetooth disconnected during read")
            val packet = readSync(tx, (deadline - System.currentTimeMillis()).coerceAtLeast(1L))
            if (packet.isEmpty() || (packet.size == 1 && packet[0].toInt() == 0)) {
                // Adaptive poll (audit finding 27): a fixed 30 ms spin
                // burned CPU in the bridge's mutex for the whole wait;
                // back off 5 ms -> 40 ms while no data is arriving.
                try { Thread.sleep(emptyPollMs) } catch (_: InterruptedException) {}
                emptyPollMs = (emptyPollMs * 2).coerceAtMost(40L)
                continue
            }
            val frame = assembler.append(packet)
            if (frame != null) {
                val rx = rxChar
                if (rx != null && packet.size >= 5) {
                    val ack = byteArrayOf(2) + packet.copyOfRange(1, 5)
                    try {
                        writeSync(rx, ack, (deadline - System.currentTimeMillis()).coerceAtLeast(1L))
                    } catch (e: Exception) {
                        Log.w(TAG, "ACK write failed: ${e.message}")
                        ConnectionJournal.recordError(ConnectionJournal.CAT_BLE, "BLE ACK write", e)
                        if (BleRecovery.isRecoverable(e.message)) resetGatt("ACK write failed")
                    }
                }
                return frame
            }
        }
        throw TimeoutException("Bluetooth response timed out on TX")
    }

    fun disconnect() = resetGatt("disconnect", statusOverride = "Off")

    /** Tear the GATT session down so nothing wedged is reused. */
    @SuppressLint("MissingPermission")
    private fun resetGatt(reason: String, statusOverride: String? = null) {
        val wasConnected = connected
        connected = false
        mtu = 23
        session = ""
        challenge = ByteArray(0)
        val g = gatt
        gatt = null
        rxChar = null
        txChar = null
        infoChar = null
        if (gattError == null) gattError = "Bluetooth disconnected"
        readError = gattError
        writeError = gattError
        failAllLatches()
        try { g?.disconnect() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        try { g?.close() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
        if (wasConnected || statusOverride != null) {
            ConnectionJournal.record(ConnectionJournal.CAT_BLE, "BLE GATT reset: $reason")
        }
        status(statusOverride ?: "Disconnected")
    }

    @SuppressLint("MissingPermission")
    private fun scanForBridge(adapter: android.bluetooth.BluetoothAdapter, timeoutMs: Long): BluetoothDevice? {
        Log.i(TAG, "Starting BLE scan for Comma bridge...")
        val scanner = adapter.bluetoothLeScanner
        if (scanner != null) {
            val latch = CountDownLatch(1)
            val foundRef = java.util.concurrent.atomic.AtomicReference<BluetoothDevice?>()
            val serviceUuid = ParcelUuid.fromString(GalaxyBle.SERVICE_UUID)

            val callback = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val dev = result.device ?: return
                    val rec = result.scanRecord
                    val devName = dev.name ?: rec?.deviceName ?: ""
                    if (CommaDeviceMatcher.isBridge(
                            devName,
                            rec?.serviceUuids?.map { it.uuid.toString() }
                        )) {
                        if (foundRef.compareAndSet(null, dev)) {
                            Log.i(TAG, "Discovered Comma LE peripheral: ${dev.address} ($devName)")
                            ConnectionJournal.record(
                                ConnectionJournal.CAT_BLE,
                                "BLE scan found Galaxy bridge"
                            )
                            latch.countDown()
                        }
                    }
                }
                override fun onScanFailed(errorCode: Int) {
                    Log.w(TAG, "BLE scan failed with error code: $errorCode")
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_BLE,
                        "BLE scan failed (error $errorCode)"
                    )
                    latch.countDown()
                }
            }

            // I-18: service-UUID/name filters only — no personal
            // device-address filter.
            val filters = listOf(
                ScanFilter.Builder().setServiceUuid(serviceUuid).build(),
                ScanFilter.Builder().setDeviceName("Galaxy").build()
            )
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .build()
            try {
                scanner.startScan(filters, settings, callback)
                latch.await(
                    minOf(timeoutMs, BleAutoConnect.SCAN_WINDOW_MS),
                    TimeUnit.MILLISECONDS
                )
            } finally {
                try { scanner.stopScan(callback) } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            }
            val scanned = foundRef.get()
            if (scanned != null) return scanned
        }

        try {
            val bonded = adapter.bondedDevices
            val commaBond = bonded?.firstOrNull { dev ->
                CommaDeviceMatcher.isBridge(
                    dev.name,
                    try { dev.uuids?.map { it.uuid.toString() } } catch (_: SecurityException) { null }
                )
            }
            if (commaBond != null) {
                Log.i(TAG, "Found bonded Comma device fallback: ${commaBond.address} (${commaBond.name})")
                return commaBond
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not check bonded devices: ${e.message}")
        }
        return null
    }

    /**
     * Synchronous characteristic write, bounded by [timeoutMs]
     * (I-11: callers pass their remaining total deadline; the
     * 8 s default is only a per-write ceiling).
     */
    private fun writeSync(
        char: BluetoothGattCharacteristic,
        bytes: ByteArray,
        timeoutMs: Long = 8000
    ) {
        synchronized(this) {
            val g = gatt ?: throw IllegalStateException("Bluetooth disconnected")
            writeError = null
            val latch = CountDownLatch(1)
            writeLatch = latch
            val writeType = BleRecovery.writeTypeFor(char.properties)
            var startCode = -1
            val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                startCode = g.writeCharacteristic(char, bytes, writeType)
                startCode == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.writeType = writeType
                @Suppress("DEPRECATION")
                char.value = bytes
                @Suppress("DEPRECATION")
                g.writeCharacteristic(char)
            }
            if (!ok) {
                val e = IllegalStateException(
                    "Bluetooth write failed to start (code=$startCode ${bleStartCodeName(startCode)} size=${bytes.size} " +
                        "mtu=$mtu properties=${char.properties} writeType=$writeType)"
                )
                ConnectionJournal.recordError(ConnectionJournal.CAT_BLE, "BLE write start", e)
                throw e
            }
            if (!latch.await(minOf(timeoutMs, 8000L).coerceAtLeast(1L), TimeUnit.MILLISECONDS)) {
                val e = TimeoutException("Bluetooth write timed out (size=${bytes.size} mtu=$mtu)")
                ConnectionJournal.recordError(ConnectionJournal.CAT_BLE, "BLE write", e)
                throw e
            }
            writeError?.let { throw IllegalStateException(it) }
        }
    }

    private fun bleStartCodeName(code: Int): String = when (code) {
        0 -> "SUCCESS"
        200 -> "ERROR_GATT_WRITE_NOT_ALLOWED"
        201 -> "ERROR_GATT_WRITE_REQUEST_BUSY"
        202 -> "ERROR_GATT_WRITE_INVALID_LENGTH"
        -1 -> "legacy-no-code"
        else -> "code-$code"
    }

    /** Synchronous characteristic read, bounded by [timeoutMs] (I-11). */
    private fun readSync(
        char: BluetoothGattCharacteristic,
        timeoutMs: Long = 6000
    ): ByteArray {
        synchronized(this) {
            val g = gatt ?: throw IllegalStateException("Bluetooth disconnected")
            readValue = null
            readError = null
            val latch = CountDownLatch(1)
            readLatch = latch
            val ok = g.readCharacteristic(char)
            if (!ok) {
                val e = IllegalStateException("Bluetooth read failed to start on ${char.uuid}")
                ConnectionJournal.recordError(ConnectionJournal.CAT_BLE, "BLE read start", e)
                throw e
            }
            if (!latch.await(minOf(timeoutMs, 6000L).coerceAtLeast(1L), TimeUnit.MILLISECONDS)) {
                throw TimeoutException("Bluetooth read timed out on ${char.uuid}")
            }
            readError?.let { throw IllegalStateException(it) }
            return readValue ?: ByteArray(0)
        }
    }

    private enum class ConnectSource(val label: String) {
        CACHED("cached"), SCAN("scan")
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.d(TAG, "onConnectionStateChange: status=$status, newState=$newState")
            if (g !== gatt) {
                // Late callback from a superseded attempt: never let
                // it wipe the live session; just release its handle.
                try { g.close() } catch (_: Exception) {}
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS ||
                newState == BluetoothProfile.STATE_DISCONNECTED
            ) {
                // Status code (133 etc.) is the diagnosis; it
                // must reach the journal, not just Log.d.
                if (attemptVerboseJournal ||
                    status == BluetoothGatt.GATT_SUCCESS
                ) {
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_BLE,
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            "BLE GATT disconnected"
                        } else {
                            "BLE GATT error status=$status state=$newState"
                        }
                    )
                }
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    gattError = "Bluetooth connection failed (status $status)"
                } else if (gattError == null) {
                    gattError = "Bluetooth disconnected"
                }
                readError = gattError
                writeError = gattError
                connected = false
                mtu = 23
                session = ""
                challenge = ByteArray(0)
                // Release the scarce system GATT handle now; leaking
                // it on unexpected disconnect ends in status 133.
                gatt = null
                rxChar = null; txChar = null; infoChar = null
                try { g.close() } catch (_: Exception) {}
                status("Disconnected")
                failAllLatches()
                return
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectLatch?.countDown()
                try { g.discoverServices() } catch (e: Exception) { Log.w(TAG, "Ignored failure: ${e.javaClass.simpleName}: ${e.message}") }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            Log.d(TAG, "onServicesDiscovered: status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                gattError = "Bluetooth service discovery failed (status $status)"
            }
            discoverLatch?.countDown()
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (g !== gatt) return
            Log.d(TAG, "onMtuChanged: mtu=$newMtu, status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtu = newMtu.coerceAtLeast(23)
            } else {
                Log.w(TAG, "MTU negotiation failed (status $status); keeping mtu=$mtu")
            }
            mtuLatch?.countDown()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt) return
            Log.d(TAG, "onDescriptorWrite: desc=${descriptor.uuid}, status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Descriptor write failed (status $status); notifications may be off")
            }
            descLatch?.countDown()
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int
        ) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                readValue = value
            } else {
                readError = "Bluetooth read failed (status $status) on ${characteristic.uuid}"
                Log.w(TAG, "onCharacteristicRead status=$status for char=${characteristic.uuid}")
            }
            readLatch?.countDown()
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (g !== gatt) return
            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (readValue == null) {
                    @Suppress("DEPRECATION")
                    readValue = characteristic.value
                }
            } else {
                readError = "Bluetooth read failed (status $status) on ${characteristic.uuid}"
            }
            readLatch?.countDown()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (g !== gatt) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                writeError = "Bluetooth write failed (status $status) on ${characteristic.uuid}"
            }
            writeLatch?.countDown()
        }
    }
}
