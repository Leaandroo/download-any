package io.github.leaandroo.downloadany.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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

        // SemVer 2.0.0 prerelease precedence (Low #3)
        assertTrue(isNewerVersion("0.5.3-beta.1", "0.5.3"))
        assertTrue(isNewerVersion("v0.5.3-alpha.1", "v0.5.3-alpha.2"))
        assertTrue(isNewerVersion("0.5.3-alpha.2", "0.5.3-beta.1"))
        assertTrue(isNewerVersion("0.5.3-beta.2", "0.5.3-beta.10"))
        assertTrue(isNewerVersion("1.0.0-1", "1.0.0-alpha"))
        assertTrue(isNewerVersion("1.0.0-alpha", "1.0.0-alpha.1"))
        assertFalse(isNewerVersion("0.5.3", "0.5.3-beta.1"))
        assertFalse(isNewerVersion("0.5.3-beta.1", "0.5.3-beta.1"))
        assertFalse(isNewerVersion("0.5.3-beta.1+build.1", "0.5.3-beta.1+build.2"))
        assertFalse(isNewerVersion("0.5.3-rc.1", "0.5.3-beta.9"))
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

    @Test
    fun parseDotVersion_handlesYtDlpAndMultiSegmentFormats() {
        assertEquals(listOf(2026, 3, 13), parseDotVersion("2026.03.13"))
        assertEquals(listOf(2026, 3, 13, 1), parseDotVersion("2026.03.13.1"))
        assertEquals(listOf(2026, 2, 4), parseDotVersion("v2026.02.04"))
        assertEquals(listOf(2026, 3, 13), parseDotVersion("2026.03.13-nightly"))
        assertNull(parseDotVersion(""))
        assertNull(parseDotVersion("2026"))
        assertNull(parseDotVersion("2026.xx.13"))
    }

    @Test
    fun isNewerYtDlpVersion_comparesProperly() {
        assertTrue(isNewerYtDlpVersion("2026.02.04", "2026.03.13"))
        assertTrue(isNewerYtDlpVersion("2025.12.08", "2026.01.01"))
        assertTrue(isNewerYtDlpVersion("2026.03.13", "2026.03.13.1"))
        assertTrue(isNewerYtDlpVersion("2026.03.13", "2026.03.14"))

        assertFalse(isNewerYtDlpVersion("2026.03.13", "2026.03.13"))
        assertFalse(isNewerYtDlpVersion("2026.03.13", "2026.3.13"))
        assertFalse(isNewerYtDlpVersion("2026.03.14", "2026.03.13"))
        assertFalse(isNewerYtDlpVersion("2026.03.13.1", "2026.03.13"))
        assertFalse(isNewerYtDlpVersion("", "2026.03.13"))
        assertFalse(isNewerYtDlpVersion("2026.03.13", "invalid"))
    }

    @Test
    fun requireHttpsUrl_acceptsHttpsAndRejectsInvalidSchemes() {
        val valid = requireHttpsUrl("https://github.com/Leaandroo/download-any/releases/latest")
        assertEquals("https", valid.protocol)
        assertEquals("github.com", valid.host)

        val invalidUrls = listOf(
            "http://github.com/Leaandroo/download-any",
            "file:///etc/passwd",
            "ftp://example.com/app.apk",
            "",
            "   ",
            " https://github.com/foo",
            "not a url",
            "https://user:pass@github.com/foo",
        )
        for (bad in invalidUrls) {
            assertTrue("Expected failure for '$bad'", runCatching { requireHttpsUrl(bad) }.isFailure)
        }

        assertEquals(
            "https://github.com/Leaandroo/download-any/releases/tag/v1.0.0",
            sanitizeGitHubReleaseUrl("https://github.com/Leaandroo/download-any/releases/tag/v1.0.0"),
        )
        assertEquals(
            "https://github.com/Leaandroo/download-any/releases/latest",
            sanitizeGitHubReleaseUrl("http://github.com/Leaandroo/download-any"),
        )
        assertEquals(
            "https://github.com/Leaandroo/download-any/releases/latest",
            sanitizeGitHubReleaseUrl("https://evil.example/releases"),
        )
        assertEquals(
            "https://github.com/Leaandroo/download-any/releases/latest",
            sanitizeGitHubReleaseUrl("https://github.com/attacker/repo/releases"),
        )
        assertEquals(
            "https://github.com/Leaandroo/download-any/releases/latest",
            sanitizeGitHubReleaseUrl(null),
        )
    }

    @Test
    fun validateGitHubReleaseUrl_acceptsTrustedReleaseUrls() {
        val validUrls = listOf(
            "https://github.com/Leaandroo/download-any/releases",
            "https://github.com/Leaandroo/download-any/releases/",
            "https://github.com/Leaandroo/download-any/releases/latest",
            "https://github.com/Leaandroo/download-any/releases/tag/v0.6.0",
            "HTTPS://GITHUB.COM/leaandroo/Download-Any/releases/tag/v1.2.3",
            "https://github.com:443/Leaandroo/download-any/releases/latest",
        )

        for (url in validUrls) {
            val result = AppUpdater.validateGitHubReleaseUrl(url)
            assertTrue("Expected valid release URL: $url", result.isSuccess)
            assertEquals(url, result.getOrNull())
            assertTrue("Expected trusted release URL: $url", isTrustedGitHubReleaseUrl(url))
            assertEquals(url, sanitizeGitHubReleaseUrl(url))
        }
    }

    @Test
    fun validateGitHubReleaseUrl_rejectsUntrustedSchemesHostsPathsAndInjections() {
        val rejectedUrls = listOf(
            // Forbidden schemes
            "http://github.com/Leaandroo/download-any/releases/latest",
            "file:///etc/passwd",
            "javascript:alert(1)",
            "cmd:/c calc",
            "ftp://github.com/Leaandroo/download-any/releases/latest",
            // Deceptive hosts
            "https://github.com.evil.com/Leaandroo/download-any/releases/latest",
            "https://evil-github.com/Leaandroo/download-any/releases/latest",
            "https://sub.github.com/Leaandroo/download-any/releases/latest",
            "https://github.com./Leaandroo/download-any/releases/latest",
            // Embedded userinfo / @
            "https://github.com@evil.com/Leaandroo/download-any/releases/latest",
            "https://user:pass@github.com/Leaandroo/download-any/releases/latest",
            "https://@github.com/Leaandroo/download-any/releases/latest",
            // Non-standard ports
            "https://github.com:8443/Leaandroo/download-any/releases/latest",
            "https://github.com:80/Leaandroo/download-any/releases/latest",
            "https://github.com:/Leaandroo/download-any/releases/latest",
            // Wrong GitHub repository or non-releases path / traversal
            "https://github.com/attacker/repo/releases",
            "https://github.com/attacker/download-any/releases/latest",
            "https://github.com/Leaandroo/other-repo/releases/latest",
            "https://github.com/Leaandroo/download-any",
            "https://github.com/Leaandroo/download-any/issues",
            "https://github.com/Leaandroo/download-any/releases-fake",
            "https://github.com/Leaandroo/download-any/releases/../../attacker/repo/releases",
            "https://github.com/Leaandroo/download-any/releases/%2e%2e/%2e%2e/attacker/repo/releases",
            "https://github.com/Leaandroo/download-any/releases/%2f..%2fattacker",
            // Backslashes, whitespace, and control chars
            "https://github.com\\Leaandroo\\download-any\\releases",
            "https://github.com\\@evil.com/Leaandroo/download-any/releases",
            "https://github.com/Leaandroo/download-any/releases/latest\n",
            "https://github.com/Leaandroo/download-any/releases/latest\r\n",
            "https://github.com/Leaandroo/download-any/releases/tag/v1\u0000",
            "https://github.com/Leaandroo/download-any/releases/tag/v1 2",
            " https://github.com/Leaandroo/download-any/releases/latest",
            "",
            "   ",
        )

        for (bad in rejectedUrls) {
            assertTrue(
                "Expected rejection for '$bad'",
                AppUpdater.validateGitHubReleaseUrl(bad).isFailure,
            )
            assertFalse(
                "Expected untrusted for '$bad'",
                isTrustedGitHubReleaseUrl(bad),
            )
            assertEquals(
                "https://github.com/Leaandroo/download-any/releases/latest",
                sanitizeGitHubReleaseUrl(bad),
            )
        }
        assertTrue(AppUpdater.validateGitHubReleaseUrl(null).isFailure)
        assertFalse(isTrustedGitHubReleaseUrl(null))
    }

    @Test
    fun validateInstallableApkFile_requiresExistingRegularFile() {
        assertTrue(AppUpdater.validateInstallableApkFile(null).isFailure)
        assertTrue(AppUpdater.validateInstallableApkFile("").isFailure)
        assertTrue(AppUpdater.validateInstallableApkFile("   ").isFailure)

        val tempDir = Files.createTempDirectory("download-any-apk-test").toFile()
        try {
            // Directory must be rejected
            assertTrue(AppUpdater.validateInstallableApkFile(tempDir.absolutePath).isFailure)

            // Non-existent file must be rejected (e.g., cache purged by Android)
            val missingApk = File(tempDir, "missing-update.apk")
            assertTrue(AppUpdater.validateInstallableApkFile(missingApk.absolutePath).isFailure)

            // Existing regular file must pass
            val existingApk = File(tempDir, "download-any-v0.6.0.apk")
            existingApk.writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
            val result = AppUpdater.validateInstallableApkFile(existingApk.absolutePath)
            assertTrue(result.isSuccess)
            assertEquals(existingApk.absolutePath, result.getOrNull()?.absolutePath)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun verifySha256FailClosed_enforcesPresenceAndMatch() {
        val validHash = "0123456789abcdef".repeat(4)
        val otherHash = "fedcba9876543210".repeat(4)
        val sums = """
            $validHash  download-any-android.apk
            $otherHash  download-any-linux-x86_64
        """.trimIndent()

        // Missing or blank sums -> fail closed
        assertTrue(verifySha256FailClosed(null, "download-any-android.apk", validHash).isFailure)
        assertTrue(verifySha256FailClosed("   ", "download-any-android.apk", validHash).isFailure)

        // Missing asset entry -> fail closed
        assertTrue(verifySha256FailClosed(sums, "missing.apk", validHash).isFailure)

        // Hash mismatch -> fail closed
        assertTrue(verifySha256FailClosed(sums, "download-any-android.apk", otherHash).isFailure)

        // Malformed actual hash -> fail closed
        assertTrue(verifySha256FailClosed(sums, "download-any-android.apk", "not-hex").isFailure)
        assertTrue(verifySha256FailClosed(sums, "download-any-android.apk", "").isFailure)

        // Matching hash (case-insensitive) -> succeeds with normalized lowercase hash
        val okLower = verifySha256FailClosed(sums, "download-any-android.apk", validHash)
        assertTrue(okLower.isSuccess)
        assertEquals(validHash, okLower.getOrNull())

        val okUpper = verifySha256FailClosed(sums, "download-any-android.apk", validHash.uppercase())
        assertTrue(okUpper.isSuccess)
        assertEquals(validHash, okUpper.getOrNull())
    }

    @Test
    fun verifyApkSigningIdentity_enforcesPackageAndSignerRules() {
        val pkg = "io.github.leaandroo.downloadany"
        val certA = "a".repeat(64)
        val certB = "b".repeat(64)
        val certC = "c".repeat(64)

        val installedSingle = ApkSigningIdentity(
            packageName = pkg,
            currentSignerDigests = setOf(certA),
        )

        // Matching single signer (case-insensitive)
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedSingle,
                archive = ApkSigningIdentity(
                    packageName = pkg,
                    currentSignerDigests = setOf(certA.uppercase()),
                ),
            ).isSuccess,
        )

        // Mismatched single signer
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedSingle,
                archive = ApkSigningIdentity(
                    packageName = pkg,
                    currentSignerDigests = setOf(certB),
                ),
            ).isFailure,
        )

        // Wrong or null package name
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedSingle,
                archive = ApkSigningIdentity(
                    packageName = "com.evil.impostor",
                    currentSignerDigests = setOf(certA),
                ),
            ).isFailure,
        )
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedSingle,
                archive = ApkSigningIdentity(
                    packageName = null,
                    currentSignerDigests = setOf(certA),
                ),
            ).isFailure,
        )
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = "   ",
                installed = installedSingle,
                archive = installedSingle,
            ).isFailure,
        )

        // Empty installed or archive signers
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = ApkSigningIdentity(pkg, emptySet()),
                archive = installedSingle,
            ).isFailure,
        )
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedSingle,
                archive = ApkSigningIdentity(pkg, emptySet()),
            ).isFailure,
        )

        // Valid Android v3 key-rotation lineage (archive signed with certB, history includes certA)
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedSingle,
                archive = ApkSigningIdentity(
                    packageName = pkg,
                    currentSignerDigests = setOf(certB),
                    historySignerDigests = setOf(certA.uppercase(), certB),
                    hasMultipleSigners = false,
                ),
            ).isSuccess,
        )

        // Multi-signer exact match succeeds
        val installedMulti = ApkSigningIdentity(
            packageName = pkg,
            currentSignerDigests = setOf(certA, certB),
            hasMultipleSigners = true,
        )
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedMulti,
                archive = ApkSigningIdentity(
                    packageName = pkg,
                    currentSignerDigests = setOf(certB.uppercase(), certA),
                    hasMultipleSigners = true,
                ),
            ).isSuccess,
        )

        // Multi-signer partial match fails
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedMulti,
                archive = ApkSigningIdentity(
                    packageName = pkg,
                    currentSignerDigests = setOf(certA, certC),
                    hasMultipleSigners = true,
                ),
            ).isFailure,
        )
        assertTrue(
            verifyApkSigningIdentity(
                expectedPackageName = pkg,
                installed = installedMulti,
                archive = ApkSigningIdentity(
                    packageName = pkg,
                    currentSignerDigests = setOf(certA),
                    historySignerDigests = setOf(certA, certB),
                    hasMultipleSigners = false,
                ),
            ).isFailure,
        )
    }
}
