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

/**
 * Early prediction (Paramesh 2026-12-31: "blink right and blink
 * left are coming very late. Predict early and warn"): warnings
 * are timed by predicted seconds-to-maneuver at current speed,
 * not distance alone. A lane change needs blinker lead + gap
 * search + the move itself, so lead grows per lane to cross.
 */
object BlinkPredict {
    /** Seconds to reach the maneuver; null = speed unknown. */
    fun etaSec(distanceM: Double, speedMs: Double): Double? =
        if (distanceM.isFinite() && distanceM > 0.0 &&
            speedMs.isFinite() && speedMs > 1.0)
            distanceM / speedMs else null

    /** Exit lead: base + per-lane; -1 unknown assumes 2, 0 = none. */
    fun exitLeadSec(lanesUpTo: Int): Double =
        30.0 + 15.0 * (if (lanesUpTo >= 0) lanesUpTo else 2)

    /**
     * Turn blink window: 30 s at highway speed, 20 s in town
     * (earlier would warn before the previous intersection),
     * +10 s per lane that must be crossed for the turn.
     */
    /**
     * A maneuver that truly needs a turn signal. Modifier alone
     * is not enough (Paramesh 2026-12-31: "not near turn, blink
     * left now"): continue/merge/on-ramp steps carry left/right
     * modifiers but are not turns, and roundabout signalling
     * follows different rules.
     */
    fun isBlinkTurn(m: NavManeuver): Boolean {
        if (!m.valid) return false
        val t = m.type.lowercase().trim()
        val mod = m.modifier.lowercase().trim()
        if (!mod.contains("left") && !mod.contains("right")) return false
        return t == "turn" || t == "end of road" ||
            (t.isEmpty() && (mod == "left" || mod == "right" ||
                mod.startsWith("sharp ") || mod.startsWith("slight ")))
    }

    /**
     * Direction cross-check (Paramesh 2026-12-31: wrong blink
     * direction): false only on positive contradiction between
     * the modifier side and real lane guidance — active lanes
     * whose directions are all the opposite side, or an active
     * lane direction naming only the opposite side. No lane
     * data = no contradiction, modifier stands.
     */
    fun directionVerified(m: NavManeuver, left: Boolean): Boolean {
        val claimed = if (left) "left" else "right"
        val opposite = if (left) "right" else "left"
        var sawActiveDir = false
        var sawOpposite = false
        var sawClaimed = false
        for (lane in LaneGuidance.lanesToShow(m)) {
            if (!lane.active) continue
            for (dir in lane.directions) {
                sawActiveDir = true
                val d = dir.lowercase()
                if (d.contains(opposite)) sawOpposite = true
                if (d.contains(claimed)) sawClaimed = true
            }
        }
        if (sawActiveDir && sawOpposite && !sawClaimed) return false
        val ald = m.activeLaneDirection.lowercase()
        if (ald.contains(opposite) && !ald.contains(claimed)) return false
        return true
    }

    /**
     * Three turn-blink voice levels (Paramesh 2026-12-31):
     * pre-warning 100-200 ft out, warning near 50 ft, final
     * repeated alert after that if still no blink. The banner
     * highlights earlier by predicted time; voice follows feet.
     */
    enum class TurnBlinkStage { PRE, WARN, FINAL }

    fun turnBlinkStage(distanceM: Double): TurnBlinkStage? = when {
        !distanceM.isFinite() || distanceM <= 0.0 -> null
        // Bands widened for 1 Hz tick + GPS latency: final
        // repeated at <=50 ft, warning 50-100 ft, pre 100-200 ft.
        distanceM <= 50.0 * 0.3048 -> TurnBlinkStage.FINAL
        distanceM <= 100.0 * 0.3048 -> TurnBlinkStage.WARN
        distanceM <= 200.0 * 0.3048 -> TurnBlinkStage.PRE
        else -> null
    }

    fun turnBlinkVoice(stage: TurnBlinkStage, left: Boolean,
                       distanceM: Double): String {
        val side = if (left) "left" else "right"
        return when (stage) {
            TurnBlinkStage.PRE -> {
                val feet = (((distanceM / 0.3048) + 25.0) / 50.0).toInt()
                    .coerceIn(2, 4) * 50
                "Blink $side in $feet feet."
            }
            TurnBlinkStage.WARN -> BlinkAlert.voice(left)
            TurnBlinkStage.FINAL ->
                BlinkAlert.voice(left) + " " + BlinkAlert.voice(left)
        }
    }

