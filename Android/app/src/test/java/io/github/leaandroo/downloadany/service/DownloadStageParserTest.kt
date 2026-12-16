package io.github.leaandroo.downloadany.service

import io.github.leaandroo.downloadany.stickers.StickerConverter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadStageParserTest {

    private val initialStage = DownloadStage("Preparando descarga", "Iniciando...")

    @Test
    fun parseDownloadStage_extractionLines() {
        val lines = listOf(
            "[youtube] Extracting URL: https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            "[youtube] dQw4w9WgXcQ: Downloading webpage",
            "[twitter] 123456789: Downloading guest token",
            "[Instagram] C12345: Downloading JSON metadata",
            "[generic] Extracting URL: https://example.com/video",
            "[tiktok] 987654: Downloading video webpage",
        )
        for (line in lines) {
            val stage = parseDownloadStage(line, initialStage)
            assertNotNull("Expected stage for: $line", stage)
            assertEquals("Analizando enlace", stage!!.title)
            assertFalse(stage.isDeterminate)
        }
    }

    @Test
    fun parseDownloadStage_infoLines() {
        val thumb = parseDownloadStage("[info] Downloading video thumbnail 41 ...", initialStage)
        assertEquals("Descargando portada", thumb?.title)
        assertFalse(thumb!!.isDeterminate)

        val subs = parseDownloadStage("[info] Writing video subtitles to: video.es.vtt", initialStage)
        assertEquals("Descargando subtítulos", subs?.title)
        assertFalse(subs!!.isDeterminate)

        val fmt = parseDownloadStage("[info] dQw4w9WgXcQ: Downloading 1 format(s): 137+140", initialStage)
        assertEquals("Preparando descarga", fmt?.title)
        assertFalse(fmt!!.isDeterminate)
    }

    @Test
    fun parseDownloadStage_playlistItems() {
        val stage = parseDownloadStage("[download] Downloading item 2 of 5", initialStage)
        assertEquals("Descargando playlist", stage?.title)
        assertEquals("Elemento 2 de 5", stage?.detail)
        assertFalse(stage!!.isDeterminate)

        assertEquals(2 to 5, parsePlaylistItemLine("[download] Downloading item 2 of 5"))
        assertEquals(3 to 12, parsePlaylistItemLine("[download] Downloading video 3 of 12"))
        assertEquals(4 to null, parsePlaylistItemLine("[download] Downloading item 4"))
        assertNull(parsePlaylistItemLine("[download] Downloading item 1 of 1"))
        assertNull(parsePlaylistItemLine("[download] Downloading playlist: Mi lista"))

        assertEquals("Playlist · 2 de 5", PlaylistProgress(2, 5).badgeLabel())
        assertEquals("Playlist · #4", PlaylistProgress(4, null).badgeLabel())

        assertEquals("Mi canción", parseItemTitleLine("ITEM_TITLE|Mi canción"))
        assertNull(parseItemTitleLine("ITEM_TITLE|NA"))
        assertNull(parseItemTitleLine("ITEM_TITLE|  "))
    }

    @Test
    fun parseDownloadStage_destinationVideoAndAudioAndExtras() {
        val video = parseDownloadStage("[download] Destination: /tmp/work/video.f137.mp4", initialStage)
        assertEquals("Descargando video", video?.title)
        assertTrue(video!!.isDeterminate)
        assertTrue(isDestinationLine("[download] Destination: /tmp/work/video.f137.mp4"))

        val audioExts = listOf("m4a", "mp3", "opus", "ogg", "wav", "flac", "aac", "weba")
        for (ext in audioExts) {
            val audio = parseDownloadStage("[download] Destination: /tmp/work/track.f140.$ext", initialStage)
            assertEquals("Descargando audio", audio?.title)
            assertTrue("Audio should be determinate for .$ext", audio!!.isDeterminate)
        }

        val sub = parseDownloadStage("[download] Destination: /tmp/work/video.es.vtt", initialStage)
        assertEquals("Descargando subtítulos", sub?.title)
        assertFalse(sub!!.isDeterminate)

        val img = parseDownloadStage("[download] Destination: /tmp/work/thumb.webp", initialStage)
        assertEquals("Descargando portada", img?.title)
        assertFalse(img!!.isDeterminate)
    }

    @Test
    fun parseDownloadStage_youtubeWebmAudioAndAudioOnlyMode() {
        val ytAudioWebm = parseDownloadStage(
            "[download] Destination: /tmp/work/song.f251.webm",
            initialStage,
        )
        assertEquals("Descargando audio", ytAudioWebm?.title)
        assertEquals("Descargando pista de audio...", ytAudioWebm?.detail)
        assertTrue(ytAudioWebm!!.isDeterminate)

        val ytAudioWebm249 = parseDownloadStage(
            "[download] Destination: /tmp/work/song.f249.webm",
            initialStage,
        )
        assertEquals("Descargando audio", ytAudioWebm249?.title)
        assertTrue(ytAudioWebm249!!.isDeterminate)

        val genericWebmVideo = parseDownloadStage(
            "[download] Destination: /tmp/work/video.f313.webm",
            initialStage,
            isAudioOnly = false,
        )
        assertEquals("Descargando video", genericWebmVideo?.title)

        val audioOnlyWebm = parseDownloadStage(
            "[download] Destination: /tmp/work/track.webm",
            initialStage,
            isAudioOnly = true,
        )
        assertEquals("Descargando audio", audioOnlyWebm?.title)
        assertTrue(audioOnlyWebm!!.isDeterminate)

        // Subtitles and thumbnails must still take precedence even in AudioOnly mode
        val audioOnlySub = parseDownloadStage(
            "[download] Destination: /tmp/work/track.es.vtt",
            initialStage,
            isAudioOnly = true,
        )
        assertEquals("Descargando subtítulos", audioOnlySub?.title)
        assertFalse(audioOnlySub!!.isDeterminate)

        val audioOnlyThumb = parseDownloadStage(
            "[download] Destination: /tmp/work/cover.webp",
            initialStage,
            isAudioOnly = true,
        )
        assertEquals("Descargando portada", audioOnlyThumb?.title)
        assertFalse(audioOnlyThumb!!.isDeterminate)
    }

    @Test
    fun parseDownloadStage_alreadyDownloaded() {
        val stage = parseDownloadStage(
            "[download] /tmp/work/video.mp4 has already been downloaded",
            initialStage,
        )
        assertEquals("Verificando archivo", stage?.title)
        assertFalse(stage!!.isDeterminate)
    }

    @Test
    fun parseDownloadStage_postProcessingStages() {
        val merger = parseDownloadStage("[Merger] Merging formats into \"output.mp4\"", initialStage)
        assertEquals("Uniendo archivos", merger?.title)
        assertFalse(merger!!.isDeterminate)

        val remux = parseDownloadStage("[VideoRemuxer] Remuxing video from webm to mp4", initialStage)
        assertEquals("Empaquetando video", remux?.title)
        assertFalse(remux!!.isDeterminate)

        val convertGif = parseDownloadStage(
            "[VideoConvertor] Converting video from mp4 to gif; Destination: clip.gif",
            initialStage,
        )
        assertEquals("Convirtiendo a GIF", convertGif?.title)
        assertFalse(convertGif!!.isDeterminate)

        val convertVideo = parseDownloadStage(
            "[VideoConvertor] Converting video from mkv to mp4",
            initialStage,
        )
        assertEquals("Convirtiendo video", convertVideo?.title)
        assertFalse(convertVideo!!.isDeterminate)

        val extractAudio = parseDownloadStage("[ExtractAudio] Destination: song.mp3", initialStage)
        assertEquals("Convirtiendo audio", extractAudio?.title)
        assertFalse(extractAudio!!.isDeterminate)

        val sponsor = parseDownloadStage("[SponsorBlock] Fetching SponsorBlock segments", initialStage)
        assertEquals("Quitando segmentos", sponsor?.title)
        assertFalse(sponsor!!.isDeterminate)

        val chapters = parseDownloadStage("[ModifyChapters] Removing chapters", initialStage)
        assertEquals("Quitando segmentos", chapters?.title)

        val embedSub = parseDownloadStage("[EmbedSubtitle] Embedding subtitles in \"video.mp4\"", initialStage)
        assertEquals("Incrustando subtítulos", embedSub?.title)

        val thumbConvert = parseDownloadStage("[ThumbnailsConvertor] Converting thumbnail to png", initialStage)
        assertEquals("Incrustando portada", thumbConvert?.title)

        val embedThumb = parseDownloadStage("[EmbedThumbnail] mutagen: Adding thumbnail to file", initialStage)
        assertEquals("Incrustando portada", embedThumb?.title)

        val metadata = parseDownloadStage("[Metadata] Adding metadata to \"video.mp4\"", initialStage)
        assertEquals("Guardando metadatos", metadata?.title)

        val fixupM4a = parseDownloadStage("[FixupM4a] Correcting container of \"audio.m4a\"", initialStage)
        assertEquals("Ajustando archivo", fixupM4a?.title)

        val fixupMp4 = parseDownloadStage("[FixupMp4] Fixing mp4 container", initialStage)
        assertEquals("Ajustando archivo", fixupMp4?.title)

        val moveFiles = parseDownloadStage("[MoveFiles] Moving file to final destination", initialStage)
        assertEquals("Guardando archivo", moveFiles?.title)

        val jsChallenge = parseDownloadStage(
            "[youtube] [jsc:quickjs] Solving JS challenges using quickjs",
            initialStage,
        )
        assertEquals("Procesando contenido", jsChallenge?.title)
        assertFalse(jsChallenge!!.isDeterminate)
    }

    @Test
    fun parseDownloadStage_ignoresRegularProgressAndDebugLines() {
        assertNull(parseDownloadStage("[download]  42.3% of   10.00MiB at    2.10MiB/s ETA 00:03", initialStage))
        assertNull(parseDownloadStage("[debug] Command-line config: []", initialStage))
        assertNull(parseDownloadStage("", initialStage))
        assertNull(parseDownloadStage("   ", initialStage))
    }

    @Test
    fun formatEta_formatsSecondsAndMinutes() {
        assertEquals("0s", formatEta(0L))
        assertEquals("45s", formatEta(45L))
        assertEquals("1:05", formatEta(65L))
        assertEquals("12:00", formatEta(720L))
    }

    @Test
    fun resolveTrimmedOutputFileName_handlesCustomAndDefaultNames() {
        assertEquals(
            "clip_recorte.mp4",
            StickerConverter.resolveTrimmedOutputFileName(null, "clip", "mp4"),
        )
        assertEquals(
            "clip_recorte.gif",
            StickerConverter.resolveTrimmedOutputFileName("   ", "clip", "gif"),
        )
        assertEquals(
            "mi_video.mp4",
            StickerConverter.resolveTrimmedOutputFileName("mi_video", "clip", "mp4"),
        )
        assertEquals(
            "mi_video.mp4",
            StickerConverter.resolveTrimmedOutputFileName("mi_video.mp4", "clip", "mp4"),
        )
        assertEquals(
            "mi_video.mp4",
            StickerConverter.resolveTrimmedOutputFileName("mi_video.webm", "clip", "mp4"),
        )
        assertEquals(
            "animacion.gif",
            StickerConverter.resolveTrimmedOutputFileName("animacion", "clip", "gif"),
        )
    }
}
