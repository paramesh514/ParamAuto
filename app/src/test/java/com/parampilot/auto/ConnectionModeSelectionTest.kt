package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectionModeSelectionTest {
    @Test fun rowTapViewsWithoutSelecting() {
        assertEquals(
            CommaClient.MODE_COMMA_CONNECT,
            ConnectionModeSelection.viewedOnRowTap(
                CommaClient.MODE_COMMA_CONNECT
            )
        )
    }

    @Test fun radioTogglesSelectUnselect() {
        val sel = ConnectionModeSelection.toggledSelection(
            CommaClient.MODE_AUTO, CommaClient.MODE_LOCAL, true
        )
        assertEquals(CommaClient.MODE_LOCAL, sel)
        assertNull(
            ConnectionModeSelection.toggledSelection(
                sel, CommaClient.MODE_LOCAL, true
            )
        )
        // Reselect after unselect works.
        assertEquals(
            CommaClient.MODE_LOCAL,
            ConnectionModeSelection.toggledSelection(
                null, CommaClient.MODE_LOCAL, true
            )
        )
    }

    @Test fun unreadyCannotSelectButSectionStillShows() {
        assertEquals(
            CommaClient.MODE_AUTO,
            ConnectionModeSelection.toggledSelection(
                CommaClient.MODE_AUTO,
                CommaClient.MODE_COMMA_CONNECT, false
            )
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.COMMA_CONNECT,
            ConnectionModeSelection.sectionFor(
                CommaClient.MODE_COMMA_CONNECT
            )
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.BLUETOOTH,
            ConnectionModeSelection.sectionFor(CommaClient.MODE_BLUETOOTH)
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.AUTO,
            ConnectionModeSelection.sectionFor(CommaClient.MODE_AUTO)
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.LOCAL,
            ConnectionModeSelection.sectionFor(CommaClient.MODE_LOCAL)
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.CLOUD,
            ConnectionModeSelection.sectionFor(CommaClient.MODE_CLOUD)
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.SUNNY_BLE,
            ConnectionModeSelection.sectionFor(SunnyBle.MODE)
        )
        assertEquals(
            ConnectionModeSelection.ModeSection.AUTO,
            ConnectionModeSelection.sectionFor("unknown")
        )
        assertNull(
            ConnectionModeSelection.toggledSelection(
                null, CommaClient.MODE_CLOUD, false
            )
        )
    }
}