    fun turnBlinkDistanceM(speedMs: Double, lanesUpTo: Int = 0): Double {
        val speed = if (speedMs.isFinite() && speedMs > 0.0) speedMs else 0.0
        val leadSec = (if (speed >= 20.0) 30.0 else 20.0) +
            10.0 * lanesUpTo.coerceIn(0, 4)
        return (speed * leadSec).coerceIn(200.0, 1200.0)
    }
}

/**
 * Monotonic turn-blink announcer: each level speaks once per
 * turn (GPS jitter across a band never re-speaks), a distance
 * jump marks the next same-name turn, and flipping onto the
 * wrong blinker mid-level speaks immediately.
 */
class TurnBlinkAnnouncer {
    private var key: String? = null
    private var highest: BlinkPredict.TurnBlinkStage? = null
    private var lastDistanceM: Double = Double.NaN
    private var wasWrong: Boolean = false

    @Synchronized
    fun reset() {
        key = null; highest = null
        lastDistanceM = Double.NaN; wasWrong = false
    }

    /** Voice phrase to speak now, or null. */
    @Synchronized
    fun onTick(m: NavManeuver, left: Boolean,
               wrongBlinkerOn: Boolean): String? {
        val stage = BlinkPredict.turnBlinkStage(m.distanceM) ?: return null
        // Modifier-only key: lookahead and live maneuver name
        // the same exit differently; distance jump separates
        // consecutive same-side exits.
        val k = m.modifier.lowercase()
        val jumped = k == key && lastDistanceM.isFinite() &&
            (m.distanceM > lastDistanceM +
                VoiceGuidanceAnnouncer.NEXT_MANEUVER_JUMP_M ||
                (highest == BlinkPredict.TurnBlinkStage.FINAL &&
                    m.distanceM > lastDistanceM + 25.0))
        if (k != key || jumped) {
            key = k; highest = null; wasWrong = false
        }
        lastDistanceM = m.distanceM
        val wrongFlip = wrongBlinkerOn && !wasWrong && highest != null
        val h = highest
        if (!wrongFlip && h != null && stage.ordinal <= h.ordinal) {
            wasWrong = wrongBlinkerOn
            return null
        }
        if (h == null || stage.ordinal > h.ordinal) highest = stage
        wasWrong = wrongBlinkerOn
        return (if (wrongBlinkerOn) "Wrong blinker on. " else "") +
            BlinkPredict.turnBlinkVoice(stage, left, m.distanceM)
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

    /**
     * Early-warning distance: 0.75 mi per lane, 1.5-3 mi band,
     * or however far away the predicted lead time starts at the
     * current speed, whichever is earlier (farther).
     */
    fun earlyDistanceM(lanesUpTo: Int, speedMs: Double = 0.0): Double {
        val speed = if (speedMs.isFinite() && speedMs > 0.0) speedMs else 0.0
        // Predicted-time distance with a smooth 1.5 mi floor:
        // stopped and rolling use the same formula, so the
        // warning never pops in/out as speed crosses zero.
        return maxOf(1.5 * METERS_PER_MILE,
            speed * BlinkPredict.exitLeadSec(lanesUpTo))
            .coerceAtMost(3.5 * METERS_PER_MILE)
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

    fun stageFor(
        distanceM: Double,
        lanesUpTo: Int,
        speedMs: Double = 0.0,
    ): Stage? {
        if (!distanceM.isFinite() || distanceM <= 0.0) return null
        val early = earlyDistanceM(lanesUpTo, speedMs)
        val speed = if (speedMs.isFinite() && speedMs > 0.0) speedMs else 0.0
        // Final/escalate also time-based so at highway speed the
        // last warning is not inside the last few seconds.
        val escalateM = minOf(early, maxOf(early / 2.0,
            speed * BlinkPredict.exitLeadSec(lanesUpTo) / 2.0))
        val finalM = minOf(escalateM,
            maxOf(0.4 * METERS_PER_MILE, speed * 20.0))
        return when {
            distanceM <= finalM -> Stage.FINAL
            distanceM <= escalateM -> Stage.ESCALATE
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
        speedMs: Double = 0.0,
        wrongBlinkerOn: Boolean = false,
    ): Decision? {
        if (!isExitManeuver(m)) return null
        val left = sideLeft(m) ?: return null
        if (!BlinkPredict.directionVerified(m, left)) return null
        val lanesOrNull = lanesUpTo(m, left)
        // All lanes valid: no lane change needed.
        val shown = LaneGuidance.lanesToShow(m)
        if (shown.isNotEmpty() && shown.all { it.active }) return null
        val lanes = lanesOrNull ?: -1
        val stage = stageFor(m.distanceM,
            lanesOrNull ?: -1, speedMs) ?: return null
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
                when {
                    blinkerOn -> ""
                    wrongBlinkerOn -> " — wrong blinker on · " +
                        BlinkAlert.banner(left)
                    else -> " · " + BlinkAlert.banner(left)
                }
            voice = "$dist. ${move.replaceFirstChar { it.uppercase() }}." +
                (if (wrongBlinkerOn && !blinkerOn)
                    " Wrong blinker on." else "") +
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
    private var wasWrong: Boolean = false
    private var lastSpokenMs: Long = 0L

    companion object { const val FLIP_COOLDOWN_MS = 5_000L }
    private var lastDistanceM: Double = Double.NaN

    @Volatile var banner: String? = null
        private set
    @Volatile var lastStage: ExitLaneAlert.Stage? = null
        private set

    @Synchronized
    fun reset() {
        key = null
        highestStage = null
        wasOccupied = false
        wasWrong = false
        lastDistanceM = Double.NaN
        banner = null
        lastStage = null
    }

    /** Returns voice phrase to speak now, or null. */
    @Synchronized
    fun onTick(
        m: NavManeuver,
        bsm: BlinkerBsm.Side,
        blinker: BlinkerBsm.Side,
        canSpeak: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
        speedMs: Double = 0.0,
        wrongBlinkerOn: Boolean = false,
    ): String? {
        val d = ExitLaneAlert.decide(m, bsm, blinker, speedMs,
            wrongBlinkerOn)
        if (d == null) {
            banner = null
            lastStage = null
            return null
        }
        // Blinker already on: no warning at all (Paramesh
        // 2026-12-31), and do not consume the stage — if the
        // blinker goes off, the warning can still fire. A blind
        // spot vehicle still warns: that is not a blink nag.
        if (d.blinkerOn && !d.blindspotOccupied) {
            banner = null
            lastStage = null
            return null
        }
        banner = d.banner
        lastStage = d.stage
        val k = "${m.type}|${m.modifier}|${m.street}"
        val jumped = k == key && lastDistanceM.isFinite() &&
            m.distanceM > lastDistanceM +
                VoiceGuidanceAnnouncer.NEXT_MANEUVER_JUMP_M
        if (k != key || jumped) {
            key = k
            highestStage = null
            wasOccupied = false
            wasWrong = false
        }
        lastDistanceM = m.distanceM
        val occupiedFlip = d.blindspotOccupied != wasOccupied &&
            highestStage != null &&
            nowMs - lastSpokenMs >= FLIP_COOLDOWN_MS
        val wrongFlip = wrongBlinkerOn && !wasWrong &&
            highestStage != null &&
            nowMs - lastSpokenMs >= FLIP_COOLDOWN_MS

        if (!canSpeak) return null
        val highest = highestStage
        if (!occupiedFlip && !wrongFlip && highest != null &&
            d.stage.ordinal <= highest.ordinal) {
            // Do not consume a wrong-flip during cooldown.
            if (!wrongBlinkerOn) wasWrong = false
            return null
        }
        if (highest == null || d.stage.ordinal > highest.ordinal) {
            highestStage = d.stage
        }
        lastSpokenMs = nowMs
        wasOccupied = d.blindspotOccupied
        wasWrong = wrongBlinkerOn
        ConnectionJournal.record(
            ConnectionJournal.CAT_NAV,
            "exit-lane alert stage=${d.stage} side=" +
                (if (d.sideLeft) "left" else "right") +
                " lanesUpTo=${d.lanesUpTo} distM=${m.distanceM.toInt()}" +
                " speedMs=${"%.1f".format(java.util.Locale.US, speedMs)}" +
                " etaSec=" + (BlinkPredict.etaSec(m.distanceM, speedMs)
                    ?.let { "%.0f".format(java.util.Locale.US, it) } ?: "?") +
                " leadSec=${BlinkPredict.exitLeadSec(d.lanesUpTo).toInt()}" +
                " bsmOccupied=${d.blindspotOccupied} blinkerOn=${d.blinkerOn}")
        return d.voice
    }
}
