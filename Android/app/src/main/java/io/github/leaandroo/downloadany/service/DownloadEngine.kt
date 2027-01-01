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
private val STALE_CACHE_WORK_DIRS = listOf(
    "download-work",
    "sticker-pending",
    "sticker-work",
    "sticker-trim-work",
    "video-trim-work",
)
private val PRIMARY_VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "mov", "m4v", "gif", "avi")
private const val DEFAULT_UPDATE_APK_MAX_AGE_MS = 24L * 60L * 60L * 1000L

/**
 * Purges orphaned temporary working folders left behind by previous app crashes or process kills,
 * plus stale `.apk`/`.tmp` files in `cacheDir/updates`.
 */
internal fun purgeStaleCacheDirs(
    cacheDir: File,
    maxUpdateApkAgeMs: Long = DEFAULT_UPDATE_APK_MAX_AGE_MS,
    nowMillis: Long = System.currentTimeMillis(),
): Int {
    if (!cacheDir.isDirectory) return 0
    var removedCount = 0

    for (dirName in STALE_CACHE_WORK_DIRS) {
        val workRoot = File(cacheDir, dirName)
        if (!workRoot.isDirectory) continue
        val children = workRoot.listFiles().orEmpty()
        for (child in children) {
            if (runCatching { child.deleteRecursively() }.getOrDefault(false)) {
                removedCount += 1
            }
        }
    }

    val updatesDir = File(cacheDir, "updates")
    if (updatesDir.isDirectory) {
        for (entry in updatesDir.listFiles().orEmpty()) {
            val lower = entry.name.lowercase(Locale.ROOT)
            val isTemp = lower.endsWith(".tmp") || lower.endsWith(".part")
            val ageMs = (nowMillis - entry.lastModified()).coerceAtLeast(0L)
            if (isTemp || ageMs >= maxUpdateApkAgeMs) {
                if (runCatching { entry.deleteRecursively() }.getOrDefault(false)) {
                    removedCount += 1
                }
            }
        }
    }

    return removedCount
}

internal fun clearDirectoryContents(dir: File) {
    if (!dir.isDirectory) return
    for (child in dir.listFiles().orEmpty()) {
        runCatching { child.deleteRecursively() }
    }
}

/**
 * Removes only temporary/partial yt-dlp artifacts inside [dir] before retrying a transient failure.
 */
internal fun clearPartialRetryArtifacts(dir: File): Int {
    if (!dir.isDirectory) return 0
    var removed = 0
    for (child in dir.listFiles().orEmpty()) {
        if (!child.isFile) continue
        if (DownloadHistoryStore.isTempDownloadArtifact(child.name)) {
            if (runCatching { child.delete() }.getOrDefault(false)) {
                removed += 1
            }
        }
    }
    return removed
}

internal enum class DownloadPhase(val label: String) {
    Startup("inicio"),
    Metadata("metadatos"),
    Download("descarga"),
    PostProcess("FFmpeg"),
    Save("guardado"),
    Retry("reintento");

    companion object {
        fun fromStageTitle(title: String): DownloadPhase = when (title) {
            "Preparando descarga" -> Startup
            "Analizando enlace", "Procesando contenido", "Preparando transmisión" -> Metadata
            "Descargando video",
            "Descargando audio",
            "Descargando archivo",
            "Descargando GIF",
            "Descargando portada",
            "Descargando subtítulos",
            "Descargando playlist",
            "Verificando archivo",
            -> Download
            "Uniendo archivos",
            "Empaquetando video",
            "Convirtiendo video",
            "Convirtiendo a GIF",
            "Convirtiendo audio",
            "Quitando segmentos",
            "Incrustando subtítulos",
            "Incrustando portada",
            "Guardando metadatos",
            "Ajustando archivo",
            "Creando sticker",
            -> PostProcess
            "Guardando archivo" -> Save
            "Reintentando descarga" -> Retry
            else -> Metadata
        }
    }
}

internal class DownloadStageProfiler(
    private val clockMs: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private val startedAtMs: Long = clockMs()
    private var phaseStartedAtMs: Long = startedAtMs
    private var currentPhase: DownloadPhase = DownloadPhase.Startup
    private val totalsMs = LongArray(DownloadPhase.entries.size)
    private var finished: Boolean = false

    @Synchronized
    fun enter(next: DownloadPhase) {
        if (finished || next == currentPhase) return
        val now = clockMs()
        totalsMs[currentPhase.ordinal] += (now - phaseStartedAtMs).coerceAtLeast(0L)
        currentPhase = next
        phaseStartedAtMs = now
    }

    fun enterStage(stage: DownloadStage) {
        enter(DownloadPhase.fromStageTitle(stage.title))
    }

    @Synchronized
    fun finish() {
        if (finished) return
        val now = clockMs()
        totalsMs[currentPhase.ordinal] += (now - phaseStartedAtMs).coerceAtLeast(0L)
        phaseStartedAtMs = now
        finished = true
    }

    @Synchronized
    fun durationMs(phase: DownloadPhase): Long = totalsMs[phase.ordinal]

    @Synchronized
    fun formatSummary(): String {
        finish()
        val totalMs = (clockMs() - startedAtMs).coerceAtLeast(0L)
        val parts = mutableListOf(
            String.format(Locale.US, "total %.1fs", totalMs / 1000.0),
        )
        for (phase in DownloadPhase.entries) {
            val ms = totalsMs[phase.ordinal]
            if (ms >= 50L) {
                parts.add(String.format(Locale.US, "%s %.1fs", phase.label, ms / 1000.0))
            }
        }
        return "Perfil de descarga: ${parts.joinToString(" · ")}"
    }
}

internal fun isDefinitiveDownloadError(combinedLower: String): Boolean {
    return combinedLower.contains("sign in") ||
        combinedLower.contains("login required") ||
        combinedLower.contains("authentication required") ||
        combinedLower.contains("age-restricted") ||
        combinedLower.contains("private video") ||
        combinedLower.contains("this video is private") ||
        combinedLower.contains("account is private") ||
        combinedLower.contains("members-only") ||
        combinedLower.contains("protected tweets") ||
        combinedLower.contains("http error 401") ||
        combinedLower.contains("http error 404") ||
        combinedLower.contains("returned error: 404") ||
        combinedLower.contains("http error 410") ||
        combinedLower.contains("http error 429") ||
        combinedLower.contains("too many requests") ||
        combinedLower.contains("video unavailable") ||
        combinedLower.contains("has been removed") ||
        combinedLower.contains("does not exist") ||
        combinedLower.contains("status not found") ||
        combinedLower.contains("not available in your country") ||
        combinedLower.contains("geo-restricted") ||
        combinedLower.contains("blocked it in your country") ||
        combinedLower.contains("unsupported url") ||
        combinedLower.contains("no video formats found") ||
        combinedLower.contains("no space left on device") ||
        combinedLower.contains("permission denied") ||
        combinedLower.contains("enospc") ||
        combinedLower.contains("eacces")
}

internal fun shouldRetryYouTube403(
    platform: DetectedPlatform,
    combinedLower: String,
): Boolean {
    if (platform != DetectedPlatform.YouTube || isDefinitiveDownloadError(combinedLower)) {
        return false
    }
    return combinedLower.contains("http error 403")
}

internal fun shouldRetryTwitterMediaIndex(
    platform: DetectedPlatform,
    normalizedUrl: String,
    combinedLower: String,
): Pair<String, Int>? {
    if (platform != DetectedPlatform.Twitter || isDefinitiveDownloadError(combinedLower)) {
        return null
    }
    if (!combinedLower.contains("is not a video")) return null
    return YtDlpConfigBuilder.extractTwitterMediaIndex(normalizedUrl)
}

internal fun moveOrCopyToStaging(source: File, destination: File): File {
    destination.parentFile?.let { parent ->
        if (!parent.exists()) {
            parent.mkdirs()
        }
    }
    if (destination.exists()) {
        destination.delete()
    }
    if (source.renameTo(destination)) {
        return destination
    }
    source.copyTo(destination, overwrite = true)
    runCatching { source.delete() }
    return destination
}

