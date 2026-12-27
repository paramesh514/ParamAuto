package com.parampilot.auto

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Athena settings store (Param, 2026-12-25): target preference,
 * dongle ID, and the comma JWT. The JWT is encrypted with an
 * Android Keystore AES/GCM key before it touches prefs and is
 * never logged. Existing Mapbox/Google keys predate this and stay
 * as they are — this store does not migrate or touch them.
 */
class AthenaNavStore(
    private val prefs: SharedPreferences,
    private val cipher: SecretCipher
) {
    interface SecretCipher {
        fun encrypt(plain: String): String
        fun decrypt(cipherText: String): String?
    }

    fun preference(): NavTargetPreference =
        NavTargetPreference.parse(prefs.getString(KEY_PREFERENCE, null))

    fun setPreference(preference: NavTargetPreference) {
        prefs.edit().putString(KEY_PREFERENCE, preference.name).apply()
    }

    /** User-entered dongle only (learned value never overwrites). */
    fun manualDongleId(): String? =
        prefs.getString(KEY_DONGLE, null)?.trim()?.ifEmpty { null }

    /** Effective dongle: user-entered, else Galaxy-learned. */
    fun dongleId(): String? = manualDongleId() ?: learnedDongleId()

    fun learnedDongleId(): String? =
        prefs.getString(KEY_LEARNED_DONGLE, null)?.trim()?.ifEmpty { null }

    fun setLearnedDongleId(dongleId: String?) {
        val clean = dongleId?.trim()?.ifEmpty { null }
        synchronized(historyLock) {
            val clearContact = (manualDongleId() ?: clean) != dongleId()
            prefs.edit().apply {
                if (clean == null) remove(KEY_LEARNED_DONGLE)
                else putString(KEY_LEARNED_DONGLE, clean)
                if (clearContact) {
                    remove(KEY_LAST_ATHENA_CONTACT_WALL_MS)
                    remove(KEY_EVER_CONNECTED)
                    remove(KEY_SAVED_NEXT)
                    remove(KEY_OFFLINE_SNAPSHOT)
                    remove(KEY_OFFLINE_SNAPSHOT_AT)
                }
            }.apply()
            if (clearContact) bumpContactHistoryVersionLocked()
        }
    }

    fun learnedDongleSuffix(): String? =
        prefs.getString(KEY_LEARNED_SUFFIX, null)?.trim()?.ifEmpty { null }

    fun setLearnedDongleSuffix(suffix: String?) {
        val clean = suffix?.trim()?.lowercase()?.ifEmpty { null }
        prefs.edit().apply {
            if (clean == null) remove(KEY_LEARNED_SUFFIX)
            else putString(KEY_LEARNED_SUFFIX, clean)
        }.apply()
    }

    fun setDongleId(dongleId: String?) {
        val clean = dongleId?.trim()?.ifEmpty { null }
        synchronized(historyLock) {
            val clearContact = (clean ?: learnedDongleId()) != dongleId()
            prefs.edit().apply {
                if (clean == null) remove(KEY_DONGLE) else putString(KEY_DONGLE, clean)
                if (clearContact) {
                    remove(KEY_LAST_ATHENA_CONTACT_WALL_MS)
                    remove(KEY_EVER_CONNECTED)
                    remove(KEY_SAVED_NEXT)
                    remove(KEY_OFFLINE_SNAPSHOT)
                    remove(KEY_OFFLINE_SNAPSHOT_AT)
                }
            }.apply()
            if (clearContact) bumpContactHistoryVersionLocked()
        }
    }

    fun jwt(): String? = readEncrypted(KEY_JWT)

    /** Returns false when encryption failed; nothing is stored then. */
    fun setJwt(jwt: String?): Boolean {
        val clean = jwt?.trim()?.ifEmpty { null }
        if (clean == null) {
            synchronized(historyLock) {
                prefs.edit()
                    .remove(KEY_JWT)
                    .remove(KEY_LAST_ATHENA_CONTACT_WALL_MS)
                    .remove(KEY_EVER_CONNECTED)
                    .remove(KEY_SAVED_NEXT)
                    .remove(KEY_OFFLINE_SNAPSHOT)
                    .remove(KEY_OFFLINE_SNAPSHOT_AT)
                    .apply()
                bumpContactHistoryVersionLocked()
            }
            return true
        }
        val encrypted = try {
            cipher.encrypt(clean)
        } catch (e: Exception) {
            return false
        }
        // Decrypt outside historyLock (Keystore crypto); inside,
        // recheck ciphertext unchanged before trusting compare.
        val storedBefore = prefs.getString(KEY_JWT, null)
        val prev = if (storedBefore != null) readEncrypted(KEY_JWT) else null
        synchronized(historyLock) {
            val changed = prefs.getString(KEY_JWT, null) != storedBefore ||
                prev != clean
            prefs.edit().apply {
                putString(KEY_JWT, encrypted)
                if (changed) {
                    remove(KEY_LAST_ATHENA_CONTACT_WALL_MS)
                    remove(KEY_EVER_CONNECTED)
                    remove(KEY_SAVED_NEXT)
                    remove(KEY_OFFLINE_SNAPSHOT)
                    remove(KEY_OFFLINE_SNAPSHOT_AT)
                }
            }.apply()
            if (changed) bumpContactHistoryVersionLocked()
        }
        return true
    }

    fun hasJwt(): Boolean = prefs.getString(KEY_JWT, null) != null

    /** Optional Mapbox pk token for fork builds that accept
     *  setMapboxToken. Never required for destination send. */
    fun mapboxToken(): String? = readEncrypted(KEY_MAPBOX)

    private fun readEncrypted(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        var definiteLoss = false
        val plain = try {
            cipher.decrypt(stored)?.trim()?.ifEmpty { null }
        } catch (e: Exception) {
            // Wipe only on definite credential loss (bad tag /
            // unrecoverable key / corrupt encoding); transient
            // Keystore errors keep the ciphertext for retry.
            definiteLoss = e is javax.crypto.AEADBadTagException ||
                e is java.security.UnrecoverableKeyException ||
                e is java.security.InvalidKeyException ||
                e is javax.crypto.IllegalBlockSizeException ||
                e is IllegalArgumentException
            if (definiteLoss) KeystoreSecretCipher.clearCachedKey()
            null
        }
        if (plain == null && definiteLoss) {
            prefs.edit().remove(key).apply()
        }
        return plain
    }

    fun setMapboxToken(token: String?): Boolean {
        val clean = token?.trim()?.ifEmpty { null }
        if (clean == null) {
            prefs.edit().remove(KEY_MAPBOX).apply()
            return true
        }
        val encrypted = try {
            cipher.encrypt(clean)
        } catch (e: Exception) {
            return false
        }
        prefs.edit().putString(KEY_MAPBOX, encrypted).apply()
        return true
    }

    fun hasMapboxToken(): Boolean = prefs.getString(KEY_MAPBOX, null) != null

    /** Cheap UI-thread check: no Keystore decrypt. A stale
     *  undecryptable JWT is wiped at send time (see [jwt]). */
    fun isConfigured(): Boolean =
        AthenaNavClient.validDongleId(dongleId().orEmpty()) && hasJwt()

    /** Persisted athena-trip flag: cancel X must clear athena even
     *  after process death, and only for athena trips. */
    fun sessionActive(): Boolean = prefs.getBoolean(KEY_SESSION, false)

    fun setSessionActive(active: Boolean) {
        prefs.edit().putBoolean(KEY_SESSION, active).apply()
    }

    /** Wall-clock ms of last successful athena contact for the
     *  current dongle/JWT, or 0L if unknown/cleared. */
    fun lastAthenaContactWallMs(): Long =
        prefs.getLong(KEY_LAST_ATHENA_CONTACT_WALL_MS, 0L)

    fun setLastAthenaContactWallMs(
        wallMs: Long, expectedHistoryVersion: Long? = null
    ) {
        synchronized(historyLock) {
            if (expectedHistoryVersion != null &&
                expectedHistoryVersion != contactHistoryVersion) return
            if (wallMs <= 0L) {
                prefs.edit().remove(KEY_LAST_ATHENA_CONTACT_WALL_MS).apply()
            } else if (wallMs > lastAthenaContactWallMs() ||
                lastAthenaContactWallMs() > wallMs + 60_000L) {
                // Second clause: NTP backward jump poisoned future
                // stamp; recover instead of locking out (r5).
                prefs.edit()
                    .putLong(KEY_LAST_ATHENA_CONTACT_WALL_MS, wallMs)
                    .putBoolean(KEY_EVER_CONNECTED, true)
                    .putBoolean(KEY_SAVED_NEXT, false).apply()
            }
        }
    }

    /** Sticky Comma Connect (Param 2026-12-27): once connected,
     *  never reads not-connected again; offline = waiting/retry.
     *  Cleared only by clearAll / credential change. */
    fun everConnected(): Boolean =
        prefs.getBoolean(KEY_EVER_CONNECTED, false)

    fun setEverConnected() {
        if (!everConnected()) {
            prefs.edit().putBoolean(KEY_EVER_CONNECTED, true).apply()
        }
    }

    /** Destination saved_next in comma DB, waiting for boot. */
    fun savedNextPending(): Boolean =
        prefs.getBoolean(KEY_SAVED_NEXT, false)

    fun setSavedNextPending(pending: Boolean) {
        prefs.edit().putBoolean(KEY_SAVED_NEXT, pending).apply()
    }

    /** Last Comma Connect offline-data snapshot (JSON summary,
     *  no signed URLs/secrets) + fetch wall time for honest age. */
    fun offlineSnapshot(): Pair<String, Long>? {
        val json = prefs.getString(KEY_OFFLINE_SNAPSHOT, null)
            ?: return null
        val at = prefs.getLong(KEY_OFFLINE_SNAPSHOT_AT, 0L)
        return if (at > 0L) json to at else null
    }

    fun setOfflineSnapshot(json: String, atWallMs: Long) {
        prefs.edit()
            .putString(KEY_OFFLINE_SNAPSHOT, json)
            .putLong(KEY_OFFLINE_SNAPSHOT_AT, atWallMs)
            .apply()
    }

    fun clearAll() {
        synchronized(historyLock) {
            prefs.edit()
                .remove(KEY_DONGLE)
                .remove(KEY_JWT)
                .remove(KEY_MAPBOX)
                .remove(KEY_PREFERENCE)
                .remove(KEY_SESSION)
                .remove(KEY_LEARNED_DONGLE)
                .remove(KEY_LEARNED_SUFFIX)
                .remove(KEY_LAST_ATHENA_CONTACT_WALL_MS)
                .remove(KEY_EVER_CONNECTED)
                .remove(KEY_SAVED_NEXT)
                .remove(KEY_OFFLINE_SNAPSHOT)
                .remove(KEY_OFFLINE_SNAPSHOT_AT)
                .apply()
            bumpContactHistoryVersionLocked()
        }
    }

    companion object {
        private const val PREFS = "athena_nav"
        private const val KEY_PREFERENCE = "nav_target_preference"
        private const val KEY_DONGLE = "dongle_id"
        private const val KEY_JWT = "jwt_encrypted"
        private const val KEY_MAPBOX = "mapbox_encrypted"
        private const val KEY_SESSION = "athena_session_active"
        private const val KEY_LEARNED_DONGLE = "learned_dongle_id"
        private const val KEY_LEARNED_SUFFIX = "learned_dongle_suffix"
        private const val KEY_LAST_ATHENA_CONTACT_WALL_MS = "last_athena_contact_wall_ms"
        private const val KEY_EVER_CONNECTED = "comma_connect_ever_connected"
        private const val KEY_SAVED_NEXT = "comma_connect_saved_next"
        private const val KEY_OFFLINE_SNAPSHOT = "comma_connect_offline_snapshot"
        private const val KEY_OFFLINE_SNAPSHOT_AT = "comma_connect_offline_snapshot_at"

        private val historyVersion = java.util.concurrent.atomic.AtomicLong(0L)
        private val historyLock = Any()

        /** Monotonic counter bumped when credential changes or clearAll
         *  wipe last-contact history so NavStateManager drops its cache. */
        val contactHistoryVersion: Long get() = historyVersion.get()

        private fun bumpContactHistoryVersionLocked() {
            historyVersion.incrementAndGet()
        }

        /** Unencrypted Long only: no Keystore/cipher construction,
         *  safe on UI/render thread (review r1). */
        fun readLastAthenaContactWallMs(context: Context): Long =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_ATHENA_CONTACT_WALL_MS, 0L)

        /** Version-guarded write without constructing the store /
         *  cipher (review r2). */
        fun writeLastAthenaContactWallMs(
            context: Context, wallMs: Long, expectedHistoryVersion: Long
        ) {
            if (wallMs <= 0L) return
            synchronized(historyLock) {
                if (expectedHistoryVersion != contactHistoryVersion) return
                val prefs = context.getSharedPreferences(
                    PREFS, Context.MODE_PRIVATE)
                // Monotonic: older in-flight write never wins (r4),
                // unless stored is far-future NTP poison (r5).
                val stored = prefs.getLong(
                    KEY_LAST_ATHENA_CONTACT_WALL_MS, 0L)
                if (wallMs > stored || stored > wallMs + 60_000L) {
                    prefs.edit()
                        .putLong(KEY_LAST_ATHENA_CONTACT_WALL_MS, wallMs)
                        .putBoolean(KEY_EVER_CONNECTED, true)
                        .putBoolean(KEY_SAVED_NEXT, false)
                        .apply()
                }
            }
        }

        fun create(context: Context): AthenaNavStore = AthenaNavStore(
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE),
            KeystoreSecretCipher
        )
    }
}

/** AES/GCM with a non-exportable Android Keystore key; IV prepended. */
object KeystoreSecretCipher : AthenaNavStore.SecretCipher {
    private const val ALIAS = "paramauto_athena_jwt"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    @Volatile private var cachedKey: SecretKey? = null
    @Synchronized fun clearCachedKey() {
        cachedKey = null
        try {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .deleteEntry(ALIAS)
        } catch (_: Exception) {}
    }

    @Synchronized
    private fun key(): SecretKey {
        cachedKey?.let { return it }
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)
            ?.let { cachedKey = it.secretKey; return it.secretKey }
        val generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        )
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey().also { cachedKey = it }
    }

    override fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + encrypted, Base64.NO_WRAP)
    }

    override fun decrypt(cipherText: String): String? {
        val raw = Base64.decode(cipherText, Base64.NO_WRAP)
        if (raw.size <= IV_BYTES) throw IllegalArgumentException("corrupt")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(
            Cipher.DECRYPT_MODE, key(),
            GCMParameterSpec(TAG_BITS, raw.copyOfRange(0, IV_BYTES))
        )
        return String(
            cipher.doFinal(raw.copyOfRange(IV_BYTES, raw.size)),
            Charsets.UTF_8
        )
    }
}
