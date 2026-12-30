package com.parampilot.auto

/**
 * Connectivity modes (Param, 2026-12-25: "Make comma connect is
 * one connectivity modes" + "Show all connectivity modes for
 * starpilot and comma connect for other software").
 *
 * StarPilot shows every mode; openpilot shows Comma Connect only;
 * sunnypilot adds dev/staging-gated Sunny BLE; no comma hides modes.
 * Galaxy modes drive Star navigation, Comma Connect drives Stock
 * navigation — never both for one trip.
 */
enum class ConnectivityMode(val stored: String, val label: String) {
    AUTO(CommaClient.MODE_AUTO, "Automatic"),
    GALAXY_BLUETOOTH(CommaClient.MODE_BLUETOOTH, "Galaxy Bluetooth"),
    GALAXY_LAN(CommaClient.MODE_LOCAL, "Galaxy LAN / Wi-Fi"),
    GALAXY_CLOUD(CommaClient.MODE_CLOUD, "Galaxy Cloud"),
    COMMA_CONNECT(CommaClient.MODE_COMMA_CONNECT, "Comma Connect"),
    SUNNY_BLE(SunnyBle.MODE, "Sunny BLE");

    val isGalaxy: Boolean get() = this in GALAXY_MODES

    companion object {
        val GALAXY_MODES = setOf(GALAXY_BLUETOOTH, GALAXY_LAN, GALAXY_CLOUD)
        fun parse(stored: String?): ConnectivityMode =
            entries.firstOrNull { it.stored == stored } ?: AUTO
    }
}

object ConnectivityModePolicy {

    /**
     * Modes per selected software (Param, 2026-12-25): Galaxy
     * and Sunny BLE never coexist. StarPilot: Auto + Galaxy +
     * Comma Connect. Sunnypilot: Auto + Sunny BLE (dev/staging-gated) +
     * Comma Connect. Openpilot/legacy non-Star: Auto + Comma
     * Connect. No comma: hidden.
     */
    fun visibleModes(
        branch: Onboarding.Branch?,
        sunnyBleProven: Boolean = false
    ): List<ConnectivityMode> = when (branch) {
        Onboarding.Branch.STAR_PILOT -> listOf(
            ConnectivityMode.AUTO,
            ConnectivityMode.GALAXY_BLUETOOTH,
            ConnectivityMode.GALAXY_LAN,
            ConnectivityMode.GALAXY_CLOUD,
            ConnectivityMode.COMMA_CONNECT
        )
        Onboarding.Branch.SUNNYPILOT -> buildList {
            add(ConnectivityMode.AUTO)
            if (sunnyBleProven) add(ConnectivityMode.SUNNY_BLE)
            add(ConnectivityMode.COMMA_CONNECT)
        }
        Onboarding.Branch.OPENPILOT,
        Onboarding.Branch.OTHER,
        Onboarding.Branch.NON_STAR_PILOT -> listOf(
            ConnectivityMode.AUTO, ConnectivityMode.COMMA_CONNECT
        )
        Onboarding.Branch.NO_COMMA, null -> emptyList()
    }

    /** Auto order within the selected software only. */
    fun autoOrder(branch: Onboarding.Branch?): List<ConnectivityMode> =
        when (branch) {
            Onboarding.Branch.STAR_PILOT -> listOf(
                ConnectivityMode.GALAXY_BLUETOOTH,
                ConnectivityMode.GALAXY_LAN,
                ConnectivityMode.GALAXY_CLOUD,
                ConnectivityMode.COMMA_CONNECT
            )
            Onboarding.Branch.SUNNYPILOT -> listOf(
                ConnectivityMode.SUNNY_BLE,
                ConnectivityMode.COMMA_CONNECT
            )
            else -> listOf(ConnectivityMode.COMMA_CONNECT)
        }

    /**
     * Branch for an existing user who never ran setup: a known
     * Galaxy comma is StarPilot; athena-only setup is other
     * software; neither is unknown (modes hidden until setup).
     */
    fun inferBranch(
        saved: Onboarding.Branch?,
        galaxyKnown: Boolean,
        athenaConfigured: Boolean
    ): Onboarding.Branch? = saved ?: when {
        galaxyKnown -> Onboarding.Branch.STAR_PILOT
        athenaConfigured -> Onboarding.Branch.NON_STAR_PILOT
        else -> null
    }

    /** Navigation engine a forced mode implies; AUTO leaves the
     *  user's Star/Stock preference untouched. */
    fun navPreferenceFor(mode: ConnectivityMode): NavTargetPreference? =
        when {
            mode.isGalaxy -> NavTargetPreference.GALAXY
            mode == ConnectivityMode.COMMA_CONNECT ||
                mode == ConnectivityMode.SUNNY_BLE ->
                NavTargetPreference.ATHENA
            else -> null
        }

    fun galaxyFeaturesAvailable(mode: ConnectivityMode): Boolean =
        mode.isGalaxy || mode == ConnectivityMode.AUTO

    fun galaxyUnavailableReason(mode: ConnectivityMode): String? = when {
        galaxyFeaturesAvailable(mode) -> null
        mode == ConnectivityMode.SUNNY_BLE ->
            "Galaxy features unavailable in Sunny BLE mode — " +
                "requires StarPilot"
        else ->
            "Galaxy features unavailable in Comma Connect mode — " +
                "destination and sync use comma connect (athena)"
    }

