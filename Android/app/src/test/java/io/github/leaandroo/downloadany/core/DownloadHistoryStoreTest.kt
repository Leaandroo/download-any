package io.github.leaandroo.downloadany.core

import io.github.leaandroo.downloadany.service.SavedFileRef
import io.github.leaandroo.downloadany.service.writeWithPendingRollback
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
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

    @Test
    fun cleanupAndCountExpiredHandleMoreThan500FilesInDirectory() {
        val tempRoot = Files.createTempDirectory("download-any-over500-test").toFile()
        try {
            val downloadsDir = File(tempRoot, "downloads").apply { mkdirs() }
            val manifestFile = File(tempRoot, "managed_downloads.json")
            val now = 1_700_000_000_000L
            val maxAgeMillis = 7L * 24L * 60L * 60L * 1000L

            val recentFiles = ArrayList<File>(505)
            val expiredManagedFiles = ArrayList<File>(15)
            val expiredUnmanagedFiles = ArrayList<File>(5)
            val managedUris = ArrayList<String>(520)

            for (i in 0 until 505) {
                val file = File(downloadsDir, "recent_${i.toString().padStart(3, '0')}.mp4")
                file.writeBytes(byteArrayOf(1, 2, 3, (i % 127).toByte()))
                assertTrue(file.setLastModified(now - (i + 1) * 1_000L))
                recentFiles.add(file)
                managedUris.add(file.toURI().toString())
            }

            for (i in 0 until 15) {
                val file = File(downloadsDir, "expired_${i.toString().padStart(2, '0')}.mp4")
                file.writeBytes(byteArrayOf(4, 5, 6, (i % 127).toByte()))
                assertTrue(file.setLastModified(now - maxAgeMillis - (i + 1) * 60_000L))
                expiredManagedFiles.add(file)
                managedUris.add(file.toURI().toString())
            }

            for (i in 0 until 5) {
                val file = File(downloadsDir, "personal_unmanaged_${i.toString().padStart(2, '0')}.mp4")
                file.writeBytes(byteArrayOf(7, 8, 9, (i % 127).toByte()))
                assertTrue(file.setLastModified(now - (maxAgeMillis * 10) - (i + 1) * 60_000L))
                expiredUnmanagedFiles.add(file)
            }

            DownloadHistoryStore.registerManagedDownloadsInFile(
                manifestFile = manifestFile,
                uriStrings = managedUris,
                nowMillis = now - 5_000L,
            )

            // 1. Default UI listing stays capped at MAX_ITEMS (500), newest-first.
            val uiListing = DownloadHistoryStore.listDownloadsInDirectory(
                dir = downloadsDir,
                nowMillis = now,
            )
            assertEquals(DownloadHistoryStore.MAX_ITEMS, uiListing.size)
            assertTrue(
                uiListing.zipWithNext().all { (newer, older) ->
                    newer.downloadedAtMillis >= older.downloadedAtMillis
                },
            )
            val uiNames = uiListing.map { it.fileName }.toSet()
            assertTrue("recent_000.mp4" in uiNames)
            assertTrue("recent_499.mp4" in uiNames)
            assertFalse("recent_500.mp4" in uiNames)
            assertTrue(expiredManagedFiles.none { it.name in uiNames })
            assertTrue(expiredUnmanagedFiles.none { it.name in uiNames })

            // 2. Unbounded listing (maxItems = null) scans every media file without truncation.
            val fullListing = DownloadHistoryStore.listDownloadsInDirectory(
                dir = downloadsDir,
                maxItems = null,
                nowMillis = now,
            )
            assertEquals(525, fullListing.size)

            // 3. Counting expired managed files finds all 15 expired files beyond item #500.
            val expiredCount = DownloadHistoryStore.countExpiredManagedInDirectory(
                dir = downloadsDir,
                manifestFile = manifestFile,
                maxAgeMillis = maxAgeMillis,
                nowMillis = now,
            )
            assertEquals(15, expiredCount)

            // 4. Cleanup deletes all 15 expired managed files beyond #500 and preserves all others.
            val deletedCount = DownloadHistoryStore.cleanupExpiredInDirectory(
                dir = downloadsDir,
                manifestFile = manifestFile,
                maxAgeMillis = maxAgeMillis,
                nowMillis = now,
            )
            assertEquals(15, deletedCount)

            assertTrue(expiredManagedFiles.all { !it.exists() })
            assertTrue(recentFiles.all { it.exists() })
            assertTrue(expiredUnmanagedFiles.all { it.exists() })

            // 5. Manifest retains only the 505 surviving managed entries.
            val remainingKeys = DownloadHistoryStore.loadManagedKeysFromFile(manifestFile)
            assertEquals(505, remainingKeys.size)
            for (file in recentFiles) {
                val key = DownloadHistoryStore.canonicalManagedKey(file.toURI().toString())
                assertTrue(key in remainingKeys)
            }
            for (file in expiredManagedFiles) {
                val key = DownloadHistoryStore.canonicalManagedKey(file.toURI().toString())
                assertFalse(key in remainingKeys)
            }

            // 6. Re-running count and cleanup after deletion is a no-op.
            assertEquals(
                0,
                DownloadHistoryStore.countExpiredManagedInDirectory(
                    dir = downloadsDir,
                    manifestFile = manifestFile,
                    maxAgeMillis = maxAgeMillis,
                    nowMillis = now,
                ),
            )
            assertEquals(
                0,
                DownloadHistoryStore.cleanupExpiredInDirectory(
                    dir = downloadsDir,
                    manifestFile = manifestFile,
                    maxAgeMillis = maxAgeMillis,
                    nowMillis = now,
                ),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun orderAndLimitAndScannerCleanupHandleOver500ContentUrisAndFailClosed() {
        val tempRoot = Files.createTempDirectory("download-any-over500-scanner-test").toFile()
        try {
            val manifestFile = File(tempRoot, "managed_downloads.json")
            val now = 1_700_000_000_000L
            val maxAgeMillis = 86_400_000L

            val allItems = ArrayList<DownloadHistoryItem>(523)
            val managedDownloadsUris = ArrayList<String>(520)

            for (i in 0 until 505) {
                val id = 1000 + i
                allItems.add(
                    DownloadHistoryItem(
                        id = "content://media/external/video/media/$id",
                        uriString = "content://media/external/video/media/$id",
                        fileName = "recent_${i.toString().padStart(3, '0')}.mp4",
                        sizeBytes = 1024L,
                        mimeType = "video/mp4",
                        downloadedAtMillis = now - (i + 1) * 1_000L,
                    ),
                )
                managedDownloadsUris.add("content://media/external/downloads/$id")
            }

            val expectedExpiredIds = HashSet<String>(15)
            for (i in 0 until 15) {
                val id = 2000 + i
                val uri = "content://media/external/video/media/$id"
                expectedExpiredIds.add(uri)
                allItems.add(
                    DownloadHistoryItem(
                        id = uri,
                        uriString = uri,
                        fileName = "expired_${i.toString().padStart(2, '0')}.mp4",
                        sizeBytes = 1024L,
                        mimeType = "video/mp4",
                        downloadedAtMillis = now - (maxAgeMillis * 2) - (i + 1) * 1_000L,
                    ),
                )
                managedDownloadsUris.add("content://media/external/downloads/$id")
            }

            for (i in 0 until 3) {
                val id = 3000 + i
                val uri = "content://media/external/video/media/$id"
                allItems.add(
                    DownloadHistoryItem(
                        id = uri,
                        uriString = uri,
                        fileName = "unmanaged_${i.toString().padStart(2, '0')}.mp4",
                        sizeBytes = 2048L,
                        mimeType = "video/mp4",
                        downloadedAtMillis = now - (maxAgeMillis * 10) - (i + 1) * 1_000L,
                    ),
                )
            }

            // Reverse input order to confirm sorting before truncation.
            val reversedInput = allItems.reversed()
            val capped = DownloadHistoryStore.orderAndLimitDownloads(reversedInput)
            assertEquals(DownloadHistoryStore.MAX_ITEMS, capped.size)
            assertEquals("recent_000.mp4", capped.first().fileName)
            assertEquals("recent_499.mp4", capped.last().fileName)
            assertTrue(capped.none { it.uriString in expectedExpiredIds })

            val unbounded = DownloadHistoryStore.orderAndLimitDownloads(reversedInput, maxItems = null)
            assertEquals(523, unbounded.size)
            assertTrue(DownloadHistoryStore.orderAndLimitDownloads(reversedInput, maxItems = 0).isEmpty())
            assertTrue(DownloadHistoryStore.orderAndLimitDownloads(reversedInput, maxItems = -5).isEmpty())

            // Missing manifest must fail closed without invoking scanner or deleter.
            assertEquals(
                0,
                DownloadHistoryStore.countExpiredManagedWithScanner(
                    manifestFile = manifestFile,
                    maxAgeMillis = maxAgeMillis,
                    nowMillis = now,
                    listAllDownloads = { error("Scanner should not run when manifest is missing") },
                ),
            )
            assertEquals(
                0,
                DownloadHistoryStore.cleanupExpiredWithScanner(
                    manifestFile = manifestFile,
                    maxAgeMillis = maxAgeMillis,
                    nowMillis = now,
                    listAllDownloads = { error("Scanner should not run when manifest is missing") },
                    deleteItem = { error("Deleter should not run when manifest is missing") },
                ),
            )

            // Register all 520 managed items under MediaStore.Downloads URIs.
            DownloadHistoryStore.registerManagedDownloadsInFile(
                manifestFile = manifestFile,
                uriStrings = managedDownloadsUris,
                nowMillis = now - 10_000L,
            )

            assertEquals(
                15,
                DownloadHistoryStore.countExpiredManagedWithScanner(
                    manifestFile = manifestFile,
                    maxAgeMillis = maxAgeMillis,
                    nowMillis = now,
                    listAllDownloads = {
                        DownloadHistoryStore.orderAndLimitDownloads(reversedInput, maxItems = null)
                    },
                ),
            )

            val deletedUris = LinkedHashSet<String>()
            val deletedCount = DownloadHistoryStore.cleanupExpiredWithScanner(
                manifestFile = manifestFile,
                maxAgeMillis = maxAgeMillis,
                nowMillis = now,
                listAllDownloads = {
                    DownloadHistoryStore.orderAndLimitDownloads(reversedInput, maxItems = null)
                },
                deleteItem = { item ->
                    deletedUris.add(item.uriString)
                    Result.success(Unit)
                },
            )
            assertEquals(15, deletedCount)
            assertEquals(expectedExpiredIds, deletedUris)
            assertEquals(505, DownloadHistoryStore.loadManagedKeysFromFile(manifestFile).size)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun matchesManagedRelativePathAndSelectionAcceptOnlyManagedFolderAndSubfolders() {
        val (selection, selectionArgs) = DownloadHistoryStore.buildMediaStoreRelativePathSelection()
        assertEquals(
            "(relative_path = ? OR relative_path = ? OR relative_path LIKE ?)",
            selection,
        )
        assertArrayEquals(
            arrayOf(
                "Download/DownloadAny/",
                "Download/DownloadAny",
                "Download/DownloadAny/%",
            ),
            selectionArgs,
        )
        assertFalse(selectionArgs.any { it.startsWith("%") })

        val accepted = listOf(
            "Download/DownloadAny/",
            "Download/DownloadAny",
            "Download/DownloadAny/sub/",
            "Download/DownloadAny/sub",
            "Download/DownloadAny/sub/nested/",
            "download/downloadany/",
            "DOWNLOAD/DOWNLOADANY",
            "Download/downloadany/Sub/",
        )
        for (path in accepted) {
            assertTrue(
                "Expected managed relative path to match: $path",
                DownloadHistoryStore.matchesManagedRelativePath(path),
            )
        }

        val rejected = listOf(
            "Download/DownloadAnyBackup/",
            "Download/DownloadAnyBackup",
            "Download/DownloadAny2/",
            "Download/DownloadAny2/sub/",
            "Download/MyDownloadAny/",
            "Pictures/DownloadAny/",
            "Download/DownloadAny/../Other/",
            "",
            "   ",
            null,
        )
        for (path in rejected) {
            assertFalse(
                "Expected foreign or invalid relative path to be rejected: $path",
                DownloadHistoryStore.matchesManagedRelativePath(path),
            )
        }

        // Verify the generated SQLite selectionArgs themselves reject sibling folders.
        fun matchesSqlSelectionArgs(candidate: String): Boolean {
            val exactWithSlash = selectionArgs[0]
            val exactNoSlash = selectionArgs[1]
            val likePrefix = selectionArgs[2].removeSuffix("%")
            return candidate == exactWithSlash ||
                candidate == exactNoSlash ||
                candidate.startsWith(likePrefix, ignoreCase = true)
        }
        assertTrue(matchesSqlSelectionArgs("Download/DownloadAny/"))
        assertTrue(matchesSqlSelectionArgs("Download/DownloadAny"))
        assertTrue(matchesSqlSelectionArgs("Download/DownloadAny/sub/"))
        assertFalse(matchesSqlSelectionArgs("Download/DownloadAnyBackup/"))
        assertFalse(matchesSqlSelectionArgs("Download/DownloadAny2/"))
        assertFalse(matchesSqlSelectionArgs("Download/MyDownloadAny/"))
        assertFalse(matchesSqlSelectionArgs("Pictures/DownloadAny/"))
    }

    @Test
    fun shouldUseFileSystemFallbackIsTrueOnlyBelowApi29() {
        for (sdkInt in 24..28) {
            assertTrue(
                "Expected filesystem fallback enabled on API $sdkInt",
                DownloadHistoryStore.shouldUseFileSystemFallback(sdkInt),
            )
        }
        for (sdkInt in 29..35) {
            assertFalse(
                "Expected filesystem fallback disabled on API $sdkInt (Scoped Storage)",
                DownloadHistoryStore.shouldUseFileSystemFallback(sdkInt),
            )
        }
    }

    @Test
    fun writeWithPendingRollbackDeletesTargetWhenStreamIsNullOrWriteOrCommitFails() {
        // 1. Null output stream must delete the pending target and never commit.
        var rolledBackOnNull: String? = null
        var committedOnNull = false
        try {
            writeWithPendingRollback(
                createTarget = { "content://media/external/downloads/101" },
                openOutputStream = { null },
                writeContent = { fail("writeContent must not run when stream is null") },
                commit = {
                    committedOnNull = true
                    SavedFileRef(it, "video.mp4", "video/mp4")
                },
                rollback = { rolledBackOnNull = it },
                createFailureMessage = "create failed",
                openStreamFailureMessage = "stream null",
            )
            fail("Expected IOException when openOutputStream returns null")
        } catch (expected: IOException) {
            assertEquals("stream null", expected.message)
        }
        assertEquals("content://media/external/downloads/101", rolledBackOnNull)
        assertFalse(committedOnNull)

        // 2. Write failure mid-stream must close stream, delete target, and not commit.
        var streamClosed = false
        var rolledBackOnWriteError: String? = null
        var committedOnWriteError = false
        val failingStream = object : OutputStream() {
            override fun write(b: Int) {
                throw IOException("disk full")
            }

            override fun close() {
                streamClosed = true
            }
        }
        try {
            writeWithPendingRollback(
                createTarget = { "content://com.example.docs/document/zero_byte_doc" },
                openOutputStream = { failingStream },
                writeContent = { out -> out.write(byteArrayOf(1, 2, 3)) },
                commit = {
                    committedOnWriteError = true
                    SavedFileRef(it, "clip.mp4", "video/mp4")
                },
                rollback = { rolledBackOnWriteError = it },
                createFailureMessage = "create failed",
                openStreamFailureMessage = "stream null",
            )
            fail("Expected IOException when write fails")
        } catch (expected: IOException) {
            assertEquals("disk full", expected.message)
        }
        assertTrue(streamClosed)
        assertEquals("content://com.example.docs/document/zero_byte_doc", rolledBackOnWriteError)
        assertFalse(committedOnWriteError)

        // 3. Commit failure (e.g. IS_PENDING = 0 update error) must still roll back pending row,
        //    and rollback exception must not mask the original commit error.
        var rollbackInvokedOnCommitFail = false
        try {
            writeWithPendingRollback<String, SavedFileRef>(
                createTarget = { "content://media/external/downloads/202" },
                openOutputStream = { ByteArrayOutputStream() },
                writeContent = { out -> out.write(byteArrayOf(9, 8, 7)) },
                commit = { throw IOException("publish failed") },
                rollback = {
                    rollbackInvokedOnCommitFail = true
                    throw RuntimeException("secondary delete failure")
                },
                createFailureMessage = "create failed",
                openStreamFailureMessage = "stream null",
            )
            fail("Expected IOException when commit fails")
        } catch (expected: IOException) {
            assertEquals("publish failed", expected.message)
        }
        assertTrue(rollbackInvokedOnCommitFail)

        // 4. createTarget returning null must fail without attempting rollback.
        var rollbackInvokedOnCreateNull = false
        try {
            writeWithPendingRollback<String, SavedFileRef>(
                createTarget = { null },
                openOutputStream = { ByteArrayOutputStream() },
                writeContent = { },
                commit = { SavedFileRef(it, "clip.mp4", "video/mp4") },
                rollback = { rollbackInvokedOnCreateNull = true },
                createFailureMessage = "insert returned null",
                openStreamFailureMessage = "stream null",
            )
            fail("Expected IOException when createTarget returns null")
        } catch (expected: IOException) {
            assertEquals("insert returned null", expected.message)
        }
        assertFalse(rollbackInvokedOnCreateNull)

        // 5. Happy path writes payload, returns final auto-renamed display name, and skips rollback.
        val writtenBuffer = ByteArrayOutputStream()
        var rollbackInvokedOnSuccess = false
        val saved = writeWithPendingRollback(
            createTarget = { "content://media/external/downloads/303" },
            openOutputStream = { writtenBuffer },
            writeContent = { out -> out.write(byteArrayOf(42, 43, 44)) },
            commit = { uri ->
                SavedFileRef(
                    uriString = uri,
                    fileName = "video (1).mp4",
                    mimeType = "video/mp4",
                )
            },
            rollback = { rollbackInvokedOnSuccess = true },
            createFailureMessage = "create failed",
            openStreamFailureMessage = "stream null",
        )
        assertArrayEquals(byteArrayOf(42, 43, 44), writtenBuffer.toByteArray())
        assertEquals("content://media/external/downloads/303", saved.uriString)
        assertEquals("video (1).mp4", saved.fileName)
        assertFalse(rollbackInvokedOnSuccess)
    }

    @Test
    fun storageMutationSecurityErrorsGiveClearMessagesAndPreserveManifestOnDeleteFailure() {
        val recoverableDeleteMsg = DownloadHistoryStore.formatStorageMutationError(
            operation = DownloadHistoryStore.StorageMutationOperation.DELETE,
            isRecoverableSecurity = true,
            isSecurityException = true,
        )
        val recoverableRenameMsg = DownloadHistoryStore.formatStorageMutationError(
            operation = DownloadHistoryStore.StorageMutationOperation.RENAME,
            isRecoverableSecurity = true,
            isSecurityException = true,
        )
        val genericSecurityDeleteMsg = DownloadHistoryStore.formatStorageMutationError(
            operation = DownloadHistoryStore.StorageMutationOperation.DELETE,
            isRecoverableSecurity = false,
            isSecurityException = true,
        )
        val genericSecurityRenameMsg = DownloadHistoryStore.formatStorageMutationError(
            operation = DownloadHistoryStore.StorageMutationOperation.RENAME,
            isRecoverableSecurity = false,
            isSecurityException = true,
        )

        assertTrue(recoverableDeleteMsg.contains("permiso", ignoreCase = true))
        assertTrue(recoverableRenameMsg.contains("permiso", ignoreCase = true))
        assertNotEquals(recoverableDeleteMsg, recoverableRenameMsg)
        assertTrue(genericSecurityDeleteMsg.contains("permiso", ignoreCase = true))
        assertTrue(genericSecurityRenameMsg.contains("permiso", ignoreCase = true))

        // Failed deletion (e.g. RecoverableSecurityException) must NOT remove the item from manifest.
        val tempRoot = Files.createTempDirectory("download-any-security-manifest-test").toFile()
        try {
            val manifestFile = File(tempRoot, "managed_downloads.json")
            val now = 20_000_000_000L
            val maxAge = 86_400_000L
            val itemUri = "content://media/external/video/media/777"
            DownloadHistoryStore.registerManagedDownloadInFile(
                manifestFile = manifestFile,
                uriString = "content://media/external/downloads/777",
                nowMillis = now - maxAge * 2,
            )

            val expiredItem = DownloadHistoryItem(
                id = itemUri,
                uriString = itemUri,
                fileName = "protected.mp4",
                sizeBytes = 2048L,
                mimeType = "video/mp4",
                downloadedAtMillis = now - maxAge * 2,
            )

            val deletedCount = DownloadHistoryStore.cleanupExpiredWithScanner(
                manifestFile = manifestFile,
                maxAgeMillis = maxAge,
                nowMillis = now,
                listAllDownloads = { listOf(expiredItem) },
                deleteItem = {
                    Result.failure(IllegalStateException(recoverableDeleteMsg, SecurityException("denied")))
                },
            )
            assertEquals(0, deletedCount)
            assertEquals(
                setOf("media:777"),
                DownloadHistoryStore.loadManagedKeysFromFile(manifestFile),
            )
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
