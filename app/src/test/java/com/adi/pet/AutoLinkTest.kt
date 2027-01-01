package com.adi.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoLinkTest {
    @Test fun foregroundBackoffStaysBetween1500And3000() {
        assertEquals(1500L, Backoff.delayMs(0, true))
        var prev = 0L
        for (a in 0..40) {
            val d = Backoff.delayMs(a, true)
            assertTrue("attempt $a: $d", d in 1500L..3000L)
            assertTrue(d >= prev)          // never shorter than the one before
            prev = d
        }
        assertEquals(3000L, Backoff.delayMs(40, true))
    }

    @Test fun backgroundStartsFastThenSlowsDown() {
        for (a in 0 until Backoff.BG_FAST_TRIES) assertTrue(Backoff.delayMs(a, false) <= 3000L)
        assertTrue(Backoff.delayMs(Backoff.BG_FAST_TRIES + 3, false) > 3000L)
        assertEquals(Backoff.BG_MAX_MS, Backoff.delayMs(500, false))
    }

    @Test fun negativeAttemptIsTreatedAsFirst() {
        assertEquals(1500L, Backoff.delayMs(-5, true))
    }

    private fun pill(s: BleClient.State, retrying: Boolean = false, saved: Boolean = true, auth: Boolean = false, bt: Boolean = true) =
        PillLogic.of(s, retrying, saved, auth, bt)

    @Test fun pillFollowsTheLink() {
        assertEquals(Pill.CONNECTED, pill(BleClient.State.AUTHED))
        assertEquals(Pill.SCANNING, pill(BleClient.State.SCANNING))
        assertEquals(Pill.CONNECTING, pill(BleClient.State.CONNECTING))
        assertEquals(Pill.RECONNECTING, pill(BleClient.State.CONNECTING, retrying = true))
        assertEquals(Pill.RECONNECTING, pill(BleClient.State.IDLE, retrying = true))
        assertEquals(Pill.DISCONNECTED, pill(BleClient.State.IDLE))
    }

    @Test fun pillExplainsProblems() {
        assertEquals(Pill.BT_OFF, pill(BleClient.State.IDLE, bt = false))
        assertEquals(Pill.NO_DEVICE, pill(BleClient.State.IDLE, saved = false))
        assertEquals(Pill.WRONG_PIN, pill(BleClient.State.IDLE, auth = true))
        assertEquals(Pill.CONNECTED, pill(BleClient.State.AUTHED, auth = true))   // a working link always wins
    }

    @Test fun onlyWorkingStatesPulse() {
        assertTrue(Pill.SCANNING.pulse && Pill.CONNECTING.pulse && Pill.RECONNECTING.pulse)
        assertTrue(!Pill.CONNECTED.pulse && !Pill.DISCONNECTED.pulse && !Pill.WRONG_PIN.pulse)
        assertEquals("Connected", Pill.CONNECTED.text)
    }
}
