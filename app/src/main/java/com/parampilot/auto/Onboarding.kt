package com.parampilot.auto

import android.content.Context

/**
 * First-run setup flow (Param, 2026-12-25):
 * 1. Do you have a comma?
 * 5. Yes -> which one: StarPilot vs non-StarPilot
 *    (openpilot/sunnypilot/other).
 * 6. Non-StarPilot -> comma connect dongle ID + JWT only.
 * 7. StarPilot -> Galaxy primary + comma connect fallback.
 * 2-4. Provider multi-select checkboxes (OSM/Mapbox/Google, at
 *    least one) run for BOTH branches, after comma setup when
 *    there is a comma. Mapbox key asked only if Mapbox checked,
 *    Google key only if Google checked, OSM needs no key.
 * Existing configured users are never forced through on update;
 * Settings can re-run it any time.
 */
object Onboarding {

    private const val PREFS = "paramauto_setup"
    private const val KEY_DONE = "onboarding_v1_done"
    private const val KEY_BRANCH = "setup_branch"
    private const val KEY_PROVIDERS = "setup_providers"

    enum class Branch { NO_COMMA, STAR_PILOT, SUNNYPILOT, OPENPILOT, OTHER, NON_STAR_PILOT }

    enum class Step {
        HAVE_COMMA, WHICH_COMMA, NAV_ENGINE, COMMA_CONNECT, GALAXY,
        PROVIDERS, PROVIDER_KEYS, DONE
    }

    /** Ordered steps for a branch; providers always run. */
    fun stepsFor(branch: Branch): List<Step> = when (branch) {
        Branch.NO_COMMA -> listOf(
            Step.HAVE_COMMA, Step.PROVIDERS, Step.PROVIDER_KEYS, Step.DONE
        )
        Branch.SUNNYPILOT, Branch.OPENPILOT, Branch.OTHER,
        Branch.NON_STAR_PILOT -> listOf(
            Step.HAVE_COMMA, Step.WHICH_COMMA, Step.COMMA_CONNECT,
            Step.PROVIDERS, Step.PROVIDER_KEYS, Step.DONE
        )
        Branch.STAR_PILOT -> listOf(
            Step.HAVE_COMMA, Step.WHICH_COMMA, Step.NAV_ENGINE, Step.GALAXY,
            Step.COMMA_CONNECT, Step.PROVIDERS, Step.PROVIDER_KEYS,
            Step.DONE
        )
    }

    /** StarPilot navigation engine choice (Param, 2026-12-25):
     *  Star = Galaxy, Stock = athena Navigation alpha. Only
     *  StarPilot gets the choice; non-StarPilot is stock only,
     *  no comma is neither. Default Star. */
    fun engineChoices(branch: Branch): List<NavTargetPreference> =
        if (branch == Branch.STAR_PILOT) listOf(
            NavTargetPreference.GALAXY, NavTargetPreference.ATHENA
        ) else emptyList()

    fun defaultEngine(branch: Branch): NavTargetPreference? =
        if (branch == Branch.STAR_PILOT) NavTargetPreference.GALAXY
        else null

    /**
     * Navigation (alpha) requirement, stated up front in setup
     * (Param, 2026-12-30): routing on the comma needs a Mapbox
     * key/token on the comma itself, or comma prime. A Mapbox
     * key saved in ParamAuto for the phone does not replace it,
     * and stock software cannot receive a token from ParamAuto.
     */
    const val NAVIGATION_ALPHA_MAPBOX_NOTE: String =
        "Mapbox key needed for Navigation (alpha) to work: " +
            "the comma needs its own Mapbox token (or comma " +
            "prime) for routing. A Mapbox key saved in " +
            "ParamAuto is for the phone and does not replace " +
            "the comma's token (stock software cannot receive " +
            "a token from ParamAuto)."

    /** True when this setup branch/engine uses Navigation (alpha). */
    fun usesNavigationAlpha(
        branch: Branch?,
        preference: NavTargetPreference
    ): Boolean = when (branch) {
        Branch.SUNNYPILOT, Branch.OPENPILOT, Branch.OTHER,
        Branch.NON_STAR_PILOT -> true
        Branch.STAR_PILOT ->
            preference == NavTargetPreference.ATHENA
        Branch.NO_COMMA, null -> false
    }

