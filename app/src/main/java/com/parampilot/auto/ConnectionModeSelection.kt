package com.parampilot.auto

/**
 * Connection mode dialog interaction (Param, 2026-12-30):
 * tapping a connection row only *views* its related settings
 * below — it never selects it. The radio button is the only
 * selector, and tapping it toggles select/unselect. Unselecting
 * leaves no pending selection, so Apply changes nothing.
 */
object ConnectionModeSelection {

    /** Row tap: view that connection's settings, selection untouched. */
    fun viewedOnRowTap(clickedMode: String): String = clickedMode

    /**
     * Radio tap: select [clickedMode], or unselect it if it was
     * already selected. Unready transports cannot be selected
     * (their settings still show on row tap so they can be set up).
     */
    fun toggledSelection(
        selectedMode: String?,
        clickedMode: String,
        selectable: Boolean
    ): String? = when {
        !selectable -> selectedMode
        selectedMode == clickedMode -> null
        else -> clickedMode
    }

    enum class ModeSection {
        AUTO, BLUETOOTH, LOCAL, CLOUD, COMMA_CONNECT, SUNNY_BLE,
        PARAM_CONNECT, PARAM_BLE
    }

    /**
     * Related-settings section for a tapped parallel transport
     * (Paramesh, 2026-12-31): tapping a connection shows only its
     * settings below. Param Connect settings moved here from
     * Phone data; Param Local shares them (watcher 8080 token /
     * threshold are the local watcher settings).
     */
    fun sectionForTransport(
        transport: ParallelTransport
    ): ModeSection = when (transport) {
        ParallelTransport.COMMA_CONNECT -> ModeSection.COMMA_CONNECT
        ParallelTransport.GALAXY_BLE -> ModeSection.BLUETOOTH
        ParallelTransport.GALAXY_LOCAL -> ModeSection.LOCAL
        ParallelTransport.GALAXY_CLOUD -> ModeSection.CLOUD
        ParallelTransport.PARAM_BLE -> ModeSection.PARAM_BLE
        ParallelTransport.PARAM_LOCAL,
        ParallelTransport.PARAM_CONNECT -> ModeSection.PARAM_CONNECT
    }

    /** Primary-route mode a transport corresponds to, if any. */
    fun modeForTransport(transport: ParallelTransport): String? =
        when (transport) {
            ParallelTransport.GALAXY_BLE -> CommaClient.MODE_BLUETOOTH
            ParallelTransport.GALAXY_LOCAL -> CommaClient.MODE_LOCAL
            ParallelTransport.GALAXY_CLOUD -> CommaClient.MODE_CLOUD
            ParallelTransport.COMMA_CONNECT ->
                CommaClient.MODE_COMMA_CONNECT
            ParallelTransport.PARAM_BLE,
            ParallelTransport.PARAM_LOCAL,
            ParallelTransport.PARAM_CONNECT -> null
        }

    /** Which related-settings section shows for the viewed mode. */
    fun sectionFor(viewedMode: String): ModeSection =
        when (viewedMode) {
            CommaClient.MODE_BLUETOOTH -> ModeSection.BLUETOOTH
            CommaClient.MODE_LOCAL -> ModeSection.LOCAL
            CommaClient.MODE_CLOUD -> ModeSection.CLOUD
            CommaClient.MODE_COMMA_CONNECT -> ModeSection.COMMA_CONNECT
            SunnyBle.MODE -> ModeSection.SUNNY_BLE
            else -> ModeSection.AUTO
        }
}
