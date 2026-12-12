package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YtDlpConfigBuilderTest {

    @Test
    fun detectsSupportedPlatformsAutomatically() {
        assertEquals(
            DetectedPlatform.YouTube,
            DetectedPlatform.detect("https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
        )
        assertEquals(
            DetectedPlatform.YouTube,
            DetectedPlatform.detect("https://youtu.be/dQw4w9WgXcQ"),
        )
        assertEquals(
            DetectedPlatform.YouTube,
            DetectedPlatform.detect("https://www.youtube-nocookie.com/embed/dQw4w9WgXcQ"),
        )
        assertEquals(
            DetectedPlatform.Twitter,
            DetectedPlatform.detect("https://x.com/user/status/1234567890"),
        )
        assertEquals(
            DetectedPlatform.Twitter,
            DetectedPlatform.detect("https://twitter.com/user/status/1234567890"),
        )
        assertEquals(
            DetectedPlatform.Twitter,
            DetectedPlatform.detect("https://fxtwitter.com/user/status/1234567890"),
        )
        assertEquals(
            DetectedPlatform.Twitter,
            DetectedPlatform.detect("https://vxtwitter.com/user/status/1234567890"),
        )
        assertEquals("Twitter", DetectedPlatform.Twitter.label)
        assertEquals(
            DetectedPlatform.Instagram,
            DetectedPlatform.detect("https://www.instagram.com/reel/Cxyz12345/"),
        )
        assertEquals(
            DetectedPlatform.Instagram,
            DetectedPlatform.detect("https://instagr.am/p/Cxyz12345/"),
        )
        assertEquals(
            DetectedPlatform.Other,
            DetectedPlatform.detect("https://vimeo.com/123456"),
        )
        assertEquals(DetectedPlatform.Invalid, DetectedPlatform.detect(""))
        assertEquals(DetectedPlatform.Invalid, DetectedPlatform.detect("solo-texto"))
    }

    @Test
    fun normalizesUrlsAndTwitterProxies() {
        assertEquals(
            "https://youtu.be/dQw4w9WgXcQ",
            YtDlpConfigBuilder.normalizeUrl("  youtu.be/dQw4w9WgXcQ  ").getOrThrow(),
        )
        assertEquals(
            "https://x.com/user/status/1234567890?s=20",
            YtDlpConfigBuilder.normalizeUrl("https://fxtwitter.com/user/status/1234567890?s=20")
                .getOrThrow(),
        )
        assertEquals(
            "https://x.com/user/status/1234567890",
            YtDlpConfigBuilder.normalizeUrl("vxtwitter.com/user/status/1234567890").getOrThrow(),
        )
        assertTrue(YtDlpConfigBuilder.normalizeUrl("   ").isFailure)
        assertTrue(YtDlpConfigBuilder.normalizeUrl("invalid-host").isFailure)
    }

    @Test
    fun skipsEmbedThumbnailForWebmAndWav() {
        val webmConfig = DownloadConfig(
            mode = DownloadMode.VideoAndAudio,
            videoContainer = VideoContainer.Webm,
            embedThumbnail = true,
        )
        assertFalse(YtDlpConfigBuilder.supportsThumbnailEmbedding(webmConfig))
        val webmOpts = YtDlpConfigBuilder.buildOptions("https://youtu.be/abc", webmConfig, "/tmp/work")
        assertFalse(webmOpts.any { it.first == "--embed-thumbnail" })

        val mkvConfig = DownloadConfig(
            mode = DownloadMode.VideoAndAudio,
            videoContainer = VideoContainer.Mkv,
            embedThumbnail = true,
        )
        assertTrue(YtDlpConfigBuilder.supportsThumbnailEmbedding(mkvConfig))
        val mkvOpts = YtDlpConfigBuilder.buildOptions("https://youtu.be/abc", mkvConfig, "/tmp/work")
        assertTrue(mkvOpts.any { it.first == "--embed-thumbnail" })

        val wavConfig = DownloadConfig(
            mode = DownloadMode.AudioOnly,
            audioFormat = AudioFormat.Wav,
            embedThumbnail = true,
        )
        assertFalse(YtDlpConfigBuilder.supportsThumbnailEmbedding(wavConfig))
        val wavOpts = YtDlpConfigBuilder.buildOptions("https://youtu.be/abc", wavConfig, "/tmp/work")
        assertFalse(wavOpts.any { it.first == "--embed-thumbnail" })

        val mp3Config = DownloadConfig(
            mode = DownloadMode.AudioOnly,
            audioFormat = AudioFormat.Mp3,
            embedThumbnail = true,
        )
        assertTrue(YtDlpConfigBuilder.supportsThumbnailEmbedding(mp3Config))
        val mp3Opts = YtDlpConfigBuilder.buildOptions("https://youtu.be/abc", mp3Config, "/tmp/work")
        assertTrue(mp3Opts.any { it.first == "--embed-thumbnail" })
    }

    @Test
    fun youtubePlaylistToggleAllowsPlaylistOnlyForYouTube() {
        val defaultCfg = DownloadConfig()
        val defaultYtOpts = YtDlpConfigBuilder.buildOptions(
            "https://www.youtube.com/watch?v=abc&list=PL123",
            defaultCfg,
            "/tmp/work",
        )
        assertTrue(defaultYtOpts.any { it.first == "--no-playlist" })
        assertTrue(defaultYtOpts.any { it.first == "--playlist-items" && it.second == "1" })

        val playlistCfg = DownloadConfig(noPlaylist = false)
        val ytOpts = YtDlpConfigBuilder.buildOptions(
            "https://www.youtube.com/watch?v=abc&list=PL123",
            playlistCfg,
            "/tmp/work",
        )
        assertFalse(ytOpts.any { it.first == "--no-playlist" })
        assertFalse(ytOpts.any { it.first == "--playlist-items" })

        val twitterOpts = YtDlpConfigBuilder.buildOptions(
            "https://twitter.com/user/status/1234567890",
            playlistCfg,
            "/tmp/work",
        )
        assertTrue(twitterOpts.any { it.first == "--no-playlist" })
        assertTrue(twitterOpts.any { it.first == "--playlist-items" && it.second == "1" })

        val instaOpts = YtDlpConfigBuilder.buildOptions(
            "https://www.instagram.com/p/Cxyz12345/",
            playlistCfg,
            "/tmp/work",
        )
        assertTrue(instaOpts.any { it.first == "--no-playlist" })
        assertTrue(instaOpts.any { it.first == "--playlist-items" && it.second == "1" })
    }

    @Test
    fun addsDefaultTrimFilenamesUnlessOverridden() {
        val defaultOpts = YtDlpConfigBuilder.buildOptions(
            "https://x.com/user/status/123",
            DownloadConfig(),
            "/tmp/work",
        )
        assertTrue(defaultOpts.any { it.first == "--trim-filenames" && it.second == "180" })

        val customOpts = YtDlpConfigBuilder.buildOptions(
            "https://x.com/user/status/123",
            DownloadConfig(extraArgs = "--trim-filenames 80"),
            "/tmp/work",
        )
        assertEquals(1, customOpts.count { it.first == "--trim-filenames" })
        assertTrue(customOpts.any { it.first == "--trim-filenames" && it.second == "80" })

        val equalsOpts = YtDlpConfigBuilder.buildOptions(
            "https://x.com/user/status/123",
            DownloadConfig(extraArgs = "--trim-filenames=90"),
            "/tmp/work",
        )
        assertFalse(equalsOpts.any { it.first == "--trim-filenames" && it.second == "180" })
        assertTrue(equalsOpts.any { it.first == "--trim-filenames=90" })
    }

    @Test
    fun splitsQuotedExtraArgs() {
        val args = YtDlpConfigBuilder.splitShellArgs(
            """--retries 5 --user-agent "Mozilla/5.0 Test" --referer 'https://example.com/a b'""",
        )
        assertEquals(
            listOf(
                "--retries",
                "5",
                "--user-agent",
                "Mozilla/5.0 Test",
                "--referer",
                "https://example.com/a b",
            ),
            args,
        )
    }
}
