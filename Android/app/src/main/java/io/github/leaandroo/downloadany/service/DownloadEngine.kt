package io.github.leaandroo.downloadany.service

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.github.leaandroo.downloadany.BuildConfig
import io.github.leaandroo.downloadany.core.CookiesManager
import io.github.leaandroo.downloadany.core.DetectedPlatform
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.core.DownloadMode
import io.github.leaandroo.downloadany.core.VideoContainer
import io.github.leaandroo.downloadany.core.VideoQuality
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import io.github.leaandroo.downloadany.stickers.ExclusiveOperationGate
import io.github.leaandroo.downloadany.stickers.StickerConverter
import io.github.leaandroo.downloadany.stickers.StickerPackStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

sealed class RuntimeState {
    data object Preparing : RuntimeState()
    data object Ready : RuntimeState()
    data class Failed(val message: String) : RuntimeState()
}

data class SavedFileRef(
    val uriString: String,
    val fileName: String,
    val mimeType: String,
)

sealed class DownloadStatus {
    data object Idle : DownloadStatus()
    data object Running : DownloadStatus()
    data class Success(
        val message: String,
        val savedFiles: List<SavedFileRef> = emptyList(),
        val stickerCreated: Boolean = false,
    ) : DownloadStatus()
    data class PendingStickerTrim(
        val sourceFilePath: String,
        val durationMs: Long,
    ) : DownloadStatus()
    data class Error(
        val message: String,
        val isCancelled: Boolean = false,
        val errorLogSaved: Boolean = false,
    ) : DownloadStatus()
}

sealed class UpdateStatus {
    data object Idle : UpdateStatus()
    data object Updating : UpdateStatus()
    data class Success(
        val message: String,
        val apkPath: String? = null,
        val manualReleaseUrl: String? = null,
    ) : UpdateStatus()
    data class Error(val message: String) : UpdateStatus()
}

data class DownloadStage(
    val title: String,
    val detail: String = "",
    val isDeterminate: Boolean = false,
)

data class PlaylistProgress(
    val current: Int,
    val total: Int? = null,
    val currentTitle: String? = null,
) {
    fun badgeLabel(): String = if (total != null) {
        "Playlist · $current de $total"
    } else {
        "Playlist · #$current"
    }
}

private val AUDIO_EXTENSIONS = setOf("m4a", "mp3", "opus", "ogg", "wav", "flac", "aac", "weba")
private val SUBTITLE_EXTENSIONS = setOf("vtt", "srt", "ass", "lrc")
private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")
private val YOUTUBE_AUDIO_SUFFIXES = listOf(
    ".f249.webm",
    ".f250.webm",
    ".f251.webm",
    ".f600.webm",
    ".f139.m4a",
    ".f140.m4a",
    ".f141.m4a",
    ".f256.m4a",
    ".f258.m4a",
    ".f599.m4a",
)
private val PLAYLIST_ITEM_REGEX = Regex(
    """^\[download]\s+Downloading (?:item|video)\s+(\d+)(?:\s+of\s+(\d+))?\b""",
    RegexOption.IGNORE_CASE,
)
private val TAG_PREFIX_REGEX = Regex("""^\[([A-Za-z0-9:_.-]+)]\s*(.*)$""")
private val KNOWN_EXTRACTOR_PREFIXES = listOf(
    "youtube",
    "twitter",
    "instagram",
    "generic",
    "tiktok",
    "facebook",
    "reddit",
    "twitch",
    "vimeo",
    "soundcloud",
    "threads",
    "bluesky",
)

internal fun isDestinationLine(line: String): Boolean {
    return line.trim().startsWith("[download] Destination:", ignoreCase = true)
}

internal fun parsePlaylistItemLine(line: String): Pair<Int, Int?>? {
    val trimmed = line.trim()
    val match = PLAYLIST_ITEM_REGEX.find(trimmed) ?: return null
    val current = match.groupValues[1].toIntOrNull() ?: return null
    if (current <= 0) return null
    val rawTotal = match.groupValues.getOrNull(2).orEmpty()
    val total = if (rawTotal.isNotEmpty()) {
        val parsed = rawTotal.toIntOrNull() ?: return null
        if (parsed <= 0) return null
        parsed
    } else {
        null
    }
    if (total == 1 && current == 1) return null
    return current to total
}

internal fun parseItemTitleLine(line: String): String? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("ITEM_TITLE|")) return null
    val title = trimmed.removePrefix("ITEM_TITLE|").trim()
    if (title.isEmpty() || title.equals("NA", ignoreCase = true)) return null
    return title
}

