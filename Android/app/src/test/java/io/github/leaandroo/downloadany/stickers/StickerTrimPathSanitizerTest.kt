package io.github.leaandroo.downloadany.stickers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StickerTrimPathSanitizerTest {

    @Test
    fun sanitizeTrimOutputStemPreservesNormalUnicodeAndSpaces() {
        assertEquals(
            "Mi video de vacaciones 2026 (ñandú 🎬)",
            StickerConverter.sanitizeTrimOutputStem("Mi video de vacaciones 2026 (ñandú 🎬).mp4"),
        )
        assertEquals(
            "clip_simple",
            StickerConverter.sanitizeTrimOutputStem("clip_simple"),
        )
        assertEquals(
            "archive.tar",
            StickerConverter.sanitizeTrimOutputStem("archive.tar.gz"),
        )
    }

    @Test
    fun sanitizeTrimOutputStemStripsUnixAndWindowsTraversalPaths() {
        val unixResult = StickerConverter.sanitizeTrimOutputStem("../../etc/passwd.mp4")
        assertEquals("passwd", unixResult)
        assertFalse(unixResult.contains('/'))
        assertFalse(unixResult.contains(".."))

        val windowsResult = StickerConverter.sanitizeTrimOutputStem("..\\..\\windows\\system32\\evil.mp4")
        assertEquals("evil", windowsResult)
        assertFalse(windowsResult.contains('\\'))
        assertFalse(windowsResult.contains(".."))

        val mixedResult = StickerConverter.sanitizeTrimOutputStem("foo/bar/baz..qux.mkv")
        assertEquals("baz.qux", mixedResult)
        assertFalse(mixedResult.contains('/'))
        assertFalse(mixedResult.contains('\\'))
        assertFalse(mixedResult.contains(".."))
    }

    @Test
    fun sanitizeTrimOutputStemHandlesNullEmptyAndDotsOnly() {
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem(null))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem(""))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem("   "))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem("."))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem(".."))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem("..."))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem(".mp4"))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem("..mp4"))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem("../../"))
        assertEquals("clip", StickerConverter.sanitizeTrimOutputStem("..", fallback = "clip"))
    }

    @Test
    fun sanitizeTrimOutputStemRemovesNulControlAndForbiddenChars() {
        val nulAndNewlines = StickerConverter.sanitizeTrimOutputStem("clip\u0000name\r\nline2.mp4")
        assertEquals("clipnameline2", nulAndNewlines)
        assertFalse(nulAndNewlines.contains('\u0000'))
        assertFalse(nulAndNewlines.contains('\r'))
        assertFalse(nulAndNewlines.contains('\n'))

        assertEquals("video", StickerConverter.sanitizeTrimOutputStem("\u0000\r\n\t"))
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem(".\u0000."))

        val forbidden = StickerConverter.sanitizeTrimOutputStem("clip:1*2?3\"4<5>6|7.mp4")
        assertEquals("clip1234567", forbidden)
        assertEquals("video", StickerConverter.sanitizeTrimOutputStem(":*?\"<>|.mp4"))

        assertEquals("clean_name", StickerConverter.sanitizeTrimOutputStem("  ...clean_name...  .mp4"))
    }

    @Test
    fun sanitizeTrimOutputStemCapsVeryLongNamesSafely() {
        val longName = "a".repeat(250) + ".mp4"
        val sanitized = StickerConverter.sanitizeTrimOutputStem(longName)
        assertEquals(120, sanitized.length)
        assertEquals("a".repeat(120), sanitized)

        // Ensure truncation does not leave a dangling UTF-16 high surrogate at the boundary.
        val emojiBoundaryName = "a".repeat(119) + "🎬" + "b".repeat(100) + ".mp4"
        val sanitizedEmoji = StickerConverter.sanitizeTrimOutputStem(emojiBoundaryName)
        assertEquals(119, sanitizedEmoji.length)
        assertFalse(Character.isHighSurrogate(sanitizedEmoji.last()))
    }

    @Test
    fun sanitizeExtensionAcceptsValidAndRejectsInvalidExtensions() {
        assertEquals("mp4", StickerConverter.sanitizeExtension("mp4"))
        assertEquals("mp4", StickerConverter.sanitizeExtension(".MP4"))
        assertEquals("mkv", StickerConverter.sanitizeExtension("mkv"))
        assertEquals("gif", StickerConverter.sanitizeExtension(" .GiF "))
        assertEquals("m4v", StickerConverter.sanitizeExtension("m4v"))

        assertEquals("mp4", StickerConverter.sanitizeExtension("../sh"))
        assertEquals("mp4", StickerConverter.sanitizeExtension("mp4/evil"))
        assertEquals("mp4", StickerConverter.sanitizeExtension("mp4\\evil"))
        assertEquals("mp4", StickerConverter.sanitizeExtension(""))
        assertEquals("mp4", StickerConverter.sanitizeExtension("   "))
        assertEquals("mp4", StickerConverter.sanitizeExtension(null))
        assertEquals("mp4", StickerConverter.sanitizeExtension("..mp4"))
        assertEquals("mp4", StickerConverter.sanitizeExtension("mp4\u0000"))
        assertEquals("mp4", StickerConverter.sanitizeExtension("abcdefghi"))
        assertEquals("gif", StickerConverter.sanitizeExtension("../sh", fallback = "gif"))
    }

    @Test
    fun resolveSafeWorkFileAcceptsNormalFileInsideWorkDir() {
        val workDir = Files.createTempDirectory("download-any-trim-safe-ok").toFile()
        try {
            val resolved = StickerConverter.resolveSafeWorkFile(workDir, "mi_video_recorte.mp4")
            val expected = File(workDir.canonicalFile, "mi_video_recorte.mp4")
            assertEquals(expected.canonicalFile, resolved)
            assertEquals(workDir.canonicalFile, resolved.parentFile?.canonicalFile)
            assertTrue(resolved.canonicalPath.startsWith(workDir.canonicalPath + File.separator))
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun resolveSafeWorkFileRejectsTraversalSubdirsAndNulBytes() {
        val workDir = Files.createTempDirectory("download-any-trim-safe-bad").toFile()
        try {
            val rejectedNames = listOf(
                "",
                "   ",
                ".",
                "..",
                "../escape.mp4",
                "..\\escape.mp4",
                "sub/file.mp4",
                "sub\\file.mp4",
                "evil\u0000.mp4",
                "\u0000",
                "evil\nname.mp4",
            )
            for (badName in rejectedNames) {
                try {
                    StickerConverter.resolveSafeWorkFile(workDir, badName)
                    fail("Expected IllegalArgumentException for unsafe file name '$badName'")
                } catch (_: IllegalArgumentException) {
                    // Expected
                }
            }
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun resolveSafeWorkFileRejectsSymlinkPointingOutsideWorkDir() {
        val root = Files.createTempDirectory("download-any-trim-safe-symlink").toFile()
        try {
            val workDir = File(root, "work").apply { mkdirs() }
            val outsideTarget = File(root, "outside_secret.mp4").apply { writeText("secret") }
            val escapeLink = File(workDir, "escape.mp4").toPath()

            val symlinksSupported = runCatching {
                Files.createSymbolicLink(escapeLink, outsideTarget.toPath())
                true
            }.getOrDefault(false)
            assumeTrue("Filesystem does not permit symlink creation in this environment", symlinksSupported)

            try {
                StickerConverter.resolveSafeWorkFile(workDir, "escape.mp4")
                fail("Expected IllegalArgumentException for symlink pointing outside workDir")
            } catch (_: IllegalArgumentException) {
                // Expected
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolveTrimmedOutputFileNameHardensMaliciousDefaultsAndExtensions() {
        assertEquals(
            "passwd_recorte.mp4",
            StickerConverter.resolveTrimmedOutputFileName(
                customOutputName = null,
                defaultStem = "../../etc/passwd",
                outExt = "../sh",
            ),
        )
        assertEquals(
            "passwd_recorte.mp4",
            StickerConverter.resolveTrimmedOutputFileName(
                customOutputName = "../evil",
                defaultStem = "../../etc/passwd",
                outExt = "mp4/evil",
            ),
        )
        assertEquals(
            "evilname.mp4",
            StickerConverter.resolveTrimmedOutputFileName(
                customOutputName = "evil\n:name",
                defaultStem = "clip",
                outExt = "mp4",
            ),
        )
    }
}
