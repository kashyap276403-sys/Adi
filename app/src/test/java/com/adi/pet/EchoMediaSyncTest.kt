package com.adi.pet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EchoMediaSyncTest {
    private fun sync() = EchoMediaSync()

    @Test fun cleanMakesAsciiAndKeepsItShort() {
        assertEquals("Cafe del Mar", EchoMediaSync.clean("Caf\u00e9  del   Mar", 48))
        assertEquals("It's - fine", EchoMediaSync.clean("It\u2019s \u2014 fine", 48))
        assertEquals("a/b", EchoMediaSync.clean("a|b", 48))
        assertEquals("", EchoMediaSync.clean("   ", 48))
        assertEquals("", EchoMediaSync.clean(null, 48))
        assertEquals(10, EchoMediaSync.clean("x".repeat(60), 10).length)
        assertEquals("A?B", EchoMediaSync.clean("A\u0939\u0928B", 48))   // a run of unknown letters is one ?
    }

    @Test fun playCommandShapesTitleAndArtist() {
        assertEquals("MUS:PLAY:Tum Hi Ho|Arijit Singh", EchoMediaSync.playCommand("Tum Hi Ho", "Arijit Singh"))
        assertEquals("MUS:PLAY:Song|", EchoMediaSync.playCommand("Song", null))
        assertEquals("MUS:PLAY:Now playing|Artist", EchoMediaSync.playCommand("\u0939\u093f\u0928\u094d\u0926\u0940", "Artist"))
        assertTrue(EchoMediaSync.playCommand("t".repeat(99), "a".repeat(99)).length <= 9 + 48 + 1 + 32)
    }

    @Test fun waitsForTheMetadataToSettle() {
        val s = sync()
        s.onTrack("Song", "Art", true, 1000)
        assertEquals(emptyList<String>(), s.poll(1100, true))
        assertEquals(listOf("MUS:PLAY:Song|Art"), s.poll(1400, true))
        assertEquals(emptyList<String>(), s.poll(5000, true))   // never the same thing twice
    }

    @Test fun nothingIsConsumedWhileNotLinked() {
        val s = sync()
        s.onTrack("Song", "Art", true, 0)
        assertEquals(emptyList<String>(), s.poll(1000, false))
        assertEquals(listOf("MUS:PLAY:Song|Art"), s.poll(1000, true))
    }

    @Test fun pauseResumeAndStop() {
        val s = sync()
        s.onTrack("Song", "Art", true, 0); s.poll(1000, true)
        s.onTrack("Song", "Art", false, 2000)
        assertEquals(listOf("MUS:PAUSE"), s.poll(2400, true))
        s.onTrack("Song", "Art", true, 3000)
        assertEquals(listOf("MUS:PLAY:Song|Art"), s.poll(3400, true))
        s.onTrack("", "", false, 4000)
        assertEquals(listOf("MUS:STOP"), s.poll(4400, true))
        assertEquals(emptyList<String>(), s.poll(9000, true))
    }

    @Test fun pausedWhileThePetIsIdleSendsNothing() {
        val s = sync()
        s.onTrack("Song", "Art", false, 0)
        assertEquals(emptyList<String>(), s.poll(1000, true))
    }

    @Test fun trackChangeWhilePausedShowsItThenPauses() {
        val s = sync()
        s.onTrack("One", "A", true, 0); s.poll(1000, true)
        s.onTrack("Two", "B", false, 2000)
        assertEquals(listOf("MUS:PLAY:Two|B", "MUS:PAUSE"), s.poll(2400, true))
    }

    @Test fun rateLimit() {
        val s = sync()
        s.onTrack("One", "A", true, 0); assertEquals(1, s.poll(400, true).size)
        s.onTrack("Two", "A", true, 450)
        assertEquals(emptyList<String>(), s.poll(700, true))     // settle time not over
        assertEquals(1, s.poll(800, true).size)
    }

    @Test fun leavingMusicModeOnThePetIsRespectedUntilTheTrackChanges() {
        val s = sync()
        s.onTrack("One", "A", true, 0); s.poll(1000, true)
        s.petExited()
        assertEquals(emptyList<String>(), s.poll(5000, true))
        s.onTrack("Two", "A", true, 6000)
        assertEquals(listOf("MUS:PLAY:Two|A"), s.poll(6400, true))
    }

    @Test fun pausingAndResumingBringsItBackAfterAnExit() {
        val s = sync()
        s.onTrack("One", "A", true, 0); s.poll(1000, true)
        s.petExited()
        s.onTrack("One", "A", false, 2000); s.poll(2400, true)
        s.onTrack("One", "A", true, 3000)
        assertEquals(listOf("MUS:PLAY:One|A"), s.poll(3400, true))
    }

    @Test fun disablingStopsOnceAndThenStaysQuiet() {
        val s = sync()
        s.onTrack("One", "A", true, 0); s.poll(1000, true)
        s.setEnabled(false)
        assertEquals(listOf("MUS:STOP"), s.poll(2000, true))
        s.onTrack("Two", "A", true, 3000)
        assertEquals(emptyList<String>(), s.poll(4000, true))
        s.setEnabled(true)
        assertEquals(listOf("MUS:PLAY:Two|A"), s.poll(5000, true))
    }

    @Test fun resetAndSendNowSendAgain() {
        val s = sync()
        s.onTrack("One", "A", true, 0); s.poll(1000, true)
        assertEquals(emptyList<String>(), s.poll(2000, true))
        s.reset()
        assertEquals(listOf("MUS:PLAY:One|A"), s.poll(3000, true))
        s.sendNow()
        assertEquals(listOf("MUS:PLAY:One|A"), s.poll(3100, true))
    }

    @Test fun stopByUserStaysStoppedUntilANewTrack() {
        val s = sync()
        s.onTrack("One", "A", true, 0); s.poll(1000, true)
        s.stopByUser()
        assertEquals(listOf("MUS:STOP"), s.poll(2000, true))
        assertEquals(emptyList<String>(), s.poll(9000, true))
        s.onTrack("Two", "A", true, 10000)
        assertEquals(listOf("MUS:PLAY:Two|A"), s.poll(10400, true))
    }
}