internal fun selectPrimaryMediaFile(files: List<File>): File? {
    if (files.isEmpty()) return null
    return files.sortedWith(
        compareByDescending<File> { file ->
            val ext = file.extension.lowercase(Locale.ROOT)
            when {
                ext in PRIMARY_VIDEO_EXTENSIONS -> 2
                ext in AUDIO_EXTENSIONS -> 1
                else -> 0
            }
        }.thenByDescending { it.length() }
            .thenByDescending { it.lastModified() }
            .thenBy { it.name.lowercase(Locale.ROOT) },
    ).firstOrNull()
}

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
    val queue: List<DownloadQueueItem> = emptyList(),
    val completedRevision: Long = 0L,
    val lastCompletedWasSticker: Boolean = false,
)

object DownloadEngine {

    private const val MAX_LOG_LINES = 400
    private const val MAX_ITEM_LOG_LINES = 200
    private const val FILE_COPY_BUFFER_BYTES = 64 * 1024
    private const val PROGRESS_THROTTLE_MS = 80L
    private const val YTDLP_LATEST_RELEASE_URL =
        "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
    private const val OP_UPDATE = "update"
    private const val OP_STICKER_TRIM = "sticker_trim"

    private class ActiveStickerTrim(
        val token: ExclusiveOperationGate.Token,
        val queueItemId: String?,
        val queueRunId: Long?,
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
    private val queueLock = Any()
    private var nextQueueOrder = 0L

    @Volatile
    private var maxConcurrentDownloads: Int = DownloadConfig.DEFAULT_MAX_CONCURRENT_DOWNLOADS

    private val sessionTracker = DownloadSessionTracker<Job>(DownloadConfig.DEFAULT_MAX_CONCURRENT_DOWNLOADS)
    private val playlistExpansionJobs = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Job>>()
    private val exclusiveGate = ExclusiveOperationGate()
    private val activeStickerTrim = AtomicReference<ActiveStickerTrim?>(null)

    internal fun hasActiveDownload(): Boolean =
        sessionTracker.hasRunningSession() || _state.value.queue.any { it.status.isInFlight }

    fun hasActiveOperation(): Boolean =
        exclusiveGate.isBusy || hasActiveDownload() || activeStickerTrim.get() != null

    private fun syncDerivedFields(state: DownloadEngineState): DownloadEngineState {
        val activeItem = state.queue.firstOrNull { it.status.isActive && it.pendingStickerTrim == null }
        val trimItem = state.queue.firstOrNull { it.pendingStickerTrim != null }
        val trimInfo = trimItem?.pendingStickerTrim
        val derivedStatus = when {
            activeItem != null || activeStickerTrim.get() != null -> DownloadStatus.Running
            trimInfo != null -> DownloadStatus.PendingStickerTrim(
                sourceFilePath = trimInfo.sourceFilePath,
                durationMs = trimInfo.durationMs,
            )
            else -> DownloadStatus.Idle
        }
        return if (activeItem != null) {
            state.copy(
                downloadStatus = derivedStatus,
                progressPercent = activeItem.progressPercent,
                progressEtaSeconds = activeItem.progressEtaSeconds,
                progressLine = activeItem.progressLine,
                currentStage = activeItem.stage,
                playlistProgress = activeItem.playlistProgress,
                isStickerConversion = activeItem.isStickerConversion,
            )
        } else {
            state.copy(
                downloadStatus = derivedStatus,
                progressPercent = 0f,
                progressEtaSeconds = -1L,
                progressLine = trimItem?.progressLine ?: "",
                currentStage = trimItem?.stage ?: DownloadStage("Preparando descarga", "Iniciando..."),
                playlistProgress = null,
                isStickerConversion = activeStickerTrim.get() != null,
            )
        }
    }

    private fun updateQueueState(transform: (DownloadEngineState) -> DownloadEngineState) {
        _state.update { current ->
            syncDerivedFields(transform(current))
        }
    }

    private fun updateQueueItem(
        itemId: String,
        runId: Long,
        session: DownloadSession<Job>? = null,
        markEnded: Boolean = false,
        markCompleted: Boolean = false,
        completedWasSticker: Boolean = false,
        appendGlobalLog: String? = null,
        transform: (DownloadQueueItem) -> DownloadQueueItem,
    ) {
        if (session != null && markEnded) {
            sessionTracker.markWorkEnded(session)
        }
        if (session != null && !sessionTracker.isCurrent(session)) {
            return
        }
        updateQueueState { current ->
            var matched = false
            val updatedQueue = current.queue.map { item ->
                if (item.id == itemId && item.runId == runId) {
                    matched = true
                    transform(item)
                } else {
                    item
                }
            }
            if (!matched) {
                current
            } else {
                var next = current.copy(queue = updatedQueue)
                if (appendGlobalLog != null) {
                    next = next.copy(logs = appendLog(next.logs, appendGlobalLog))
                }
                if (markCompleted) {
                    next = next.copy(
                        completedRevision = next.completedRevision + 1L,
                        lastCompletedWasSticker = completedWasSticker,
                    )
                }
                next
            }
        }
    }

    private fun markItemCancelled(
        itemId: String,
        runId: Long,
        session: DownloadSession<Job>,
    ) {
        val message = session.cancelReason?.takeIf { it.isNotBlank() } ?: "Descarga cancelada."
        updateQueueItem(itemId, runId, session, markEnded = true) { item ->
            item.copy(
                status = QueueItemStatus.Cancelled,
                stage = DownloadStage("Cancelado", message, isDeterminate = false),
                progressPercent = 0f,
                progressEtaSeconds = -1L,
                isStickerConversion = false,
                pendingStickerTrim = null,
                message = message,
                processId = null,
            )
        }
    }

    private fun markStickerTrimCancelled(trimExec: ActiveStickerTrim) {
        if (activeStickerTrim.get() !== trimExec) return
        val message = trimExec.cancelReason?.takeIf { it.isNotBlank() } ?: "Operación cancelada."
        val itemId = trimExec.queueItemId
        val runId = trimExec.queueRunId
        if (itemId != null && runId != null) {
            updateQueueItem(itemId, runId) { item ->
                item.copy(
                    status = QueueItemStatus.Cancelled,
                    stage = DownloadStage("Cancelado", message, isDeterminate = false),
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    isStickerConversion = false,
                    pendingStickerTrim = null,
                    message = message,
                )
            }
        } else {
            updateQueueState { it }
        }
    }

    private fun appendItemLog(existing: List<String>, line: String): List<String> {
        val next = existing + line
        return if (next.size > MAX_ITEM_LOG_LINES) {
            next.subList(next.size - MAX_ITEM_LOG_LINES, next.size)
        } else {
            next
        }
    }

    fun purgeStaleCacheDirsAsync(context: Context) {
        val cacheDir = context.applicationContext.cacheDir
        scope.launch {
            runCatching { purgeStaleCacheDirs(cacheDir) }
        }
    }

    fun retryInitRuntime(context: Context) {
        if (_state.value.runtimeState is RuntimeState.Ready) return
        runtimeInitInProgress.set(false)
        initRuntime(context)
    }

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
                pumpQueue(appContext)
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

    fun setMaxConcurrentDownloads(context: Context, limit: Int) {
        maxConcurrentDownloads = limit.coerceIn(
            DownloadConfig.MIN_CONCURRENT_DOWNLOADS,
            DownloadConfig.MAX_CONCURRENT_DOWNLOADS,
        )
        pumpQueue(context.applicationContext)
    }

    fun startDownload(
        context: Context,
        rawUrl: String,
        config: DownloadConfig,
        downloadYoutubePlaylist: Boolean,
        asWhatsAppSticker: Boolean = false,
    ) {
        enqueueDownload(
            context = context,
            rawUrl = rawUrl,
            config = config,
            downloadYoutubePlaylist = downloadYoutubePlaylist,
            asWhatsAppSticker = asWhatsAppSticker,
        )
    }

    fun enqueueDownload(
        context: Context,
        rawUrl: String,
        config: DownloadConfig,
        downloadYoutubePlaylist: Boolean,
        asWhatsAppSticker: Boolean = false,
    ): Result<String> {
        if (_state.value.updateStatus is UpdateStatus.Updating) {
            return Result.failure(
                IllegalStateException("Esperá a que termine la actualización antes de descargar."),
            )
        }

        when (val runtime = _state.value.runtimeState) {
            is RuntimeState.Preparing -> {
                return Result.failure(
                    IllegalStateException(
                        "El motor de descargas todavía se está preparando. Esperá unos segundos.",
                    ),
                )
            }

            is RuntimeState.Failed -> {
                return Result.failure(IllegalStateException(runtime.message))
            }

            is RuntimeState.Ready -> Unit
        }

        val normalizedUrl = YtDlpConfigBuilder.normalizeUrl(rawUrl).getOrElse { err ->
            return Result.failure(
                IllegalArgumentException(err.message ?: "La URL no es válida."),
            )
        }

        val appContext = context.applicationContext
        maxConcurrentDownloads = config.effectiveMaxConcurrentDownloads()

        val shouldExpandPlaylist = YtDlpConfigBuilder.shouldExpandPlaylistUrl(
            rawUrl = normalizedUrl,
            downloadYoutubePlaylist = downloadYoutubePlaylist,
            asWhatsAppSticker = asWhatsAppSticker,
        )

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
            config.copy(noPlaylist = !shouldExpandPlaylist)
        }

        val itemId = "q-${UUID.randomUUID()}"
        val platform = DetectedPlatform.detect(normalizedUrl)
        if (shouldExpandPlaylist) {
            val processId = "pl-${UUID.randomUUID()}"
            synchronized(queueLock) {
                nextQueueOrder += 1L
                val order = nextQueueOrder
                val placeholder = DownloadQueueItem(
                    id = itemId,
                    runId = 1L,
                    rawUrl = rawUrl.trim(),
                    normalizedUrl = normalizedUrl,
                    isPlaylistExpansion = true,
                    platform = platform,
                    config = effectiveConfig,
                    downloadYoutubePlaylist = true,
                    asWhatsAppSticker = false,
                    status = QueueItemStatus.Processing,
                    stage = DownloadStage(
                        title = "Analizando playlist",
                        detail = "Obteniendo lista de elementos...",
                        isDeterminate = false,
                    ),
                    enqueuedOrder = order,
                    processId = processId,
                )
                updateQueueState { current ->
                    current.copy(queue = current.queue + placeholder)
                }
            }
            launchPlaylistExpansionJob(
                appContext = appContext,
                itemId = itemId,
                runId = 1L,
                normalizedUrl = normalizedUrl,
                processId = processId,
            )
            return Result.success(itemId)
        }

        synchronized(queueLock) {
            nextQueueOrder += 1L
            val order = nextQueueOrder
            val newItem = DownloadQueueItem(
                id = itemId,
                runId = 1L,
                rawUrl = rawUrl.trim(),
                normalizedUrl = normalizedUrl,
                platform = platform,
                config = effectiveConfig,
                downloadYoutubePlaylist = false,
                asWhatsAppSticker = asWhatsAppSticker,
                status = QueueItemStatus.Queued,
                stage = DownloadStage("En cola", "Esperando turno en la cola..."),
                enqueuedOrder = order,
            )
            updateQueueState { current ->
                current.copy(queue = current.queue + newItem)
            }
        }

        pumpQueue(appContext)
        return Result.success(itemId)
    }

