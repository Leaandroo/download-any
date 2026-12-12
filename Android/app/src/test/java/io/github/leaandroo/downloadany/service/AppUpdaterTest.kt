package io.github.leaandroo.downloadany.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun parseSemver_validFormats() {
        assertEquals(Triple(0, 2, 0), parseSemver("0.2.0"))
        assertEquals(Triple(0, 2, 0), parseSemver("v0.2.0"))
        assertEquals(Triple(1, 3, 4), parseSemver("V1.3.4"))
        assertEquals(Triple(0, 2, 0), parseSemver("0.2"))
        assertEquals(Triple(2, 5, 0), parseSemver("v2.5"))
        assertEquals(Triple(1, 0, 0), parseSemver("v1.0.0-beta.1"))
        assertEquals(Triple(1, 2, 3), parseSemver("1.2.3+build.42"))
        assertEquals(Triple(1, 2, 3), parseSemver("  v1.2.3-rc1+meta  "))
    }

    @Test
    fun parseSemver_invalidFormats() {
        assertNull(parseSemver(""))
        assertNull(parseSemver("   "))
        assertNull(parseSemver("v"))
        assertNull(parseSemver("1"))
        assertNull(parseSemver("1.2.3.4"))
        assertNull(parseSemver("v1.a.0"))
        assertNull(parseSemver("-1.0.0"))
    }

    @Test
    fun isNewerVersion_comparesProperly() {
        assertTrue(isNewerVersion("0.2.0", "v0.2.1"))
        assertTrue(isNewerVersion("0.2.0", "0.3.0"))
        assertTrue(isNewerVersion("0.2", "v1.0.0"))
        assertTrue(isNewerVersion("0.2.0", "v0.3"))

        assertFalse(isNewerVersion("0.2.0", "v0.2.0"))
        assertFalse(isNewerVersion("0.2.0", "0.2"))
        assertFalse(isNewerVersion("0.2.1", "v0.2.0"))
        assertFalse(isNewerVersion("1.0.0", "v0.9.9"))
        assertFalse(isNewerVersion("invalid", "v1.0.0"))
        assertFalse(isNewerVersion("0.2.0", "invalid"))
    }

    @Test
    fun parseSha256ForAsset_findsMatchingAsset() {
        val hashA = "a".repeat(64)
        val hashB = "0123456789abcdef".repeat(4)
        val sums = """
            # SHA256 checksums
            $hashA  download-any-linux-x86_64
            ${hashB.uppercase()} *./dist/download-any-android.apk
        """.trimIndent()

        assertEquals(hashA, parseSha256ForAsset(sums, "download-any-linux-x86_64"))
        assertEquals(hashB, parseSha256ForAsset(sums, "download-any-android.apk"))
        assertNull(parseSha256ForAsset(sums, "nonexistent.apk"))
        assertNull(parseSha256ForAsset(sums, ""))
    }

    @Test
    fun parseSha256ForAsset_ignoresInvalidHashes() {
        val sums = """
            notavalidhash  download-any-android.apk
            ${"z".repeat(64)}  download-any-android.apk
        """.trimIndent()

        assertNull(parseSha256ForAsset(sums, "download-any-android.apk"))
    }
}
