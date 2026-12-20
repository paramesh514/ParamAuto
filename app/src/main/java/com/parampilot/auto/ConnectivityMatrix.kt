package com.parampilot.auto

/**
 * The connectivity matrix (Param, 2026-11-23) — how the app
 * behaves for each combination of comma internet and phone
 * internet:
 *
 * 1. Both have internet — normal operation, comma first.
 * 2. Comma has internet, phone does not — use all comma things;
 *    no phone things (comma search replaces phone search, phone
 *    data fetches stop).
 * 3. Comma has no internet, phone does — all features stay
 *    available, with the comma shown out of sync.
 * 4. Neither has internet — everything that needs internet is
 *    disabled and the screens show "No internet connectivity".
 *
 * The comma's internet state combines its Galaxy Networks link
 * (wifi/cellular = it has a link; "none" = no link, hence no
 * internet) with the nav snapshot's network word — see
 * [commaHasInternet] for the combined verdict. An unreported
 * or unrecognized state classifies as UNKNOWN and gates
 * nothing. The phone's state is Android's own
 * validated-internet verdict, kept in
 * [NavStateManager.phoneInternet].
 */
object ConnectivityMatrix {

    enum class Scenario {
        /** No comma connection at all — the pre-existing offline
         * world (the app acts as a map app; destinations queue). */
        COMMA_OFFLINE,

        /** Scenario 1: both online. */
        NORMAL,

        /** Scenario 2: comma online, phone offline. */
        COMMA_ONLY,

        /** Scenario 3: comma offline, phone online. */
        COMMA_OUT_OF_SYNC,

        /** Scenario 4: both offline. */
        NO_INTERNET,

        /** Comma link unreported/unrecognized — gate nothing. */
        UNKNOWN
    }

    /** The comma's internet state from its Galaxy link word:
     * true/false when the link settles it, null when unknown. */
    private fun linkHasInternet(commaLink: String?): Boolean? = when {
        commaLink?.trim().equals("wifi", ignoreCase = true) ||
            commaLink?.trim().equals("cellular", ignoreCase = true) -> true
        commaLink?.trim().equals("none", ignoreCase = true) -> false
        else -> null
    }

    /**
     * Combined comma internet verdict from BOTH reports.
     *
     * The navigation snapshot's `network` word is asymmetric on
     * current StarPilot: `offline` when deviceState reports no
     * network, otherwise `unknown` — it never says `online`
     * (journal 2026-12-19: connected comma on internet stayed
     * `network=unknown`, so Net stayed grey). The Galaxy
     * Networks `link` word supplies the missing positive
     * (wifi/cellular). An explicit negative from either report
     * vetoes a positive from the other: the snapshot is fresher
     * than the 30 s link refresh, so `offline` + stale `wifi`
     * must not show green, and `none` + stale `online` must not
     * either. No settled report either way stays unknown.
     */
    fun commaHasInternet(commaLink: String?, commaNetwork: String?): Boolean? {
        val link = linkHasInternet(commaLink)
        val network = when {
            commaNetwork?.trim().equals("online", ignoreCase = true) -> true
            commaNetwork?.trim().equals("offline", ignoreCase = true) -> false
            else -> null
        }
        return when {
            link == false || network == false -> false
            link == true || network == true -> true
            else -> null
        }
    }

    fun snapshotSaysOffline(word: String?): Boolean =
        word?.trim().equals("offline", ignoreCase = true)

    fun linkIsNone(link: String?): Boolean =
        link?.trim().equals("none", ignoreCase = true)

    /** Explicit comma-offline verdict shared by routing policies. */
    fun isCommaOffline(commaLink: String?, commaNetwork: String?): Boolean =
        commaHasInternet(commaLink, commaNetwork) == false

    fun scenario(
        commaConnected: Boolean,
        commaLink: String?,
        phoneInternet: Boolean,
        commaNetwork: String?
    ): Scenario {
        if (!commaConnected) return Scenario.COMMA_OFFLINE
        return when (commaHasInternet(commaLink, commaNetwork)) {
            true -> if (phoneInternet) Scenario.NORMAL else Scenario.COMMA_ONLY
            false -> if (phoneInternet) Scenario.COMMA_OUT_OF_SYNC else Scenario.NO_INTERNET
            null -> Scenario.UNKNOWN
        }
    }

    /** The scenario for the app's current shared state. */
    fun current(): Scenario = scenario(
        commaConnected = NavStateManager.isConnected,
        commaLink = NavStateManager.commaNetworks?.link,
        phoneInternet = NavStateManager.phoneInternet,
        commaNetwork = NavStateManager.commaNetwork
    )

    /**
     * Search runs against the comma (over the comma's own
     * internet) rather than any phone source. The user's
     * phone-search toggle still rules in every other scenario.
     */
    fun useCommaSearch(scenario: Scenario, usePhoneSearch: Boolean): Boolean =
        // Standalone: with no comma connected there is no comma
        // search to prefer — phone search runs even when its
        // toggle is off, or search would return nothing at all.
        scenario != Scenario.COMMA_OFFLINE &&
            (!usePhoneSearch || scenario == Scenario.COMMA_ONLY)

    /**
     * Any network search at all (phone or comma): only scenario 4
     * disables it — everywhere else at least one side has internet
     * to search with. Comma-offline keeps the phone-search
     * map-app mode.
     */
    fun searchAllowed(scenario: Scenario): Boolean =
        scenario != Scenario.NO_INTERNET
}