internal fun parseDownloadStage(
    line: String,
    currentStage: DownloadStage,
    isAudioOnly: Boolean = false,
): DownloadStage? {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return null

    PLAYLIST_ITEM_REGEX.find(trimmed)?.let { match ->
        val current = match.groupValues[1]
        val total = match.groupValues.getOrNull(2).orEmpty()
        val detail = if (total.isNotEmpty()) {
            "Elemento $current de $total"
        } else {
            "Elemento #$current"
        }
        return DownloadStage(
            title = "Descargando playlist",
            detail = detail,
            isDeterminate = false,
        )
    }

    if (trimmed.startsWith("[download] Destination:", ignoreCase = true)) {
        val rawPath = trimmed.substringAfter(':').trim()
        val fileName = rawPath.substringAfterLast('/').substringAfterLast('\\')
        val lowerFileName = fileName.lowercase(Locale.ROOT)
        val ext = lowerFileName.substringAfterLast('.', "")
        return when {
            ext in SUBTITLE_EXTENSIONS -> DownloadStage(
                title = "Descargando subtítulos",
                detail = "Descargando subtítulos...",
                isDeterminate = false,
            )

            ext in IMAGE_EXTENSIONS -> DownloadStage(
                title = "Descargando portada",
                detail = "Descargando miniatura...",
                isDeterminate = false,
            )

            ext in AUDIO_EXTENSIONS ||
                isAudioOnly ||
                YOUTUBE_AUDIO_SUFFIXES.any { lowerFileName.endsWith(it) } -> DownloadStage(
                title = "Descargando audio",
                detail = "Descargando pista de audio...",
                isDeterminate = true,
            )

            else -> DownloadStage(
                title = "Descargando video",
                detail = "Descargando video...",
                isDeterminate = true,
            )
        }
    }

    if (
        trimmed.startsWith("[download]", ignoreCase = true) &&
        trimmed.contains("has already been downloaded", ignoreCase = true)
    ) {
        return DownloadStage(
            title = "Verificando archivo",
            detail = "El archivo ya estaba descargado",
            isDeterminate = false,
        )
    }

    if (trimmed.startsWith("[info]", ignoreCase = true)) {
        return when {
            trimmed.contains("thumbnail", ignoreCase = true) -> DownloadStage(
                title = "Descargando portada",
                detail = "Descargando miniatura...",
                isDeterminate = false,
            )

            trimmed.contains("subtitle", ignoreCase = true) -> DownloadStage(
                title = "Descargando subtítulos",
                detail = "Descargando subtítulos...",
                isDeterminate = false,
            )

            trimmed.contains("Downloading", ignoreCase = true) -> DownloadStage(
                title = "Preparando descarga",
                detail = "Seleccionando la mejor calidad...",
                isDeterminate = false,
            )

            else -> null
        }
    }

    val tagMatch = TAG_PREFIX_REGEX.matchEntire(trimmed) ?: return null
    val rawTag = tagMatch.groupValues[1]
    val tagLower = rawTag.lowercase(Locale.ROOT)
    val rest = tagMatch.groupValues[2]

    return when {
        tagLower == "merger" -> DownloadStage(
            title = "Uniendo archivos",
            detail = "Uniendo video y audio...",
            isDeterminate = false,
        )

        tagLower == "videoremuxer" -> DownloadStage(
            title = "Empaquetando video",
            detail = "Ajustando el formato del video...",
            isDeterminate = false,
        )

        tagLower == "videoconvertor" -> if (trimmed.contains("gif", ignoreCase = true)) {
            DownloadStage(
                title = "Convirtiendo a GIF",
                detail = "Generando animación GIF...",
                isDeterminate = false,
            )
        } else {
            DownloadStage(
                title = "Convirtiendo video",
                detail = "Convirtiendo formato de video...",
                isDeterminate = false,
            )
        }

        tagLower == "extractaudio" -> DownloadStage(
            title = "Convirtiendo audio",
            detail = "Extrayendo y convirtiendo el audio...",
            isDeterminate = false,
        )

        tagLower == "sponsorblock" || tagLower == "modifychapters" -> DownloadStage(
            title = "Quitando segmentos",
            detail = "Eliminando segmentos patrocinados...",
            isDeterminate = false,
        )

        tagLower == "embedsubtitle" -> DownloadStage(
            title = "Incrustando subtítulos",
            detail = "Agregando subtítulos al video...",
            isDeterminate = false,
        )

        tagLower == "thumbnailsconvertor" || tagLower == "embedthumbnail" -> DownloadStage(
            title = "Incrustando portada",
            detail = "Agregando imagen de portada...",
            isDeterminate = false,
        )

        tagLower == "metadata" -> DownloadStage(
            title = "Guardando metadatos",
            detail = "Agregando información del archivo...",
            isDeterminate = false,
        )

        tagLower.startsWith("fixup") -> DownloadStage(
            title = "Ajustando archivo",
            detail = "Corrigiendo el contenedor final...",
            isDeterminate = false,
        )

        tagLower == "movefiles" -> DownloadStage(
            title = "Guardando archivo",
            detail = "Finalizando archivo...",
            isDeterminate = false,
        )

        tagLower == "download" || tagLower == "debug" -> null

        tagLower == "hlsnative" -> DownloadStage(
            title = "Preparando transmisión",
            detail = "Obteniendo segmentos del video...",
            isDeterminate = false,
        )

        trimmed.contains("solving js challenges", ignoreCase = true) -> DownloadStage(
            title = "Procesando contenido",
            detail = "Resolviendo verificación de YouTube...",
            isDeterminate = false,
        )

        KNOWN_EXTRACTOR_PREFIXES.any { prefix ->
            tagLower == prefix || tagLower.startsWith("$prefix:")
        } || rest.contains("webpage", ignoreCase = true) ||
            rest.contains("player", ignoreCase = true) ||
            rest.contains("api", ignoreCase = true) ||
            rest.contains("extracting", ignoreCase = true) ||
            rest.contains("json", ignoreCase = true) ||
            rest.contains("m3u8", ignoreCase = true) -> {
            if (
                currentStage.title == "Analizando enlace" &&
                currentStage.detail == "Obteniendo información del video..."
            ) {
                currentStage
            } else {
                DownloadStage(
                    title = "Analizando enlace",
                    detail = "Obteniendo información del video...",
                    isDeterminate = false,
                )
            }
        }

        else -> null
    }
}

internal fun formatEta(seconds: Long): String {
    val safe = seconds.coerceAtLeast(0L)
    val mins = safe / 60
    val secs = safe % 60
    return if (mins > 0) {
        String.format(Locale.US, "%d:%02d", mins, secs)
    } else {
        "${secs}s"
    }
}

/**
 * Pure transactional write helper used for MediaStore (`IS_PENDING = 1`) and SAF (`DocumentFile`)
 * exports. Guarantees [rollback] runs whenever opening the output stream returns `null`, writing
 * fails, or [commit] fails, preventing orphaned `IS_PENDING = 1` rows or 0-byte SAF documents.
 */
internal fun <T : Any, R> writeWithPendingRollback(
    createTarget: () -> T?,
    openOutputStream: (T) -> OutputStream?,
    writeContent: (OutputStream) -> Unit,
    commit: (T) -> R,
    rollback: (T) -> Unit,
    createFailureMessage: String,
    openStreamFailureMessage: String,
): R {
    val target = createTarget() ?: throw IOException(createFailureMessage)
    return try {
        val stream = openOutputStream(target) ?: throw IOException(openStreamFailureMessage)
        stream.use { out ->
            writeContent(out)
            out.flush()
        }
        commit(target)
    } catch (t: Throwable) {
        runCatching { rollback(target) }
        throw t
    }
}

data class DownloadEngineState(
    val runtimeState: RuntimeState = RuntimeState.Preparing,
    val downloadStatus: DownloadStatus = DownloadStatus.Idle,
    val updateStatus: UpdateStatus = UpdateStatus.Idle,
    val progressPercent: Float = 0f,
    val progressEtaSeconds: Long = -1L,
    val progressLine: String = "",
    val currentStage: DownloadStage = DownloadStage("Preparando descarga", "Iniciando..."),
    val playlistProgress: PlaylistProgress? = null,
    val isStickerConversion: Boolean = false,
    val logs: List<String> = emptyList(),
)

object DownloadEngine {

    private const val MAX_LOG_LINES = 400
    private const val YTDLP_LATEST_RELEASE_URL =
        "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
    private const val OP_DOWNLOAD = "download"
    private const val OP_UPDATE = "update"
    private const val OP_STICKER_TRIM = "sticker_trim"

