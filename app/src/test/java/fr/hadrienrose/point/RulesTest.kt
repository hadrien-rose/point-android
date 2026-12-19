package fr.hadrienrose.point

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RulesTest {
    @Test fun navigation() {
        assertTrue(Rules.canNavigate("https", "chat.hadrien-rose.com", "/point"))
        assertTrue(Rules.canNavigate("https", "chat.hadrien-rose.com", "/point/x"))
        assertTrue(Rules.canNavigate("https", "chat.hadrien-rose.com", "/cdn-cgi/access/authorized"))
        assertTrue(Rules.canNavigate("https", "hadrien-rose.cloudflareaccess.com", "/cdn-cgi/access/login"))
        assertFalse(Rules.canNavigate("https", "chat.hadrien-rose.com", "/"))
        assertFalse(Rules.canNavigate("https", "chat.hadrien-rose.com", "/mails"))
        assertFalse(Rules.canNavigate("https", "chat.hadrien-rose.com", "/pointage"))
        assertFalse(Rules.canNavigate("https", "chat.hadrien-rose.com", "/point/../mails"))
        assertFalse(Rules.canNavigate("http", "chat.hadrien-rose.com", "/point"))
    }

    @Test fun chargement() {
        assertTrue(Rules.canLoad("chat.hadrien-rose.com", "https", "chat.hadrien-rose.com", "/api/point/etat"))
        assertTrue(Rules.canLoad("chat.hadrien-rose.com", "https", "chat.hadrien-rose.com", "/api/conversations"))
        assertFalse(Rules.canLoad("chat.hadrien-rose.com", "https", "cdn.example.com", "/x.js"))
    }

    @Test fun versions() {
        assertTrue(Rules.isNewer(102, 101))
        assertTrue(Rules.isReleaseApk("https://github.com/hadrien-rose/point-android/releases/download/v1.0.3/point-1.0.3.apk"))
        assertFalse(Rules.isReleaseApk("https://github.com/hadrien-rose/notes-android/releases/download/v1/a.apk"))
        assertEquals("note.docx", Rules.downloadName("../note.docx"))
    }
}
