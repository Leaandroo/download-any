package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

    @Test
    fun rejectsNetscapeInjectionAndControlCharsInDomainNameAndValue() {
        val content = CookiesManager.buildNetscapeCookiesFile(
            linkedMapOf(
                "youtube.com\n.evil.com" to "SID=injected_domain_nl",
                "youtube.com\tTRUE" to "SID=injected_domain_tab",
                "youtube.com\r" to "SID=injected_domain_cr",
                "youtube.com\u0000" to "SID=injected_domain_nul",
                "#comment.youtube.com" to "SID=comment_domain",
                "x.com" to "GOOD=val1; bad\r=cr; bad\u0000=nul; crval=a\rb; nulval=a\u0000b; trail=ok\n; OK2=val2",
            ),
        )

        val dataLines = content.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith('#') }
            .toList()
        assertEquals(
            listOf(
                ".x.com\tTRUE\t/\tTRUE\t2147483647\tGOOD\tval1",
                ".x.com\tTRUE\t/\tTRUE\t2147483647\tOK2\tval2",
            ),
            dataLines,
        )
    }

    @Test
    fun migratesLegacyCookiesFromFilesDirToNoBackupDirAndDeletesLegacyCopy() {
        val root = Files.createTempDirectory("download-any-cookies-migrate").toFile()
        try {
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            val legacyFilesDir = File(root, "files").apply { mkdirs() }
            val legacyFile = File(legacyFilesDir, CookiesManager.COOKIES_FILE_NAME)
            val cookiePayload = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t2147483647\tSID\tmigrated_secret\n"
            legacyFile.writeText(cookiePayload, Charsets.UTF_8)

            val resolved = CookiesManager.resolveCookiesFile(noBackupDir, legacyFilesDir)

            assertEquals(File(noBackupDir, CookiesManager.COOKIES_FILE_NAME).absolutePath, resolved.absolutePath)
            assertTrue(resolved.isFile)
            assertEquals(cookiePayload, resolved.readText(Charsets.UTF_8))
            assertFalse("Legacy cookies.txt must be deleted after migration", legacyFile.exists())
            assertEquals(listOf(CookiesManager.COOKIES_FILE_NAME), noBackupDir.list()?.toList())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun preservesNoBackupCookiesAndRemovesStaleLegacyCopy() {
        val root = Files.createTempDirectory("download-any-cookies-preserve").toFile()
        try {
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            val legacyFilesDir = File(root, "files").apply { mkdirs() }
            val currentPayload = "# Netscape HTTP Cookie File\n.x.com\tTRUE\t/\tTRUE\t2147483647\tauth_token\tcurrent_tok\n"
            val stalePayload = "# Netscape HTTP Cookie File\n.x.com\tTRUE\t/\tTRUE\t2147483647\tauth_token\tstale_tok\n"

            val target = File(noBackupDir, CookiesManager.COOKIES_FILE_NAME)
            val legacy = File(legacyFilesDir, CookiesManager.COOKIES_FILE_NAME)
            target.writeText(currentPayload, Charsets.UTF_8)
            legacy.writeText(stalePayload, Charsets.UTF_8)

            val resolved = CookiesManager.resolveCookiesFile(noBackupDir, legacyFilesDir)

            assertEquals(target.absolutePath, resolved.absolutePath)
            assertEquals(currentPayload, resolved.readText(Charsets.UTF_8))
            assertFalse("Stale legacy cookies.txt must be removed", legacy.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun writesCookiesAtomicallyAndClearsBothLocations() {
        val root = Files.createTempDirectory("download-any-cookies-atomic").toFile()
        try {
            val noBackupDir = File(root, "no_backup").apply { mkdirs() }
            val legacyFilesDir = File(root, "files").apply { mkdirs() }
            val target = File(noBackupDir, CookiesManager.COOKIES_FILE_NAME)
            val legacy = File(legacyFilesDir, CookiesManager.COOKIES_FILE_NAME)

            val first = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t2147483647\tSID\tfirst\n"
            val second = "# Netscape HTTP Cookie File\n.youtube.com\tTRUE\t/\tTRUE\t2147483647\tSID\tsecond\n"

            CookiesManager.writeFileAtomically(target, first)
            assertEquals(first, target.readText(Charsets.UTF_8))

            CookiesManager.writeFileAtomically(target, second)
            assertEquals(second, target.readText(Charsets.UTF_8))
            assertEquals(listOf(CookiesManager.COOKIES_FILE_NAME), noBackupDir.list()?.toList())

            legacy.writeText(first, Charsets.UTF_8)
            CookiesManager.clearCookiesFiles(noBackupDir, legacyFilesDir)
            assertFalse(target.exists())
            assertFalse(legacy.exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
