package com.adi.pet

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NoteTextTest {
    @Test fun fileNameCleansUp() {
        assertEquals("note.txt", NoteText.fileName("   "))
        assertEquals("my_notes.txt", NoteText.fileName("My Notes"))
        assertEquals("abc.txt", NoteText.fileName("abc.TXT"))
        assertEquals("a-b_c.txt", NoteText.fileName("a-b_c"))
        assertEquals("note.txt", NoteText.fileName("..."))
        assertEquals(24, NoteText.fileName("x".repeat(50)).length)
    }

    @Test fun asciiBytesReplacesOthers() {
        assertArrayEquals("a?b c\nd".toByteArray(), NoteText.asciiBytes("a\u00e9b\tc\r\nd"))
    }

    @Test fun bannerShortensAndFallsBack() {
        assertEquals("Mom", NoteText.banner("Mom", "WhatsApp"))
        assertEquals("WhatsApp", NoteText.banner(null, "WhatsApp"))
        assertEquals("WhatsApp", NoteText.banner("\u0939\u093f", "WhatsApp"))
        assertEquals(17, NoteText.banner("A".repeat(40), "x").length)
    }

    @Test fun mirrorClassify() {
        assertEquals('W', NotifMirror.classify("com.whatsapp", null, true, true, true, true))
        assertNull(NotifMirror.classify("com.whatsapp", null, false, true, true, true))
        assertEquals('T', NotifMirror.classify("org.telegram.messenger", "msg", true, true, true, true))
        assertEquals('C', NotifMirror.classify("com.google.android.dialer", "call", true, true, true, false))
        assertEquals('N', NotifMirror.classify("com.other", "msg", false, false, false, true))
        assertNull(NotifMirror.classify("com.other", "email", true, true, true, true))
    }
}
