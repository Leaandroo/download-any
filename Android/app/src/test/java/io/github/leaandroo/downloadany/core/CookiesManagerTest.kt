package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CookiesManagerTest {

    @Test
    fun normalizesDomainsDeduplicatesAndRejectsMalformedEntries() {
        val content = CookiesManager.buildNetscapeCookiesFile(
            linkedMapOf(
                "https://YOUTUBE.COM/watch" to "SID=old; bad name=x; noequals; HSID=ok1",
                "youtube.com" to "SID=new; badval=abc\tdef; badnl=abc\ndef",
                "localhost" to "ignored=1",
                "" to "ignored2=2",
            ),
        )

        assertTrue(content.startsWith("# Netscape HTTP Cookie File\n"))
        assertTrue(content.contains(".youtube.com\tTRUE\t/\tTRUE\t2147483647\tSID\tnew\n"))
        assertTrue(content.contains(".youtube.com\tTRUE\t/\tTRUE\t2147483647\tHSID\tok1\n"))
        assertFalse(content.contains("SID\told"))
        assertFalse(content.contains("bad name"))
        assertFalse(content.contains("badval"))
        assertFalse(content.contains("badnl"))
        assertFalse(content.contains("localhost"))
        assertFalse(content.contains("ignored"))
    }

    @Test
    fun producesHeaderOnlyWhenNoValidCookiesExist() {
        val content = CookiesManager.buildNetscapeCookiesFile(emptyMap())
        assertEquals("# Netscape HTTP Cookie File\n", content)
    }
}
