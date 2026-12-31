package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdatePolicyTest {





    @Test fun notifiesNewerBuild() = assertEquals(
        AppUpdatePolicy.Decision.NOTIFY,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_AVAILABLE, 132, 131, 0)
    )

    @Test fun sameBuildNeverRepeats() = assertEquals(
        AppUpdatePolicy.Decision.SKIP_ALREADY_NOTIFIED,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_AVAILABLE, 132, 131, 132)
    )

    @Test fun newerThanIgnoredNotifiesAgain() = assertEquals(
        AppUpdatePolicy.Decision.NOTIFY,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_AVAILABLE, 133, 131, 132)
    )

    @Test fun upToDateSkips() = assertEquals(
        AppUpdatePolicy.Decision.SKIP_UP_TO_DATE,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_AVAILABLE, 131, 131, 0)
    )

    @Test fun inProgressSkips() = assertEquals(
        AppUpdatePolicy.Decision.SKIP_IN_PROGRESS,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_IN_PROGRESS, 132, 131, 0)
    )

    @Test fun unknownInstalledVersionSkips() = assertEquals(
        AppUpdatePolicy.Decision.SKIP_UNKNOWN,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_AVAILABLE, 132, -1, 0)
    )

    @Test fun notAvailableSkips() = assertEquals(
        AppUpdatePolicy.Decision.SKIP_UP_TO_DATE,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_NOT_AVAILABLE, 131, 131, 0)
    )

    @Test fun unknownSkips() = assertEquals(
        AppUpdatePolicy.Decision.SKIP_UNKNOWN,
        AppUpdatePolicy.decide(AppUpdatePolicy.AVAILABILITY_UNKNOWN, 0, 131, 0)
    )
}