    /** Comma Connect step copy; alpha branches lead with the
     *  Mapbox-key requirement instead of burying it. */
    fun commaConnectNote(
        branch: Branch?,
        preference: NavTargetPreference
    ): String = when {
        usesNavigationAlpha(branch, preference) ->
            NAVIGATION_ALPHA_MAPBOX_NOTE + "\n\nFirst enable it " +
                "on the comma: Settings → Developer → turn on " +
                "\"navigation (alpha)\". Destinations arrive via " +
                "comma connect; guidance shows only when the car " +
                "is started/onroad and clears when parked/offroad." +
                "\n\nThen enter only dongle ID + JWT from " +
                "jwt.comma.ai — stored encrypted, never logged."
        branch == Branch.STAR_PILOT ->
            "Fallback only: dongle ID and a JWT from " +
                "jwt.comma.ai. Stored encrypted, never logged." +
                "\n\nIf you use this fallback or later switch to " +
                "Stock navigation (with \"navigation (alpha)\" " +
                "enabled on the comma):\n\n" +
                NAVIGATION_ALPHA_MAPBOX_NOTE
        else ->
            "Dongle ID and a JWT from jwt.comma.ai. " +
                "Stored encrypted, never logged."
    }

    fun commaConnectTitle(
        branch: Branch?,
        preference: NavTargetPreference
    ): String =
        if (branch == Branch.STAR_PILOT &&
            !usesNavigationAlpha(branch, preference)
        ) "COMMA CONNECT (FALLBACK)" else "COMMA CONNECT"

    fun mapboxProviderLabel(
        branch: Branch?,
        preference: NavTargetPreference
    ): String =
        if (usesNavigationAlpha(branch, preference)) {
            "Mapbox (needs Mapbox token — phone only)"
        } else {
            "Mapbox (needs Mapbox token)"
        }

    /** Short branch-picker warning; full note on later steps. */
    fun whichCommaNote(): String =
        "sunnypilot / openpilot / other use Navigation " +
            "(alpha): Mapbox key needed on the comma " +
            "(or comma prime) for it to work."

    fun mapboxKeyLabel(
        branch: Branch?,
        preference: NavTargetPreference
    ): String =
        if (usesNavigationAlpha(branch, preference)) {
            "Mapbox public token (pk.…) — phone maps/routes " +
                "only, not sent to the comma"
        } else {
            "Mapbox public token (pk.…)"
        }

    /** Provider fallback priority among selected: Google -> Mapbox
     *  -> OSM (existing route-provider order). */
    val PROVIDER_PRIORITY = listOf(
        PhoneGoogle.SOURCE_GOOGLE,
        PhoneGoogle.SOURCE_MAPBOX,
        PhoneGoogle.SOURCE_OSM
    )

    fun orderedProviders(selected: Set<String>): List<String> =
        PROVIDER_PRIORITY.filter { it in selected }

    fun providersValid(selected: Set<String>): Boolean =
        selected.isNotEmpty() &&
            selected.all { it in PROVIDER_PRIORITY }

    /** Keys to ask for, in priority order; OSM never needs one. */
    fun keysNeeded(selected: Set<String>): List<String> =
        orderedProviders(selected).filter { it != PhoneGoogle.SOURCE_OSM }

    /**
     * Existing-user skip: anyone with prior onboarding done, a
     * known comma, saved provider keys, or athena setup is already
     * configured and must not be forced through the wizard.
     */
    fun isExistingConfigured(
        onboardingDone: Boolean,
        hasComma: Boolean,
        hasProviderKey: Boolean,
        athenaConfigured: Boolean
    ): Boolean =
        onboardingDone || hasComma || hasProviderKey || athenaConfigured

