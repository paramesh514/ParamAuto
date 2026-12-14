package com.parampilot.auto

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Google-Maps-standard voice guidance (audit 2026-12-12: ParamAuto
 * had turn banners/lanes/ETA but no spoken instructions at all).
 *
 * Pure announcer in the shared business layer: phone and car share
 * the same maneuver, so one announcer speaks for both surfaces.
 * Stages like Google Maps: prepare (speed-scaled), approach, now.
 * Each stage speaks once per maneuver; jumping straight into a
 * closer stage speaks only that stage (no burst of stale prompts).
 */
class VoiceGuidanceAnnouncer {

    enum class Stage { PREPARE, APPROACH, NOW, ARRIVED }

    private var maneuverKey: String? = null
    private var spoken: MutableSet<Stage> = mutableSetOf()
    private var lastDistanceM: Double = Double.NaN

    @Synchronized
    fun reset() {
        maneuverKey = null
        spoken.clear()
        lastDistanceM = Double.NaN
    }

    /** Returns the phrase to speak now, or null. Thread-safe: the
     *  shared controller may be ticked from car/main/location paths. */
    @Synchronized
    fun onManeuver(m: NavManeuver, speedMs: Double): String? {
        if (!m.valid) return null
        // Missing distance reads 0.0; that is not "turn now".
        if (!m.distanceM.isFinite() || m.distanceM < 0.0) return null
        val kind = ManeuverLogic.classify(m.type, m.modifier)
        if (kind == ManeuverKind.PASS_THROUGH) return null
        val key = "${m.type}|${m.modifier}|${m.street}"
        // Consecutive identical turns (same type/modifier/street,
        // e.g. two unnamed right turns) share a key: a large forward
        // distance jump after the previous one was reached means a
        // NEW maneuver, not the same one getting farther away.
        val jumpedToNext = key == maneuverKey && lastDistanceM.isFinite() &&
            m.distanceM > lastDistanceM + NEXT_MANEUVER_JUMP_M &&
            (Stage.NOW in spoken || m.distanceM > approachDistanceM(speedMs))
        if (key != maneuverKey || jumpedToNext) {
            maneuverKey = key
            spoken = mutableSetOf()
        }
        lastDistanceM = m.distanceM
        if (kind == ManeuverKind.ARRIVE) {
            // distanceM == 0.0 is "missing", not "arrived".
            if (m.distanceM > 0.0 &&
                m.distanceM <= PhoneGuidance.ARRIVAL_DISTANCE_M &&
                spoken.add(Stage.ARRIVED)
            ) return "You have arrived at your destination."
            return null
        }
        if (m.distanceM <= 0.0) return null
        val stage = stageFor(m.distanceM, speedMs) ?: return null
        if (stage in spoken) return null
        // Mark this and all farther stages spoken: never burst.
        spoken.addAll(Stage.values().filter { it.ordinal <= stage.ordinal })
        return phrase(m, stage)
    }

