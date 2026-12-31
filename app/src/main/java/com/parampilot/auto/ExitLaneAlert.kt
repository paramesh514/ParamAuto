package com.parampilot.auto

/**
 * Exit lane alert (Paramesh 2026-12-30: wrong lane before exit,
 * needed 2-3 lane changes; "build exit lane alert. Alert user
 * with blinker needs to on").
 *
 * Early warning scaled by lanes that may need crossing, banner +
 * voice on phone and car (shared business layer, one announcer).
 * Sound category is ALERT: speaks in Alert and Unmute sound
 * modes, silent in Mute (see VoiceGuidancePrefs.SoundMode).
 *
 * Honesty rules: current lane is not known, so lane count is
 * "up to N lanes" (worst case from far side to nearest valid
 * exit lane); no lane data = no invented count. Blind spot
 * occupied on the move side = never prompt the move, prompt
 * waiting instead. Blinker already on = do not nag for it.
 */
/**
 * The only two blink alerts (Paramesh 2026-12-30: "Blink left /
 * Blink right only 2 alerts used by all use cases"): exit lane,
 * turn approach and lead-slow lane suggestion all speak/banner
 * through these. Reason text varies, blink instruction does not.
 */
object BlinkAlert {
    fun voice(left: Boolean): String =
        if (left) "Blink left." else "Blink right."
    fun banner(left: Boolean): String =
        if (left) "◀◀ Blink left" else "Blink right ▶▶"
    /** Side from a directional suggestion message, else null. */
    fun sideFromMessage(message: String?): Boolean? = when {
        message == null -> null
        message.startsWith("Left lane") -> true
        message.startsWith("Right lane") -> false
        else -> null
    }
}

object ExitLaneAlert {

    enum class Stage { EARLY, ESCALATE, FINAL }

    data class Decision(
        val stage: Stage,
        val sideLeft: Boolean,
        /** Worst-case lanes to cross; 0 = unknown (no lane data). */
        val lanesUpTo: Int,
        val blindspotOccupied: Boolean,
        val blinkerOn: Boolean,
        val banner: String,
        val voice: String,
    )

    private const val METERS_PER_MILE = 1609.344

    /** Early-warning distance: 0.5 mi per lane, 1-2 mi band. */
    fun earlyDistanceM(lanesUpTo: Int): Double {
        val lanes = if (lanesUpTo > 0) lanesUpTo else 2
        return (lanes * 0.5 * METERS_PER_MILE)
            .coerceIn(METERS_PER_MILE, 2.0 * METERS_PER_MILE)
    }

    fun isExitManeuver(m: NavManeuver): Boolean {
        if (!m.valid) return false
        val t = m.type.lowercase()
        if (t.contains("roundabout") || t.contains("rotary")) return false
        return t.contains("exit") || t.contains("off ramp") ||
            t.contains("off-ramp") || t.contains("off_ramp") || t.contains("fork")
    }

    /** Exit side; null when modifier does not say left/right. */
    fun sideLeft(m: NavManeuver): Boolean? {
        val mod = m.modifier.lowercase()
        return when {
            mod.contains("left") -> true
            mod.contains("right") -> false
            else -> null
        }
    }

    /**
     * Worst-case lanes to cross from real lane data: valid exit
     * lanes are the active ones; from the far edge to the nearest
     * active lane. 0 when no real lane data (never fabricated).
     */
    /** Null = no real lane data; 0 = far-edge/all lanes valid. */
    fun lanesUpTo(m: NavManeuver, left: Boolean): Int? {
        val lanes = LaneGuidance.lanesToShow(m)
        if (lanes.size < 2) return null
        val first = lanes.indexOfFirst { it.active }
        if (first < 0) return null
        val last = lanes.indexOfLast { it.active }
        return if (left) (lanes.size - 1 - last) else first
    }

    fun stageFor(distanceM: Double, lanesUpTo: Int): Stage? {
        if (!distanceM.isFinite() || distanceM <= 0.0) return null
        val early = earlyDistanceM(lanesUpTo)
        return when {
            distanceM <= 0.25 * METERS_PER_MILE -> Stage.FINAL
            distanceM <= early / 2.0 -> Stage.ESCALATE
            distanceM <= early -> Stage.EARLY
            else -> null
        }
    }

