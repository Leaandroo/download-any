package io.github.leaandroo.downloadany.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class HealthDiagnosticsTest {

    @Test
    fun classifyStorageBytesEnforcesThresholdsAndWritePermission() {
        assertEquals(
            DiagnosticSeverity.ERROR,
            HealthDiagnostics.classifyStorageBytes(writable = false, freeBytes = 10L * 1024 * 1024 * 1024).first,
        )
        assertEquals(
            DiagnosticSeverity.ERROR,
            HealthDiagnostics.classifyStorageBytes(writable = true, freeBytes = 10L * 1024 * 1024).first,
        )
        assertEquals(
            DiagnosticSeverity.WARNING,
            HealthDiagnostics.classifyStorageBytes(writable = true, freeBytes = 120L * 1024 * 1024).first,
        )
        val (sev, msg) = HealthDiagnostics.classifyStorageBytes(
            writable = true,
            freeBytes = 4L * 1024 * 1024 * 1024,
        )
        assertEquals(DiagnosticSeverity.OK, sev)
        assertTrue(msg.contains("4.0 GB"))
    }

    @Test
    fun inspectNetscapeCookiesFileCountsDomainsWithoutLeakingValues() {
        val dir = Files.createTempDirectory("download-any-diag-cookies").toFile()
        try {
            val file = File(dir, "cookies.txt")
            file.writeText(
                """
                # Netscape HTTP Cookie File
                .youtube.com	TRUE	/	TRUE	2147483647	SID	SECRET_YT_SID_VALUE
                .accounts.google.com	TRUE	/	TRUE	2147483647	HSID	SECRET_GOOGLE_TOKEN
                .x.com	TRUE	/	TRUE	2147483647	auth_token	SECRET_X_TOKEN
                """.trimIndent(),
            )

            val (count, domains) = HealthDiagnostics.inspectNetscapeCookiesFile(file)
            assertEquals(3, count)
            assertEquals(listOf("google.com", "x.com", "youtube.com"), domains)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun redactSensitiveAndPersonalTextFiltersSecretsQueryParamsAndUserPaths() {
        val raw = """
            Authorization: Bearer super_secret_jwt_123
            Cookie: sessionid=PRIVATE_COOKIE_VALUE
            URL: https://user:pass@example.com/watch?token=MY_TOKEN&sig=XYZ
            Win: C:\Users\Leandro\Downloads\clip.mp4
            Mac: /Users/alice/Downloads/clip.mp4
            Linux: /home/bob/Videos/clip.mp4
            Android: /storage/emulated/0/Download/clip.mp4
        """.trimIndent()

        val redacted = HealthDiagnostics.redactSensitiveAndPersonalText(raw)
        assertFalse(redacted.contains("super_secret_jwt_123"))
        assertFalse(redacted.contains("PRIVATE_COOKIE_VALUE"))
        assertFalse(redacted.contains("user:pass"))
        assertFalse(redacted.contains("MY_TOKEN"))
        assertFalse(redacted.contains("Leandro"))
        assertFalse(redacted.contains("alice"))
        assertFalse(redacted.contains("bob"))
        assertFalse(redacted.contains("/storage/emulated/0"))
        assertTrue(redacted.contains("<USER_DIR>"))
        assertTrue(redacted.contains("<USER_STORAGE>"))
    }

    @Test
    fun formatRedactedReportOutputsStructuredSafeSummary() {
        val report = DiagnosticReport(
            appVersion = "0.5.3",
            osInfo = "Android 15 (API 35) · arm64-v8a",
            checks = listOf(
                DiagnosticCheck(
                    id = "ytdlp",
                    title = "yt-dlp y Python",
                    severity = DiagnosticSeverity.OK,
                    summary = "yt-dlp v2025.01.01 · Python listo",
                ),
                DiagnosticCheck(
                    id = "storage",
                    title = "Carpeta y almacenamiento",
                    severity = DiagnosticSeverity.WARNING,
                    summary = "Carpeta escribible · espacio bajo (180 MB libres).",
                    detail = "/storage/emulated/0/Download/Download-Any",
                ),
            ),
        )

        val logs = listOf(
            "ERROR: https://api.site.com/dl?access_token=TOP_SECRET",
            "Cookie: auth_token=DO_NOT_LEAK",
        )

        val text = HealthDiagnostics.formatRedactedReport(report, logs)
        assertTrue(text.contains("Download Any · Reporte de diagnóstico (v0.5.3)"))
        assertTrue(text.contains("[OK] yt-dlp y Python"))
        assertTrue(text.contains("[WARN] Carpeta y almacenamiento"))
        assertTrue(text.contains("<USER_STORAGE>/Download/Download-Any"))
        assertFalse(text.contains("TOP_SECRET"))
        assertFalse(text.contains("DO_NOT_LEAK"))
    }
}
