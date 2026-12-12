package com.parampilot.auto

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneOnlyNavTest {
    @Test fun commaOfflinePhoneOnline() {
        assertTrue(PhoneOnlyNav.shouldUsePhoneOnly("offline", true))
        assertTrue(PhoneOnlyNav.shouldUsePhoneOnly("OFFLINE", true))
    }
    @Test fun otherwiseNormalSend() {
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("online", true))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("unknown", true))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly(null, true))
        assertFalse(PhoneOnlyNav.shouldUsePhoneOnly("offline", false))
    }
}