    fun shouldShow(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_DONE, false)) return false
        val commaPrefs = context.getSharedPreferences(
            "comma_client", Context.MODE_PRIVATE
        )
        val existing = isExistingConfigured(
            onboardingDone = false,
            hasComma = !commaPrefs.getString("comma_ip", null).isNullOrBlank(),
            hasProviderKey = commaPrefs.all.entries.any { (k, v) ->
                (k.contains("token") || k.contains("api_key")) &&
                    v is String && v.isNotBlank()
            },
            athenaConfigured = AthenaNavStore.create(context).isConfigured()
        )
        if (existing) markDone(context)
        return !existing
    }

    fun markDone(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_DONE, true).apply()
    }

    private fun clearSunnyGateIfSwitched(context: Context, branch: Branch) {
        if (branch != Branch.SUNNYPILOT && SunnyBle.gateOpen(context)) {
            SunnyBle.clearSeen(context, "software switch to $branch")
        }
    }

    fun saveChoice(context: Context, branch: Branch, providers: Set<String>) {
        clearSunnyGateIfSwitched(context, branch)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_BRANCH, branch.name)
            .putStringSet(KEY_PROVIDERS, providers)
            .putBoolean(KEY_DONE, true)
            .apply()
        NavStateManager.noteSavedBranch(branch)
        ConnectionJournal.record(
            ConnectionJournal.CAT_APP,
            "setup flow complete branch=${branch.name} " +
                "providers=${orderedProviders(providers).joinToString(",")}"
        )
    }

    /** Existing-user migration (live bug 123): branch unknown
     *  must not persist. Galaxy/comma IP evidence = StarPilot;
     *  athena-only in comma_connect = OpenPilot; else StarPilot
     *  (historic default). Pure decision for tests. */
    fun migratedBranch(galaxyKnown: Boolean, athenaConfigured: Boolean, mode: String): Branch = when {
        galaxyKnown -> Branch.STAR_PILOT
        mode == CommaClient.MODE_PHONE_ONLY -> Branch.NO_COMMA
        athenaConfigured && mode == CommaClient.MODE_COMMA_CONNECT -> Branch.OPENPILOT
        else -> Branch.STAR_PILOT
    }

    fun migrateBranchIfUnknown(context: Context): Branch? {
        savedBranch(context)?.let { return it }
        val commaPrefs = context.getSharedPreferences("comma_client", Context.MODE_PRIVATE)
        val galaxyKnown = !commaPrefs.getString("comma_ip", null).isNullOrBlank() ||
            !commaPrefs.getString("user_local_ip", null).isNullOrBlank() ||
            !commaPrefs.getString("last_scanned_ip", null).isNullOrBlank() ||
            BleBridgeClient.hasPairingKey(context) ||
            GalaxyCloudSession.hasPassword()
        val athena = AthenaNavStore.create(context).isConfigured()
        val savedMode = commaPrefs.getString("connection_mode", null)
        val phoneOnly = savedMode == CommaClient.MODE_PHONE_ONLY ||
            savedMode == "none"
        if (!galaxyKnown && !athena && !phoneOnly) return null
        val branch = migratedBranch(galaxyKnown, athena,
            commaPrefs.getString("connection_mode", null).orEmpty())
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BRANCH, branch.name).putBoolean(KEY_DONE, true).apply()
        NavStateManager.noteSavedBranch(branch)
        ConnectionJournal.record(ConnectionJournal.CAT_APP,
            "comma software type migrated branch=${branch.name} (was unknown)")
        return branch
    }

    /** Pure read; writes note the branch to NavStateManager. */
    fun savedBranch(context: Context): Branch? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_BRANCH, null)
            ?.let { raw -> Branch.entries.firstOrNull { it.name == raw } }

    private const val KEY_OTHER_NAME = "setup_other_software_name"

    /** Software-type selector (Param, 2026-12-25): first
     *  Connectivity setting. Other carries a custom name. */
    fun saveSoftwareType(context: Context, branch: Branch, otherName: String = "") {
        clearSunnyGateIfSwitched(context, branch)
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BRANCH, branch.name)
            .putString(KEY_OTHER_NAME, otherName.trim())
            .putBoolean(KEY_DONE, true).apply()
        NavStateManager.noteSavedBranch(branch)
        ConnectionJournal.record(ConnectionJournal.CAT_APP,
            "comma software type=${branch.name}" +
                if (branch == Branch.OTHER && otherName.isNotBlank())
                    " other=${otherName.trim()}" else "")
    }
    fun otherSoftwareName(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_OTHER_NAME, "").orEmpty()
    fun softwareLabel(context: Context): String =
        when (savedBranch(context)) {
            Branch.NO_COMMA -> "No comma"
            Branch.STAR_PILOT -> "StarPilot"
            Branch.OPENPILOT -> "OpenPilot"
            Branch.SUNNYPILOT -> "SunnyPilot"
            Branch.OTHER, Branch.NON_STAR_PILOT ->
                otherSoftwareName(context).ifBlank { "Other" }
            null -> "Not selected"
        }

    fun savedProviders(context: Context): Set<String> =
        (context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_PROVIDERS, emptySet()) ?: emptySet()).toSet()
}
