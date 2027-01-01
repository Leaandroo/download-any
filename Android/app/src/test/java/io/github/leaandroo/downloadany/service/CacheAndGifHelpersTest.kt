package io.github.leaandroo.downloadany.service

import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.stickers.StickerConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class CacheAndGifHelpersTest {

    @Test
    fun purgeStaleCacheDirsCleansWorkFoldersAndOldUpdateApks() {
        val cacheDir = Files.createTempDirectory("download-any-cache-purge-test").toFile()
        try {
            val dlWork = File(cacheDir, "download-work/session-1").apply { mkdirs() }
            File(dlWork, "partial.mp4.part").writeText("partial")
            val stickerPending = File(cacheDir, "sticker-pending/job-1").apply { mkdirs() }
            File(stickerPending, "clip.mp4").writeText("clip")
            val videoTrimWork = File(cacheDir, "video-trim-work/job-2").apply { mkdirs() }
            File(videoTrimWork, "trim.mp4").writeText("trim")

            val updatesDir = File(cacheDir, "updates").apply { mkdirs() }
            val now = 10_000_000_000L
            val oldApk = File(updatesDir, "download-any-v0.5.0.apk").apply {
                writeText("old-apk")
                setLastModified(now - 48L * 60L * 60L * 1000L)
            }
            val recentApk = File(updatesDir, "download-any-v0.5.3.apk").apply {
                writeText("recent-apk")
                setLastModified(now - 10L * 60L * 1000L)
            }
            val tempApk = File(updatesDir, "download-any-v0.5.3.apk.tmp").apply {
                writeText("tmp-apk")
                setLastModified(now)
            }

            val removed = purgeStaleCacheDirs(
                cacheDir = cacheDir,
                maxUpdateApkAgeMs = 24L * 60L * 60L * 1000L,
                nowMillis = now,
            )

            assertTrue(removed >= 5)
            assertFalse(dlWork.exists())
            assertFalse(stickerPending.exists())
            assertFalse(videoTrimWork.exists())
            assertFalse(oldApk.exists())
            assertFalse(tempApk.exists())
            assertTrue(recentApk.isFile)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun isTempDownloadArtifactFiltersPartFragAndTempFiles() {
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("video.mp4.part"))
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("video.mp4.part-Frag1"))
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("video.mp4.part-Frag42.part"))
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("video.mp4.ytdl"))
        assertTrue(DownloadHistoryStore.isTempDownloadArtifact("video.mp4.temp"))
        assertFalse(DownloadHistoryStore.isTempDownloadArtifact("video.mp4"))
        assertFalse(DownloadHistoryStore.isTempDownloadArtifact("party-fragment.mp4"))
    }

    @Test
    fun selectPrimaryMediaFileAndStagingAreDeterministic() {
        val dir = Files.createTempDirectory("download-any-primary-media-test").toFile()
        try {
            val thumb = File(dir, "aaa_thumb.jpg").apply { writeBytes(ByteArray(2048)) }
            val audio = File(dir, "bbb_audio.m4a").apply { writeBytes(ByteArray(4096)) }
            val smallVid = File(dir, "ccc_small.mp4").apply { writeBytes(ByteArray(1024)) }
            val mainVid = File(dir, "zzz_main.mp4").apply { writeBytes(ByteArray(8192)) }

            val selected = selectPrimaryMediaFile(listOf(thumb, audio, smallVid, mainVid))
            assertNotNull(selected)
            assertEquals(mainVid.name, selected!!.name)

            val stagingDest = File(dir, "staged/clip.mp4")
            val moved = moveOrCopyToStaging(mainVid, stagingDest)
            assertTrue(moved.isFile)
            assertEquals(8192L, moved.length())
            assertFalse(mainVid.exists())

            clearDirectoryContents(dir)
            assertTrue(dir.isDirectory)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parseGifDurationMsComputesAnimatedDurationAndIgnoresStaticOrInvalid() {
        // 3 frames: 50cs (500ms) + 0cs (default 100ms) + 1cs (clamped to min 20ms) = 620ms
        val animatedGif = buildSyntheticGif(listOf(50, 0, 1))
        assertEquals(620L, StickerConverter.parseGifDurationMs(animatedGif))

        // Long GIF: 120 frames x 10cs (100ms) = 12_000ms (> TRIM_THRESHOLD_MS)
        val longGif = buildSyntheticGif(List(120) { 10 })
        assertEquals(12_000L, StickerConverter.parseGifDurationMs(longGif))
        assertTrue(StickerConverter.parseGifDurationMs(longGif) > StickerConverter.TRIM_THRESHOLD_MS)

        // Single-frame static GIF returns 0L
        val staticGif = buildSyntheticGif(listOf(10))
        assertEquals(0L, StickerConverter.parseGifDurationMs(staticGif))

        // Non-GIF / truncated bytes return 0L safely
        assertEquals(0L, StickerConverter.parseGifDurationMs("not a gif".toByteArray()))
        assertEquals(0L, StickerConverter.parseGifDurationMs(byteArrayOf()))
        assertEquals(0L, StickerConverter.parseGifDurationMs(animatedGif.copyOf(10)))
    }

    private fun buildSyntheticGif(frameDelaysCs: List<Int>): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: GIF89a
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        // Logical Screen Descriptor: 1x1, no GCT (packed=0x00)
        out.write(byteArrayOf(0x01, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00))
        for (delayCs in frameDelaysCs) {
            // Graphic Control Extension (0x21 0xF9, block size 4)
            out.write(0x21)
            out.write(0xF9)
            out.write(0x04)
            out.write(0x00) // packed
            out.write(delayCs and 0xFF)
            out.write((delayCs ushr 8) and 0xFF)
            out.write(0x00) // transparent index
            out.write(0x00) // terminator
            // Image Descriptor (0x2C, 9 bytes, no LCT)
            out.write(0x2C)
            out.write(byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00))
            // LZW minimum code size + 1-byte sub-block + terminator
            out.write(0x02)
            out.write(0x01)
            out.write(0x00)
            out.write(0x00)
        }
        // Trailer
        out.write(0x3B)
        return out.toByteArray()
    }
}