    private fun launchPlaylistExpansionJob(
        appContext: Context,
        itemId: String,
        runId: Long,
        normalizedUrl: String,
        processId: String,
    ) {
        DownloadForegroundService.start(appContext)
        val job = scope.launch {
            try {
                val cookiesPath = CookiesManager.cookiesFilePath(appContext)
                val request = YtDlpConfigBuilder.buildPlaylistExpansionRequest(
                    url = normalizedUrl,
                    cookiesFilePath = cookiesPath,
                )
                val entries = mutableListOf<YtDlpConfigBuilder.PlaylistEntry>()
                val seenUrls = HashSet<String>()
                var playlistTitle: String? = null
                val collectedLogs = mutableListOf<String>()

                val response = YoutubeDL.getInstance().execute(request, processId) { _, _, line ->
                    val trimmed = line?.trim().orEmpty()
                    if (trimmed.isEmpty()) return@execute
                    val parsed = YtDlpConfigBuilder.parseFlatPlaylistEntryJson(trimmed, normalizedUrl)
                    if (parsed != null) {
                        val (entry, plTitle) = parsed
                        if (playlistTitle == null && plTitle != null) {
                            playlistTitle = plTitle
                        }
                        if (seenUrls.add(entry.url)) {
                            entries.add(entry)
                            val count = entries.size
                            if (count == 1 || count % 5 == 0) {
                                val detail = if (count == 1) {
                                    "1 elemento encontrado..."
                                } else {
                                    "$count elementos encontrados..."
                                }
                                synchronized(queueLock) {
                                    updateQueueState { current ->
                                        current.copy(
                                            queue = current.queue.map { existing ->
                                                if (existing.id == itemId && existing.runId == runId && existing.status.isActive) {
                                                    existing.copy(
                                                        titleHint = existing.titleHint ?: playlistTitle,
                                                        stage = DownloadStage("Analizando playlist", detail, isDeterminate = false),
                                                    )
                                                } else {
                                                    existing
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    } else if (!trimmed.startsWith("{")) {
                        val safe = HealthDiagnostics.redactSensitiveAndPersonalText(trimmed)
                        collectedLogs.add(safe)
                    }
                }

                // Also scan response.out in case any lines were not forwarded via callback
                if (entries.isEmpty() && !response.out.isNullOrBlank()) {
                    for (line in response.out.lineSequence()) {
                        val parsed = YtDlpConfigBuilder.parseFlatPlaylistEntryJson(line, normalizedUrl)
                        if (parsed != null) {
                            val (entry, plTitle) = parsed
                            if (playlistTitle == null && plTitle != null) {
                                playlistTitle = plTitle
                            }
                            if (seenUrls.add(entry.url)) {
                                entries.add(entry)
                            }
                        }
                    }
                }

                currentCoroutineContext().ensureActive()

                if (entries.isNotEmpty()) {
                    var replaced = false
                    synchronized(queueLock) {
                        val updatedQueue = replacePlaylistExpansionInQueue(
                            queue = _state.value.queue,
                            placeholderId = itemId,
                            runId = runId,
                            entries = entries,
                            allocateItemId = { "q-${UUID.randomUUID()}" },
                            allocateOrder = {
                                nextQueueOrder += 1L
                                nextQueueOrder
                            },
                        )
                        if (updatedQueue != null) {
                            replaced = true
                            updateQueueState { current -> current.copy(queue = updatedQueue) }
                        }
                    }
                    if (replaced) {
                        pumpQueue(appContext)
                    }
                } else {
                    val errLines = buildList {
                        addAll(collectedLogs)
                        response.err?.lineSequence()?.forEach { l ->
                            val t = l.trim()
                            if (t.isNotEmpty()) add(HealthDiagnostics.redactSensitiveAndPersonalText(t))
                        }
                    }
                    val errMsg = if (errLines.isNotEmpty()) {
                        YtDlpConfigBuilder.classifyDownloadError(errLines)
                    } else {
                        "No se encontraron elementos disponibles en esta playlist."
                    }
                    synchronized(queueLock) {
                        updateQueueState { current ->
                            current.copy(
                                queue = current.queue.map { existing ->
                                    if (existing.id == itemId && existing.runId == runId && existing.status.isActive) {
                                        existing.copy(
                                            status = QueueItemStatus.Failed,
                                            message = errMsg,
                                            logs = errLines.takeLast(MAX_ITEM_LOG_LINES),
                                            processId = null,
                                        )
                                    } else {
                                        existing
                                    }
                                },
                            )
                        }
                    }
                }
            } catch (_: CancellationException) {
                // Cancellation already updated the queue item
            } catch (e: Exception) {
                val safeErr = HealthDiagnostics.redactSensitiveAndPersonalText(
                    e.message?.takeIf { it.isNotBlank() } ?: "No se pudo leer la playlist.",
                )
                val friendly = YtDlpConfigBuilder.classifyDownloadError(listOf(safeErr))
                synchronized(queueLock) {
                    updateQueueState { current ->
                        current.copy(
                            queue = current.queue.map { existing ->
                                if (existing.id == itemId && existing.runId == runId && existing.status.isActive) {
                                    existing.copy(
                                        status = QueueItemStatus.Failed,
                                        message = friendly,
                                        logs = appendItemLog(existing.logs, safeErr),
                                        processId = null,
                                    )
                                } else {
                                    existing
                                }
                            },
                        )
                    }
                }
            } finally {
                playlistExpansionJobs.remove(itemId)
                if (!hasActiveDownload()) {
                    DownloadForegroundService.stop(appContext)
                }
            }
        }
        playlistExpansionJobs[itemId] = processId to job
    }

    private fun pumpQueue(appContext: Context): Boolean {
        val toLaunch = mutableListOf<Pair<DownloadQueueItem, DownloadSession<Job>>>()
        synchronized(queueLock) {
            if (_state.value.updateStatus is UpdateStatus.Updating) return false
            if (_state.value.runtimeState !is RuntimeState.Ready) return false
            val limit = maxConcurrentDownloads.coerceIn(
                DownloadConfig.MIN_CONCURRENT_DOWNLOADS,
                DownloadConfig.MAX_CONCURRENT_DOWNLOADS,
            )
            val candidates = selectNextFifoQueueItems(_state.value.queue, limit)
            for (candidate in candidates) {
                val processId = "dl-${UUID.randomUUID()}"
                val session = sessionTracker.tryStartSession(processId, limit) ?: break
                val startedItem = candidate.copy(
                    status = QueueItemStatus.Processing,
                    stage = DownloadStage(
                        title = "Preparando descarga",
                        detail = "Iniciando...",
                        isDeterminate = false,
                    ),
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    progressLine = "Iniciando descarga...",
                    playlistProgress = null,
                    isStickerConversion = false,
                    savedFiles = emptyList(),
                    stickerCreated = false,
                    pendingStickerTrim = null,
                    message = "",
                    errorLogSaved = false,
                    logs = emptyList(),
                    processId = processId,
                )
                updateQueueState { current ->
                    current.copy(
                        queue = current.queue.map { existing ->
                            if (existing.id == candidate.id && existing.runId == candidate.runId) {
                                startedItem
                            } else {
                                existing
                            }
                        },
                    )
                }
                toLaunch.add(startedItem to session)
            }
        }

        if (toLaunch.isEmpty()) return false
        DownloadForegroundService.start(appContext)
        for ((item, session) in toLaunch) {
            launchQueueItemJob(appContext, item, session)
        }
        return true
    }

    private fun launchQueueItemJob(
        appContext: Context,
        item: DownloadQueueItem,
        session: DownloadSession<Job>,
    ) {
        val itemId = item.id
        val runId = item.runId
        val normalizedUrl = item.normalizedUrl
        val effectiveConfig = item.config
        val asWhatsAppSticker = item.asWhatsAppSticker
        val processId = session.processId

        val job = scope.launch {
            val profiler = DownloadStageProfiler()
            val progressThrottle = ProgressUpdateThrottle()
            val workDir = File(appContext.cacheDir, "download-work/${UUID.randomUUID()}")
            try {
                if (!workDir.mkdirs() && !workDir.isDirectory) {
                    throw IOException("No se pudo crear la carpeta temporal de descarga.")
                }

                profiler.enter(DownloadPhase.Metadata)
                val analyzeStage = DownloadStage(
                    title = "Analizando enlace",
                    detail = "Verificando tipo de contenido...",
                    isDeterminate = false,
                )
                updateQueueItem(itemId, runId, session) { current ->
                    current.copy(
                        status = classifyActiveQueueStatus(analyzeStage),
                        stage = analyzeStage,
                        progressPercent = 0f,
                        progressEtaSeconds = -1L,
                    )
                }

                // Direct `.gif` URLs and Tenor/Giphy pages bypass yt-dlp (which rejects `image/gif`).
                val detectedTwitterGif = AtomicBoolean(false)
                val directGifUrl = resolveDirectGifUrl(normalizedUrl)
                if (directGifUrl != null) {
                    if (session.isCancelled) throw CancellationException("Descarga cancelada.")
                    profiler.enter(DownloadPhase.Download)
                    downloadDirectGifIntoWorkDir(directGifUrl, workDir, itemId, runId, session)
                } else {
                    val cookiesPath = CookiesManager.cookiesFilePath(appContext)
                    val isDirectTwitterGifUrl = !asWhatsAppSticker &&
                        effectiveConfig.mode != DownloadMode.AudioOnly &&
                        effectiveConfig.videoContainer != VideoContainer.Gif &&
                        YtDlpConfigBuilder.isTwitterGifUrl(normalizedUrl)
                    val downloadConfig = if (isDirectTwitterGifUrl) {
                        val gifNotice = "GIF de Twitter detectado: se descargará automáticamente en formato .gif."
                        updateQueueItem(itemId, runId, session, appendGlobalLog = gifNotice) { current ->
                            current.copy(logs = appendItemLog(current.logs, gifNotice))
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
                    val detectedPlatform = item.platform
                    val response = try {
                        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                            handleYtDlpProgressLine(
                                itemId = itemId,
                                runId = runId,
                                session = session,
                                progress = progress,
                                etaInSeconds = etaInSeconds,
                                line = line,
                                isAudioOnlyDownload = isAudioOnlyDownload,
                                detectedTwitterGif = detectedTwitterGif,
                                profiler = profiler,
                                progressThrottle = progressThrottle,
                            )
                        }
                    } catch (firstErr: Throwable) {
                        val itemLogs = currentItemLogs(itemId, runId)
                        val combinedLogs = itemLogs.joinToString("\n").lowercase(Locale.ROOT)
                        val errText = (firstErr.message.orEmpty() + "\n" + combinedLogs).lowercase(Locale.ROOT)
                        val twitterMediaRetry = if (!session.isCancelled) {
                            shouldRetryTwitterMediaIndex(detectedPlatform, normalizedUrl, errText)
                        } else {
                            null
                        }
                        if (!session.isCancelled && shouldRetryYouTube403(detectedPlatform, errText)) {
                            profiler.enter(DownloadPhase.Retry)
                            val retryStage = DownloadStage(
                                title = "Reintentando descarga",
                                detail = "YouTube rechazó el stream directo, probando formato HLS alternativo...",
                                isDeterminate = false,
                            )
                            val retryLog = "YouTube devolvió HTTP 403; reintentando automáticamente con formato HLS alternativo..."
                            updateQueueItem(itemId, runId, session, appendGlobalLog = retryLog) { current ->
                                current.copy(
                                    status = classifyActiveQueueStatus(retryStage),
                                    progressPercent = 0f,
                                    progressEtaSeconds = -1L,
                                    stage = retryStage,
                                    logs = appendItemLog(current.logs, retryLog),
                                )
                            }
                            delay(800L)
                            if (session.isCancelled) throw CancellationException("Descarga cancelada.")
                            clearDirectoryContents(workDir)
                            detectedTwitterGif.set(false)
                            profiler.enter(DownloadPhase.Metadata)
                            val retryRequest = YtDlpConfigBuilder.buildYoutubeDLRequest(
                                url = normalizedUrl,
                                config = downloadConfig,
                                workDirPath = workDir.absolutePath,
                                cookiesFilePath = cookiesPath,
                                preferHlsFallback = true,
                            ).apply {
                                addOption("--no-cache-dir")
                            }
                            YoutubeDL.getInstance().execute(retryRequest, processId) { progress, etaInSeconds, line ->
                                handleYtDlpProgressLine(
                                    itemId = itemId,
                                    runId = runId,
                                    session = session,
                                    progress = progress,
                                    etaInSeconds = etaInSeconds,
                                    line = line,
                                    isAudioOnlyDownload = isAudioOnlyDownload,
                                    detectedTwitterGif = detectedTwitterGif,
                                    profiler = profiler,
                                    progressThrottle = progressThrottle,
                                )
                            }
                        } else if (twitterMediaRetry != null) {
                            val (strippedUrl, mediaIdx) = twitterMediaRetry
                            profiler.enter(DownloadPhase.Retry)
                            val retryStage = DownloadStage(
                                title = "Reintentando descarga",
                                detail = "Obteniendo el archivo #$mediaIdx de la publicación...",
                                isDeterminate = false,
                            )
                            val retryLog = "Reintentando publicación múltiple de Twitter seleccionando el elemento #$mediaIdx..."
                            updateQueueItem(itemId, runId, session, appendGlobalLog = retryLog) { current ->
                                current.copy(
                                    status = classifyActiveQueueStatus(retryStage),
                                    progressPercent = 0f,
                                    progressEtaSeconds = -1L,
                                    stage = retryStage,
                                    logs = appendItemLog(current.logs, retryLog),
                                )
                            }
                            clearDirectoryContents(workDir)
                            detectedTwitterGif.set(false)
                            profiler.enter(DownloadPhase.Metadata)
                            val retryRequest = YtDlpConfigBuilder.buildYoutubeDLRequest(
                                url = strippedUrl,
                                config = downloadConfig,
                                workDirPath = workDir.absolutePath,
                                cookiesFilePath = cookiesPath,
                                overridePlaylistItem = mediaIdx,
                            )
                            YoutubeDL.getInstance().execute(retryRequest, processId) { progress, etaInSeconds, line ->
                                handleYtDlpProgressLine(
                                    itemId = itemId,
                                    runId = runId,
                                    session = session,
                                    progress = progress,
                                    etaInSeconds = etaInSeconds,
                                    line = line,
                                    isAudioOnlyDownload = isAudioOnlyDownload,
                                    detectedTwitterGif = detectedTwitterGif,
                                    profiler = profiler,
                                    progressThrottle = progressThrottle,
                                )
                            }
                        } else {
                            throw firstErr
                        }
                    }

                    if (session.isCancelled) {
                        markItemCancelled(itemId, runId, session)
                        return@launch
                    }

                    if (response.exitCode != 0) {
                        val stderrLines = response.err.orEmpty()
                            .lineSequence()
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                            .toList()
                        var finalLogs = currentItemLogs(itemId, runId)
                        for (line in stderrLines) {
                            if (finalLogs.lastOrNull() != line) {
                                finalLogs = appendItemLog(finalLogs, line)
                            }
                        }
                        val savedLog = writeErrorLogFile(
                            context = appContext,
                            config = effectiveConfig,
                            url = normalizedUrl,
                            logs = finalLogs,
                        )
                        val friendlyErr = YtDlpConfigBuilder.classifyDownloadError(finalLogs)
                        updateQueueItem(
                            itemId = itemId,
                            runId = runId,
                            session = session,
                            markEnded = true,
                            appendGlobalLog = friendlyErr,
                        ) { current ->
                            current.copy(
                                status = QueueItemStatus.Failed,
                                logs = finalLogs,
                                message = friendlyErr,
                                errorLogSaved = savedLog,
                                processId = null,
                            )
                        }
                        return@launch
                    }
                }

                if (session.isCancelled) {
                    markItemCancelled(itemId, runId, session)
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
                        logs = currentItemLogs(itemId, runId),
                    )
                    updateQueueItem(itemId, runId, session, markEnded = true) { current ->
                        current.copy(
                            status = QueueItemStatus.Failed,
                            message = "No se encontró ningún archivo descargado.",
                            errorLogSaved = savedLog,
                            processId = null,
                        )
                    }
                    return@launch
                }

                if (asWhatsAppSticker) {
                    val sourceFile = selectPrimaryMediaFile(producedFiles) ?: producedFiles.first()
                    val probeStage = DownloadStage(
                        title = "Creando sticker",
                        detail = "Analizando duración del video...",
                        isDeterminate = false,
                    )
                    updateQueueItem(itemId, runId, session) { current ->
                        current.copy(
                            status = QueueItemStatus.Processing,
                            progressPercent = 0f,
                            progressEtaSeconds = -1L,
                            stage = probeStage,
                            isStickerConversion = true,
                        )
                    }
                    val durationMs = StickerConverter.probeDurationMs(sourceFile)
                    if (durationMs > StickerConverter.TRIM_THRESHOLD_MS) {
                        val stagingDir = File(appContext.cacheDir, "sticker-pending/${UUID.randomUUID()}")
                        stagingDir.mkdirs()
                        val stagedFile = moveOrCopyToStaging(
                            source = sourceFile,
                            destination = File(stagingDir, sourceFile.name),
                        )
                        updateQueueItem(itemId, runId, session, markEnded = true) { current ->
                            current.copy(
                                status = QueueItemStatus.Processing,
                                progressPercent = 0f,
                                progressEtaSeconds = -1L,
                                progressLine = "Elegí el tramo de hasta 10 segundos para el sticker.",
                                stage = DownloadStage(
                                    title = "Recortar sticker",
                                    detail = "Elegí el tramo de hasta 10 segundos para el sticker.",
                                    isDeterminate = false,
                                ),
                                pendingStickerTrim = PendingStickerTrimInfo(
                                    sourceFilePath = stagedFile.absolutePath,
                                    durationMs = durationMs,
                                ),
                                processId = null,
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
                        itemId = itemId,
                        runId = runId,
                        session = session,
                        isCancelled = { session.isCancelled },
                    )
                    return@launch
                }

                val filesToExport = if (
                    detectedTwitterGif.get() &&
                    effectiveConfig.mode != DownloadMode.AudioOnly &&
                    effectiveConfig.videoContainer != VideoContainer.Gif
                ) {
                    profiler.enter(DownloadPhase.PostProcess)
                    val gifStage = DownloadStage(
                        title = "Convirtiendo a GIF",
                        detail = "Generando animación GIF...",
                        isDeterminate = false,
                    )
                    val gifLog = "GIF de Twitter detectado: convirtiendo automáticamente a formato .gif..."
                    updateQueueItem(itemId, runId, session, appendGlobalLog = gifLog) { current ->
                        current.copy(
                            status = QueueItemStatus.Processing,
                            stage = gifStage,
                            progressPercent = 0f,
                            progressEtaSeconds = -1L,
                            logs = appendItemLog(current.logs, gifLog),
                        )
                    }
                    producedFiles.map { src ->
                        val ext = src.extension.lowercase(Locale.ROOT)
                        if (ext == "gif" || ext !in PRIMARY_VIDEO_EXTENSIONS) {
                            src
                        } else {
                            val gifName = "${src.nameWithoutExtension.ifBlank { "twitter_gif" }}.gif"
                            val gifTarget = resolveUniqueFile(src.parentFile ?: workDir, gifName)
                            val converted = StickerConverter.convertVideoToGif(
                                context = appContext,
                                inputFile = src,
                                outputFile = gifTarget,
                                isCancelled = { session.isCancelled },
                            )
                            converted.fold(
                                onSuccess = { gifFile ->
                                    runCatching { src.delete() }
                                    gifFile
                                },
                                onFailure = { src },
                            )
                        }
                    }
                } else {
                    producedFiles
                }

                profiler.enter(DownloadPhase.Save)
                val saveStage = DownloadStage(
                    title = "Guardando archivo",
                    detail = "Guardando en tu dispositivo...",
                    isDeterminate = false,
                )
                updateQueueItem(itemId, runId, session) { current ->
                    current.copy(
                        status = QueueItemStatus.Processing,
                        stage = saveStage,
                        progressPercent = 0f,
                        progressEtaSeconds = -1L,
                    )
                }

                val savedFiles = exportDownloadedFiles(
                    context = appContext,
                    files = filesToExport,
                    config = effectiveConfig,
                )
                val successMsg = if (savedFiles.size == 1) {
                    "¡Descarga completada!"
                } else {
                    "¡Descarga completada! (${savedFiles.size} archivos guardados)"
                }
                val profileSummary = profiler.formatSummary()

                updateQueueItem(
                    itemId = itemId,
                    runId = runId,
                    session = session,
                    markEnded = true,
                    markCompleted = true,
                    completedWasSticker = false,
                    appendGlobalLog = profileSummary,
                ) { current ->
                    current.copy(
                        status = QueueItemStatus.Completed,
                        progressPercent = 100f,
                        progressEtaSeconds = 0L,
                        savedFiles = savedFiles,
                        stickerCreated = false,
                        message = successMsg,
                        logs = appendItemLog(current.logs, profileSummary),
                        processId = null,
                    )
                }
            } catch (_: YoutubeDL.CanceledException) {
                markItemCancelled(itemId, runId, session)
            } catch (_: CancellationException) {
                markItemCancelled(itemId, runId, session)
            } catch (e: Exception) {
                if (session.isCancelled) {
                    markItemCancelled(itemId, runId, session)
                } else {
                    val errText = e.stackTraceToString().trim()
                    val shortErr = e.message?.trim().orEmpty()
                    var updatedLogs = currentItemLogs(itemId, runId)
                    if (shortErr.isNotEmpty()) {
                        updatedLogs = appendItemLog(updatedLogs, shortErr)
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
                    val friendlyErr = YtDlpConfigBuilder.classifyDownloadError(updatedLogs)
                    updateQueueItem(
                        itemId = itemId,
                        runId = runId,
                        session = session,
                        markEnded = true,
                        appendGlobalLog = friendlyErr,
                    ) { current ->
                        current.copy(
                            status = QueueItemStatus.Failed,
                            logs = updatedLogs,
                            message = friendlyErr,
                            errorLogSaved = savedLog,
                            processId = null,
                        )
                    }
                }
            } finally {
                sessionTracker.markWorkEnded(session)
                workDir.deleteRecursively()
                val wasLastSession = sessionTracker.finishSession(session)
                val startedMore = pumpQueue(appContext)
                if (wasLastSession && !startedMore && !hasQueuedItems()) {
                    DownloadForegroundService.stop(appContext)
                }
            }
        }
        job.invokeOnCompletion {
            val wasLastSession = sessionTracker.finishSession(session)
            val startedMore = pumpQueue(appContext)
            if (wasLastSession && !startedMore && !hasQueuedItems()) {
                DownloadForegroundService.stop(appContext)
            }
        }
        sessionTracker.attachJob(session, job) { it.cancel() }
    }

    private fun hasQueuedItems(): Boolean =
        _state.value.queue.any { it.status == QueueItemStatus.Queued }

    private fun currentItemLogs(itemId: String, runId: Long): List<String> =
        _state.value.queue.firstOrNull { it.id == itemId && it.runId == runId }?.logs.orEmpty()

    fun cancelQueueItem(context: Context, itemId: String, reason: String? = null) {
        val appContext = context.applicationContext
        val cancelMsg = reason?.takeIf { it.isNotBlank() } ?: "Descarga cancelada."
        var cancelledSession: CancelSessionResult<Job>? = null
        var cancelledExpansion: Pair<String, Job>? = null
        var stagedTrimPathToDelete: String? = null

        synchronized(queueLock) {
            val target = _state.value.queue.firstOrNull { it.id == itemId } ?: return
            if (!target.status.isInFlight) return

            stagedTrimPathToDelete = target.pendingStickerTrim?.sourceFilePath
            if (target.isPlaylistExpansion) {
                cancelledExpansion = playlistExpansionJobs.remove(itemId)
            } else {
                val pid = target.processId
                if (pid != null) {
                    cancelledSession = sessionTracker.cancelSession(pid, cancelMsg)
                }
            }

            updateQueueState { current ->
                current.copy(
                    queue = current.queue.map { existing ->
                        if (existing.id == itemId) {
                            existing.copy(
                                runId = existing.runId + 1L,
                                status = QueueItemStatus.Cancelled,
                                stage = DownloadStage("Cancelado", cancelMsg, isDeterminate = false),
                                progressPercent = 0f,
                                progressEtaSeconds = -1L,
                                isStickerConversion = false,
                                pendingStickerTrim = null,
                                message = cancelMsg,
                                processId = null,
                            )
                        } else {
                            existing
                        }
                    },
                )
            }
        }

        stagedTrimPathToDelete?.let { path ->
            File(path).parentFile?.let { parent ->
                scope.launch(Dispatchers.IO) { runCatching { parent.deleteRecursively() } }
            }
        }

        cancelledExpansion?.let { (pid, job) ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
            job.cancel()
        }

        cancelledSession?.let { cancelled ->
            val pid = cancelled.processId
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
            scope.launch {
                repeat(6) {
                    delay(100L)
                    if (!sessionTracker.isCurrent(cancelled.session)) return@launch
                    runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
                }
            }
            cancelled.job?.cancel()
        }

        val startedMore = pumpQueue(appContext)
        if (!startedMore && !hasActiveDownload()) {
            DownloadForegroundService.stop(appContext)
        }
    }

    fun retryQueueItem(context: Context, itemId: String, latestConfig: DownloadConfig): Result<Unit> {
        if (_state.value.updateStatus is UpdateStatus.Updating) {
            return Result.failure(
                IllegalStateException("Esperá a que termine la actualización antes de reintentar."),
            )
        }
        val appContext = context.applicationContext
        maxConcurrentDownloads = latestConfig.effectiveMaxConcurrentDownloads()

        var restartExpansion: Triple<Long, String, String>? = null
        synchronized(queueLock) {
            val target = _state.value.queue.firstOrNull { it.id == itemId }
            if (target != null && target.isPlaylistExpansion &&
                (target.status == QueueItemStatus.Failed || target.status == QueueItemStatus.Cancelled)
            ) {
                val nextRunId = target.runId + 1L
                val newProcessId = "pl-${UUID.randomUUID()}"
                updateQueueState { current ->
                    current.copy(
                        queue = current.queue.map { existing ->
                            if (existing.id == itemId) {
                                existing.copy(
                                    runId = nextRunId,
                                    status = QueueItemStatus.Processing,
                                    stage = DownloadStage(
                                        title = "Analizando playlist",
                                        detail = "Obteniendo lista de elementos...",
                                        isDeterminate = false,
                                    ),
                                    message = "",
                                    logs = emptyList(),
                                    processId = newProcessId,
                                )
                            } else {
                                existing
                            }
                        },
                    )
                }
                restartExpansion = Triple(nextRunId, target.normalizedUrl, newProcessId)
            } else {
                nextQueueOrder += 1L
                val order = nextQueueOrder
                updateQueueState { current ->
                    current.copy(queue = requeueItemAtFifoTail(current.queue, itemId, order))
                }
            }
        }
        restartExpansion?.let { (newRunId, url, pid) ->
            launchPlaylistExpansionJob(appContext, itemId, newRunId, url, pid)
            return Result.success(Unit)
        }
        pumpQueue(appContext)
        return Result.success(Unit)
    }

    fun removeQueueItem(itemId: String) {
        synchronized(queueLock) {
            updateQueueState { current ->
                current.copy(
                    queue = current.queue.filterNot { it.id == itemId && it.status.isClearable },
                )
            }
        }
    }

    fun clearFinishedQueueItems() {
        synchronized(queueLock) {
            updateQueueState { current ->
                current.copy(queue = clearFinishedQueueItemsFrom(current.queue))
            }
        }
    }

    fun cancelDownload(reason: String? = null) {
        cancelActiveOperation(reason)
    }

    fun cancelActiveOperation(reason: String? = null) {
        val cancelMsg = reason?.takeIf { it.isNotBlank() } ?: "Descarga cancelada."
        val cancelledSessions = sessionTracker.cancelAllActive(cancelMsg)
        val cancelledExpansions = playlistExpansionJobs.values.toList()
        playlistExpansionJobs.clear()

        synchronized(queueLock) {
            updateQueueState { current ->
                current.copy(
                    queue = current.queue.map { existing ->
                        if (existing.status.isInFlight) {
                            existing.copy(
                                runId = existing.runId + 1L,
                                status = QueueItemStatus.Cancelled,
                                stage = DownloadStage("Cancelado", cancelMsg, isDeterminate = false),
                                progressPercent = 0f,
                                progressEtaSeconds = -1L,
                                isStickerConversion = false,
                                pendingStickerTrim = null,
                                message = cancelMsg,
                                processId = null,
                            )
                        } else {
                            existing
                        }
                    },
                )
            }
        }

        for ((pid, job) in cancelledExpansions) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
            job.cancel()
        }

        for (cancelled in cancelledSessions) {
            val pid = cancelled.processId
            runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
            scope.launch {
                repeat(6) {
                    delay(100L)
                    if (!sessionTracker.isCurrent(cancelled.session)) return@launch
                    runCatching { YoutubeDL.getInstance().destroyProcessById(pid) }
                }
            }
            cancelled.job?.cancel()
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
        speedUpToFit: Boolean = false,
        defaultErrorMessage: String,
        errorLogConfig: DownloadConfig? = null,
        errorLogUrl: String? = null,
        itemId: String? = null,
        runId: Long? = null,
        session: DownloadSession<Job>? = null,
        isCancelled: () -> Boolean = { false },
    ) {
        currentCoroutineContext().ensureActive()
        if (session?.isCancelled == true || isCancelled()) {
            throw CancellationException("Operación cancelada.")
        }
        if (itemId != null && runId != null) {
            updateQueueItem(itemId, runId, session) { item ->
                item.copy(
                    status = QueueItemStatus.Processing,
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    progressLine = "Optimizando animación y audio para WhatsApp...",
                    stage = DownloadStage(
                        title = "Creando sticker",
                        detail = "Optimizando animación y audio para WhatsApp...",
                        isDeterminate = false,
                    ),
                    isStickerConversion = true,
                    pendingStickerTrim = null,
                )
            }
        }
        val converted = StickerConverter.convertFile(
            context = appContext,
            inputFile = sourceFile,
            workDir = workDir,
            startSeconds = startSeconds,
            requestedDurationSeconds = durationSeconds,
            speedUpToFit = speedUpToFit,
            isCancelled = { session?.isCancelled == true || isCancelled() },
        ) { logLine ->
            if (itemId != null && runId != null) {
                updateQueueItem(itemId, runId, session, appendGlobalLog = logLine) { current ->
                    current.copy(
                        progressLine = logLine,
                        stage = DownloadStage(
                            title = "Creando sticker",
                            detail = logLine,
                            isDeterminate = false,
                        ),
                        logs = appendItemLog(current.logs, logLine),
                    )
                }
            }
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            val msg = err.message?.takeIf { it.isNotBlank() } ?: defaultErrorMessage
            val currentLogs = if (itemId != null && runId != null) {
                currentItemLogs(itemId, runId)
            } else {
                _state.value.logs
            }
            val finalLogs = if (errorLogConfig != null && errorLogUrl != null) {
                appendItemLog(currentLogs, msg)
            } else {
                currentLogs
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
            if (itemId != null && runId != null) {
                updateQueueItem(itemId, runId, session, markEnded = true, appendGlobalLog = msg) { current ->
                    current.copy(
                        status = QueueItemStatus.Failed,
                        isStickerConversion = false,
                        logs = finalLogs,
                        message = msg,
                        errorLogSaved = savedLog,
                        processId = null,
                    )
                }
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
            if (itemId != null && runId != null) {
                updateQueueItem(itemId, runId, session, markEnded = true) { current ->
                    current.copy(
                        status = QueueItemStatus.Failed,
                        isStickerConversion = false,
                        message = msg,
                        processId = null,
                    )
                }
            }
            return
        }

        val hasAudio = addedEntry.soundFileName != null
        val doneMsg = if (hasAudio) {
            "Se agregó a tu paquete de WhatsApp (con audio)."
        } else {
            "Se agregó a tu paquete de WhatsApp (sin audio)."
        }
        if (itemId != null && runId != null) {
            updateQueueItem(
                itemId = itemId,
                runId = runId,
                session = session,
                markEnded = true,
                markCompleted = true,
                completedWasSticker = true,
            ) { current ->
                current.copy(
                    status = QueueItemStatus.Completed,
                    progressPercent = 100f,
                    progressEtaSeconds = -1L,
                    isStickerConversion = false,
                    stickerCreated = true,
                    message = doneMsg,
                    processId = null,
                )
            }
        }
    }

    fun finalizePendingStickerTrim(
        context: Context,
        sourceFilePath: String,
        startSeconds: Float,
        durationSeconds: Float,
        speedUpToFit: Boolean = false,
    ) {
        val gateToken = exclusiveGate.tryAcquire(OP_STICKER_TRIM) ?: return
        val appContext = context.applicationContext
        val sourceFile = File(sourceFilePath)
        val matchingItem = _state.value.queue.firstOrNull {
            it.pendingStickerTrim?.sourceFilePath == sourceFilePath
        }
        val trimExec = ActiveStickerTrim(
            token = gateToken,
            queueItemId = matchingItem?.id,
            queueRunId = matchingItem?.runId,
        )
        activeStickerTrim.set(trimExec)

        if (matchingItem != null) {
            updateQueueItem(matchingItem.id, matchingItem.runId) { current ->
                current.copy(
                    status = QueueItemStatus.Processing,
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    progressLine = "Optimizando animación y audio para WhatsApp...",
                    stage = DownloadStage(
                        title = "Creando sticker",
                        detail = "Optimizando animación y audio para WhatsApp...",
                        isDeterminate = false,
                    ),
                    isStickerConversion = true,
                    pendingStickerTrim = null,
                )
            }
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
            updateQueueState { it }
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
                    speedUpToFit = speedUpToFit,
                    defaultErrorMessage = "No se pudo convertir el tramo elegido a sticker.",
                    itemId = matchingItem?.id,
                    runId = matchingItem?.runId,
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
                    if (activeStickerTrim.get() === trimExec && matchingItem != null) {
                        updateQueueItem(matchingItem.id, matchingItem.runId) { current ->
                            current.copy(
                                status = QueueItemStatus.Failed,
                                isStickerConversion = false,
                                message = msg,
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
        synchronized(queueLock) {
            updateQueueState { current ->
                current.copy(
                    queue = current.queue.map { existing ->
                        if (existing.pendingStickerTrim?.sourceFilePath == sourceFilePath) {
                            existing.copy(
                                status = QueueItemStatus.Cancelled,
                                stage = DownloadStage("Cancelado", "Creación de sticker cancelada."),
                                isStickerConversion = false,
                                pendingStickerTrim = null,
                                message = "Creación de sticker cancelada.",
                            )
                        } else {
                            existing
                        }
                    },
                )
            }
        }
        val parentDir = File(sourceFilePath).parentFile ?: return
        scope.launch(Dispatchers.IO) {
            runCatching { parentDir.deleteRecursively() }
        }
    }

    suspend fun checkForYtDlpUpdate(context: Context): String? = withContext(Dispatchers.IO) {
        try {
            val installedVersion = YoutubeDL.getInstance()
                .version(context.applicationContext)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: return@withContext null
            val remoteTag = AppUpdater.fetchLatestReleaseTagCancellable(YTDLP_LATEST_RELEASE_URL)
                ?: return@withContext null
            if (isNewerYtDlpVersion(installedVersion, remoteTag)) remoteTag else null
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    fun startUpdate(context: Context) {
        if (hasActiveDownload()) {
            _state.update {
                it.copy(
                    updateStatus = UpdateStatus.Error(
                        "Hay descargas en curso. Esperá a que terminen para actualizar.",
                    ),
                )
            }
            return
        }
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
            val runtime = _state.value.runtimeState
            if (runtime is RuntimeState.Preparing) {
                _state.update {
                    it.copy(
                        updateStatus = UpdateStatus.Error(
                            "El motor todavía se está preparando. Esperá unos segundos.",
                        ),
                    )
                }
                return
            }
            val canUpdateEngine = runtime is RuntimeState.Ready

            val appContext = context.applicationContext
            _state.update { it.copy(updateStatus = UpdateStatus.Updating, logs = emptyList()) }

            val job = scope.launch {
                try {
                    val ytDlpStatus = if (canUpdateEngine) {
                        _state.update {
                            it.copy(logs = appendLog(it.logs, "Buscando actualizaciones del motor interno..."))
                        }
                        val status = YoutubeDL.getInstance().updateYoutubeDL(appContext)
                        val ytDlpLog = when (status) {
                            YoutubeDL.UpdateStatus.DONE -> "Motor interno actualizado."
                            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "El motor interno ya está al día."
                            null -> "No se pudo verificar el estado del motor interno."
                        }
                        _state.update { it.copy(logs = appendLog(it.logs, ytDlpLog)) }
                        status
                    } else {
                        _state.update {
                            it.copy(
                                logs = appendLog(
                                    it.logs,
                                    "Motor interno no disponible; verificando actualizaciones de la aplicación...",
                                ),
                            )
                        }
                        null
                    }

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
                            when {
                                !canUpdateEngine -> UpdateStatus.Success(
                                    "La app está al día (v${BuildConfig.VERSION_NAME}). Reintentá inicializar el motor desde la pestaña Descargar.",
                                )

                                ytDlpStatus == YoutubeDL.UpdateStatus.DONE -> UpdateStatus.Success(
                                    "Motor actualizado y app al día (v${BuildConfig.VERSION_NAME}).",
                                )

                                else -> UpdateStatus.Success(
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
        updateQueueState { it }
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
                                input.copyTo(out, bufferSize = FILE_COPY_BUFFER_BYTES)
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
                                input.copyTo(out, bufferSize = FILE_COPY_BUFFER_BYTES)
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
                                input.copyTo(out, bufferSize = FILE_COPY_BUFFER_BYTES)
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

    private suspend fun resolveDirectGifUrl(url: String): String? {
        if (YtDlpConfigBuilder.isDirectGifUrl(url)) return url
        if (!YtDlpConfigBuilder.isGifPageHost(url)) return null

        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    runCatching { conn.disconnect() }
                }
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                YtDlpConfigBuilder.extractGifUrlFromHtml(html)
            } finally {
                cancelHandle?.dispose()
                conn.disconnect()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun downloadDirectGifIntoWorkDir(
        gifUrl: String,
        workDir: File,
        itemId: String,
        runId: Long,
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
        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                runCatching { conn.disconnect() }
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IOException("HTTP Error $code al descargar el GIF directo.")
            }
            val totalBytes = conn.contentLengthLong
            val gifStage = DownloadStage(
                title = "Descargando GIF",
                detail = "Descargando animación...",
                isDeterminate = totalBytes > 0L,
            )
            updateQueueItem(itemId, runId, session) { current ->
                current.copy(
                    status = QueueItemStatus.Downloading,
                    stage = gifStage,
                    progressPercent = 0f,
                    progressEtaSeconds = -1L,
                    progressLine = "Descargando GIF...",
                )
            }
            var downloaded = 0L
            var lastProgressEmitMs = 0L
            var lastProgressPct = -1f
            conn.inputStream.use { input ->
                destFile.outputStream().use { out ->
                    val buffer = ByteArray(FILE_COPY_BUFFER_BYTES)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (session.isCancelled) throw CancellationException("Descarga cancelada.")
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100f) / totalBytes).coerceIn(0f, 100f)
                            val nowMs = android.os.SystemClock.elapsedRealtime()
                            if (pct >= 100f || nowMs - lastProgressEmitMs >= PROGRESS_THROTTLE_MS || pct - lastProgressPct >= 1f) {
                                lastProgressEmitMs = nowMs
                                lastProgressPct = pct
                                updateQueueItem(itemId, runId, session) { current ->
                                    current.copy(
                                        status = QueueItemStatus.Downloading,
                                        progressPercent = pct,
                                        progressLine = "Descargando GIF...",
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } finally {
            cancelHandle?.dispose()
            conn.disconnect()
        }
    }

    internal class ProgressUpdateThrottle(
        private val minIntervalMs: Long = PROGRESS_THROTTLE_MS,
    ) {
        private var lastEmitMs = 0L
        private var lastPercent = -1f

        @Synchronized
        fun shouldEmit(percent: Float, nowMs: Long = android.os.SystemClock.elapsedRealtime()): Boolean {
            if (percent >= 100f || lastPercent < 0f) {
                lastEmitMs = nowMs
                lastPercent = percent
                return true
            }
            if (nowMs - lastEmitMs >= minIntervalMs || kotlin.math.abs(percent - lastPercent) >= 0.5f) {
                lastEmitMs = nowMs
                lastPercent = percent
                return true
            }
            return false
        }
    }

    private fun handleYtDlpProgressLine(
        itemId: String,
        runId: Long,
        session: DownloadSession<Job>,
        progress: Float,
        etaInSeconds: Long,
        line: String,
        isAudioOnlyDownload: Boolean,
        detectedTwitterGif: AtomicBoolean? = null,
        profiler: DownloadStageProfiler? = null,
        progressThrottle: ProgressUpdateThrottle? = null,
    ) {
        if (session.isCancelled) {
            runCatching { YoutubeDL.getInstance().destroyProcessById(session.processId) }
            return
        }
        if (!sessionTracker.isCurrent(session)) return
        val trimmedLine = line.trim()
        if (trimmedLine.isNotEmpty()) {
            YtDlpConfigBuilder.parseMediaUrlIsTwitterGif(trimmedLine)?.let { isGif ->
                detectedTwitterGif?.set(isGif)
                return
            }
        }
        val isPureProgressTick = trimmedLine.startsWith("[download]", ignoreCase = true) &&
            trimmedLine.contains('%') &&
            !isDestinationLine(trimmedLine) &&
            !trimmedLine.contains("has already been downloaded", ignoreCase = true)
        if (isPureProgressTick && progress >= 0f) {
            profiler?.enter(DownloadPhase.Download)
            if (progressThrottle != null && !progressThrottle.shouldEmit(progress)) {
                return
            }
        }
        val globalLogLine = if (trimmedLine.isNotEmpty() && !isPureProgressTick && parseItemTitleLine(trimmedLine) == null) {
            trimmedLine
        } else {
            null
        }
        updateQueueItem(itemId, runId, session, appendGlobalLog = globalLogLine) { current ->
            val parsedTitle = if (trimmedLine.isNotEmpty()) {
                parseItemTitleLine(trimmedLine)
            } else {
                null
            }
            if (parsedTitle != null) {
                val updatedPlaylist = current.playlistProgress?.copy(currentTitle = parsedTitle)
                return@updateQueueItem current.copy(playlistProgress = updatedPlaylist)
            }

            val updatedLogs = if (trimmedLine.isNotEmpty() && !isPureProgressTick) {
                appendItemLog(current.logs, trimmedLine)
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
                    currentStage = current.stage,
                    isAudioOnly = isAudioOnlyDownload,
                )
            } else {
                null
            }
            if (parsedStage != null) {
                profiler?.enterStage(parsedStage)
            }
            val newDestination = isDestinationLine(trimmedLine)
            var nextStage = parsedStage ?: current.stage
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
                profiler?.enter(DownloadPhase.Download)
                nextProgress = progress.coerceIn(0f, 100f)
                nextEta = etaInSeconds
            }

            current.copy(
                status = classifyActiveQueueStatus(nextStage),
                progressPercent = nextProgress,
                progressEtaSeconds = nextEta,
                progressLine = if (trimmedLine.isNotEmpty()) trimmedLine else current.progressLine,
                stage = nextStage,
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
