package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
