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
        assertTrue(ytOpts.any { it.first == "--no-quiet" })
        assertTrue(ytOpts.any { it.first == "--progress" })
        assertTrue(ytOpts.any { it.first == "--no-simulate" })
        assertTrue(ytOpts.any { it.first == "--print" && it.second == "before_dl:ITEM_TITLE|%(title)s" })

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

    @Test
    fun addsCookiesOptionWhenProvidedUnlessOverridden() {
        val withCookies = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(),
            workDirPath = "/tmp/work",
            cookiesFilePath = "/data/user/0/app/files/cookies.txt",
        )
        assertTrue(
            withCookies.any {
                it.first == "--cookies" && it.second == "/data/user/0/app/files/cookies.txt"
            },
        )

        val withoutCookies = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(),
            workDirPath = "/tmp/work",
            cookiesFilePath = null,
        )
        assertFalse(withoutCookies.any { it.first == "--cookies" })

        val overridden = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(extraArgs = "--cookies /custom/cookies.txt"),
            workDirPath = "/tmp/work",
            cookiesFilePath = "/data/user/0/app/files/cookies.txt",
        )
        assertEquals(1, overridden.count { it.first == "--cookies" })
        assertTrue(overridden.any { it.first == "--cookies" && it.second == "/custom/cookies.txt" })

        val overriddenEquals = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(extraArgs = "--cookies=/custom/cookies.txt"),
            workDirPath = "/tmp/work",
            cookiesFilePath = "/data/user/0/app/files/cookies.txt",
        )
        assertFalse(overriddenEquals.any { it.first == "--cookies" })
        assertTrue(overriddenEquals.any { it.first == "--cookies=/custom/cookies.txt" })
    }

    @Test
    fun prioritizesAv1AndSmallerFallbackForVideoModes() {
        val mp4Opts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(videoContainer = VideoContainer.Mp4),
            workDirPath = "/tmp/work",
        )
        assertTrue(mp4Opts.any { it.first == "-S" && it.second == YtDlpConfigBuilder.VIDEO_CODEC_SORT_ORDER })
        val formatExpr = mp4Opts.first { it.first == "-f" }.second.orEmpty()
        assertFalse(formatExpr.contains("[ext=mp4]"))

        val videoOnlyOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(mode = DownloadMode.VideoOnly),
            workDirPath = "/tmp/work",
        )
        assertTrue(videoOnlyOpts.any { it.first == "-S" && it.second == YtDlpConfigBuilder.VIDEO_CODEC_SORT_ORDER })

        val audioOnlyOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(mode = DownloadMode.AudioOnly),
            workDirPath = "/tmp/work",
        )
        assertFalse(audioOnlyOpts.any { it.first == "-S" })

        val gifOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(videoContainer = VideoContainer.Gif),
            workDirPath = "/tmp/work",
        )
        assertFalse(gifOpts.any { it.first == "-S" })

        val customSortOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(extraArgs = "-S vcodec:h264"),
            workDirPath = "/tmp/work",
        )
        assertFalse(customSortOpts.any { it.second == YtDlpConfigBuilder.VIDEO_CODEC_SORT_ORDER })
        assertTrue(customSortOpts.any { it.first == "-S" && it.second == "vcodec:h264" })
    }

    @Test
    fun classifiesDownloadErrorsWithFriendlySpanishMessages() {
        assertEquals(
            "Este contenido requiere iniciar sesión (es privado, +18 o delicado). Iniciá sesión desde Ajustes → Sesión y red.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: [youtube] abc: Sign in to confirm you're not a bot."),
            ),
        )
        assertEquals(
            "Este contenido requiere iniciar sesión (es privado, +18 o delicado). Iniciá sesión desde Ajustes → Sesión y red.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: [twitter] 123: NSFW tweet requires login"),
            ),
        )
        assertEquals(
            "Sin conexión a internet o el servidor no respondió. Revisá tu red e intentá de nuevo.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: Unable to download webpage: <urlopen error [Errno -2] Name or service not known>"),
            ),
        )
        assertEquals(
            "El video no está disponible o fue eliminado.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: [youtube] xyz: Video unavailable"),
            ),
        )
        assertEquals(
            "Este video no está disponible en tu país.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: [youtube] xyz: The uploader has not made this video available in your country"),
            ),
        )
        assertEquals(
            "No se encontró ningún video descargable en ese enlace.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: Unsupported URL: https://example.com/page"),
            ),
        )
        assertEquals(
            "No hay suficiente espacio libre o permisos para guardar el archivo.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("OSError: [Errno 28] No space left on device"),
            ),
        )
        assertEquals(
            "La plataforma bloqueó la descarga o cambió su formato. Probá tocar 'Actualizar' para actualizar el motor.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: unable to download video data: HTTP Error 403: Forbidden"),
            ),
        )
        assertEquals(
            "No se pudo completar la descarga. Abrí el registro para ver el detalle.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: Something completely unexpected happened"),
            ),
        )
    }

    @Test
    fun buildsValidNetscapeCookiesFile() {
        val content = CookiesManager.buildNetscapeCookiesFile(
            linkedMapOf(
                "youtube.com" to "SID=abc123; HSID=def=456; invalid_entry",
                ".x.com" to "auth_token=tok999; ct0=csrf000",
                "instagram.com" to "   ",
            ),
        )

        val expected = buildString {
            append("# Netscape HTTP Cookie File\n")
            append(".youtube.com\tTRUE\t/\tTRUE\t2147483647\tSID\tabc123\n")
            append(".youtube.com\tTRUE\t/\tTRUE\t2147483647\tHSID\tdef=456\n")
            append(".x.com\tTRUE\t/\tTRUE\t2147483647\tauth_token\ttok999\n")
            append(".x.com\tTRUE\t/\tTRUE\t2147483647\tct0\tcsrf000\n")
        }
        assertEquals(expected, content)
    }

    @Test
    fun detectsTwitterGifUrlsAndNormalizesTrailingVideoSegment() {
        assertTrue(YtDlpConfigBuilder.isTwitterGifUrl("https://video.twimg.com/tweet_video/AbC123.mp4"))
        assertFalse(
            YtDlpConfigBuilder.isTwitterGifUrl("https://video.twimg.com/ext_tw_video/123/pu/vid/a.mp4"),
        )
        assertEquals(
            DetectedPlatform.Twitter,
            DetectedPlatform.detect("https://video.twimg.com/tweet_video/AbC123.mp4"),
        )
        assertEquals(
            "https://x.com/miensha00/status/2119869530327732250",
            YtDlpConfigBuilder.normalizeUrl(
                "https://x.com/miensha00/status/2119869530327732250/video/1",
            ).getOrThrow(),
        )
        assertEquals(
            "https://x.com/miensha00/status/2119869530327732250",
            YtDlpConfigBuilder.normalizeUrl(
                "https://x.com/miensha00/status/2119869530327732250/photo/1",
            ).getOrThrow(),
        )
        assertEquals(
            "https://x.com/vishalvinjapuri/status/2132360215660220769/photo/2",
            YtDlpConfigBuilder.normalizeUrl(
                "https://x.com/vishalvinjapuri/status/2132360215660220769/photo/2",
            ).getOrThrow(),
        )
        assertEquals(
            "https://x.com/vishalvinjapuri/status/2132360215660220769" to 2,
            YtDlpConfigBuilder.extractTwitterMediaIndex(
                "https://x.com/vishalvinjapuri/status/2132360215660220769/video/2",
            ),
        )
        assertEquals(
            "https://x.com/vishalvinjapuri/status/2132360215660220769" to 2,
            YtDlpConfigBuilder.extractTwitterMediaIndex(
                "https://x.com/vishalvinjapuri/status/2132360215660220769/photo/2",
            ),
        )
    }

    @Test
    fun parsesLatestChangelogSectionAndFiltersExpiredDownloads() {
        val sample = """
            # Novedades

            ## v0.4.0
            - Cambio uno.
            * Cambio dos.

            ## 0.3.1
            - Cambio viejo.
        """.trimIndent()
        val parsed = ChangelogParser.parseLatestRelease(sample)
        assertEquals("0.4.0", parsed?.version)
        assertEquals(1, parsed?.sections?.size)
        assertEquals(listOf("Cambio uno.", "Cambio dos."), parsed?.sections?.first()?.items)

        val minorSeriesSample = """
            # Novedades

            ## 0.5.10
            - Mejora diez.

            ## 0.5.1
            - Fix uno.

            ## 0.5.0
            - Gran actualización 0.5.

            ## 0.4.9
            - Cambio viejo.
        """.trimIndent()
        val seriesParsed = ChangelogParser.parseLatestRelease(minorSeriesSample)
        assertEquals("0.5.10", seriesParsed?.version)
        assertEquals(
            listOf("0.5.10", "0.5.1", "0.5.0"),
            seriesParsed?.sections?.map { it.version },
        )

        val nextMinorSample = """
            # Novedades

            ## 0.6.0
            - Nueva gran actualización 0.6.

            ## 0.5.10
            - No debe aparecer en 0.6.
        """.trimIndent()
        val nextParsed = ChangelogParser.parseLatestRelease(nextMinorSample)
        assertEquals("0.6.0", nextParsed?.version)
        assertEquals(listOf("0.6.0"), nextParsed?.sections?.map { it.version })

        val now = 10_000_000_000L
        val oldItem = DownloadHistoryItem(
            id = "old",
            uriString = "file:///tmp/old.mp4",
            fileName = "old.mp4",
            sizeBytes = 100L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - 90_000_000L,
        )
        val freshItem = DownloadHistoryItem(
            id = "fresh",
            uriString = "file:///tmp/fresh.mp4",
            fileName = "fresh.mp4",
            sizeBytes = 100L,
            mimeType = "video/mp4",
            downloadedAtMillis = now - 3_600_000L,
        )
        val expired = DownloadHistoryStore.filterExpiredItems(
            items = listOf(oldItem, freshItem),
            maxAgeMillis = AutoDeleteAfter.OneDay.maxAgeMillis!!,
            nowMillis = now,
        )
        assertEquals(listOf(oldItem), expired)
    }

    @Test
    fun `twitter retry overridePlaylistItem replaces no-playlist cleanly`() {
        val opts = YtDlpConfigBuilder.buildOptions(
            url = "https://x.com/user/status/1234567890",
            config = DownloadConfig(),
            workDirPath = "/tmp/work",
            overridePlaylistItem = 2,
        )
        assertFalse(opts.any { it.first == "--no-playlist" })
        val playlistItems = opts.filter { it.first == "--playlist-items" }
        assertEquals(listOf("--playlist-items" to "2"), playlistItems)
    }

    @Test
    fun buildsOptionsForAudioOnlySubtitlesSponsorBlockAndGifDetection() {
        val audioOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://youtu.be/abc",
            config = DownloadConfig(
                mode = DownloadMode.AudioOnly,
                audioFormat = AudioFormat.Flac,
                rateLimit = "3M",
                sponsorblockRemove = true,
            ),
            workDirPath = "/tmp/work",
        )
        assertTrue(audioOpts.any { it.first == "-x" })
        assertTrue(audioOpts.any { it.first == "--audio-format" && it.second == "flac" })
        assertTrue(audioOpts.any { it.first == "--limit-rate" && it.second == "3M" })
        assertTrue(audioOpts.any { it.first == "--sponsorblock-remove" })

        val subOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://youtu.be/abc",
            config = DownloadConfig(
                downloadSubtitles = true,
                embedSubtitles = true,
                subtitleLangs = "es,en",
            ),
            workDirPath = "/tmp/work",
        )
        assertTrue(subOpts.any { it.first == "--write-subs" })
        assertTrue(subOpts.any { it.first == "--embed-subs" })
        assertTrue(subOpts.any { it.first == "--sub-langs" && it.second == "es,en" })

        assertTrue(YtDlpConfigBuilder.isDirectGifUrl("https://media.giphy.com/media/1/giphy.gif?cid=a"))
        assertFalse(YtDlpConfigBuilder.isDirectGifUrl("https://youtu.be/abc"))
        assertTrue(YtDlpConfigBuilder.isGifPageHost("https://tenor.com/view/cat-123"))
        assertTrue(YtDlpConfigBuilder.isGifPageHost("https://giphy.com/gifs/abc-123"))
    }
}