    private class ActiveStickerTrim(
        val token: ExclusiveOperationGate.Token,
    ) {
        private val cancelledFlag = AtomicBoolean(false)
        private val cancelReasonRef = AtomicReference<String?>(null)
        private val jobRef = AtomicReference<Job?>(null)

        val isCancelled: Boolean
            get() = cancelledFlag.get()

        val cancelReason: String?
            get() = cancelReasonRef.get()

        fun attachJob(job: Job) {
            jobRef.set(job)
            if (cancelledFlag.get()) {
                job.cancel()
            }
        }

        fun cancel(reason: String? = null) {
            if (!reason.isNullOrBlank()) {
                cancelReasonRef.compareAndSet(null, reason)
            }
            cancelledFlag.set(true)
            jobRef.get()?.cancel()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadEngineState())
    val state: StateFlow<DownloadEngineState> = _state.asStateFlow()

    private val runtimeInitInProgress = AtomicBoolean(false)
    private val sessionTracker = DownloadSessionTracker<Job>()
    private val exclusiveGate = ExclusiveOperationGate()
    private val activeStickerTrim = AtomicReference<ActiveStickerTrim?>(null)

    internal fun hasActiveDownload(): Boolean = sessionTracker.hasRunningSession()

    fun hasActiveOperation(): Boolean =
        exclusiveGate.isBusy || sessionTracker.hasRunningSession() || activeStickerTrim.get() != null

    private fun updateStateIfSessionCurrent(
        session: DownloadSession<Job>,
        markEnded: Boolean = false,
        transform: (DownloadEngineState) -> DownloadEngineState,
    ) {
        if (markEnded) {
            sessionTracker.markWorkEnded(session)
        }
        if (sessionTracker.isCurrent(session)) {
            _state.update(transform)
        }
    }

    private fun updateStateForSession(
        session: DownloadSession<Job>?,
        markEnded: Boolean = false,
        transform: (DownloadEngineState) -> DownloadEngineState,
    ) {
        if (session != null) {
            updateStateIfSessionCurrent(session, markEnded = markEnded, transform = transform)
        } else {
            _state.update(transform)
        }
    }

    private fun markCancelled(session: DownloadSession<Job>) {
        val message = session.cancelReason?.takeIf { it.isNotBlank() } ?: "Descarga cancelada."
        updateStateIfSessionCurrent(session) {
            it.copy(
                isStickerConversion = false,
                downloadStatus = DownloadStatus.Error(
                    message = message,
                    isCancelled = true,
                ),
            )
        }
    }

    private fun markStickerTrimCancelled(trimExec: ActiveStickerTrim) {
        if (activeStickerTrim.get() !== trimExec) return
        val message = trimExec.cancelReason?.takeIf { it.isNotBlank() } ?: "Operación cancelada."
        _state.update {
            it.copy(
                isStickerConversion = false,
                downloadStatus = DownloadStatus.Error(
                    message = message,
                    isCancelled = true,
                ),
            )
        }
    }

    private fun DownloadEngineState.resetToIdle(): DownloadEngineState = copy(
        downloadStatus = DownloadStatus.Idle,
        progressPercent = 0f,
        progressEtaSeconds = -1L,
        playlistProgress = null,
        isStickerConversion = false,
        currentStage = DownloadStage("Preparando descarga", "Iniciando..."),
    )

    fun initRuntime(context: Context) {
        if (_state.value.runtimeState is RuntimeState.Ready) return
        if (!runtimeInitInProgress.compareAndSet(false, true)) return

        val appContext = context.applicationContext
        _state.update { it.copy(runtimeState = RuntimeState.Preparing) }

        scope.launch {
            try {
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                _state.update { it.copy(runtimeState = RuntimeState.Ready) }
            } catch (e: Exception) {
                runtimeInitInProgress.set(false)
                val detail = e.localizedMessage?.takeIf { it.isNotBlank() }
                    ?: e.javaClass.simpleName
                _state.update {
                    it.copy(
                        runtimeState = RuntimeState.Failed(
                            "No se pudo inicializar el motor de descargas: $detail",
                        ),
                    )
                }
            }
        }
    }

    fun startDownload(
        context: Context,
        rawUrl: String,
        config: DownloadConfig,
        downloadYoutubePlaylist: Boolean,
        asWhatsAppSticker: Boolean = false,
    ) {
        val gateToken = exclusiveGate.tryAcquire(OP_DOWNLOAD) ?: return
        var launched = false
        try {
            when (val runtime = _state.value.runtimeState) {
                is RuntimeState.Preparing -> {
                    _state.update {
                        it.copy(
                            logs = emptyList(),
                            downloadStatus = DownloadStatus.Error(
                                "El motor de descargas todavía se está preparando. Esperá unos segundos.",
                            ),
                        )
                    }
                    return
                }

                is RuntimeState.Failed -> {
                    _state.update {
                        it.copy(
                            logs = emptyList(),
                            downloadStatus = DownloadStatus.Error(runtime.message),
                        )
                    }
                    return
                }

                is RuntimeState.Ready -> Unit
            }

            val normalizedUrl = YtDlpConfigBuilder.normalizeUrl(rawUrl).getOrElse { err ->
                _state.update {
                    it.copy(
                        logs = emptyList(),
                        downloadStatus = DownloadStatus.Error(
                            err.message ?: "La URL no es válida.",
                        ),
                    )
                }
                return
            }

            val appContext = context.applicationContext
            val effectiveConfig = if (asWhatsAppSticker) {
                config.copy(
                    mode = DownloadMode.VideoAndAudio,
                    quality = VideoQuality.P720,
                    videoContainer = VideoContainer.Mp4,
                    downloadSubtitles = false,
                    embedSubtitles = false,
                    embedThumbnail = false,
                    embedMetadata = false,
                    noPlaylist = true,
                )
            } else {
                config.copy(noPlaylist = !downloadYoutubePlaylist)
            }
            val processId = "dl-${UUID.randomUUID()}"
            val session = sessionTracker.tryStartSession(processId) ?: return

            _state.update {
                it.copy(
                    downloadStatus = DownloadStatus.Running,
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    progressLine = "Iniciando descarga...",
                    currentStage = DownloadStage(
                        title = "Preparando descarga",
                        detail = "Iniciando...",
                        isDeterminate = false,
                    ),
                    playlistProgress = null,
                    isStickerConversion = false,
                    logs = emptyList(),
                )
            }

            DownloadForegroundService.start(appContext)

            val job = scope.launch {
                val workDir = File(appContext.cacheDir, "download-work/${UUID.randomUUID()}")
                try {
                    if (!workDir.mkdirs() && !workDir.isDirectory) {
                        throw IOException("No se pudo crear la carpeta temporal de descarga.")
                    }

                    updateStateIfSessionCurrent(session) {
                        it.copy(
                            currentStage = DownloadStage(
                                title = "Analizando enlace",
                                detail = "Verificando tipo de contenido...",
                                isDeterminate = false,
                            ),
                            progressPercent = 0f,
                            progressEtaSeconds = -1L,
                        )
                    }

                    // Direct `.gif` URLs and Tenor/Giphy pages bypass yt-dlp (which rejects `image/gif`).
                    val directGifUrl = resolveDirectGifUrl(normalizedUrl)
                    if (directGifUrl != null) {
                        if (session.isCancelled) throw CancellationException("Descarga cancelada.")
                        downloadDirectGifIntoWorkDir(directGifUrl, workDir, session)
                    } else {
                        val cookiesPath = CookiesManager.cookiesFilePath(appContext)
                        val shouldAutoGif = !asWhatsAppSticker &&
                            effectiveConfig.mode != DownloadMode.AudioOnly &&
                            effectiveConfig.videoContainer != VideoContainer.Gif &&
                            (
                                YtDlpConfigBuilder.isTwitterGifUrl(normalizedUrl) ||
                                    (
                                        DetectedPlatform.detect(normalizedUrl) == DetectedPlatform.Twitter &&
                                            isTwitterGifByMetadata(normalizedUrl, cookiesPath, session)
                                        )
                                )
                        val downloadConfig = if (shouldAutoGif) {
                            updateStateIfSessionCurrent(session) { current ->
                                current.copy(
                                    logs = appendLog(
                                        current.logs,
                                        "GIF de Twitter detectado: se descargará automáticamente en formato .gif.",
                                    ),
                                )
                            }
                            effectiveConfig.copy(videoContainer = VideoContainer.Gif)
                        } else {
                            effectiveConfig
                        }

                        if (session.isCancelled) throw CancellationException("Descarga cancelada.")

                        val request = YtDlpConfigBuilder.buildYoutubeDLRequest(
                            url = normalizedUrl,
                            config = downloadConfig,
                            workDirPath = workDir.absolutePath,
                            cookiesFilePath = cookiesPath,
                        )

                        val isAudioOnlyDownload = downloadConfig.mode == DownloadMode.AudioOnly
                        val detectedPlatform = DetectedPlatform.detect(normalizedUrl)
                        val isYouTube = detectedPlatform == DetectedPlatform.YouTube
                        val response = try {
                            YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                                handleYtDlpProgressLine(session, progress, etaInSeconds, line, isAudioOnlyDownload)
                            }
                        } catch (firstErr: Throwable) {
                            val combinedLogs = _state.value.logs.joinToString("\n").lowercase()
                            val errText = (firstErr.message.orEmpty() + "\n" + combinedLogs).lowercase()
                            val isAuthErr = errText.contains("sign in") ||
                                errText.contains("age-restricted") ||
                                errText.contains("private video") ||
                                errText.contains("members-only") ||
                                errText.contains("login required")
                            val twitterMediaRetry = if (
                                !session.isCancelled &&
                                detectedPlatform == DetectedPlatform.Twitter &&
                                errText.contains("is not a video")
                            ) {
                                YtDlpConfigBuilder.extractTwitterMediaIndex(normalizedUrl)
                            } else {
                                null
                            }
                            if (!session.isCancelled && isYouTube && errText.contains("http error 403") && !isAuthErr) {
                                updateStateIfSessionCurrent(session) { current ->
                                    current.copy(
                                        progressPercent = 0f,
                                        progressEtaSeconds = -1L,
                                        currentStage = DownloadStage(
                                            title = "Reintentando descarga",
                                            detail = "YouTube rechazó la conexión, reintentando automáticamente...",
                                            isDeterminate = false,
                                        ),
                                        logs = appendLog(
                                            current.logs,
                                            "YouTube devolvió HTTP 403; reintentando automáticamente con una extracción nueva...",
                                        ),
                                    )
                                }
                                delay(1_500L)
                                if (session.isCancelled) throw CancellationException("Descarga cancelada.")
                                val retryRequest = YtDlpConfigBuilder.buildYoutubeDLRequest(
                                    url = normalizedUrl,
                                    config = downloadConfig,
                                    workDirPath = workDir.absolutePath,
                                    cookiesFilePath = cookiesPath,
                                ).apply {
                                    addOption("--no-cache-dir")
                                }
                                YoutubeDL.getInstance().execute(retryRequest, processId) { progress, etaInSeconds, line ->
                                    handleYtDlpProgressLine(session, progress, etaInSeconds, line, isAudioOnlyDownload)
                                }
                            } else if (twitterMediaRetry != null) {
                                val (strippedUrl, mediaIdx) = twitterMediaRetry
                                updateStateIfSessionCurrent(session) { current ->
                                    current.copy(
                                        progressPercent = 0f,
                                        progressEtaSeconds = -1L,
                                        currentStage = DownloadStage(
                                            title = "Reintentando descarga",
                                            detail = "Obteniendo el archivo #$mediaIdx de la publicación...",
                                            isDeterminate = false,
                                        ),
                                        logs = appendLog(
                                            current.logs,
                                            "Reintentando publicación múltiple de Twitter seleccionando el elemento #$mediaIdx...",
                                        ),
                                    )
                                }
                                val retryRequest = YtDlpConfigBuilder.buildYoutubeDLRequest(
                                    url = strippedUrl,
                                    config = downloadConfig,
                                    workDirPath = workDir.absolutePath,
                                    cookiesFilePath = cookiesPath,
                                    overridePlaylistItem = mediaIdx,
                                )
                                YoutubeDL.getInstance().execute(retryRequest, processId) { progress, etaInSeconds, line ->
                                    handleYtDlpProgressLine(session, progress, etaInSeconds, line, isAudioOnlyDownload)
                                }
                            } else {
                                throw firstErr
                            }
                        }

                        if (session.isCancelled) {
                            markCancelled(session)
                            return@launch
                        }

                        if (response.exitCode != 0) {
                            val stderrLines = response.err.orEmpty()
                                .lineSequence()
                                .map { it.trim() }
                                .filter { it.isNotEmpty() }
                                .toList()
                            var finalLogs = _state.value.logs
                            for (line in stderrLines) {
                                if (finalLogs.lastOrNull() != line) {
                                    finalLogs = appendLog(finalLogs, line)
                                }
                            }
                            val savedLog = writeErrorLogFile(
                                context = appContext,
                                config = effectiveConfig,
                                url = normalizedUrl,
                                logs = finalLogs,
                            )
                            updateStateIfSessionCurrent(session, markEnded = true) { current ->
                                current.copy(
                                    logs = finalLogs,
                                    downloadStatus = DownloadStatus.Error(
                                        message = YtDlpConfigBuilder.classifyDownloadError(finalLogs),
                                        errorLogSaved = savedLog,
                                    ),
                                )
                            }
                            return@launch
                        }
                    }

                    if (session.isCancelled) {
                        markCancelled(session)
                        return@launch
                    }

                    val producedFiles = workDir.walkTopDown()
                        .filter { it.isFile && !DownloadHistoryStore.isTempDownloadArtifact(it.name) }
                        .toList()

                    if (producedFiles.isEmpty()) {
                        val savedLog = writeErrorLogFile(
                            context = appContext,
                            config = effectiveConfig,
                            url = normalizedUrl,
                            logs = _state.value.logs,
                        )
                        updateStateIfSessionCurrent(session, markEnded = true) {
                            it.copy(
                                downloadStatus = DownloadStatus.Error(
                                    message = "No se encontró ningún archivo descargado.",
                                    errorLogSaved = savedLog,
                                ),
                            )
                        }
                        return@launch
                    }

                    if (asWhatsAppSticker) {
                        val sourceFile = producedFiles.first()
                        updateStateIfSessionCurrent(session) {
                            it.copy(
                                progressPercent = 0f,
                                progressEtaSeconds = -1L,
                                currentStage = DownloadStage(
                                    title = "Creando sticker",
                                    detail = "Analizando duración del video...",
                                    isDeterminate = false,
                                ),
                            )
                        }
                        val durationMs = StickerConverter.probeDurationMs(sourceFile)
                        if (durationMs > StickerConverter.TRIM_THRESHOLD_MS) {
                            val stagingDir = File(appContext.cacheDir, "sticker-pending/${UUID.randomUUID()}")
                            stagingDir.mkdirs()
                            val stagedFile = File(stagingDir, sourceFile.name)
                            sourceFile.copyTo(stagedFile, overwrite = true)
                            updateStateIfSessionCurrent(session, markEnded = true) {
                                it.copy(
                                    progressPercent = 0f,
                                    progressEtaSeconds = -1L,
                                    progressLine = "Elegí el tramo de hasta 10 segundos para el sticker.",
                                    currentStage = DownloadStage(
                                        title = "Creando sticker",
                                        detail = "Elegí el tramo de hasta 10 segundos para el sticker.",
                                        isDeterminate = false,
                                    ),
                                    downloadStatus = DownloadStatus.PendingStickerTrim(
                                        sourceFilePath = stagedFile.absolutePath,
                                        durationMs = durationMs,
                                    ),
                                )
                            }
                            return@launch
                        }

                        convertAndStoreSticker(
                            appContext = appContext,
                            sourceFile = sourceFile,
                            workDir = workDir,
                            defaultErrorMessage = "No se pudo convertir el video en sticker para WhatsApp.",
                            errorLogConfig = effectiveConfig,
                            errorLogUrl = normalizedUrl,
                            session = session,
                            isCancelled = { session.isCancelled },
                        )
                        return@launch
                    }

                    updateStateIfSessionCurrent(session) {
                        it.copy(
                            currentStage = DownloadStage(
                                title = "Guardando archivo",
                                detail = "Guardando en tu dispositivo...",
                                isDeterminate = false,
                            ),
                            progressPercent = 0f,
                            progressEtaSeconds = -1L,
                        )
                    }

                    val savedFiles = exportDownloadedFiles(
                        context = appContext,
                        files = producedFiles,
                        config = effectiveConfig,
                    )
                    val successMsg = if (savedFiles.size == 1) {
                        "¡Descarga completada!"
                    } else {
                        "¡Descarga completada! (${savedFiles.size} archivos guardados)"
                    }

                    updateStateIfSessionCurrent(session, markEnded = true) {
                        it.copy(
                            progressPercent = 100f,
                            progressEtaSeconds = 0L,
                            downloadStatus = DownloadStatus.Success(
                                message = successMsg,
                                savedFiles = savedFiles,
                            ),
                        )
                    }
                } catch (_: YoutubeDL.CanceledException) {
                    markCancelled(session)
                } catch (_: CancellationException) {
                    markCancelled(session)
                } catch (e: Exception) {
                    if (session.isCancelled) {
                        markCancelled(session)
                    } else {
                        val errText = e.stackTraceToString().trim()
                        val shortErr = e.message?.trim().orEmpty()
                        var updatedLogs = _state.value.logs
                        if (shortErr.isNotEmpty()) {
                            updatedLogs = appendLog(updatedLogs, shortErr)
                        }
                        val logPayload = if (errText.isNotEmpty()) {
                            updatedLogs + errText
                        } else {
                            updatedLogs
                        }
                        val savedLog = writeErrorLogFile(
                            context = appContext,
                            config = effectiveConfig,
                            url = normalizedUrl,
                            logs = logPayload,
                        )
                        updateStateIfSessionCurrent(session, markEnded = true) { current ->
                            current.copy(
                                logs = updatedLogs,
                                downloadStatus = DownloadStatus.Error(
                                    message = YtDlpConfigBuilder.classifyDownloadError(updatedLogs),
                                    errorLogSaved = savedLog,
                                ),
                            )
                        }
                    }
                } finally {
                    sessionTracker.markWorkEnded(session)
                    workDir.deleteRecursively()
                    if (sessionTracker.finishSession(session)) {
                        DownloadForegroundService.stop(appContext)
                    }
                    exclusiveGate.release(gateToken)
                }
            }
            job.invokeOnCompletion {
                if (sessionTracker.finishSession(session)) {
                    DownloadForegroundService.stop(appContext)
                }
                exclusiveGate.release(gateToken)
            }
            launched = true
            sessionTracker.attachJob(session, job) { it.cancel() }
        } finally {
            if (!launched) {
                exclusiveGate.release(gateToken)
            }
        }
    }