    companion object {
        /** Forward jump (m) that marks a new same-key maneuver. */
        const val NEXT_MANEUVER_JUMP_M = 300.0

        private fun saneSpeed(speedMs: Double): Double =
            if (speedMs.isFinite() && speedMs > 0.0) speedMs else 0.0

        fun prepareDistanceM(speedMs: Double): Double =
            (saneSpeed(speedMs) * 60.0).coerceIn(500.0, 3000.0)

        fun approachDistanceM(speedMs: Double): Double =
            (saneSpeed(speedMs) * 15.0).coerceIn(150.0, 500.0)

        const val NOW_DISTANCE_M = 60.0

        fun stageFor(distanceM: Double, speedMs: Double): Stage? = when {
            !distanceM.isFinite() || distanceM <= 0.0 -> null
            distanceM <= NOW_DISTANCE_M -> Stage.NOW
            distanceM <= approachDistanceM(speedMs) -> Stage.APPROACH
            distanceM <= prepareDistanceM(speedMs) -> Stage.PREPARE
            else -> null
        }

        fun instruction(m: NavManeuver): String {
            val mod = m.modifier.lowercase()
            val type = m.type.lowercase()
            val base = when {
                mod.contains("uturn") || mod.contains("u-turn") -> "Make a U-turn"
                type.contains("roundabout") || type.contains("rotary") ->
                    "At the roundabout, take the exit"
                type.contains("on ramp") || type.contains("on-ramp") -> when {
                    mod.contains("left") -> "Take the ramp on the left"
                    mod.contains("right") -> "Take the ramp on the right"
                    else -> "Take the ramp"
                }
                type.contains("ramp") || type.contains("exit") -> when {
                    mod.contains("left") -> "Take the exit on the left"
                    mod.contains("right") -> "Take the exit on the right"
                    else -> "Take the exit"
                }
                type.contains("merge") -> "Merge"
                type.contains("fork") -> when {
                    mod.contains("left") -> "Keep left at the fork"
                    mod.contains("right") -> "Keep right at the fork"
                    else -> "Keep straight at the fork"
                }
                mod.contains("sharp left") -> "Make a sharp left turn"
                mod.contains("sharp right") -> "Make a sharp right turn"
                mod.contains("slight left") -> "Bear left"
                mod.contains("slight right") -> "Bear right"
                mod.contains("left") -> "Turn left"
                mod.contains("right") -> "Turn right"
                else -> "Continue straight"
            }
            val street = m.street.trim()
            return if (street.isNotEmpty() &&
                !street.equals("destination", ignoreCase = true)
            ) "$base onto $street" else base
        }

        fun distancePhrase(distanceM: Double): String {
            val miles = distanceM / Units.METERS_PER_MILE
            val feet = distanceM * Units.FEET_PER_METER
            return when {
                // Tenths of a mile, matching the visual banner, so
                // speech and banner never disagree (0.96 mi used to
                // announce "a quarter mile").
                miles >= 0.3 -> when {
                    miles in 0.45..0.55 -> "In half a mile"
                    else -> {
                        val rounded = (miles * 10).roundToInt() / 10.0
                        val whole = rounded.roundToInt()
                        when {
                            rounded == 1.0 -> "In 1 mile"
                            rounded == whole.toDouble() -> "In $whole miles"
                            else -> "In $rounded miles"
                        }
                    }
                }
                feet >= 1100 -> "In a quarter mile"
                else -> "In ${(feet / 50).roundToInt().coerceAtLeast(1) * 50} feet"
            }
        }
        fun phrase(m: NavManeuver, stage: Stage): String = when (stage) {
            Stage.NOW -> "${instruction(m)}."
            Stage.APPROACH, Stage.PREPARE ->
                "${distancePhrase(m.distanceM)}, ${instruction(m).replaceFirstChar { it.lowercase() }}."
            Stage.ARRIVED -> "You have arrived at your destination."
        }
    }
}

/** On/off preference, Google-Maps default on. Shared by phone,
 * car and settings: one persisted state + observer, so muting on
 * any surface updates the others immediately (2026-12-14). */
object VoiceGuidancePrefs {
    enum class Source(val label: String) {
        CAR("car"), PHONE("phone"), SETTINGS("settings")
    }

    private const val PREFS = "voice_guidance"
    private const val KEY = "enabled"
    private val lock = Any()
    private val listeners =
        java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    // Cached: read at 1 Hz by the controller ticker; the first
    // SharedPreferences load is the only disk touch.
    @Volatile private var cached: Boolean? = null

    fun addListener(listener: (Boolean) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun isEnabled(context: Context): Boolean = synchronized(lock) {
        cached ?: context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY, true).also { cached = it }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val changed = synchronized(lock) {
            val was = cached
            cached = enabled
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY, enabled).apply()
            was != enabled
        }
        if (changed) listeners.forEach { runCatching { it(enabled) } }
    }

    fun journalDetail(source: Source, enabled: Boolean): String =
        "mute tapped (${source.label}): voice guidance " +
            if (enabled) "on" else "muted"

    /** Shared mute toggle; returns new enabled state. */
    fun toggle(context: Context, source: Source): Boolean {
        val enable = synchronized(lock) {
            val next = !(cached ?: context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY, true).also { cached = it })
            cached = next
            context.applicationContext
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY, next).apply()
            next
        }
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV, journalDetail(source, enable))
        listeners.forEach { runCatching { it(enable) } }
        return enable
    }
}

/**
 * Thin Android TTS wrapper; lazy init, flush queue per prompt.
 * Navigation audio attributes + transient-duck audio focus so
 * prompts duck music/podcasts and route as guidance in Android
 * Auto; focus is abandoned when the utterance finishes/errors.
 */
