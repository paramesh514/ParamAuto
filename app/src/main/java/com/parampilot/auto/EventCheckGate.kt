package com.parampilot.auto

import android.content.Context

/**
 * Shared throttle for event-based checks (app update, model catalog).
 * No polling: callers invoke [tryAcquire] on an event (foreground,
 * comma-connected transition); the gate decides cheaply in memory.
 * Preferences are read once per process and written only when a
 * check actually runs or fails.
 *
 * Success throttles for [intervalMs]; a connect transition may run
 * sooner (after [transitionFloorMs] since the last attempt) but
 * never inside a failure backoff.
 */
class EventCheckGate(
    private val prefsName: String,
    private val intervalMs: Long,
    private val failureBackoffMs: Long = 5L * 60L * 1000L,
    private val transitionFloorMs: Long = 60_000L,
) {
    @Volatile private var loaded = false
    @Volatile private var nextAllowedMs = 0L
    @Volatile private var failureUntilMs = 0L
    @Volatile private var lastAttemptMs = 0L

    @Synchronized
    fun tryAcquire(context: Context, nowMs: Long, transition: Boolean = false): Boolean {
        load(context)
        // Wall clock stepped backwards (NTP/timezone correction):
        // persisted deadlines would wedge checks until it catches up.
        if (nowMs < lastAttemptMs ||
            nextAllowedMs - nowMs > intervalMs ||
            failureUntilMs - nowMs > failureBackoffMs
        ) {
            nextAllowedMs = 0L
            failureUntilMs = 0L
            lastAttemptMs = 0L
            persist(context)
        }
        if (nowMs < failureUntilMs) return false
        val due = nowMs >= nextAllowedMs
        val transitionDue = transition &&
            (lastAttemptMs <= 0L || nowMs - lastAttemptMs >= transitionFloorMs)
        if (!due && !transitionDue) return false
        lastAttemptMs = nowMs
        nextAllowedMs = nowMs + intervalMs
        persist(context)
        return true
    }

    /** Transient failure: retry after the backoff, not the interval. */
    @Synchronized
    fun markFailure(context: Context, nowMs: Long = System.currentTimeMillis()) {
        load(context)
        failureUntilMs = nowMs + failureBackoffMs
        nextAllowedMs = failureUntilMs
        persist(context)
    }

    private fun load(context: Context) {
        if (loaded) return
        val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        nextAllowedMs = prefs.getLong(KEY_NEXT_ALLOWED, 0L)
        failureUntilMs = prefs.getLong(KEY_FAILURE_UNTIL, 0L)
        lastAttemptMs = prefs.getLong(KEY_LAST_ATTEMPT, 0L)
        loaded = true
    }

    private fun persist(context: Context) {
        context.getSharedPreferences(prefsName, Context.MODE_PRIVATE).edit()
            .putLong(KEY_NEXT_ALLOWED, nextAllowedMs)
            .putLong(KEY_FAILURE_UNTIL, failureUntilMs)
            .putLong(KEY_LAST_ATTEMPT, lastAttemptMs)
            .apply()
    }

    private companion object {
        const val KEY_NEXT_ALLOWED = "next_allowed_ms"
        const val KEY_FAILURE_UNTIL = "failure_until_ms"
        const val KEY_LAST_ATTEMPT = "last_attempt_ms"
    }
}