    fun cancelDownload(reason: String? = null) {
        cancelActiveOperation(reason)
    }

    fun cancelActiveOperation(reason: String? = null) {
        val cancelledSession = sessionTracker.cancelActive(reason)
        if (cancelledSession != null) {
            markCancelled(cancelledSession.session)
            val pid = cancelledSession.processId
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
            scope.launch {
                repeat(6) {
                    delay(100L)
                    if (!sessionTracker.isCurrent(cancelledSession.session)) return@launch
                    runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
                }
            }
            cancelledSession.job?.cancel()
        }

        val trimExec = activeStickerTrim.get()
        if (trimExec != null) {
            trimExec.cancel(reason)
            markStickerTrimCancelled(trimExec)
        }
    }

    private suspend fun convertAndStoreSticker(
        appContext: Context,
        sourceFile: File,
        workDir: File,
        startSeconds: Float = 0f,
        durationSeconds: Float = StickerConverter.MAX_DURATION_SECONDS.toFloat(),
        defaultErrorMessage: String,
        errorLogConfig: DownloadConfig? = null,
        errorLogUrl: String? = null,
        session: DownloadSession<Job>? = null,
        isCancelled: () -> Boolean = { false },
    ) {
        currentCoroutineContext().ensureActive()
        if (session?.isCancelled == true || isCancelled()) {
            throw CancellationException("Operación cancelada.")
        }
        updateStateForSession(session) {
            it.copy(
                downloadStatus = DownloadStatus.Running,
                progressPercent = 0f,
                progressEtaSeconds = -1L,
                progressLine = "Optimizando animación y audio para WhatsApp...",
                currentStage = DownloadStage(
                    title = "Creando sticker",
                    detail = "Optimizando animación y audio para WhatsApp...",
                    isDeterminate = false,
                ),
                isStickerConversion = true,
            )
        }
        val converted = StickerConverter.convertFile(
            context = appContext,
            inputFile = sourceFile,
            workDir = workDir,
            startSeconds = startSeconds,
            requestedDurationSeconds = durationSeconds,
            isCancelled = { session?.isCancelled == true || isCancelled() },
        ) { logLine ->
            updateStateForSession(session) { current ->
                current.copy(
                    progressLine = logLine,
                    currentStage = DownloadStage(
                        title = "Creando sticker",
                        detail = logLine,
                        isDeterminate = false,
                    ),
                    logs = appendLog(current.logs, logLine),
                )
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            val msg = err.message?.takeIf { it.isNotBlank() } ?: defaultErrorMessage
            val finalLogs = if (errorLogConfig != null && errorLogUrl != null) {
                appendLog(_state.value.logs, msg)
            } else {
                _state.value.logs
            }
            val savedLog = if (errorLogConfig != null && errorLogUrl != null) {
                writeErrorLogFile(
                    context = appContext,
                    config = errorLogConfig,
                    url = errorLogUrl,
                    logs = finalLogs,
                )
            } else {
                false
            }
            updateStateForSession(session, markEnded = true) {
                it.copy(
                    isStickerConversion = false,
                    logs = finalLogs,
                    downloadStatus = DownloadStatus.Error(
                        message = msg,
                        errorLogSaved = savedLog,
                    ),
                )
            }
            return
        }

        currentCoroutineContext().ensureActive()
        if (session?.isCancelled == true || isCancelled()) {
            throw CancellationException("Operación cancelada.")
        }

        val addedEntry = StickerPackStore.addSticker(
            context = appContext,
            webpTempFile = converted.webpFile,
            opusTempFile = converted.opusFile,
            fps = converted.fps,
            internalSizePx = converted.internalSizePx,
            durationSeconds = converted.durationSeconds,
            webpQuality = converted.webpQuality,
        ).getOrElse { err ->
            if (err is CancellationException) throw err
            val msg = err.message?.takeIf { it.isNotBlank() }
                ?: "No se pudo guardar el sticker en el paquete."
            updateStateForSession(session, markEnded = true) {
                it.copy(
                    isStickerConversion = false,
                    downloadStatus = DownloadStatus.Error(message = msg),
                )
            }
            return
        }

        val hasAudio = addedEntry.soundFileName != null
        updateStateForSession(session, markEnded = true) {
            it.copy(
                progressPercent = 100f,
                progressEtaSeconds = -1L,
                isStickerConversion = false,
                downloadStatus = DownloadStatus.Success(
                    message = if (hasAudio) {
                        "Se agregó a tu paquete de WhatsApp (con audio)."
                    } else {
                        "Se agregó a tu paquete de WhatsApp (sin audio)."
                    },
                    stickerCreated = true,
                ),
            )
        }
    }

    fun finalizePendingStickerTrim(
        context: Context,
        sourceFilePath: String,
        startSeconds: Float,
        durationSeconds: Float,
    ) {
        val gateToken = exclusiveGate.tryAcquire(OP_STICKER_TRIM) ?: return
        val appContext = context.applicationContext
        val sourceFile = File(sourceFilePath)
        val trimExec = ActiveStickerTrim(gateToken)
        activeStickerTrim.set(trimExec)

        _state.update {
            it.copy(
                downloadStatus = DownloadStatus.Running,
                progressPercent = 0f,
                progressEtaSeconds = -1L,
                progressLine = "Optimizando animación y audio para WhatsApp...",
                currentStage = DownloadStage(
                    title = "Creando sticker",
                    detail = "Optimizando animación y audio para WhatsApp...",
                    isDeterminate = false,
                ),
                isStickerConversion = true,
            )
        }

        val cleanupCompleted = AtomicBoolean(false)
        fun finalizeOwnerResources() {
            if (!cleanupCompleted.compareAndSet(false, true)) return
            val parentDir = sourceFile.parentFile
            if (parentDir != null) {
                scope.launch(Dispatchers.IO) {
                    runCatching { parentDir.deleteRecursively() }
                }
            }
            activeStickerTrim.compareAndSet(trimExec, null)
            exclusiveGate.release(gateToken)
        }

        val job = scope.launch {
            val workDir = File(appContext.cacheDir, "sticker-trim-work/${UUID.randomUUID()}")
            try {
                currentCoroutineContext().ensureActive()
                if (trimExec.isCancelled) throw CancellationException("Operación cancelada.")
                workDir.mkdirs()
                convertAndStoreSticker(
                    appContext = appContext,
                    sourceFile = sourceFile,
                    workDir = workDir,
                    startSeconds = startSeconds,
                    durationSeconds = durationSeconds,
                    defaultErrorMessage = "No se pudo convertir el tramo elegido a sticker.",
                    isCancelled = { trimExec.isCancelled },
                )
            } catch (_: CancellationException) {
                markStickerTrimCancelled(trimExec)
            } catch (e: Exception) {
                if (trimExec.isCancelled) {
                    markStickerTrimCancelled(trimExec)
                } else {
                    val msg = e.message?.takeIf { it.isNotBlank() }
                        ?: "No se pudo convertir el tramo elegido a sticker."
                    if (activeStickerTrim.get() === trimExec) {
                        _state.update {
                            it.copy(
                                isStickerConversion = false,
                                downloadStatus = DownloadStatus.Error(message = msg),
                            )
                        }
                    }
                }
            } finally {
                workDir.deleteRecursively()
                finalizeOwnerResources()
            }
        }
        job.invokeOnCompletion {
            if (trimExec.isCancelled) {
                markStickerTrimCancelled(trimExec)
            }
            finalizeOwnerResources()
        }
        trimExec.attachJob(job)
    }

    fun cancelPendingStickerTrim(sourceFilePath: String) {
        if (exclusiveGate.isBusy) return
        _state.update {
            if (it.downloadStatus is DownloadStatus.PendingStickerTrim) {
                it.resetToIdle()
            } else {
                it
            }
        }
        val parentDir = File(sourceFilePath).parentFile ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { parentDir.deleteRecursively() }
        }
    }

