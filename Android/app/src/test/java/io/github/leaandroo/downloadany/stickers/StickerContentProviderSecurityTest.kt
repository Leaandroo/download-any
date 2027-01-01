package io.github.leaandroo.downloadany.stickers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class StickerContentProviderSecurityTest {

    @Test
    fun resolveAllowedAssetFileRejectsPackMetaJsonEvenWhenPresentOnDisk() {
        val packDir = Files.createTempDirectory("download-any-sticker-sec-meta").toFile()
        try {
            File(packDir, "pack_meta.json").writeText("""{"identifier":"download_any_pack"}""")
            File(packDir, "sticker_1.webp").writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46))

            assertNull(
                "pack_meta.json must never be exposed by the content provider",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("sticker_1.webp"),
                    requestedFileName = "pack_meta.json",
                ),
            )
            assertNull(
                "pack_meta.json must still be rejected even if erroneously present in allowlist",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("pack_meta.json"),
                    requestedFileName = "pack_meta.json",
                ),
            )
        } finally {
            packDir.deleteRecursively()
        }
    }

    @Test
    fun resolveAllowedAssetFileRejectsOrphanTempAndBackupFiles() {
        val packDir = Files.createTempDirectory("download-any-sticker-sec-orphans").toFile()
        try {
            val activeSticker = File(packDir, "sticker_1.webp").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
            val orphans = listOf(
                "orphan.webp",
                "audio.opus",
                "pack_meta.json.tmp",
                ".pack_meta.json.1234.bak",
                "backup.bak",
                "other.png",
                "secret.txt",
            )
            for (name in orphans) {
                File(packDir, name).writeBytes(byteArrayOf(9, 8, 7))
            }

            val allowed = setOf(activeSticker.name)
            for (name in orphans) {
                assertNull(
                    "Orphan/temp/non-whitelisted file '$name' must be rejected",
                    StickerPackStore.resolveAllowedAssetFile(packDir, allowed, name),
                )
            }
            assertNull(
                "Temp and backup extensions must be rejected even if present in allowlist",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("pack_meta.json.tmp", "backup.bak"),
                    requestedFileName = "pack_meta.json.tmp",
                ),
            )
            assertNull(
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("pack_meta.json.tmp", "backup.bak"),
                    requestedFileName = "backup.bak",
                ),
            )
        } finally {
            packDir.deleteRecursively()
        }
    }

    @Test
    fun resolveAllowedAssetFileRejectsPathTraversalAndMalformedNames() {
        val root = Files.createTempDirectory("download-any-sticker-sec-traversal").toFile()
        try {
            val packDir = File(root, "pack").apply { mkdirs() }
            File(root, "secret").writeText("top-secret")
            File(root, "secret.webp").writeText("top-secret-webp")
            val subDir = File(packDir, "sub").apply { mkdirs() }
            File(subDir, "file.webp").writeBytes(byteArrayOf(1, 2, 3))
            File(packDir, "sticker_1.webp").writeBytes(byteArrayOf(1, 2, 3))

            val maliciousNames = listOf(
                "../secret",
                "../secret.webp",
                "..\\secret",
                "..\\secret.webp",
                "sub/file.webp",
                "sub\\file.webp",
                "sticker_1.webp\u0000.png",
                "\u0000",
                "",
                "   ",
                ".",
                "..",
                "../pack/sticker_1.webp",
                " sticker_1.webp",
                "sticker_1.webp ",
            )

            val allowed = setOf("sticker_1.webp") + maliciousNames
            for (bad in maliciousNames) {
                assertNull(
                    "Traversal or malformed name '$bad' must be rejected",
                    StickerPackStore.resolveAllowedAssetFile(packDir, allowed, bad),
                )
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resolveAllowedAssetFileAcceptsTrayIconAndActiveStickerFiles() {
        val packDir = Files.createTempDirectory("download-any-sticker-sec-valid").toFile()
        try {
            val trayFile = File(packDir, StickerPackStore.TRAY_ICON_FILE).apply {
                writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
            }
            val stickerFile = File(packDir, "sticker_1.webp").apply {
                writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46))
            }
            val soundFile = File(packDir, "snd_1.opus").apply {
                writeBytes(byteArrayOf(0x4F, 0x67, 0x67, 0x53))
            }

            val resolvedTray = StickerPackStore.resolveAllowedAssetFile(
                packDir = packDir,
                allowedStickerFileNames = emptySet(),
                requestedFileName = StickerPackStore.TRAY_ICON_FILE,
            )
            assertNotNull(resolvedTray)
            assertEquals(trayFile.canonicalFile, resolvedTray)

            val allowed = setOf("sticker_1.webp", "snd_1.opus")
            val resolvedSticker = StickerPackStore.resolveAllowedAssetFile(
                packDir = packDir,
                allowedStickerFileNames = allowed,
                requestedFileName = "sticker_1.webp",
            )
            assertNotNull(resolvedSticker)
            assertEquals(stickerFile.canonicalFile, resolvedSticker)

            val resolvedSound = StickerPackStore.resolveAllowedAssetFile(
                packDir = packDir,
                allowedStickerFileNames = allowed,
                requestedFileName = "snd_1.opus",
            )
            assertNotNull(resolvedSound)
            assertEquals(soundFile.canonicalFile, resolvedSound)

            assertNull(
                "Missing file even if whitelisted must return null",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("missing.webp"),
                    requestedFileName = "missing.webp",
                ),
            )

            File(packDir, "dir_as_sticker.webp").mkdirs()
            assertNull(
                "Directory matching an allowed name must not be resolved as a file",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("dir_as_sticker.webp"),
                    requestedFileName = "dir_as_sticker.webp",
                ),
            )
        } finally {
            packDir.deleteRecursively()
        }
    }

    @Test
    fun resolveAllowedAssetFileRejectsSymlinksEscapingOrAliasingPackDir() {
        val root = Files.createTempDirectory("download-any-sticker-sec-symlink").toFile()
        try {
            val packDir = File(root, "pack").apply { mkdirs() }
            val outsideSecret = File(root, "outside_secret.txt").apply { writeText("secret") }
            val metaFile = File(packDir, "pack_meta.json").apply { writeText("{}") }

            val escapeLink = File(packDir, "escape.webp").toPath()
            val metaAliasLink = File(packDir, "alias.webp").toPath()
            val symlinksSupported = runCatching {
                Files.createSymbolicLink(escapeLink, outsideSecret.toPath())
                Files.createSymbolicLink(metaAliasLink, metaFile.toPath())
                true
            }.getOrDefault(false)
            assumeTrue("Filesystem does not permit symlink creation in this environment", symlinksSupported)

            assertNull(
                "Symlink pointing outside packDir must be rejected by canonicalPath check",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("escape.webp"),
                    requestedFileName = "escape.webp",
                ),
            )
            assertNull(
                "Symlink aliasing pack_meta.json inside packDir must be rejected",
                StickerPackStore.resolveAllowedAssetFile(
                    packDir = packDir,
                    allowedStickerFileNames = setOf("alias.webp"),
                    requestedFileName = "alias.webp",
                ),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun allowedStickerAssetFileNamesFiltersToActiveValidStickerAssetsOnly() {
        val pack = StickerPackState(
            stickers = listOf(
                StickerEntry(
                    id = "a1",
                    imageFileName = "st_a1.webp",
                    soundFileName = "snd_a1.opus",
                    emojis = listOf("🎬"),
                    imageSizeBytes = 100L,
                    soundSizeBytes = 50L,
                    createdAtMillis = 1L,
                ),
                StickerEntry(
                    id = "b2",
                    imageFileName = "st_b2.webp",
                    soundFileName = null,
                    emojis = listOf("😀"),
                    imageSizeBytes = 120L,
                    soundSizeBytes = 0L,
                    createdAtMillis = 2L,
                ),
                StickerEntry(
                    id = "bad",
                    imageFileName = "../pack_meta.json",
                    soundFileName = "pack_meta.json",
                    emojis = listOf("😀"),
                    imageSizeBytes = 10L,
                    soundSizeBytes = 10L,
                    createdAtMillis = 3L,
                ),
            ),
        )

        val allowed = StickerPackStore.allowedStickerAssetFileNames(pack)
        assertEquals(setOf("st_a1.webp", "snd_a1.opus", "st_b2.webp"), allowed)
    }

    @Test
    fun isReadOnlyOpenModeAcceptsOnlyStrictReadMode() {
        assertTrue(isReadOnlyOpenMode("r"))

        val rejectedModes = listOf(
            "w",
            "rw",
            "rwt",
            "wa",
            "wt",
            "R",
            " r",
            "r ",
            "",
            null,
        )
        for (mode in rejectedModes) {
            assertFalse("Mode '$mode' must be rejected", isReadOnlyOpenMode(mode))
        }
    }

    @Test
    fun mimeTypeForAssetFileNameMatchesOnlyAllowedAssetTypes() {
        assertEquals("image/png", mimeTypeForAssetFileName(StickerPackStore.TRAY_ICON_FILE))
        assertEquals("image/webp", mimeTypeForAssetFileName("sticker_1.webp"))
        assertEquals("audio/ogg", mimeTypeForAssetFileName("snd_1.opus"))

        assertNull(mimeTypeForAssetFileName("pack_meta.json"))
        assertNull(mimeTypeForAssetFileName("pack_meta.json.tmp"))
        assertNull(mimeTypeForAssetFileName("backup.bak"))
        assertNull(mimeTypeForAssetFileName("audio.m4a"))
        assertNull(mimeTypeForAssetFileName("../sticker_1.webp"))
        assertNull(mimeTypeForAssetFileName(""))
    }

    @Test
    fun resolvePackIdentifierGeneratesUniqueIdsAndMigratesLegacyFixedPackId() {
        val (migratedLegacy, legacyNeedsPersist) = StickerPackStore.resolvePackIdentifier(
            StickerPackStore.PACK_ID,
        )
        assertTrue(legacyNeedsPersist)
        assertTrue(StickerPackStore.isValidPackId(migratedLegacy))
        assertTrue(migratedLegacy != StickerPackStore.PACK_ID)

        val (migratedBlank, blankNeedsPersist) = StickerPackStore.resolvePackIdentifier("   ")
        assertTrue(blankNeedsPersist)
        assertTrue(StickerPackStore.isValidPackId(migratedBlank))

        val (migratedInvalid, invalidNeedsPersist) = StickerPackStore.resolvePackIdentifier("../bad id")
        assertTrue(invalidNeedsPersist)
        assertTrue(StickerPackStore.isValidPackId(migratedInvalid))

        val existingUnique = StickerPackStore.generateUniquePackId()
        val (preserved, preservedNeedsPersist) = StickerPackStore.resolvePackIdentifier(existingUnique)
        assertFalse(preservedNeedsPersist)
        assertEquals(existingUnique, preserved)

        val anotherUnique = StickerPackStore.generateUniquePackId()
        assertTrue(existingUnique != anotherUnique)
    }
}
