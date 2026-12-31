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
        AUTO, BLUETOOTH, LOCAL, CLOUD, COMMA_CONNECT, SUNNY_BLE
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