    suspend fun checkForYtDlpUpdate(context: Context): String? = withContext(Dispatchers.IO) {
        runCatching {
            val installedVersion = YoutubeDL.getInstance()
                .version(context.applicationContext)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return@runCatching null
            val remoteTag = AppUpdater.fetchLatestReleaseTag(YTDLP_LATEST_RELEASE_URL)
                ?: return@runCatching null
            if (isNewerYtDlpVersion(installedVersion, remoteTag)) remoteTag else null
        }.getOrNull()
    }

    fun startUpdate(context: Context) {
        val gateToken = exclusiveGate.tryAcquire(OP_UPDATE) ?: run {
            if (
                exclusiveGate.currentOperationName != OP_UPDATE &&
                _state.value.updateStatus !is UpdateStatus.Updating
            ) {
                _state.update {
                    it.copy(
                        updateStatus = UpdateStatus.Error(
                            "Hay otra operación en curso. Esperá a que termine para actualizar.",
                        ),
                    )
                }
            }
            return
        }

        var launched = false
        try {
            when (val runtime = _state.value.runtimeState) {
                is RuntimeState.Preparing -> {
                    _state.update {
                        it.copy(
                            updateStatus = UpdateStatus.Error(
                                "El motor todavía se está preparando. Esperá unos segundos.",
                            ),
                        )
                    }
                    return
                }

                is RuntimeState.Failed -> {
                    _state.update {
                        it.copy(updateStatus = UpdateStatus.Error(runtime.message))
                    }
                    return
                }

                is RuntimeState.Ready -> Unit
            }

            val appContext = context.applicationContext
            _state.update { it.copy(updateStatus = UpdateStatus.Updating, logs = emptyList()) }

            val job = scope.launch {
                try {
                    _state.update {
                        it.copy(logs = appendLog(it.logs, "Buscando actualizaciones del motor interno..."))
                    }
                    val ytDlpStatus = YoutubeDL.getInstance().updateYoutubeDL(appContext)
                    val ytDlpLog = when (ytDlpStatus) {
                        YoutubeDL.UpdateStatus.DONE -> "Motor interno actualizado."
                        YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "El motor interno ya está al día."
                        null -> "No se pudo verificar el estado del motor interno."
                    }
                    _state.update { it.copy(logs = appendLog(it.logs, ytDlpLog)) }

                    val appResult = AppUpdater.checkAndDownloadApk(
                        context = appContext,
                        currentVersion = BuildConfig.VERSION_NAME,
                    ) { logLine ->
                        _state.update { current ->
                            current.copy(logs = appendLog(current.logs, logLine))
                        }
                    }

                    val nextStatus = when (appResult) {
                        is AppUpdateCheckResult.ApkDownloaded -> UpdateStatus.Success(
                            message = "Nueva versión ${appResult.version} lista para instalar.",
                            apkPath = appResult.apkPath,
                        )

                        is AppUpdateCheckResult.ManualDownload -> UpdateStatus.Success(
                            message = "Nueva versión ${appResult.version} disponible en GitHub.",
                            manualReleaseUrl = appResult.releaseUrl,
                        )

                        AppUpdateCheckResult.UpToDate -> {
                            if (ytDlpStatus == YoutubeDL.UpdateStatus.DONE) {
                                UpdateStatus.Success(
                                    "Motor actualizado y app al día (v${BuildConfig.VERSION_NAME}).",
                                )
                            } else {
                                UpdateStatus.Success(
                                    "Ya tenés la última versión de la app y del motor.",
                                )
                            }
                        }
                    }

                    _state.update { it.copy(updateStatus = nextStatus) }
                } catch (ce: CancellationException) {
                    _state.update {
                        it.copy(updateStatus = UpdateStatus.Error("Actualización cancelada."))
                    }
                    throw ce
                } catch (e: Exception) {
                    val detail = e.localizedMessage?.takeIf { it.isNotBlank() }
                        ?: "revisá tu conexión a internet"
                    _state.update { current ->
                        current.copy(
                            logs = appendLog(current.logs, "Error al actualizar: $detail"),
                            updateStatus = UpdateStatus.Error("No se pudo actualizar: $detail"),
                        )
                    }
                } finally {
                    exclusiveGate.release(gateToken)
                }
            }
            job.invokeOnCompletion { exclusiveGate.release(gateToken) }
            launched = true
        } finally {
            if (!launched) {
                exclusiveGate.release(gateToken)
            }
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun dismissDownloadStatus() {
        _state.update {
            if (it.downloadStatus is DownloadStatus.Success ||
                it.downloadStatus is DownloadStatus.Error
            ) {
                it.resetToIdle()
            } else {
                it
            }
        }
    }

    private fun isTwitterGifByMetadata(
        url: String,
        cookiesFilePath: String?,
        session: DownloadSession<Job>,
    ): Boolean {
        if (session.isCancelled) return false
        return runCatching {
            val probeRequest = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--playlist-items", "1")
                addOption("--skip-download")
                addOption("--dump-single-json")
                if (!cookiesFilePath.isNullOrBlank()) {
                    addOption("--cookies", cookiesFilePath)
                }
            }
            val response = YoutubeDL.getInstance().execute(probeRequest, session.processId)
            YtDlpConfigBuilder.isTwitterGifUrl(response.out.orEmpty())
        }.getOrDefault(false)
    }

    private fun queryFinalDisplayName(
        resolver: ContentResolver,
        uri: Uri,
        fallbackName: String,
    ): String {
        return runCatching {
            resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    cursor.getString(nameIdx)?.takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }
        }.getOrNull() ?: fallbackName
    }