    /**
     * Pure decision for one tick, or null = no alert now.
     * [bsm] / [blinker] are tri-state watcher sides for the move
     * side; UNKNOWN blind spot still alerts (with mirror check),
     * ON never prompts the move.
     */
    fun decide(
        m: NavManeuver,
        bsm: BlinkerBsm.Side,
        blinker: BlinkerBsm.Side,
    ): Decision? {
        if (!isExitManeuver(m)) return null
        val left = sideLeft(m) ?: return null
        val lanesOrNull = lanesUpTo(m, left)
        // All lanes valid: no lane change needed.
        val shown = LaneGuidance.lanesToShow(m)
        if (shown.isNotEmpty() && shown.all { it.active }) return null
        val lanes = lanesOrNull ?: 0
        val stage = stageFor(m.distanceM, lanes) ?: return null
        val side = if (left) "left" else "right"
        val occupied = bsm == BlinkerBsm.Side.ON
        val blinkerOn = blinker == BlinkerBsm.Side.ON
        val miles = m.distanceM / METERS_PER_MILE
        val dist = if (miles >= 0.95) {
            "Exit in ${"%.1f".format(java.util.Locale.US, miles)} miles"
        } else {
            "Exit in ${maxOf(100, ((m.distanceM * 3.28084) / 100).toInt() * 100)} feet"
        }
        val move = when {
            lanes > 1 -> "move $side up to $lanes lanes"
            lanes == 1 -> "move $side one lane"
            else -> "move $side for the exit"
        }
        val banner: String
        val voice: String
        if (occupied) {
            banner = "⚠ EXIT ${side.uppercase()} — vehicle in blind spot, wait"
            voice = "$dist. Vehicle in your $side blind spot. " +
                "Wait before moving $side."
        } else {
            banner = "⚠ EXIT ${side.uppercase()} — $move" +
                if (blinkerOn) "" else " · " + BlinkAlert.banner(left)
            voice = "$dist. ${move.replaceFirstChar { it.uppercase() }}." +
                (if (blinkerOn) "" else " " + BlinkAlert.voice(left)) +
                (if (bsm == BlinkerBsm.Side.UNKNOWN)
                    " Check your $side mirror." else "")
        }
        return Decision(stage, left, lanes, occupied, blinkerOn, banner, voice)
    }
}

/**
 * Stateful announcer: each stage speaks once per exit maneuver;
 * jumping into a closer stage speaks only that stage. Banner
 * text stays available for phone + car while inside the early
 * window, refreshed per tick (blind spot / blinker changes show
 * immediately, voice does not repeat).
 */
class ExitLaneAnnouncer {
    private var key: String? = null
    private var highestStage: ExitLaneAlert.Stage? = null
    private var wasOccupied: Boolean = false
    private var lastSpokenMs: Long = 0L

    companion object { const val FLIP_COOLDOWN_MS = 5_000L }
    private var lastDistanceM: Double = Double.NaN

    @Volatile var banner: String? = null
        private set

    @Synchronized
    fun reset() {
        key = null
        highestStage = null
        wasOccupied = false
        lastDistanceM = Double.NaN
        banner = null
    }

    /** Returns voice phrase to speak now, or null. */
    @Synchronized
    fun onTick(
        m: NavManeuver,
        bsm: BlinkerBsm.Side,
        blinker: BlinkerBsm.Side,
        canSpeak: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val d = ExitLaneAlert.decide(m, bsm, blinker)
        if (d == null) {
            banner = null
            return null
        }
        banner = d.banner
        val k = "${m.type}|${m.modifier}|${m.street}"
        val jumped = k == key && lastDistanceM.isFinite() &&
            m.distanceM > lastDistanceM +
                VoiceGuidanceAnnouncer.NEXT_MANEUVER_JUMP_M
        if (k != key || jumped) {
            key = k
            highestStage = null
            wasOccupied = false
        }
        lastDistanceM = m.distanceM
        val occupiedFlip = d.blindspotOccupied != wasOccupied &&
            highestStage != null &&
            nowMs - lastSpokenMs >= FLIP_COOLDOWN_MS

        if (!canSpeak) return null
        val highest = highestStage
        if (!occupiedFlip && highest != null &&
            d.stage.ordinal <= highest.ordinal) return null
        if (highest == null || d.stage.ordinal > highest.ordinal) {
            highestStage = d.stage
        }
        lastSpokenMs = nowMs
        wasOccupied = d.blindspotOccupied
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "exit-lane alert stage=${d.stage} side=" +
                (if (d.sideLeft) "left" else "right") +
                " lanesUpTo=${d.lanesUpTo} distM=${m.distanceM.toInt()}" +
                " bsmOccupied=${d.blindspotOccupied} blinkerOn=${d.blinkerOn}")
        return d.voice
    }
}
