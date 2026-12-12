package com.parampilot.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * I-59: a destination cleared on the phone and restarted from the
 * car must come up on the phone. The shared cleared latch (reset by
 * the car selection) is the authority; the phone-local latch copy
 * must not veto the sync.
 */
class PhoneNavSyncPolicyTest {

    @Test
    fun sharedDestinationWithSharedLatchResetApplies() {
        // Car restarted Home after a phone clear: shared destination
        // present, shared latch reset by markDestinationSelected.
        assertTrue(
            PhoneNavSyncPolicy.shouldApplySharedDestination(
                sharedDestinationPresent = true,
                sharedCleared = false
            )
        )
    }

    @Test
    fun staleDestinationWithSharedLatchSetDoesNotApply() {
        // The trip the user ended is still in shared state with the
        // shared latch set: never resurrect it on the phone.
        assertFalse(
            PhoneNavSyncPolicy.shouldApplySharedDestination(
                sharedDestinationPresent = true,
                sharedCleared = true
            )
        )
    }

    @Test
    fun sharedLatchLifecycleClearThenCarReselectSameDestination() {
        val home = NavDestination("Home", "Home", 33.6, -112.1)
        try {
            // Trip live, then cleared (phone End Route): shared
            // latch set, destination gone — nothing to apply, and a
            // stale shared destination would still be vetoed.
            NavStateManager.markDestinationSelected(home)
            NavStateManager.clear()
            assertTrue(NavStateManager.navClearedByUser)
            assertFalse(
                PhoneNavSyncPolicy.shouldApplySharedDestination(
                    sharedDestinationPresent = NavStateManager.activeDestination != null,
                    sharedCleared = NavStateManager.navClearedByUser
                )
            )
            // Car restarts the SAME destination: selection resets
            // the shared latch, so the phone must apply it even
            // though its local latch still says cleared.
            NavStateManager.markDestinationSelected(home)
            assertFalse(NavStateManager.navClearedByUser)
            assertTrue(
                PhoneNavSyncPolicy.shouldApplySharedDestination(
                    sharedDestinationPresent = NavStateManager.activeDestination != null,
                    sharedCleared = NavStateManager.navClearedByUser
                )
            )
        } finally {
            NavStateManager.clear()
            NavStateManager.setNavClearedByUser(false)
            NavStateManager.clearedDestination = null
        }
    }

    @Test
    fun noSharedDestinationDoesNotApply() {
        assertFalse(
            PhoneNavSyncPolicy.shouldApplySharedDestination(
                sharedDestinationPresent = false,
                sharedCleared = false
            )
        )
        assertFalse(
            PhoneNavSyncPolicy.shouldApplySharedDestination(
                sharedDestinationPresent = false,
                sharedCleared = true
            )
        )
    }
}