class VoiceGuidanceSpeaker(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    // One cached request for the speaker's life: building a new
    // one per utterance leaked the previous and let a stale
    // callback abandon the current utterance's focus.
    private val focusRequest: AudioFocusRequest by lazy {
        AudioFocusRequest.Builder(
            AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
        ).setAudioAttributes(audioAttributes)
            .setWillPauseWhenDucked(false)
            .build()
    }
    private var focusHeld = false
    private var activeUtteranceId: String? = null
    private var utteranceSeq = 0
    private var ready = false
    private var failedAtMs = 0L
    private var pending: String? = null
    private var pendingAtMs = 0L
    private var tts: TextToSpeech? = null
    private var shutDown = false

    init { initTts() }

    @Synchronized
    private fun initTts() {
        if (shutDown) return
        ready = false
        tts = TextToSpeech(appContext) { status ->
            synchronized(this) {
                if (shutDown) return@synchronized
                if (status != TextToSpeech.SUCCESS) {
                    // Never retain/overwrite pending forever on a
                    // dead engine; a later prompt retries init.
                    ready = false
                    failedAtMs = System.currentTimeMillis()
                    pending = null
                    try { tts?.shutdown() } catch (_: Exception) {}
                    tts = null
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "voice: TTS init failed ($status)"
                    )
                    return@synchronized
                }
                val engine = tts ?: return@synchronized
                engine.setAudioAttributes(audioAttributes)
                val lang = engine.setLanguage(Locale.US)
                if (lang == TextToSpeech.LANG_MISSING_DATA ||
                    lang == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    val fallback = engine.setLanguage(Locale.getDefault())
                    ConnectionJournal.record(
                        ConnectionJournal.CAT_NAV,
                        "voice: en-US unavailable ($lang), default locale -> $fallback"
                    )
                }
                engine.setOnUtteranceProgressListener(
                    object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) =
                            abandonFocus(utteranceId)
                        @Deprecated("deprecated in API 21")
                        override fun onError(utteranceId: String?) =
                            abandonFocus(utteranceId)
                        override fun onError(utteranceId: String?, errorCode: Int) =
                            abandonFocus(utteranceId)
                        // QUEUE_FLUSH / stop() interrupt via onStop,
                        // not onDone; without this focus stayed held
                        // and music stayed ducked.
                        override fun onStop(utteranceId: String?, interrupted: Boolean) =
                            abandonFocus(utteranceId)
                    }
                )
                ready = true
                failedAtMs = 0L
                val queued = pending
                val queuedAt = pendingAtMs
                pending = null
                // A prompt queued through slow engine startup may
                // already be past the turn; drop stale phrases.
                if (queued != null &&
                    System.currentTimeMillis() - queuedAt <= PENDING_MAX_AGE_MS
                ) speakLocked(queued)
            }
        }
    }

    @Synchronized
    fun speak(text: String) {
        if (shutDown) return
        if (!ready) {
            pending = text
            pendingAtMs = System.currentTimeMillis()
            // Retry a failed engine at most every 30 s.
            if (failedAtMs > 0L &&
                System.currentTimeMillis() - failedAtMs > RETRY_AFTER_MS
            ) {
                failedAtMs = 0L
                try { tts?.shutdown() } catch (_: Exception) {}
                initTts()
            }
            return
        }
        speakLocked(text)
    }

    private fun speakLocked(text: String) {
        if (!requestFocus()) {
            // Focus denied (e.g. phone call): do not speak over it.
            ConnectionJournal.record(
                ConnectionJournal.CAT_NAV, "voice: focus denied, skipped prompt"
            )
            return
        }
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val id = "$UTTERANCE_ID-${++utteranceSeq}"
        activeUtteranceId = id
        val result = tts?.speak(
            text, TextToSpeech.QUEUE_FLUSH, params, id
        ) ?: TextToSpeech.ERROR
        if (result == TextToSpeech.ERROR) abandonFocus(id)
        ConnectionJournal.record(ConnectionJournal.CAT_NAV, "voice: $text")
    }

    /** True when guidance may speak: focus granted, or no
     *  AudioManager to ask (best-effort). */
    private fun requestFocus(): Boolean {
        val am = audioManager ?: return true
        return try {
            val granted = am.requestAudioFocus(focusRequest) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            focusHeld = granted
            granted
        } catch (_: Exception) {
            true
        }
    }

    @Synchronized
    private fun abandonFocus(utteranceId: String? = null) {
        // A flushed utterance's late callback must not abandon
        // the focus of the utterance that replaced it.
        if (utteranceId != null && utteranceId != activeUtteranceId) return
        activeUtteranceId = null
        if (!focusHeld) return
        focusHeld = false
        try { audioManager?.abandonAudioFocusRequest(focusRequest) } catch (_: Exception) {}
    }

    /** Silence an in-flight prompt now (mute / host parked). */
    @Synchronized
    fun stopSpeaking() {
        pending = null
        try { tts?.stop() } catch (_: Exception) {}
        abandonFocus()
    }

    @Synchronized
    fun shutdown() {
        shutDown = true
        pending = null
        ready = false
        abandonFocus()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
    }

    companion object {
        private const val UTTERANCE_ID = "paramauto-nav"
        private const val PENDING_MAX_AGE_MS = 5_000L
        private const val RETRY_AFTER_MS = 30_000L
    }
}