    private fun writeErrorLogFile(
        context: Context,
        config: DownloadConfig,
        url: String,
        logs: List<String>,
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val content = buildString {
            appendLine("Download Any - Registro de error")
            appendLine("URL: $url")
            appendLine("Fecha (ms): ${System.currentTimeMillis()}")
            appendLine("----------------------------------------")
            if (logs.isEmpty()) {
                appendLine("(Sin salida registrada)")
            } else {
                for (line in logs) {
                    appendLine(line)
                }
            }
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        val fileName = "error-log.txt"

        // 1. SAF folder if configured
        val treeUriRaw = config.outputTreeUri.trim()
        if (treeUriRaw.isNotEmpty()) {
            val savedSaf = runCatching {
                val rootDoc = DocumentFile.fromTreeUri(appContext, Uri.parse(treeUriRaw))
                    ?: return@runCatching false
                runCatching { rootDoc.findFile(fileName)?.delete() }
                writeWithPendingRollback(
                    createTarget = { rootDoc.createFile("text/plain", fileName) },
                    openOutputStream = { doc -> appContext.contentResolver.openOutputStream(doc.uri) },
                    writeContent = { out -> out.write(bytes) },
                    commit = { true },
                    rollback = { doc -> doc.delete() },
                    createFailureMessage = "No se pudo crear $fileName en la carpeta seleccionada.",
                    openStreamFailureMessage = "No se pudo escribir $fileName en la carpeta seleccionada.",
                )
            }.getOrDefault(false)
            if (savedSaf) return true
        }

        // 2. MediaStore Downloads/DownloadAny on Android 10+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val savedMediaStore = runCatching {
                val resolver = appContext.contentResolver
                val baseRelPath = "${Environment.DIRECTORY_DOWNLOADS}/${DownloadHistoryStore.DOWNLOADS_SUBFOLDER}"
                val relPathWithSlash = "$baseRelPath/"
                runCatching {
                    resolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)",
                        arrayOf(fileName, relPathWithSlash, baseRelPath),
                    )
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, baseRelPath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                writeWithPendingRollback(
                    createTarget = {
                        resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    },
                    openOutputStream = { uri ->
                        resolver.openOutputStream(uri)
                    },
                    writeContent = { out ->
                        out.write(bytes)
                    },
                    commit = { uri ->
                        val updatedRows = resolver.update(
                            uri,
                            ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                            null,
                            null,
                        )
                        if (updatedRows <= 0) {
                            throw IOException("No se pudo publicar $fileName en MediaStore.")
                        }
                        queryFinalDisplayName(resolver, uri, fileName)
                        true
                    },
                    rollback = { uri ->
                        resolver.delete(uri, null, null)
                    },
                    createFailureMessage = "No se pudo crear $fileName en MediaStore.",
                    openStreamFailureMessage = "No se pudo escribir $fileName en MediaStore.",
                )
            }.getOrDefault(false)
            if (savedMediaStore) return true
        }

        // 3. Legacy Downloads (API < 29) or app-private external fallback
        return runCatching {
            val targetDir = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                val downloadsDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    DownloadHistoryStore.DOWNLOADS_SUBFOLDER,
                )
                if (downloadsDir.exists() || downloadsDir.mkdirs()) {
                    downloadsDir
                } else {
                    appContext.getExternalFilesDir(null) ?: appContext.filesDir
                }
            } else {
                appContext.getExternalFilesDir(null) ?: appContext.filesDir
            }
            File(targetDir, fileName).writeBytes(bytes)
            true
        }.getOrDefault(false)
    }

    private fun appendLog(existing: List<String>, line: String): List<String> {
        val next = existing + line
        return if (next.size > MAX_LOG_LINES) {
            next.subList(next.size - MAX_LOG_LINES, next.size)
        } else {
            next
        }
    }

    fun exportFileToDownloads(
        context: Context,
        file: File,
        config: DownloadConfig,
    ): SavedFileRef {
        return exportDownloadedFiles(
            context = context.applicationContext,
            files = listOf(file),
            config = config,
        ).first()
    }

    private fun exportDownloadedFiles(
        context: Context,
        files: List<File>,
        config: DownloadConfig,
    ): List<SavedFileRef> {
        val appContext = context.applicationContext ?: context
        val saved = mutableListOf<SavedFileRef>()
        val treeUriRaw = config.outputTreeUri.trim()

        try {
            if (treeUriRaw.isNotEmpty()) {
                val treeUri = Uri.parse(treeUriRaw)
                val rootDoc = DocumentFile.fromTreeUri(appContext, treeUri)
                    ?: throw IOException("No se pudo acceder a la carpeta seleccionada.")

                for (file in files) {
                    val mimeType = DownloadHistoryStore.guessMimeFromName(file.name)
                    val savedRef = writeWithPendingRollback(
                        createTarget = {
                            rootDoc.createFile(mimeType, file.name)
                        },
                        openOutputStream = { targetDoc ->
                            appContext.contentResolver.openOutputStream(targetDoc.uri)
                        },
                        writeContent = { out ->
                            file.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        },
                        commit = { targetDoc ->
                            val fallbackName = targetDoc.name?.takeIf { it.isNotBlank() } ?: file.name
                            val finalName = queryFinalDisplayName(
                                appContext.contentResolver,
                                targetDoc.uri,
                                fallbackName,
                            )
                            SavedFileRef(targetDoc.uri.toString(), finalName, mimeType)
                        },
                        rollback = { targetDoc ->
                            targetDoc.delete()
                        },
                        createFailureMessage = "No se pudo crear el archivo ${file.name} en la carpeta elegida.",
                        openStreamFailureMessage = "No se pudo escribir el archivo ${file.name}.",
                    )
                    saved.add(savedRef)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = appContext.contentResolver
                for (file in files) {
                    val mimeType = DownloadHistoryStore.guessMimeFromName(file.name)
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                        put(
                            MediaStore.MediaColumns.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DOWNLOADS}/${DownloadHistoryStore.DOWNLOADS_SUBFOLDER}",
                        )
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }

                    val savedRef = writeWithPendingRollback(
                        createTarget = {
                            resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        },
                        openOutputStream = { itemUri ->
                            resolver.openOutputStream(itemUri)
                        },
                        writeContent = { out ->
                            file.inputStream().use { input ->
                                input.copyTo(out)
                            }
                        },
                        commit = { itemUri ->
                            val publishValues = ContentValues().apply {
                                put(MediaStore.MediaColumns.IS_PENDING, 0)
                            }
                            val updatedRows = resolver.update(itemUri, publishValues, null, null)
                            if (updatedRows <= 0) {
                                throw IOException("No se pudo finalizar el guardado de ${file.name} en Descargas.")
                            }
                            val finalName = queryFinalDisplayName(resolver, itemUri, file.name)
                            SavedFileRef(itemUri.toString(), finalName, mimeType)
                        },
                        rollback = { itemUri ->
                            resolver.delete(itemUri, null, null)
                        },
                        createFailureMessage = "No se pudo guardar ${file.name} en Descargas.",
                        openStreamFailureMessage = "No se pudo escribir ${file.name} en Descargas.",
                    )
                    saved.add(savedRef)
                }
            } else {
                @Suppress("DEPRECATION")
                val downloadsRoot = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS,
                )
                val targetDir = File(downloadsRoot, DownloadHistoryStore.DOWNLOADS_SUBFOLDER)
                if (!targetDir.exists() && !targetDir.mkdirs()) {
                    throw IOException("No se pudo crear la carpeta de descargas.")
                }

                for (file in files) {
                    val mimeType = DownloadHistoryStore.guessMimeFromName(file.name)
                    val destFile = resolveUniqueFile(targetDir, file.name)
                    try {
                        file.inputStream().use { input ->
                            destFile.outputStream().use { out ->
                                input.copyTo(out)
                                out.flush()
                            }
                        }
                    } catch (t: Throwable) {
                        runCatching { if (destFile.exists()) destFile.delete() }
                        throw t
                    }
                    runCatching {
                        MediaScannerConnection.scanFile(
                            appContext,
                            arrayOf(destFile.absolutePath),
                            arrayOf(mimeType),
                            null,
                        )
                    }
                    saved.add(SavedFileRef(Uri.fromFile(destFile).toString(), destFile.name, mimeType))
                }
            }
        } finally {
            if (saved.isNotEmpty()) {
                DownloadHistoryStore.registerManagedDownloads(appContext, saved.map { it.uriString })
            }
        }

        return saved
    }

    private fun resolveDirectGifUrl(url: String): String? {
        if (YtDlpConfigBuilder.isDirectGifUrl(url)) return url
        if (!YtDlpConfigBuilder.isGifPageHost(url)) return null

        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                YtDlpConfigBuilder.extractGifUrlFromHtml(html)
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    private fun downloadDirectGifIntoWorkDir(
        gifUrl: String,
        workDir: File,
        session: DownloadSession<Job>,
    ) {
        val rawName = runCatching {
            URI(gifUrl).path
                ?.split('/')
                ?.lastOrNull { it.isNotBlank() }
        }.getOrNull().orEmpty()

        val cleaned = rawName.replace(Regex("""[/\\:*?"<>|]"""), "_").trim().trim('.')
        val fileName = when {
            cleaned.isEmpty() || cleaned.equals("giphy.gif", ignoreCase = true) ->
                "gif_${System.currentTimeMillis() / 1000L}.gif"
            cleaned.lowercase(Locale.ROOT).endsWith(".gif") -> cleaned
            else -> "$cleaned.gif"
        }

        val destFile = File(workDir, fileName)
        val conn = (URL(gifUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP Error $code al descargar el GIF directo.")
            }
            val totalBytes = conn.contentLengthLong
            updateStateIfSessionCurrent(session) {
                it.copy(
                    currentStage = DownloadStage(
                        title = "Descargando GIF",
                        detail = "Descargando animación...",
                        isDeterminate = totalBytes > 0L,
                    ),
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    progressLine = "Descargando GIF...",
                )
            }
            var downloaded = 0L
            conn.inputStream.use { input ->
                destFile.outputStream().use { out ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (session.isCancelled) throw CancellationException("Descarga cancelada.")
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100f) / totalBytes).coerceIn(0f, 100f)
                            updateStateIfSessionCurrent(session) {
                                it.copy(
                                    progressPercent = pct,
                                    progressLine = "Descargando GIF...",
                                )
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun handleYtDlpProgressLine(
        session: DownloadSession<Job>,
        progress: Float,
        etaInSeconds: Long,
        line: String,
        isAudioOnlyDownload: Boolean,
    ) {
        if (session.isCancelled) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(session.processId) }
            return
        }
        if (!sessionTracker.isCurrent(session)) return
        val trimmedLine = line.trim()
        updateStateIfSessionCurrent(session) { current ->
            val parsedTitle = if (trimmedLine.isNotEmpty()) {
                parseItemTitleLine(trimmedLine)
            } else {
                null
            }
            if (parsedTitle != null) {
                val updatedPlaylist = current.playlistProgress?.copy(currentTitle = parsedTitle)
                return@updateStateIfSessionCurrent current.copy(playlistProgress = updatedPlaylist)
            }

            val updatedLogs = if (trimmedLine.isNotEmpty()) {
                appendLog(current.logs, trimmedLine)
            } else {
                current.logs
            }
            val parsedPlaylist = if (trimmedLine.isNotEmpty()) {
                parsePlaylistItemLine(trimmedLine)
            } else {
                null
            }
            val nextPlaylistProgress = if (parsedPlaylist != null) {
                PlaylistProgress(
                    current = parsedPlaylist.first,
                    total = parsedPlaylist.second,
                    currentTitle = null,
                )
            } else {
                current.playlistProgress
            }
            val parsedStage = if (trimmedLine.isNotEmpty()) {
                parseDownloadStage(
                    line = trimmedLine,
                    currentStage = current.currentStage,
                    isAudioOnly = isAudioOnlyDownload,
                )
            } else {
                null
            }
            val newDestination = isDestinationLine(trimmedLine)
            var nextStage = parsedStage ?: current.currentStage
            var nextProgress = when {
                newDestination -> 0f
                parsedStage != null && !parsedStage.isDeterminate -> 0f
                progress >= 0f && nextStage.isDeterminate -> progress.coerceIn(0f, 100f)
                else -> current.progressPercent
            }
            var nextEta = when {
                newDestination -> -1L
                parsedStage != null && !parsedStage.isDeterminate -> -1L
                nextStage.isDeterminate -> etaInSeconds
                else -> -1L
            }

            if (
                parsedStage == null &&
                progress >= 0f &&
                !nextStage.isDeterminate &&
                (
                    nextStage.title == "Preparando descarga" ||
                        nextStage.title == "Analizando enlace" ||
                        nextStage.title == "Procesando contenido" ||
                        nextStage.title == "Descargando playlist"
                    )
            ) {
                nextStage = DownloadStage(
                    title = "Descargando archivo",
                    detail = "Descargando...",
                    isDeterminate = true,
                )
                nextProgress = progress.coerceIn(0f, 100f)
                nextEta = etaInSeconds
            }

            current.copy(
                progressPercent = nextProgress,
                progressEtaSeconds = nextEta,
                progressLine = if (trimmedLine.isNotEmpty()) trimmedLine else current.progressLine,
                currentStage = nextStage,
                playlistProgress = nextPlaylistProgress,
                logs = updatedLogs,
            )
        }
    }

    private fun resolveUniqueFile(dir: File, fileName: String): File {
        var candidate = File(dir, fileName)
        if (!candidate.exists()) return candidate

        val base = fileName.substringBeforeLast('.', fileName)
        val ext = fileName.substringAfterLast('.', "")
        var counter = 1
        while (candidate.exists()) {
            val nextName = if (ext.isNotEmpty()) "$base ($counter).$ext" else "$base ($counter)"
            candidate = File(dir, nextName)
            counter++
        }
        return candidate
    }
}
