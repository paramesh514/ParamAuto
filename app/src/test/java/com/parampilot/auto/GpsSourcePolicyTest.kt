package com.parampilot.auto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GpsSourcePolicyTest {
    private fun comma(acc: Double? = 8.0, age: Long? = 500, fix: Boolean = true, src: String = "comma") =
        GpsSourcePolicy.Sample(fix, acc, age, src)
    private fun phone(acc: Double? = 6.0, age: Long? = 300) =
        GpsSourcePolicy.Sample(true, acc, age)

    @Test fun commaGood_noPhoneSend() {
        assertEquals(GpsSourcePolicy.Source.COMMA, GpsSourcePolicy.instantWinner(comma(), phone()).first)
    }
    @Test fun commaUnknownAccuracyFresh_stillComma() {
        assertEquals(GpsSourcePolicy.Source.COMMA, GpsSourcePolicy.instantWinner(comma(acc = null), phone(acc = 3.0)).first)
    }
    @Test fun commaNoFix_phone() {
        assertEquals(GpsSourcePolicy.Source.PHONE, GpsSourcePolicy.instantWinner(comma(fix = false), phone()).first)
    }
    @Test fun commaStale_phone() {
        assertEquals(GpsSourcePolicy.Source.PHONE, GpsSourcePolicy.instantWinner(comma(age = 9000), phone()).first)
    }
    @Test fun commaPoorAccuracy_phoneBetter() {
        assertEquals(GpsSourcePolicy.Source.PHONE, GpsSourcePolicy.instantWinner(comma(acc = 60.0), phone(acc = 8.0)).first)
    }
    @Test fun phoneClearlyBetter_takesOver() {
        assertEquals(GpsSourcePolicy.Source.PHONE, GpsSourcePolicy.instantWinner(comma(acc = 20.0), phone(acc = 5.0)).first)
    }
    @Test fun phoneEcho_notCommaNative() {
        assertTrue(GpsSourcePolicy.isPhoneEcho(comma(src = "phone")))
        assertEquals(GpsSourcePolicy.Source.PHONE, GpsSourcePolicy.instantWinner(comma(src = "phone"), phone()).first)
    }
    @Test fun phoneUnusable_comma() {
        assertEquals(GpsSourcePolicy.Source.COMMA, GpsSourcePolicy.instantWinner(comma(), phone(acc = 500.0)).first)
    }
    @Test fun hysteresis_noFlapping() {
        val st = GpsSourcePolicy.State()
        var d = GpsSourcePolicy.decide(st, comma(), phone(), 0)
        assertEquals(GpsSourcePolicy.Source.COMMA, d.chosen)
        // Phone suddenly better: votes+dwell required, no instant flip.
        d = GpsSourcePolicy.decide(st, comma(acc = 20.0), phone(acc = 5.0), 1000)
        assertEquals(GpsSourcePolicy.Source.COMMA, d.chosen); assertFalse(d.changed)
        d = GpsSourcePolicy.decide(st, comma(acc = 20.0), phone(acc = 5.0), 2000)
        assertEquals(GpsSourcePolicy.Source.COMMA, d.chosen)
        d = GpsSourcePolicy.decide(st, comma(acc = 20.0), phone(acc = 5.0), 3000)
        assertEquals(GpsSourcePolicy.Source.COMMA, d.chosen) // dwell not met
        d = GpsSourcePolicy.decide(st, comma(acc = 20.0), phone(acc = 5.0), 11_000)
        assertEquals(GpsSourcePolicy.Source.PHONE, d.chosen); assertTrue(d.changed)
    }
    @Test fun currentLost_immediateSwitch() {
        val st = GpsSourcePolicy.State()
        GpsSourcePolicy.decide(st, comma(), phone(), 0)
        val d = GpsSourcePolicy.decide(st, comma(fix = false), phone(), 1000)
        assertEquals(GpsSourcePolicy.Source.PHONE, d.chosen); assertTrue(d.changed)
    }
    @Test fun describe_hasBoth() {
        val s = GpsSourcePolicy.describe(comma(), phone())
        assertTrue(s.contains("comma[") && s.contains("phone["))
    }

    @Test fun phoneToComma_hysteresisAndVoteReset() {
        val st = GpsSourcePolicy.State()
        GpsSourcePolicy.decide(st, comma(fix = false), phone(), 0)
        var d = GpsSourcePolicy.decide(st, comma(), phone(), 1000)
        assertEquals(GpsSourcePolicy.Source.PHONE, d.chosen)
        d = GpsSourcePolicy.decide(st, comma(fix = false), phone(), 2000) // flicker back resets votes
        assertEquals(GpsSourcePolicy.Source.PHONE, d.chosen)
        GpsSourcePolicy.decide(st, comma(), phone(), 3000)
        GpsSourcePolicy.decide(st, comma(), phone(), 4000)
        d = GpsSourcePolicy.decide(st, comma(), phone(), 11_000)
        assertEquals(GpsSourcePolicy.Source.COMMA, d.chosen)
    }
    @Test fun neitherUsable_phoneNotUsable() {
        assertFalse(GpsSourcePolicy.phoneUsable(phone(acc = 500.0)))
        assertFalse(GpsSourcePolicy.phoneUsable(phone(acc = Double.NaN)))
        assertFalse(GpsSourcePolicy.phoneUsable(phone(acc = Double.POSITIVE_INFINITY)))
    }
    @Test fun boundaries() {
        assertTrue(GpsSourcePolicy.commaUsable(comma(acc = 100.0)))
        assertFalse(GpsSourcePolicy.commaUsable(comma(acc = 100.1)))
        assertEquals(GpsSourcePolicy.Source.COMMA, GpsSourcePolicy.instantWinner(comma(acc = 25.0), phone(acc = 20.0)).first)
    }
    @Test fun echoMatchingStrict() {
        assertFalse(GpsSourcePolicy.isPhoneEcho(comma(src = "not_phone")))
        assertTrue(GpsSourcePolicy.isPhoneEcho(comma(src = "companion_gps")))
    }
}
