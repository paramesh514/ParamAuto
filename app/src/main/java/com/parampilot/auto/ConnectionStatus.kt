package com.parampilot.auto

/**
 * Layer-2 decision behind BOTH displays' connection pills
 * (3-layer architecture; phone since the 2026-11-04 refactor,
 * Auto since the business-logic push the same evening): given the
 * raw facts — mode, reachability, transport — decide WHICH
 * connection state the app is in. [Result.kind] is the shared
 * decision; each display renders it in its own words (the phone's
 * verbose [Result.text], Auto's short label), so the logic exists
 * exactly once.
 *
 * Pure: the caller resolves every live read (BLE link state,
 * Galaxy session state) into [Input] first.
 */
object ConnectionStatus {

    enum class Dot { GREEN, BLUE, RED, AMBER, MUTED }

    enum class Kind {
        SIMULATING,
        LOCAL_CONNECTED,
        SCANNING,
        LOCAL_OFFLINE,
        BLUETOOTH_CONNECTED,
        BLUETOOTH_OFFLINE,
        CLOUD_CONNECTED,
        CLOUD_CONFIG_ERROR,
        CLOUD_OFFLINE,
        COMMA_CONNECT_CONNECTED,
        COMMA_CONNECT_OFFLINE,
        SUNNY_BLE_CONNECTED,
        SUNNY_BLE_OFFLINE,
        PHONE_ONLY,
        OFFLINE
    }

    data class Result(val text: String, val dot: Dot, val kind: Kind)

    data class Input(
        val simulating: Boolean,
        val mode: String,
        val commaFound: Boolean,
        val commaIp: String?,
        val isGalaxyCloud: Boolean,
        val isScanning: Boolean,
        val bleConnected: Boolean,
        val cloudHasPassword: Boolean,
        val cloudAuthFailed: Boolean,
        /** "bluetooth" | "ip" | "cloud" | "none" — the heartbeat-identified transport. */
        val transportKey: String,
        /** NavStateManager.isBleConnected, for the AUTO/NONE heuristic. */
        val bleLinkUp: Boolean,
        /** Explicit Stock (athena) engine in AUTO while a Galaxy
         *  transport serves data: pill must show it, else an
         *  athena error while "Bluetooth" looks like a bug. */
        val stockEngineActive: Boolean = false
    )

    // The connected results recur across the explicit-mode and
    // auto branches (builders extracted 2026-11-08).
    private fun bluetoothConnected() = Result("Bluetooth", Dot.BLUE, Kind.BLUETOOTH_CONNECTED)
    private fun cloudConnected() = Result("Galaxy Cloud", Dot.BLUE, Kind.CLOUD_CONNECTED)
    private fun localConnected(label: String) = Result(label, Dot.GREEN, Kind.LOCAL_CONNECTED)

    fun resolve(input: Input): Result {
        if (input.simulating) return Result("Simulating", Dot.GREEN, Kind.SIMULATING)

        val cloudError = !input.cloudHasPassword || input.cloudAuthFailed
        val displayIp = input.commaIp?.takeIf { !GalaxyCloudHost.isCloudEndpoint(it) }

        fun cloudResult(): Result = when {
            input.commaFound -> cloudConnected()
            cloudError -> Result("Galaxy Cloud (Config Error)", Dot.RED, Kind.CLOUD_CONFIG_ERROR)
            // The heartbeat identified Cloud as the serving transport:
            // the state IS cloud, even while `found` lags a beat behind.
            input.transportKey == "cloud" ->
                Result("Galaxy Cloud (Offline)", Dot.MUTED, Kind.CLOUD_CONNECTED)
            else -> Result("Galaxy Cloud (Offline)", Dot.MUTED, Kind.CLOUD_OFFLINE)
        }

        val base = when (input.mode) {
            "local" -> when {
                input.commaFound ->
                    localConnected(displayIp ?: "Local")
                input.isScanning -> Result("Scanning…", Dot.AMBER, Kind.SCANNING)
                else -> Result(
                    if (displayIp != null) "$displayIp (Offline)" else "Local (Offline)",
                    Dot.MUTED,
                    Kind.LOCAL_OFFLINE
                )
            }
            "bluetooth" -> if (input.bleConnected) {
                bluetoothConnected()
            } else {
                Result("Bluetooth (Offline)", Dot.MUTED, Kind.BLUETOOTH_OFFLINE)
            }
            "cloud" -> cloudResult()
            // Transport label follows connectivity mode (Param,
            // 2026-12-25): comma_connect is "Comma Connect",
            // never Local/Bluetooth/Cloud Galaxy labels.
            CommaClient.MODE_COMMA_CONNECT -> if (input.commaFound)
                Result("Comma Connect", Dot.GREEN, Kind.COMMA_CONNECT_CONNECTED)
            else Result("Comma Connect (Offline)", Dot.MUTED, Kind.COMMA_CONNECT_OFFLINE)
            SunnyBle.MODE -> if (input.commaFound)
                Result("Bluetooth", Dot.BLUE, Kind.SUNNY_BLE_CONNECTED)
            else Result("Bluetooth (Offline)", Dot.MUTED, Kind.SUNNY_BLE_OFFLINE)
            "phone_only", "none" -> Result("Phone only", Dot.MUTED, Kind.PHONE_ONLY)
            else -> when (input.transportKey) { // "auto": follow the identified transport
                "bluetooth" -> bluetoothConnected()
                "ip" -> localConnected(input.commaIp ?: "Connected")
                "cloud" -> cloudResult()
                else -> {
                    // transportKey is none of bluetooth/ip/cloud
                    // here (the when above consumed them), so the
                    // heuristic rests on the link/session facts.
                    val isBle = input.bleLinkUp
                    val isCloud = input.isGalaxyCloud ||
                        GalaxyCloudHost.isCloudEndpoint(input.commaIp)
                    when {
                        isBle -> bluetoothConnected()
                        isCloud && !input.commaFound && cloudError ->
                            Result("Galaxy Cloud (Config Error)", Dot.RED, Kind.CLOUD_CONFIG_ERROR)
                        isCloud && input.commaFound ->
                            cloudConnected()
                        input.commaFound && input.commaIp != null ->
                            localConnected(input.commaIp)
                        else -> Result("Offline", Dot.MUTED, Kind.OFFLINE)
                    }
                }
            }
        }
        return if (input.stockEngineActive &&
            base.kind in setOf(
                Kind.BLUETOOTH_CONNECTED, Kind.LOCAL_CONNECTED,
                Kind.CLOUD_CONNECTED
            )
        ) base.copy(text = base.text + " · Stock nav") else base
    }
}
