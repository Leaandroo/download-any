package io.github.leaandroo.downloadany.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun addsCookiesOptionWhenProvidedAndRejectsCookiesInExtraArgs() {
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

        val rejectedCookies = runCatching {
            YtDlpConfigBuilder.buildOptions(
                url = "https://www.youtube.com/watch?v=abc",
                config = DownloadConfig(extraArgs = "--cookies /custom/cookies.txt"),
                workDirPath = "/tmp/work",
                cookiesFilePath = "/data/user/0/app/files/cookies.txt",
            )
        }
        assertTrue(rejectedCookies.isFailure)

        val rejectedCookiesEquals = runCatching {
            YtDlpConfigBuilder.buildOptions(
                url = "https://www.youtube.com/watch?v=abc",
                config = DownloadConfig(extraArgs = "--cookies=/custom/cookies.txt"),
                workDirPath = "/tmp/work",
                cookiesFilePath = "/data/user/0/app/files/cookies.txt",
            )
        }
        assertTrue(rejectedCookiesEquals.isFailure)

        val rejectedBrowserCookies = runCatching {
            YtDlpConfigBuilder.buildOptions(
                url = "https://www.youtube.com/watch?v=abc",
                config = DownloadConfig(extraArgs = "--cookies-from-browser chrome"),
                workDirPath = "/tmp/work",
            )
        }
        assertTrue(rejectedBrowserCookies.isFailure)
    }

    @Test
    fun prioritizesAv1AndSmallerFallbackForVideoModes() {
        val expectedSortOrder = "hasvid,ie_pref,lang,res,fps,vcodec:av01,+size,+br"
        assertEquals(expectedSortOrder, YtDlpConfigBuilder.VIDEO_CODEC_SORT_ORDER)

        val mp4Opts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(videoContainer = VideoContainer.Mp4),
            workDirPath = "/tmp/work",
        )
        val mp4SortVal = mp4Opts.first { it.first == "-S" }.second.orEmpty()
        assertEquals(expectedSortOrder, mp4SortVal)
        assertTrue(
            "original audio language preference must precede +size so auto-dubbed tracks don't win",
            mp4SortVal.indexOf("lang") in 0 until mp4SortVal.indexOf("+size"),
        )
        val formatExpr = mp4Opts.first { it.first == "-f" }.second.orEmpty()
        assertFalse(formatExpr.contains("[ext=mp4]"))

        val autoOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(videoContainer = VideoContainer.Auto),
            workDirPath = "/tmp/work",
        )
        assertTrue(autoOpts.any { it.first == "-S" && it.second == expectedSortOrder })

        val mkvOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(videoContainer = VideoContainer.Mkv),
            workDirPath = "/tmp/work",
        )
        assertTrue(mkvOpts.any { it.first == "-S" && it.second == expectedSortOrder })

        val videoOnlyOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(mode = DownloadMode.VideoOnly),
            workDirPath = "/tmp/work",
        )
        assertTrue(videoOnlyOpts.any { it.first == "-S" && it.second == expectedSortOrder })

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

        val videoOnlyGifOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(
                mode = DownloadMode.VideoOnly,
                videoContainer = VideoContainer.Gif,
            ),
            workDirPath = "/tmp/work",
        )
        assertFalse(videoOnlyGifOpts.any { it.first == "-S" })

        val customSortOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=abc",
            config = DownloadConfig(extraArgs = "-S vcodec:h264"),
            workDirPath = "/tmp/work",
        )
        assertFalse(customSortOpts.any { it.second == YtDlpConfigBuilder.VIDEO_CODEC_SORT_ORDER })
        assertTrue(customSortOpts.any { it.first == "-S" && it.second == "vcodec:h264" })
    }

    @Test
    fun preservesYoutubeOriginalAudioPriorityBeforeSizeTiebreakers() {
        val opts = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            config = DownloadConfig(
                mode = DownloadMode.VideoAndAudio,
                quality = VideoQuality.P1080,
                videoContainer = VideoContainer.Mp4,
            ),
            workDirPath = "/tmp/work",
        )
        val sortArg = opts.firstOrNull { it.first == "-S" }?.second
        assertEquals("hasvid,ie_pref,lang,res,fps,vcodec:av01,+size,+br", sortArg)

        val fields = sortArg!!.split(',')
        val hasvidIdx = fields.indexOf("hasvid")
        val iePrefIdx = fields.indexOf("ie_pref")
        val langIdx = fields.indexOf("lang")
        val sizeIdx = fields.indexOf("+size")
        val brIdx = fields.indexOf("+br")

        assertTrue(hasvidIdx >= 0)
        assertTrue(iePrefIdx > hasvidIdx)
        assertTrue(langIdx > iePrefIdx)
        assertTrue(langIdx < sizeIdx)
        assertTrue(sizeIdx < brIdx)
    }

    @Test
    fun classifiesDownloadErrorsWithFriendlySpanishMessages() {
        assertEquals(
            "Algunos videos requieren cuenta. Iniciá sesión desde Ajustes → Sesión y red.",
            YtDlpConfigBuilder.classifyDownloadError(
                listOf("ERROR: [youtube] abc: Sign in to confirm you're not a bot."),
            ),
        )
        assertEquals(
            "Algunos videos requieren cuenta. Iniciá sesión desde Ajustes → Sesión y red.",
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

        // Low #4: resolved MEDIA_URL print marker avoids raw JSON false positives on quoted tweets
        assertEquals(
            true,
            YtDlpConfigBuilder.parseMediaUrlIsTwitterGif(
                "MEDIA_URL|https://video.twimg.com/tweet_video/AbC123.mp4|NA",
            ),
        )
        assertEquals(
            true,
            YtDlpConfigBuilder.parseMediaUrlIsTwitterGif(
                "MEDIA_URL|NA|https://video.twimg.com/tweet_video/AbC123.mp4",
            ),
        )
        assertEquals(
            false,
            YtDlpConfigBuilder.parseMediaUrlIsTwitterGif(
                "MEDIA_URL|https://video.twimg.com/ext_tw_video/123/pu/vid/a.mp4|NA",
            ),
        )
        assertNull(
            YtDlpConfigBuilder.parseMediaUrlIsTwitterGif(
                "[twitter] Extracting URL: https://x.com/user/status/123",
            ),
        )
        val twitterOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://x.com/user/status/1234567890",
            config = DownloadConfig(),
            workDirPath = "/tmp/work",
        )
        assertTrue(
            twitterOpts.any {
                it.first == "--print" &&
                    it.second == "before_dl:MEDIA_URL|%(url)s|%(requested_formats.0.url)s"
            },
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
        assertFalse(YtDlpConfigBuilder.isDirectGifUrl("file:///etc/evil.gif"))
        assertTrue(YtDlpConfigBuilder.isGifPageHost("https://tenor.com/view/cat-123"))
        assertTrue(YtDlpConfigBuilder.isGifPageHost("https://giphy.com/gifs/abc-123"))
        assertFalse(YtDlpConfigBuilder.isGifPageHost("file://tenor.com/view/cat-123"))
    }

    @Test
    fun prefixesWorkDirWithHomeAndValidatesTemplatesRateLimitSubtitlesAndUrls() {
        val colonWorkDirOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://youtu.be/abc",
            config = DownloadConfig(),
            workDirPath = "/tmp/work:2026",
        )
        assertTrue(colonWorkDirOpts.any { it.first == "-P" && it.second == "home:/tmp/work:2026" })

        val validTemplates = listOf(
            "%(title)s [%(id)s].%(ext)s",
            "%(uploader)s - %(title)s.%(ext)s",
            "%(duration>%H:%M:%S)s %(title)s.%(ext)s",
            "",
        )
        for (tmpl in validTemplates) {
            assertTrue(
                "Valid template rejected: $tmpl",
                runCatching {
                    YtDlpConfigBuilder.buildOptions(
                        url = "https://youtu.be/abc",
                        config = DownloadConfig(outputTemplate = tmpl),
                        workDirPath = "/tmp/work",
                    )
                }.isSuccess,
            )
        }

        val invalidTemplates = listOf(
            "-",
            "--exec=id",
            "/etc/passwd",
            "../evil.%(ext)s",
            "sub/dir/%(title)s.%(ext)s",
            """sub\dir\%(title)s.%(ext)s""",
            """C:\Windows\evil.mp4""",
            "C:evil.mp4",
            "subtitle:%(title)s.%(ext)s",
            ".",
            "%(title)s\n--exec",
        )
        for (tmpl in invalidTemplates) {
            assertTrue(
                "Dangerous template accepted: $tmpl",
                runCatching {
                    YtDlpConfigBuilder.buildOptions(
                        url = "https://youtu.be/abc",
                        config = DownloadConfig(outputTemplate = tmpl),
                        workDirPath = "/tmp/work",
                    )
                }.isFailure,
            )
        }

        for (validRate in listOf("", "50K", "4.2M", "500", "1.5G", "250KB", "10MiB")) {
            assertTrue(
                "Valid rateLimit rejected: $validRate",
                runCatching {
                    YtDlpConfigBuilder.buildOptions(
                        url = "https://youtu.be/abc",
                        config = DownloadConfig(rateLimit = validRate),
                        workDirPath = "/tmp/work",
                    )
                }.isSuccess,
            )
        }

        for (invalidRate in listOf("-r", "--exec=id", "0", "0.0M", "50K --exec id", "abc", "50K\n")) {
            assertTrue(
                "Invalid rateLimit accepted: $invalidRate",
                runCatching {
                    YtDlpConfigBuilder.buildOptions(
                        url = "https://youtu.be/abc",
                        config = DownloadConfig(rateLimit = invalidRate),
                        workDirPath = "/tmp/work",
                    )
                }.isFailure,
            )
        }

        for (validSubs in listOf("", "es,en", "es-419,en-US", "all,-live_chat", "en.*", "pt_BR")) {
            assertTrue(
                "Valid subtitleLangs rejected: $validSubs",
                runCatching {
                    YtDlpConfigBuilder.buildOptions(
                        url = "https://youtu.be/abc",
                        config = DownloadConfig(downloadSubtitles = true, subtitleLangs = validSubs),
                        workDirPath = "/tmp/work",
                    )
                }.isSuccess,
            )
        }

        for (invalidSubs in listOf("-es", "--exec=id", "es --exec id", "es,,en", ",es", "es/", "es\nen")) {
            assertTrue(
                "Invalid subtitleLangs accepted: $invalidSubs",
                runCatching {
                    YtDlpConfigBuilder.buildOptions(
                        url = "https://youtu.be/abc",
                        config = DownloadConfig(downloadSubtitles = true, subtitleLangs = invalidSubs),
                        workDirPath = "/tmp/work",
                    )
                }.isFailure,
            )
        }

        assertTrue(YtDlpConfigBuilder.normalizeUrl("file:///etc/passwd").isFailure)
        assertTrue(YtDlpConfigBuilder.normalizeUrl("ftp://example.com/a.mp4").isFailure)
        assertTrue(YtDlpConfigBuilder.normalizeUrl("--exec=id").isFailure)
        assertTrue(
            runCatching {
                YtDlpConfigBuilder.buildOptions(
                    url = "--exec=id",
                    config = DownloadConfig(),
                    workDirPath = "/tmp/work",
                )
            }.isFailure,
        )
    }

    @Test
    fun blocksDangerousExtraArgsPreservesBenignFlagsAndFiltersGifHtmlCdn() {
        val benignOpts = YtDlpConfigBuilder.buildOptions(
            url = "https://youtu.be/abc",
            config = DownloadConfig(
                extraArgs = """--no-mtime --embed-chapters --geo-bypass --force-ipv4 --retries 5 -Svcodec:av01 -fbestaudio""",
            ),
            workDirPath = "/tmp/work",
        )
        assertTrue(benignOpts.any { it.first == "--no-mtime" })
        assertTrue(benignOpts.any { it.first == "--embed-chapters" })
        assertTrue(benignOpts.any { it.first == "--geo-bypass" })
        assertTrue(benignOpts.any { it.first == "--force-ipv4" })
        assertTrue(benignOpts.any { it.first == "--retries" && it.second == "5" })

        val dangerousExtraArgs = listOf(
            "--exec 'id'",
            "--exec=id",
            "--EXEC=id",
            "--exec-before-download id",
            "--exec-before-download=id",
            "--exec-before=id",
            "--config-locations /tmp/evil.conf",
            "--config-location=/tmp/evil.conf",
            "--config-loc=/tmp/evil.conf",
            "--batch-file /etc/hosts",
            "--batch-file=/etc/hosts",
            "-a /etc/hosts",
            "-a/etc/hosts",
            "-ia /etc/hosts",
            "--ffmpeg-location /tmp/bin",
            "--ffmpeg-loc=/tmp/bin",
            "--js-runtimes quickjs:/tmp/evil",
            "--js-runtime=node:/tmp/evil",
            "--paths /tmp/evil",
            "--paths=/tmp/evil",
            "-P /tmp/evil",
            "-P/tmp/evil",
            "-4P/tmp/evil",
            "--output /tmp/evil.mp4",
            "--output=/tmp/evil.mp4",
            "-o /tmp/evil.mp4",
            "-o/tmp/evil.mp4",
            "-vo/tmp/evil.mp4",
            "--cookies /data/secret",
            "--cookies=/data/secret",
            "--cookies-from-browser chrome",
            "--cookies-from-browser=firefox",
            "--load-info-json /tmp/a.json",
            "--write-info-json",
            "--print-to-file title /tmp/out",
            "--print-to-file=title /tmp/out",
            "--alias --foo '--exec id'",
            "--plugin-dirs /tmp/plugins",
            "--use-postprocessor CustomPP",
            "-- https://evil.example/video",
            "-",
            "https://evil.example/video",
            "--no-mtime\n--exec id",
        )
        for (payload in dangerousExtraArgs) {
            val result = runCatching {
                YtDlpConfigBuilder.buildOptions(
                    url = "https://youtu.be/abc",
                    config = DownloadConfig(extraArgs = payload),
                    workDirPath = "/tmp/work",
                )
            }
            assertTrue("Dangerous extraArgs accepted: $payload", result.isFailure)
            val errMsg = result.exceptionOrNull()?.message.orEmpty()
            assertEquals(errMsg, YtDlpConfigBuilder.classifyDownloadError(listOf(errMsg)))
        }

        val mixedHtml = """
            <img src="http://media.giphy.com/insecure.gif">
            <img src="https://evil.example/payload.gif">
            <img src="https://user:pass@media.giphy.com/media/1/giphy.gif">
            <img src="https://media.giphy.com:8443/media/1/giphy.gif">
            <meta property="og:image" content="https://media1.tenor.com/m/abc/cat.gif">
        """.trimIndent()
        assertEquals(
            "https://media1.tenor.com/m/abc/cat.gif",
            YtDlpConfigBuilder.extractGifUrlFromHtml(mixedHtml),
        )
        assertNull(
            YtDlpConfigBuilder.extractGifUrlFromHtml("""<img src="https://evil.example/x.gif">"""),
        )
    }

    @Test
    fun addsDefaultPerformanceFlagsAndRespectsUserOverrides() {
        val defaults = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            config = DownloadConfig(),
            workDirPath = "/tmp/work",
        )
        assertTrue(defaults.any { it.first == "--concurrent-fragments" && it.second == "3" })
        assertTrue(defaults.any { it.first == "--socket-timeout" && it.second == "20" })
        assertTrue(defaults.any { it.first == "--retries" && it.second == "3" })
        assertTrue(defaults.any { it.first == "--fragment-retries" && it.second == "3" })

        val overridden = YtDlpConfigBuilder.buildOptions(
            url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            config = DownloadConfig(
                extraArgs = "--concurrent-fragments 6 --socket-timeout 10 --retries 1 --fragment-retries 2",
            ),
            workDirPath = "/tmp/work",
        )
        assertEquals(1, overridden.count { it.first == "--concurrent-fragments" })
        assertTrue(overridden.any { it.first == "--concurrent-fragments" && it.second == "6" })
        assertEquals(1, overridden.count { it.first == "--socket-timeout" })
        assertTrue(overridden.any { it.first == "--socket-timeout" && it.second == "10" })
        assertEquals(1, overridden.count { it.first == "--retries" })
        assertTrue(overridden.any { it.first == "--retries" && it.second == "1" })
        assertEquals(1, overridden.count { it.first == "--fragment-retries" })
        assertTrue(overridden.any { it.first == "--fragment-retries" && it.second == "2" })
    }

    @Test
    fun clipboardExtractionAndTrackerDeduplicateHandledLinks() {
        val yt = YtDlpConfigBuilder.extractSupportedClipboardUrl("Chequeá https://youtu.be/dQw4w9WgXcQ!")
        assertEquals("https://youtu.be/dQw4w9WgXcQ" to DetectedPlatform.YouTube, yt)

        val x = YtDlpConfigBuilder.extractSupportedClipboardUrl("https://x.com/user/status/987654")
        assertEquals(DetectedPlatform.Twitter, x?.second)

        val ig = YtDlpConfigBuilder.extractSupportedClipboardUrl("https://www.instagram.com/reel/XYZ/")
        assertEquals(DetectedPlatform.Instagram, ig?.second)

        assertNull(YtDlpConfigBuilder.extractSupportedClipboardUrl("https://example.com/article"))
        assertNull(YtDlpConfigBuilder.extractSupportedClipboardUrl("texto cualquiera"))

        val tracker = YtDlpConfigBuilder.ClipboardSuggestionTracker()
        val first = tracker.evaluate("https://youtu.be/abc123", "")
        assertEquals("https://youtu.be/abc123" to DetectedPlatform.YouTube, first)

        // Dismissing remembers the URL and avoids re-showing it
        tracker.dismiss()
        assertNull(tracker.pending())
        assertNull(tracker.evaluate("https://youtu.be/abc123", ""))

        // URL already typed in input is not suggested
        assertNull(tracker.evaluate("https://x.com/u/status/1", "https://x.com/u/status/1"))

        // Accepting returns the URL and remembers it
        assertEquals("https://x.com/u/status/2", tracker.evaluate("https://x.com/u/status/2", "")?.first)
        assertEquals("https://x.com/u/status/2", tracker.accept())
        assertNull(tracker.evaluate("https://x.com/u/status/2", ""))
    }
}
