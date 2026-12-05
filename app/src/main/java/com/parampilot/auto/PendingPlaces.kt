package com.parampilot.auto

import android.content.Context
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Offline saved-place changes (Addendum 163; Param, 2026-11-28:
 * "save places local if comma not available then sync once comma
 * connected"). Addendum 159 moved saved places onto the comma with
 * NO phone-side copy; this is the narrow override for saves only —
 * a small outbox of UNCONFIRMED operations, persisted as a JSON
 * array in the "comma_client" SharedPreferences (the
 * [DestinationQueue] shape). It is not a places store: an op leaves
 * the outbox the moment the comma confirms it, refuses it, or makes
 * it moot, and the outbox is empty in steady state.
 *
 * Three op kinds:
 * - SAVE — a place saved while the comma could not answer (star
 *   sheet, map-picked Home/Work). Carries the place itself plus an
 *   optional "home"/"work" label.
 * - REMOVE / LABEL — addressed by the comma place id of a favorite
 *   that was visible (from the last snapshot) when the change was
 *   made offline.
 *
 * The comma place id is derivable locally — the server's id is the
 * first 20 hex of sha256("lat,lon" at 6 dp) (navigation/owner.py) —
 * so a locally saved place carries the very id the comma will
 * assign it, and dedupe against the snapshot is exact.
 *
 * Queue boundary: an op is recorded ONLY when the comma never
 * answered the live attempt (no connection, transport failure, or
 * an ambiguous outcome the sync's snapshot check can resolve). An
 * answered refusal (any HTTP status) surfaces the comma's reason
 * and is never queued — retrying a hard refusal (e.g. the
 * 100-favorite cap) forever would strand the outbox.
 */
object PendingPlaces {

    private const val PREFS_NAME = "comma_client"
    private const val KEY_PENDING_PLACES = "pending_places_json"
    private const val KEY_NAME_CONFLICT = "pending_place_name_conflict"

    /** After a transport failure the sync waits this long before
     *  replaying again — the destination queue's cadence. */
    const val SYNC_RETRY_INTERVAL_MS = 15_000L

    enum class Kind { SAVE, REMOVE, LABEL }

    /** One unconfirmed saved-place change, exactly as persisted. */
    data class Op(
        val kind: Kind,
        val placeId: String,
        val name: String? = null,
        val address: String? = null,
        val latitude: Double = 0.0,
        val longitude: Double = 0.0,
        val label: String? = null,
        val queuedAtMs: Long = 0L
    )

    enum class SyncDecision { CONFIRMED_DROP, POST_SAVE, POST_LABEL, POST_REMOVE, DROP_MOOT, ASK_USER }

    /** What the sync should do with one op, decided against the
     *  freshest snapshot. [targetId] is the snapshot entry the post
     *  addresses (label replays), when one applies. */
    data class Plan(val decision: SyncDecision, val targetId: String? = null)

    /** When the most recent sync halted on a transport failure
     *  (epoch ms); drives the [SYNC_RETRY_INTERVAL_MS] cadence.
     *  Reset on success and whenever a new op is recorded. */
    @Volatile
    var lastSyncFailureAtMs: Long = 0L
        private set

    // ---- Place ids + op factories ----

    /**
     * The comma's place id for a coordinate pair, derived exactly as
     * the server derives it (navigation/owner.py): sha256 of the
     * "lat,lon" string at 6 decimal places, first 20 hex chars.
     */
    fun placeIdFor(latitude: Double, longitude: Double): String {
        val text = String.format(Locale.US, "%.6f,%.6f", latitude, longitude)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        val hex = StringBuilder(digest.size * 2)
        for (b in digest) hex.append("%02x".format(b.toInt() and 0xFF))
        return hex.substring(0, 20)
    }

    private fun validLabel(label: String?): String? =
        label?.takeIf { it == CommaPlaces.LABEL_HOME || it == CommaPlaces.LABEL_WORK }

    /** A SAVE op for [place]; its id is derived from the coordinates,
     *  never taken from the place (a phone-side place has none). */
    fun saveOp(place: NavDestination, label: String?): Op = Op(
        kind = Kind.SAVE,
        placeId = placeIdFor(place.latitude, place.longitude),
        name = place.name,
        address = place.placeName,
        latitude = place.latitude,
        longitude = place.longitude,
        label = validLabel(label)
    )

    /** A REMOVE op for a saved favorite; null when the place carries
     *  no comma id to address (nothing the comma could remove). */
    fun removeOp(place: NavDestination): Op? {
        val id = place.commaId?.takeIf { it.isNotBlank() } ?: return null
        return Op(
            kind = Kind.REMOVE,
            placeId = id,
            name = place.name,
            address = place.placeName,
            latitude = place.latitude,
            longitude = place.longitude
        )
    }

    /** A LABEL op for a saved favorite (a null [label] clears it);
     *  null when the place carries no comma id to address. */
    fun labelOp(place: NavDestination, label: String?): Op? {
        val id = place.commaId?.takeIf { it.isNotBlank() } ?: return null
        return Op(kind = Kind.LABEL, placeId = id, label = validLabel(label))
    }

    // ---- Pure (de)serialization (unit-tested) ----

    fun toJson(ops: List<Op>): JSONArray {
        val array = JSONArray()
        for (op in ops) {
            array.put(JSONObject().apply {
                put(
                    "kind", when (op.kind) {
                        Kind.SAVE -> "save"
                        Kind.REMOVE -> "remove"
                        Kind.LABEL -> "label"
                    }
                )
                put("placeId", op.placeId)
                op.name?.let { put("name", it) }
                op.address?.let { put("address", it) }
                put("latitude", op.latitude)
                put("longitude", op.longitude)
                op.label?.let { put("label", it) }
                put("queuedAtMs", op.queuedAtMs)
            })
        }
        return array
    }

    /**
     * Parses a stored outbox (a [JSONArray], its string form, or
     * null) into typed ops. Records that can never be replayed are
     * dropped, never guessed at: a SAVE needs a name and real,
     * in-range, non-0,0 coordinates (its id is re-derived from
     * them); REMOVE/LABEL need the id they address; unknown kinds
     * are dropped. An unrecognized label reads as no label.
     */
    fun parseOps(raw: Any?): List<Op> {
        val array = when (raw) {
            is JSONArray -> raw
            is String -> try {
                JSONArray(raw)
            } catch (_: Exception) {
                null
            }
            else -> null
        } ?: return emptyList()
        val out = ArrayList<Op>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val label = validLabel(obj.optString("label", "").ifEmpty { null })
            val queuedAtMs = obj.optLong("queuedAtMs", 0L)
            val name = obj.optString("name", "").ifEmpty { null }
            val address = obj.optString("address", "").ifEmpty { null }
            when (obj.optString("kind", "")) {
                "save" -> {
                    val lat = obj.optDouble("latitude", Double.NaN)
                    val lng = obj.optDouble("longitude", Double.NaN)
                    if (name == null) continue
                    if (lat.isNaN() || lng.isNaN()) continue
                    if (lat == 0.0 && lng == 0.0) continue
                    if (lat !in -90.0..90.0 || lng !in -180.0..180.0) continue
                    out.add(
                        Op(
                            kind = Kind.SAVE,
                            placeId = placeIdFor(lat, lng),
                            name = name,
                            address = address,
                            latitude = lat,
                            longitude = lng,
                            label = label,
                            queuedAtMs = queuedAtMs
                        )
                    )
                }
                "remove", "label" -> {
                    val id = obj.optString("placeId", "")
                    if (id.isBlank()) continue
                    out.add(
                        Op(
                            kind = if (obj.optString("kind") == "remove") {
                                Kind.REMOVE
                            } else {
                                Kind.LABEL
                            },
                            placeId = id,
                            name = name,
                            address = address,
                            latitude = obj.optDouble("latitude", 0.0),
                            longitude = obj.optDouble("longitude", 0.0),
                            label = label,
                            queuedAtMs = queuedAtMs
                        )
                    )
                }
                else -> continue
            }
        }
        return out
    }

    // ---- Recording: per-place coalescing (unit-tested) ----

    /**
     * Records [op] into [ops]. One place's pending story stays
     * minimal, in the order the sync must replay it:
     * - SAVE supersedes a pending SAVE/LABEL for the place (the new
     *   record is the whole intent); a pending REMOVE stays ahead of
     *   it, so remove-then-save replays as a re-add.
     * - REMOVE supersedes every pending op for the place.
     * - LABEL folds into a pending SAVE (the save now carries the
     *   label); behind a pending REMOVE it is dropped (the place is
     *   going away); otherwise it supersedes a pending LABEL.
     */
    fun record(ops: List<Op>, op: Op): List<Op> = when (op.kind) {
        Kind.SAVE -> ops.filterNot {
            it.placeId == op.placeId && it.kind != Kind.REMOVE
        } + op
        Kind.REMOVE -> ops.filterNot { it.placeId == op.placeId } + op
        Kind.LABEL -> when {
            ops.any { it.placeId == op.placeId && it.kind == Kind.REMOVE } -> ops
            ops.any { it.placeId == op.placeId && it.kind == Kind.SAVE } ->
                ops.map {
                    if (it.placeId == op.placeId && it.kind == Kind.SAVE) {
                        it.copy(label = op.label)
                    } else {
                        it
                    }
                }
            ops.any { it.placeId == op.placeId && it.kind == Kind.LABEL } ->
                ops.map {
                    if (it.placeId == op.placeId && it.kind == Kind.LABEL) op else it
                }
            else -> ops + op
        }
    }

    // ---- The display merge (unit-tested) ----

    /**
     * The ONE favorites view both UIs read (through
     * NavStateManager.commaFavorites): the comma [snapshot] with the
     * pending [ops] applied on top in recorded order. A pending SAVE
     * appears (a labeled save resolves as Home/Work); a SAVE the
     * comma already has adds no duplicate — the snapshot entry wins,
     * with the pending label shown over it; REMOVE hides; LABEL
     * moves. With no ops the snapshot itself is returned.
     */
    fun mergeFavorites(
        snapshot: List<NavDestination>,
        ops: List<Op>
    ): List<NavDestination> {
        if (ops.isEmpty()) return snapshot
        var out = snapshot
        for (op in ops) {
            out = when (op.kind) {
                Kind.SAVE -> {
                    // Addendum 180: match by location when the id
                    // misses (an offline save's id is a coordinate
                    // hash) — the place is already in the list, so
                    // the merged view must not grow a second row
                    // for it; only a label change applies.
                    val idx = out.indexOfFirst { it.commaId == op.placeId }
                        .takeIf { it >= 0 }
                        ?: out.indexOfFirst {
                            CommaPlaces.sameLocation(
                                it,
                                NavDestination(
                                    name = op.name ?: "",
                                    placeName = op.address ?: "",
                                    latitude = op.latitude,
                                    longitude = op.longitude
                                )
                            )
                        }
                    when {
                        idx < 0 -> out + NavDestination(
                            name = op.name ?: "",
                            placeName = op.address ?: op.name ?: "",
                            latitude = op.latitude,
                            longitude = op.longitude,
                            source = "comma",
                            commaId = op.placeId,
                            commaLabel = op.label
                        )
                        op.label != null && out[idx].commaLabel != op.label ->
                            out.toMutableList().also {
                                it[idx] = out[idx].copy(commaLabel = op.label)
                            }
                        else -> out
                    }
                }
                Kind.REMOVE -> out.filterNot { it.commaId == op.placeId }
                Kind.LABEL -> out.map {
                    if (it.commaId == op.placeId) it.copy(commaLabel = op.label) else it
                }
            }
        }
        return out
    }

    // ---- Sync decisions (unit-tested) ----

    /**
     * Whether a live place action that did not succeed may queue:
     * only when the comma never ANSWERED — no send attempted (null),
     * a transport failure (-1), or an ambiguous outcome (-3, the
     * request may have run; the sync's snapshot check resolves it).
     * Any positive HTTP status is an answered refusal.
     */
    fun shouldQueue(lastSendCode: Int?): Boolean =
        lastSendCode == null || lastSendCode == -1 || lastSendCode == -3

    /**
     * Decides one op against the freshest [snapshot]:
     * - SAVE already present: dropped without posting — unless it
     *   carries a label the snapshot entry lacks, when the only
     *   remaining work is a labelFavorite against that entry.
     * - SAVE absent: post the favorite (its label rides along).
     * - REMOVE: post only while the place is still there.
     * - LABEL: post while the entry's label differs; dropped as
     *   moot when the place itself is gone.
     */
    fun decide(op: Op, snapshot: List<NavDestination>): Plan {
        val entry = snapshot.firstOrNull { it.commaId == op.placeId }
        return when (op.kind) {
            Kind.SAVE -> when {
                entry != null -> when {
                    op.label == null || entry.commaLabel == op.label ->
                        Plan(SyncDecision.CONFIRMED_DROP, entry.commaId)
                    else -> Plan(SyncDecision.POST_LABEL, entry.commaId)
                }
                else -> {
                    // Addendum 180: an offline save's placeId is a
                    // coordinate hash, which never equals a comma id —
                    // matching by id alone posted a SECOND copy of
                    // every already-saved place to the comma (the
                    // duplicate Homes). Match by location instead:
                    // the same place is already on the comma, so the
                    // save is confirmed (or a label replay) — unless
                    // the two sides named it differently, which only
                    // the user can settle.
                    val opPlace = NavDestination(
                        name = op.name ?: "",
                        placeName = op.address ?: op.name ?: "",
                        latitude = op.latitude,
                        longitude = op.longitude
                    )
                    val byPlace = snapshot.firstOrNull {
                        CommaPlaces.sameLocation(it, opPlace)
                    }
                    when {
                        byPlace == null ->
                            Plan(SyncDecision.POST_SAVE, op.placeId)
                        namesConflict(byPlace.name, op.name) ->
                            Plan(SyncDecision.ASK_USER, byPlace.commaId)
                        op.label == null || byPlace.commaLabel == op.label ->
                            Plan(SyncDecision.CONFIRMED_DROP, byPlace.commaId)
                        else -> Plan(SyncDecision.POST_LABEL, byPlace.commaId)
                    }
                }
            }
            Kind.REMOVE ->
                if (entry != null) {
                    Plan(SyncDecision.POST_REMOVE, entry.commaId)
                } else {
                    Plan(SyncDecision.CONFIRMED_DROP, op.placeId)
                }
            Kind.LABEL -> when {
                entry == null -> Plan(SyncDecision.DROP_MOOT, op.placeId)
                entry.commaLabel == op.label ->
                    Plan(SyncDecision.CONFIRMED_DROP, entry.commaId)
                else -> Plan(SyncDecision.POST_LABEL, entry.commaId)
            }
        }
    }

    /**
     * Sync only while ops are pending; the first attempt is
     * immediate, and after a transport failure the next waits
     * [SYNC_RETRY_INTERVAL_MS] — the destination queue's rule.
     */
    fun shouldSync(
        hasPending: Boolean,
        lastFailureAtMs: Long = 0L,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean =
        hasPending &&
            (lastFailureAtMs == 0L || nowMs - lastFailureAtMs >= SYNC_RETRY_INTERVAL_MS)

    /**
     * Whether two names for the same place actually disagree
     * (Addendum 180): both present and different, ignoring case
     * and surrounding whitespace. A blank name never conflicts —
     * it just adopts the other side's name.
     */
    fun namesConflict(commaName: String?, phoneName: String?): Boolean {
        val a = commaName?.trim().orEmpty()
        val b = phoneName?.trim().orEmpty()
        return a.isNotEmpty() && b.isNotEmpty() && !a.equals(b, ignoreCase = true)
    }

    /**
     * A parked name conflict (Addendum 180, Param 2026-12-05:
     * "If comma and phone has same place with different name ask
     * user which one to keep"): the comma and the phone hold the
     * same location under different names. The sync parks the
     * phone's save op and records this; the UI asks, and the
     * answer either drops the op (comma name kept) or renames
     * the comma's entry (phone name kept).
     */
    data class NameConflict(
        val placeId: String,
        val commaId: String?,
        val commaName: String,
        val phoneName: String,
        val address: String,
        val latitude: Double,
        val longitude: Double
    )

    fun noteNameConflict(context: Context, conflict: NameConflict) {
        val json = JSONObject().apply {
            put("placeId", conflict.placeId)
            put("commaId", conflict.commaId ?: JSONObject.NULL)
            put("commaName", conflict.commaName)
            put("phoneName", conflict.phoneName)
            put("address", conflict.address)
            put("latitude", conflict.latitude)
            put("longitude", conflict.longitude)
        }
        prefs(context).edit().putString(KEY_NAME_CONFLICT, json.toString()).apply()
        NavStateManager.pendingPlaceConflict = conflict
    }

    fun loadNameConflict(context: Context): NameConflict? {
        val raw = prefs(context).getString(KEY_NAME_CONFLICT, null) ?: return null
        val json = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return null
        }
        return NameConflict(
            placeId = json.optString("placeId", ""),
            commaId = json.optString("commaId", "").takeIf { it.isNotEmpty() },
            commaName = json.optString("commaName", ""),
            phoneName = json.optString("phoneName", ""),
            address = json.optString("address", ""),
            latitude = json.optDouble("latitude", 0.0),
            longitude = json.optDouble("longitude", 0.0)
        )
    }

    fun clearNameConflict(context: Context) {
        prefs(context).edit().remove(KEY_NAME_CONFLICT).apply()
        NavStateManager.pendingPlaceConflict = null
    }

    fun noteSyncFailure() {
        lastSyncFailureAtMs = System.currentTimeMillis()
    }

    fun noteSyncSuccess() {
        lastSyncFailureAtMs = 0L
    }

    // ---- Persistence ----

    /** Serializes the outbox's read-modify-write cycles: recordOp
     *  runs on UI/send threads while the sync thread drops resolved
     *  ops, and an unsynchronized interleave could overwrite a
     *  just-recorded save with the sync's stale list (or resurrect
     *  a dropped op). */
    private val storeLock = Any()

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadOps(context: Context): List<Op> {
        val raw = prefs(context).getString(KEY_PENDING_PLACES, null) ?: return emptyList()
        return parseOps(raw)
    }

    /** Persists [ops] and refreshes the merged view's cache. */
    fun saveOps(context: Context, ops: List<Op>) {
        prefs(context).edit()
            .putString(KEY_PENDING_PLACES, toJson(ops).toString()).apply()
        NavStateManager.pendingPlaceOps = ops
    }

    /** Records [op] (coalesced) and persists the outbox. A fresh
     *  change also re-arms the sync cadence: it may go out on the
     *  next poll instead of waiting out an old failure's backoff. */
    fun recordOp(context: Context, op: Op): List<Op> {
        val stamped = if (op.queuedAtMs == 0L) {
            op.copy(queuedAtMs = System.currentTimeMillis())
        } else {
            op
        }
        synchronized(storeLock) {
            val next = record(loadOps(context), stamped)
            lastSyncFailureAtMs = 0L
            saveOps(context, next)
            return next
        }
    }

    /** Drops one op the sync has resolved (confirmed, posted, or
     *  refused); the rest of the outbox is untouched. */
    fun dropOp(context: Context, op: Op): List<Op> {
        synchronized(storeLock) {
            val current = loadOps(context)
            val next = current - op
            if (next.size != current.size) saveOps(context, next)
            return next
        }
    }

    /** Reloads the NavStateManager cache from storage (startup). */
    fun refreshCache(context: Context) {
        NavStateManager.pendingPlaceOps = loadOps(context)
    }
}
