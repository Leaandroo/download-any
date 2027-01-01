package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadConfigTest {

    @Test
    fun defaultConfigHasExpectedSafeValues() {
        val cfg = DownloadConfig()
        assertEquals(DownloadMode.VideoAndAudio, cfg.mode)
        assertEquals(VideoQuality.P1080, cfg.quality)
        assertEquals(VideoContainer.Mp4, cfg.videoContainer)
        assertEquals(AudioFormat.Mp3, cfg.audioFormat)
        assertEquals("", cfg.outputTreeUri)
        assertEquals("Descargas", cfg.outputFolderLabel)
        assertEquals("%(title)s [%(id)s].%(ext)s", cfg.outputTemplate)
        assertFalse(cfg.downloadSubtitles)
        assertFalse(cfg.embedSubtitles)
        assertEquals("es,en", cfg.subtitleLangs)
        assertTrue(cfg.embedThumbnail)
        assertTrue(cfg.embedMetadata)
        assertTrue(cfg.noPlaylist)
        assertFalse(cfg.sponsorblockRemove)
        assertEquals("", cfg.rateLimit)
        assertEquals("", cfg.extraArgs)
        assertEquals(AutoDeleteAfter.Never, cfg.autoDeleteAfter)
        assertEquals("", cfg.lastSeenChangelogVersion)
        assertFalse(cfg.autoDetectClipboard)
        assertEquals(DownloadConfig.DEFAULT_MAX_CONCURRENT_DOWNLOADS, cfg.maxConcurrentDownloads)
        assertEquals(2, cfg.effectiveMaxConcurrentDownloads())
        assertEquals(1, cfg.copy(maxConcurrentDownloads = 0).effectiveMaxConcurrentDownloads())
        assertEquals(4, cfg.copy(maxConcurrentDownloads = 10).effectiveMaxConcurrentDownloads())
    }

    @Test
    fun enumMappingsMatchExpectedValues() {
        assertNull(VideoQuality.Best.maxHeight)
        assertEquals(2160, VideoQuality.P2160.maxHeight)
        assertEquals(1440, VideoQuality.P1440.maxHeight)
        assertEquals(1080, VideoQuality.P1080.maxHeight)
        assertEquals(720, VideoQuality.P720.maxHeight)
        assertEquals(480, VideoQuality.P480.maxHeight)

        assertNull(VideoContainer.Auto.ext)
        assertEquals("mp4", VideoContainer.Mp4.ext)
        assertEquals("mkv", VideoContainer.Mkv.ext)
        assertEquals("webm", VideoContainer.Webm.ext)
        assertEquals("gif", VideoContainer.Gif.ext)

        assertEquals("mp3", AudioFormat.Mp3.ytdlpValue)
        assertEquals("m4a", AudioFormat.M4a.ytdlpValue)
        assertEquals("opus", AudioFormat.Opus.ytdlpValue)
        assertEquals("flac", AudioFormat.Flac.ytdlpValue)
        assertEquals("wav", AudioFormat.Wav.ytdlpValue)

        assertNull(AutoDeleteAfter.Never.maxAgeMillis)
        assertEquals(86_400_000L, AutoDeleteAfter.OneDay.maxAgeMillis)
        assertEquals(7L * 86_400_000L, AutoDeleteAfter.OneWeek.maxAgeMillis)
        assertEquals(30L * 86_400_000L, AutoDeleteAfter.OneMonth.maxAgeMillis)
    }
}