    /**
     * Destination target under a connectivity mode. Forced Galaxy
     * never falls back to athena; Comma Connect never falls back
     * to Galaxy and needs JWT/dongle setup; AUTO keeps the
     * existing NavTargetPolicy order.
     */
    fun resolveTarget(
        mode: ConnectivityMode,
        preference: NavTargetPreference,
        galaxyFresh: Boolean,
        athenaConfigured: Boolean,
        starPilotGalaxyPrimary: Boolean = false
    ): NavTargetPolicy.Resolution = when {
        mode.isGalaxy ->
            NavTargetPolicy.Resolution(NavTarget.GALAXY, "mode ${mode.stored}")
        mode == ConnectivityMode.SUNNY_BLE ->
            NavTargetPolicy.Resolution(
                null, SunnyBle.PAIRING_PENDING_REASON
            )
        mode == ConnectivityMode.COMMA_CONNECT ->
            if (athenaConfigured) {
                NavTargetPolicy.Resolution(
                    NavTarget.ATHENA, "mode comma_connect"
                )
            } else {
                NavTargetPolicy.Resolution(
                    null,
                    "Comma Connect mode but JWT/dongle not set up"
                )
            }
        else -> NavTargetPolicy.resolve(
            preference, galaxyFresh, athenaConfigured,
            starPilotGalaxyPrimary
        )
    }

    data class AthenaGate(val allowed: Boolean, val reason: String)

    /**
     * Athena (Comma Connect) activity gate (Param, 2026-12-25:
     * "Why Athena error coming while Bluetooth transport").
     * A forced Galaxy/Sunny transport mode means athena send +
     * polling are OFF, whatever stale Stock preference/session
     * is stored — the transport the user picked owns navigation.
     * AUTO with a fresh Galaxy transport allows athena only for
     * an explicit Stock engine choice, which the status pill
     * shows as "· Stock nav" so it is visibly active. Comma
     * Connect mode is athena by definition. No comma: never.
     * [explicitTest] is the Settings Comma Connect test button —
     * a deliberate user tap, allowed except No comma.
     */
    fun athenaGate(
        mode: ConnectivityMode,
        branch: Onboarding.Branch?,
        preference: NavTargetPreference,
        galaxyFresh: Boolean,
        explicitTest: Boolean = false
    ): AthenaGate = when {
        branch == Onboarding.Branch.NO_COMMA ->
            AthenaGate(false, "no comma selected (phone-only)")
        explicitTest -> AthenaGate(true, "explicit Settings test")
        mode == ConnectivityMode.COMMA_CONNECT ->
            AthenaGate(true, "comma_connect mode")
        mode.isGalaxy ->
            AthenaGate(false, "Galaxy transport mode ${mode.stored} active")
        mode == ConnectivityMode.SUNNY_BLE ->
            AthenaGate(false, "Sunny BLE transport active")
        galaxyFresh && branch == Onboarding.Branch.STAR_PILOT &&
            preference != NavTargetPreference.ATHENA ->
            AthenaGate(false, "Galaxy transport fresh, Star engine")
        galaxyFresh && branch == Onboarding.Branch.STAR_PILOT ->
            AthenaGate(true, "auto + explicit Stock engine (pill shows Stock nav)")
        else -> AthenaGate(true, "auto, no Galaxy transport")
    }

    /** Journal line for a mode pick; carries no secrets. */
    fun journalLine(mode: ConnectivityMode, branch: Onboarding.Branch?): String =
        "connectivity mode=${mode.stored} branch=${branch?.name ?: "unknown"}"
}


/**
 * Transport activation per comma software (Param, 2026-12-25:
 * "Transport should be activated based on comma software").
 * Only the selected software's transports scan/connect/poll;
 * inactive software transports stay fully off. Software switch
 * tears down the old set and activates the new set.
 */
enum class TransportKind { GALAXY_BLE, GALAXY_LAN, GALAXY_CLOUD, SUNNY_BLE, COMMA_CONNECT }

object TransportActivation {
    fun activeTransports(
        branch: Onboarding.Branch?,
        sunnyBleProven: Boolean = false
    ): Set<TransportKind> = when (branch) {
        Onboarding.Branch.STAR_PILOT -> setOf(
            TransportKind.GALAXY_BLE, TransportKind.GALAXY_LAN,
            TransportKind.GALAXY_CLOUD, TransportKind.COMMA_CONNECT
        )
        Onboarding.Branch.SUNNYPILOT -> buildSet {
            if (sunnyBleProven) add(TransportKind.SUNNY_BLE)
            add(TransportKind.COMMA_CONNECT)
        }
        Onboarding.Branch.OPENPILOT,
        Onboarding.Branch.OTHER,
        Onboarding.Branch.NON_STAR_PILOT ->
            setOf(TransportKind.COMMA_CONNECT)
        Onboarding.Branch.NO_COMMA, null -> emptySet()
    }

    fun galaxyActive(branch: Onboarding.Branch?): Boolean =
        TransportKind.GALAXY_BLE in activeTransports(branch)

    /** Teardown/activate sets for a software switch. */
    fun switchDelta(
        from: Onboarding.Branch?,
        to: Onboarding.Branch?,
        sunnyBleProven: Boolean = false
    ): Pair<Set<TransportKind>, Set<TransportKind>> {
        val old = activeTransports(from, sunnyBleProven)
        val new = activeTransports(to, sunnyBleProven)
        return (old - new) to (new - old)
    }

    fun journalLine(
        branch: Onboarding.Branch?, sunnyBleProven: Boolean = false
    ): String = "transport activation software=" +
        "${branch?.name ?: "unknown"} active=" +
        activeTransports(branch, sunnyBleProven)
            .joinToString(",") { it.name }
}
