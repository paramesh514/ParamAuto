package com.parampilot.auto

/**
 * Pure recovery policy for the Galaxy BLE bridge (2026-12-17:
 * "Bluetooth write failed to start" left Galaxy black forever —
 * the wedged GATT stayed marked connected, so the maintainer
 * never reconnected and every later request failed the same way).
 */
object BleRecovery {
    // BluetoothGattCharacteristic property bits (mirrored so this
    // policy is unit-testable without Android classes).
    const val PROPERTY_WRITE_NO_RESPONSE = 0x04
    const val PROPERTY_WRITE = 0x08
    const val WRITE_TYPE_DEFAULT = 0x02
    const val WRITE_TYPE_NO_RESPONSE = 0x01

    /** Write type the characteristic actually supports. Writing
     *  WRITE_TYPE_DEFAULT to a write-without-response-only
     *  characteristic fails to start on Android. */
    fun writeTypeFor(properties: Int): Int = when {
        properties and PROPERTY_WRITE != 0 -> WRITE_TYPE_DEFAULT
        properties and PROPERTY_WRITE_NO_RESPONSE != 0 -> WRITE_TYPE_NO_RESPONSE
        else -> WRITE_TYPE_DEFAULT
    }

    /** Failures after which the GATT session must be torn down
     *  (never reused): a failed/timed-out GATT operation can stay
     *  outstanding in the Android stack, so the next operation
     *  also fails to start until disconnect+close. */
    private val IDEMPOTENT = setOf("GET", "HEAD")
    private val RECOVERABLE = listOf(
        "write failed to start", "write timed out",
        "read failed to start", "read timed out",
        "response timed out", "bluetooth disconnected",
        "connection failed", "service discovery failed",
        "write failed (status", "read failed (status",
        "exceeded its total deadline", "timed out connecting",
        "timed out discovering"
    )

    fun isRecoverable(message: String?): Boolean {
        if (message == null) return false
        return RECOVERABLE.any { message.contains(it, ignoreCase = true) }
    }

    /** Failure known not to have transmitted anything. */
    fun neverTransmitted(message: String?): Boolean {
        if (message == null) return false
        return message.contains("write failed to start", ignoreCase = true)
    }

    /**
     * Retry once after reconnect only when the request cannot
     * have executed twice: idempotent methods, or any method
     * whose first packet never started writing (nothing reached
     * the comma). A POST whose frame was fully written but whose
     * response was lost is NOT retried.
     */
    fun shouldRetry(
        method: String,
        message: String?,
        packetsWritten: Int,
        attempt: Int
    ): Boolean {
        if (attempt >= 1 || !isRecoverable(message)) return false
        if (packetsWritten == 0 && neverTransmitted(message)) return true
        return method.uppercase(java.util.Locale.ROOT) in IDEMPOTENT
    }

    fun backoffMs(attempt: Int): Long = when (attempt) {
        0 -> 500L
        1 -> 1_500L
        else -> 4_000L
    }
}
