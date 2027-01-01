package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class DownloadHistoryStoreTest {

    @Test
    fun formatFileSizeFormatsBytesKbMbAndGb() {
        assertEquals("0 B", DownloadHistoryStore.formatFileSize(-10L))
        assertEquals("0 B", DownloadHistoryStore.formatFileSize(0L))
        assertEquals("842 B", DownloadHistoryStore.formatFileSize(842L))
        assertEquals("12.4 KB", DownloadHistoryStore.formatFileSize((12.4 * 1024).toLong()))
        assertEquals("14.2 MB", DownloadHistoryStore.formatFileSize((14.2 * 1024 * 1024).toLong()))
        assertEquals(
            "1.35 GB",
            DownloadHistoryStore.formatFileSize((1.35 * 1024 * 1024 * 1024).toLong()),
        )
    }

    @Test
    fun sanitizeNewFileNamePreservesOriginalExtensionWhenOmitted() {
        val result = DownloadHistoryStore.sanitizeNewFileName(
            rawInput = "  Mi video nuevo  ",
            currentFileName = "video_original.mp4",
        )
        assertTrue(result.isSuccess)
        assertEquals("Mi video nuevo.mp4", result.getOrNull())
    }

    @Test
    fun sanitizeNewFileNameKeepsExplicitExtension() {
        val result = DownloadHistoryStore.sanitizeNewFileName(
            rawInput = "audio_final.mp3",
            currentFileName = "audio_original.m4a",
        )
        assertTrue(result.isSuccess)
        assertEquals("audio_final.mp3", result.getOrNull())
    }

    @Test
    fun sanitizeNewFileNameHandlesFilesWithoutOriginalExtension() {
        val result = DownloadHistoryStore.sanitizeNewFileName(
            rawInput = "archivo_renombrado",
            currentFileName = "archivo_sin_ext",
        )
        assertTrue(result.isSuccess)
        assertEquals("archivo_renombrado", result.getOrNull())
    }

    @Test
    fun sanitizeNewFileNameRejectsEmptyAndUnsafeNames() {
        assertTrue(DownloadHistoryStore.sanitizeNewFileName("", "video.mp4").isFailure)
        assertTrue(DownloadHistoryStore.sanitizeNewFileName("   ", "video.mp4").isFailure)
        assertTrue(DownloadHistoryStore.sanitizeNewFileName("a/b", "video.mp4").isFailure)
        assertTrue(DownloadHistoryStore.sanitizeNewFileName("a\\b", "video.mp4").isFailure)
        assertTrue(DownloadHistoryStore.sanitizeNewFileName("../secret", "video.mp4").isFailure)
        assertTrue(DownloadHistoryStore.sanitizeNewFileName("foo..bar", "video.mp4").isFailure)
        assertTrue(DownloadHistoryStore.sanitizeNewFileName(".", "video.mp4").isFailure)
    }

    @Test
    fun tempDownloadArtifactDetectionMatchesPartYtdlAndTemp() {
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("clip.mp4.part"))
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("clip.YTDL"))
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("clip.temp"))
        assertTrue(!DownloadHistoryStore.isTempDownloadArtifact("clip.mp4"))
        assertTrue(!DownloadHistoryStore.isTempDownloadArtifact("clip.gif"))
    }

    @Test
    fun filterExpiredItemsRespectsZeroMaxAgeAndTimestamps() {
        val now = 20_000_000_000L
        val oldItem = DownloadHistoryItem(
            id = "1",
            uriString = "content://downloads/1",
            fileName = "old.mp4",
            sizeBytes = 500L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - 100_000_000L,
        )
        val unknownTs = DownloadHistoryItem(
            id = "2",
            uriString = "content://downloads/2",
            fileName = "unknown.mp4",
            sizeBytes = 500L,
            mimeType = "video/mp4",
            downloadedAtMillis = 0L,
        )
        val freshItem = DownloadHistoryItem(
            id = "3",
            uriString = "content://downloads/3",
            fileName = "fresh.mp4",
            sizeBytes = 500L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - 1_000L,
        )

        assertTrue(
            DownloadHistoryStore.filterExpiredItems(
                items = listOf(oldItem, unknownTs, freshItem),
                maxAgeMillis = 0L,
                nowMillis = now,
            ).isEmpty(),
        )

        assertEquals(
            listOf(oldItem),
            DownloadHistoryStore.filterExpiredItems(
                items = listOf(oldItem, unknownTs, freshItem),
                maxAgeMillis = 86_400_000L,
                nowMillis = now,
            ),
        )
    }

    @Test
    fun canonicalManagedKeyMatchesMediaStoreAcrossTablesAndNormalizesFileAndSafUris() {
        val downloadsUri = "content://media/external/downloads/123"
        val videoUri = "content://media/external/video/media/123"
        val audioUriWithQuery = "content://media/external/audio/media/123?includePending=1"
        val differentIdUri = "content://media/external/video/media/456"

        assertEquals("media:123", DownloadHistoryStore.canonicalManagedKey(downloadsUri))
        assertEquals(
            DownloadHistoryStore.canonicalManagedKey(downloadsUri),
            DownloadHistoryStore.canonicalManagedKey(videoUri),
        )
        assertEquals(
            DownloadHistoryStore.canonicalManagedKey(downloadsUri),
            DownloadHistoryStore.canonicalManagedKey(audioUriWithQuery),
        )
        assertNotEquals(
            DownloadHistoryStore.canonicalManagedKey(downloadsUri),
            DownloadHistoryStore.canonicalManagedKey(differentIdUri),
        )

        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2Fclip.mp4"
        assertEquals("uri:$safUri", DownloadHistoryStore.canonicalManagedKey(safUri))

        val tempDir = Files.createTempDirectory("download-any-key-test").toFile()
        try {
            val file = File(tempDir, "my clip.mp4")
            file.writeBytes(byteArrayOf(1, 2, 3))
            val uriFromJava = file.toURI().toString()
            val expectedKey = "file:${file.canonicalPath}"
            assertEquals(expectedKey, DownloadHistoryStore.canonicalManagedKey(uriFromJava))
        } finally {
            tempDir.deleteRecursively()
        }

        assertNull(DownloadHistoryStore.canonicalManagedKey("   "))
    }

    @Test
    fun manifestPersistsAtomicallyHandlesRenameRemoveAndFailsClosedOnMissingOrCorrupt() {
        val tempDir = Files.createTempDirectory("download-any-manifest-test").toFile()
        try {
            val manifestFile = File(tempDir, "managed_downloads.json")

            // 1. Missing manifest fails closed (empty set).
            assertTrue(DownloadHistoryStore.loadManagedKeysFromFile(manifestFile).isEmpty())

            // 2. Register downloads (MediaStore + SAF) and reload from disk.
            val mediaUri = "content://media/external/downloads/77"
            val safUri = "content://com.example.docs/document/clip1"
            val safRenamedUri = "content://com.example.docs/document/clip1_renamed"
            val unmanagedSafUri = "content://com.example.docs/document/personal_photo"
            val unmanagedRenamedUri = "content://com.example.docs/document/personal_photo_2"

            DownloadHistoryStore.registerManagedDownloadsInFile(
                manifestFile = manifestFile,
                uriStrings = listOf(mediaUri, safUri),
                nowMillis = 1_700_000_000_000L,
            )
            assertTrue(manifestFile.isFile)
            assertEquals(
                setOf("media:77", "uri:$safUri"),
                DownloadHistoryStore.loadManagedKeysFromFile(manifestFile),
            )

            // 3. Renaming a tracked SAF item updates its key; renaming an untracked item does NOT add it.
            DownloadHistoryStore.renameManagedDownloadInFile(manifestFile, safUri, safRenamedUri)
            DownloadHistoryStore.renameManagedDownloadInFile(manifestFile, unmanagedSafUri, unmanagedRenamedUri)
            assertEquals(
                setOf("media:77", "uri:$safRenamedUri"),
                DownloadHistoryStore.loadManagedKeysFromFile(manifestFile),
            )

            // 4. Removing a tracked item clears it while preserving other entries.
            DownloadHistoryStore.removeManagedDownloadInFile(manifestFile, safRenamedUri)
            assertEquals(
                setOf("media:77"),
                DownloadHistoryStore.loadManagedKeysFromFile(manifestFile),
            )

            // 5. Corrupt manifest fails closed (empty set).
            manifestFile.writeText("{corrupt json", Charsets.UTF_8)
            assertTrue(DownloadHistoryStore.loadManagedKeysFromFile(manifestFile).isEmpty())

            // 6. Wrong schema version also fails closed.
            manifestFile.writeText("""{"version":99,"entries":[]}""", Charsets.UTF_8)
            assertTrue(DownloadHistoryStore.loadManagedKeysFromFile(manifestFile).isEmpty())

            // 7. New registration recovers cleanly from corrupt manifest without tracking old files.
            DownloadHistoryStore.registerManagedDownloadInFile(
                manifestFile = manifestFile,
                uriString = "content://media/external/downloads/999",
                nowMillis = 1_700_000_500_000L,
            )
            assertEquals(
                setOf("media:999"),
                DownloadHistoryStore.loadManagedKeysFromFile(manifestFile),
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun filterExpiredManagedItemsSkipsUnmanagedPersonalFilesAndMatchesCrossTableMediaStore() {
        val now = 20_000_000_000L
        val maxAge = 86_400_000L

        val oldManagedMediaStore = DownloadHistoryItem(
            id = "1",
            // Scanned from MediaStore.Video.Media, while originally registered under MediaStore.Downloads
            uriString = "content://media/external/video/media/123",
            fileName = "app_download.mp4",
            sizeBytes = 1024L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - (maxAge * 2),
        )
        val freshManagedSaf = DownloadHistoryItem(
            id = "2",
            uriString = "content://com.example.docs/document/fresh_clip",
            fileName = "fresh_clip.mp4",
            sizeBytes = 1024L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - 1_000L,
        )
        val oldUnmanagedPersonal = DownloadHistoryItem(
            id = "3",
            uriString = "content://media/external/video/media/999",
            fileName = "family_vacation_2021.mp4",
            sizeBytes = 50_000L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - (maxAge * 30),
        )

        val managedKeys = setOf(
            DownloadHistoryStore.canonicalManagedKey("content://media/external/downloads/123")!!,
            DownloadHistoryStore.canonicalManagedKey(freshManagedSaf.uriString)!!,
        )

        val expired = DownloadHistoryStore.filterExpiredManagedItems(
            items = listOf(oldManagedMediaStore, freshManagedSaf, oldUnmanagedPersonal),
            managedKeys = managedKeys,
            maxAgeMillis = maxAge,
            nowMillis = now,
        )

        assertEquals(listOf(oldManagedMediaStore), expired)
        assertFalse(expired.contains(oldUnmanagedPersonal))
        assertFalse(expired.contains(freshManagedSaf))

        // Empty managed set (missing/corrupt manifest) must select zero files.
        assertTrue(
            DownloadHistoryStore.filterExpiredManagedItems(
                items = listOf(oldManagedMediaStore, oldUnmanagedPersonal),
                managedKeys = emptySet(),
                maxAgeMillis = maxAge,
                nowMillis = now,
            ).isEmpty(),
        )
    }

    @Test
    fun resolveOpenTargetPassesContentUrisDirectlyWithoutFileProvider() {
        val mediaUri = "content://media/external/video/media/123"
        val safUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2Fclip.mp4"
        var providerInvoked = false

        val mediaResult = DownloadHistoryStore.resolveOpenTarget(
            uriString = "  $mediaUri  ",
            parseDirectUri = { it },
            provideFileUri = {
                providerInvoked = true
                error("FileProvider must not be invoked for content:// URIs")
            },
        )
        assertTrue(mediaResult is OpenTargetResult.Ready)
        assertEquals(mediaUri, (mediaResult as OpenTargetResult.Ready).uri)
        assertFalse(providerInvoked)

        val safResult = DownloadHistoryStore.resolveOpenTarget(
            uriString = safUri,
            parseDirectUri = { it },
            provideFileUri = {
                providerInvoked = true
                error("FileProvider must not be invoked for content:// URIs")
            },
        )
        assertTrue(safResult is OpenTargetResult.Ready)
        assertEquals(safUri, (safResult as OpenTargetResult.Ready).uri)
        assertFalse(providerInvoked)
    }

    @Test
    fun resolveOpenTargetConvertsExistingFileUriViaFileProvider() {
        val tempDir = Files.createTempDirectory("download-any-open-existing").toFile()
        try {
            val file = File(tempDir, "clip.mp4")
            file.writeBytes(byteArrayOf(0, 1, 2, 3))

            val authority = DownloadHistoryStore.fileProviderAuthority(
                "io.github.leaandroo.downloadany",
            )
            assertEquals("io.github.leaandroo.downloadany.fileprovider", authority)

            var receivedFile: File? = null
            val result = DownloadHistoryStore.resolveOpenTarget(
                uriString = file.toURI().toString(),
                parseDirectUri = { error("parseDirectUri must not be invoked for file:// URIs") },
                provideFileUri = { target ->
                    receivedFile = target
                    "content://$authority/external_downloads/${target.name}"
                },
            )

            assertTrue(result is OpenTargetResult.Ready)
            assertEquals(
                "content://$authority/external_downloads/clip.mp4",
                (result as OpenTargetResult.Ready).uri,
            )
            assertEquals(file.canonicalFile, receivedFile?.canonicalFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resolveOpenTargetReturnsFileNotFoundWhenFileMissingOrDirectory() {
        val tempDir = Files.createTempDirectory("download-any-open-missing").toFile()
        try {
            val missingFile = File(tempDir, "deleted_video.mp4")
            var providerInvoked = false

            val missingResult = DownloadHistoryStore.resolveOpenTarget(
                uriString = missingFile.toURI().toString(),
                parseDirectUri = { it },
                provideFileUri = {
                    providerInvoked = true
                    "content://unexpected"
                },
            )
            assertTrue(missingResult is OpenTargetResult.FileNotFound)
            assertTrue((missingResult as OpenTargetResult.FileNotFound).message.isNotBlank())
            assertFalse(providerInvoked)

            val dirResult = DownloadHistoryStore.resolveOpenTarget(
                uriString = tempDir.toURI().toString(),
                parseDirectUri = { it },
                provideFileUri = {
                    providerInvoked = true
                    "content://unexpected"
                },
            )
            assertTrue(dirResult is OpenTargetResult.FileNotFound)
            assertFalse(providerInvoked)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resolveOpenTargetDecodesPercentEncodedSpacesAndSpecialChars() {
        val tempDir = Files.createTempDirectory("download-any-open-encoded").toFile()
        try {
            val subDir = File(tempDir, "Download Any").apply { mkdirs() }
            val specialFile = File(subDir, "Mi video #1 (100% + más) [HD].mp4")
            specialFile.writeBytes(byteArrayOf(4, 5, 6))

            // 1. Standard Java/RFC URI encoding (%20, %23, %25, %5B, %5D, UTF-8)
            var resolvedFromJavaUri: File? = null
            val javaUriResult = DownloadHistoryStore.resolveOpenTarget(
                uriString = specialFile.toURI().toString(),
                parseDirectUri = { it },
                provideFileUri = { target ->
                    resolvedFromJavaUri = target
                    "content://io.github.leaandroo.downloadany.fileprovider/external_downloads/encoded"
                },
            )
            assertTrue(javaUriResult is OpenTargetResult.Ready)
            assertEquals(specialFile.canonicalFile, resolvedFromJavaUri?.canonicalFile)

            // 2. Explicit Android-style file:/// URI with %20 and percent-encoded symbols
            val forwardPath = specialFile.absolutePath.replace('\\', '/')
            val leadingSlashPath = if (forwardPath.startsWith("/")) forwardPath else "/$forwardPath"
            val androidStyleUri = "file://" + leadingSlashPath
                .replace("%", "%25")
                .replace(" ", "%20")
                .replace("#", "%23")
                .replace("[", "%5B")
                .replace("]", "%5D")
                .replace("á", "%C3%A1")

            var resolvedFromAndroidStyle: File? = null
            val androidStyleResult = DownloadHistoryStore.resolveOpenTarget(
                uriString = androidStyleUri,
                parseDirectUri = { it },
                provideFileUri = { target ->
                    resolvedFromAndroidStyle = target
                    "content://io.github.leaandroo.downloadany.fileprovider/external_downloads/android-style"
                },
            )
            assertTrue(androidStyleResult is OpenTargetResult.Ready)
            assertEquals(specialFile.canonicalFile, resolvedFromAndroidStyle?.canonicalFile)

            // 3. Fallback with unencoded spaces and brackets in file:/// URI
            val rawSpaceFile = File(subDir, "clip [1] with spaces.mp4")
            rawSpaceFile.writeBytes(byteArrayOf(7, 8, 9))
            val rawForwardPath = rawSpaceFile.absolutePath.replace('\\', '/')
            val rawLeadingSlashPath = if (rawForwardPath.startsWith("/")) rawForwardPath else "/$rawForwardPath"
            val unencodedUri = "file://$rawLeadingSlashPath"

            var resolvedFromUnencoded: File? = null
            val unencodedResult = DownloadHistoryStore.resolveOpenTarget(
                uriString = unencodedUri,
                parseDirectUri = { it },
                provideFileUri = { target ->
                    resolvedFromUnencoded = target
                    "content://io.github.leaandroo.downloadany.fileprovider/external_downloads/raw"
                },
            )
            assertTrue(unencodedResult is OpenTargetResult.Ready)
            assertEquals(rawSpaceFile.canonicalFile, resolvedFromUnencoded?.canonicalFile)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resolveOpenTargetReturnsProviderErrorWhenFileProviderFails() {
        val tempDir = Files.createTempDirectory("download-any-open-provider-error").toFile()
        try {
            val file = File(tempDir, "outside_root.mp4")
            file.writeBytes(byteArrayOf(9, 8, 7))
            val providerFailure = IllegalArgumentException(
                "Failed to find configured root that contains ${file.absolutePath}",
            )

            val result = DownloadHistoryStore.resolveOpenTarget(
                uriString = file.toURI().toString(),
                parseDirectUri = { it },
                provideFileUri = { throw providerFailure },
            )

            assertTrue(result is OpenTargetResult.ProviderError)
            val err = result as OpenTargetResult.ProviderError
            assertTrue(err.message.isNotBlank())
            assertEquals(providerFailure, err.cause)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun resolveOpenTargetRejectsInvalidAndUnsupportedUris() {
        val invalidInputs = listOf(
            "",
            "   ",
            "not-a-uri",
            "content://",
            "http://example.com/video.mp4",
            "file://evil.com/storage/video.mp4",
            "file:///tmp/bad%00name.mp4",
        )

        for (raw in invalidInputs) {
            val result = DownloadHistoryStore.resolveOpenTarget(
                uriString = raw,
                parseDirectUri = { it },
                provideFileUri = { error("Provider must not be called for invalid URI: $raw") },
            )
            assertTrue("Expected InvalidUri for '$raw', got $result", result is OpenTargetResult.InvalidUri)
        }
    }
}