/**
 * Application-scoped voice guidance driver (review CRITICAL
 * 2026-12-12): previously driven only from MainActivity's ticker,
 * so guidance was silent in Android Auto and whenever the phone
 * screen was off/backgrounded. One announcer + speaker for both
 * surfaces, ticked at 1 Hz for the app process lifetime; cheap
 * no-op with no destination (TTS is created lazily on the first
 * phrase and shut down after a minute with no destination, so an
 * arrival phrase is never cut off).
 */
object VoiceGuidanceController {
    private val announcer = VoiceGuidanceAnnouncer()
    private var speaker: VoiceGuidanceSpeaker? = null
    private var appContext: Context? = null
    private var started = false
    private var noDestinationSinceMs = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            try { tick() } catch (_: Exception) {}
            handler.postDelayed(this, 1_000L)
        }
    }

    private val muteListener: (Boolean) -> Unit = { enabled ->
        if (!enabled) handler.post {
            announcer.reset()
            speaker?.stopSpeaking()
        }
    }

    @Synchronized
    fun start(context: Context) {
        appContext = context.applicationContext
        if (started) return
        started = true
        VoiceGuidancePrefs.addListener(muteListener)
        handler.post(ticker)
    }

    @Synchronized
    fun stop() {
        VoiceGuidancePrefs.removeListener(muteListener)
        handler.removeCallbacks(ticker)
        started = false
        announcer.reset()
        speaker?.shutdown()
        speaker = null
        noDestinationSinceMs = 0L
    }

    private fun tick() {
        val ctx = appContext ?: return
        if (NavStateManager.activeDestination == null) {
            announcer.reset()
            val sp = speaker ?: return
            val now = System.currentTimeMillis()
            if (noDestinationSinceMs == 0L) {
                noDestinationSinceMs = now
            } else if (now - noDestinationSinceMs > IDLE_SHUTDOWN_MS) {
                sp.shutdown()
                speaker = null
                noDestinationSinceMs = 0L
            }
            return
        }
        noDestinationSinceMs = 0L
        if (NavStateManager.hostParkedNavigation) {
            // Another nav app owns turn-by-turn in Android Auto;
            // never speak over it (review HIGH).
            announcer.reset()
            speaker?.stopSpeaking()
            return
        }
        if (!VoiceGuidancePrefs.isEnabled(ctx)) {
            announcer.reset()
            speaker?.stopSpeaking()
            return
        }
        // Speak the maneuver the banner shows: comma live guidance
        // while it is fresh, else phone-only GPS guidance.
        val commaGuiding = PhoneGuidance.commaIsGuiding(
            NavStateManager.lastPacketReceivedAtMs,
            NavStateManager.latestPacket?.nav?.valid == true,
            System.currentTimeMillis()
        )
        val gps = NavStateManager.currentGps
        val maneuver = if (!commaGuiding && gps != null) {
            NavStateManager.phoneManeuver(gps)
        } else {
            NavStateManager.getEffectiveManeuver()
        }
        val speedMs = NavStateManager.speedMs.takeIf {
            it.isFinite() && it > 0.0
        } ?: gps?.speed?.takeIf { it.isFinite() && it > 0.0 } ?: 0.0
        val phrase = announcer.onManeuver(maneuver, speedMs) ?: return
        val sp = speaker ?: VoiceGuidanceSpeaker(ctx).also { speaker = it }
        sp.speak(phrase)
    }

    private const val IDLE_SHUTDOWN_MS = 60_000L
}

/** Google-Maps-style share-ETA text (pure). */
object EtaShare {
    fun text(destinationName: String, durationMin: Int, distanceMiles: Double, etaClock: String): String {
        val dest = destinationName.trim().ifEmpty { "my destination" }
        return buildString {
            append("I'm on my way to $dest")
            if (durationMin > 0) append(", arriving in about $durationMin min")
            if (etaClock.isNotBlank()) append(" (ETA $etaClock)")
            if (distanceMiles > 0) append(", ${"%.1f".format(distanceMiles)} mi to go")
            append(".")
        }
    }
}
