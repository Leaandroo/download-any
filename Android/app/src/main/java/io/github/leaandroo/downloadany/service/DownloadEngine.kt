package io.github.leaandroo.downloadany.service

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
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
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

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

data class DownloadEngineState(
    val runtimeState: RuntimeState = RuntimeState.Preparing,
    val downloadStatus: DownloadStatus = DownloadStatus.Idle,
    val updateStatus: UpdateStatus = UpdateStatus.Idle,
    val progressPercent: Float = 0f,
    val progressEtaSeconds: Long = -1L,
    val progressLine: String = "",
    val logs: List<String> = emptyList(),
)

object DownloadEngine {

    private const val MAX_LOG_LINES = 400
    private const val DOWNLOADS_SUBFOLDER = "DownloadAny"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DownloadEngineState())
    val state: StateFlow<DownloadEngineState> = _state.asStateFlow()

    private val runtimeInitInProgress = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    @Volatile
    private var currentProcessId: String? = null

    @Volatile
    private var currentDownloadJob: Job? = null

    @Volatile
    private var currentUpdateJob: Job? = null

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
    ) {
        if (_state.value.downloadStatus is DownloadStatus.Running) return

        when (val runtime = _state.value.runtimeState) {
            is RuntimeState.Preparing -> {
                _state.update {
                    it.copy(
                        downloadStatus = DownloadStatus.Error(
                            "El motor de descargas todavía se está preparando. Esperá unos segundos.",
                        ),
                    )
                }
                return
            }

            is RuntimeState.Failed -> {
                _state.update {
                    it.copy(downloadStatus = DownloadStatus.Error(runtime.message))
                }
                return
            }

            is RuntimeState.Ready -> Unit
        }

        val normalizedUrl = YtDlpConfigBuilder.normalizeUrl(rawUrl).getOrElse { err ->
            _state.update {
                it.copy(
                    downloadStatus = DownloadStatus.Error(
                        err.message ?: "La URL no es válida.",
                    ),
                )
            }
            return
        }

        val appContext = context.applicationContext
        val effectiveConfig = config.copy(noPlaylist = !downloadYoutubePlaylist)
        val processId = "dl-${UUID.randomUUID()}"

        cancelled.set(false)
        currentProcessId = processId

        _state.update {
            it.copy(
                downloadStatus = DownloadStatus.Running,
                progressPercent = 0f,
                progressEtaSeconds = -1L,
                progressLine = "Iniciando descarga...",
                logs = emptyList(),
            )
        }

        DownloadForegroundService.start(appContext)

        currentDownloadJob = scope.launch {
            val workDir = File(appContext.cacheDir, "download-work/${UUID.randomUUID()}")
            try {
                if (!workDir.mkdirs() && !workDir.isDirectory) {
                    throw IOException("No se pudo crear la carpeta temporal de descarga.")
                }

                // Direct `.gif` URLs and Tenor/Giphy pages bypass yt-dlp (which rejects `image/gif`).
                val directGifUrl = resolveDirectGifUrl(normalizedUrl)
                if (directGifUrl != null) {
                    downloadDirectGifIntoWorkDir(directGifUrl, workDir)
                } else {
                    val cookiesPath = CookiesManager.cookiesFilePath(appContext)
                    val shouldAutoGif = effectiveConfig.mode != DownloadMode.AudioOnly &&
                        effectiveConfig.videoContainer != VideoContainer.Gif &&
                        (
                            YtDlpConfigBuilder.isTwitterGifUrl(normalizedUrl) ||
                                (
                                    DetectedPlatform.detect(normalizedUrl) == DetectedPlatform.Twitter &&
                                        isTwitterGifByMetadata(normalizedUrl, cookiesPath)
                                    )
                            )
                    val downloadConfig = if (shouldAutoGif) {
                        _state.update { current ->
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

                    val request = YtDlpConfigBuilder.buildYoutubeDLRequest(
                        url = normalizedUrl,
                        config = downloadConfig,
                        workDirPath = workDir.absolutePath,
                        cookiesFilePath = cookiesPath,
                    )

                    val response = YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                        val trimmedLine = line.trim()
                        _state.update { current ->
                            val updatedLogs = if (trimmedLine.isNotEmpty()) {
                                appendLog(current.logs, trimmedLine)
                            } else {
                                current.logs
                            }
                            val nextProgress = if (progress >= 0f) {
                                progress.coerceIn(0f, 100f)
                            } else {
                                current.progressPercent
                            }
                            current.copy(
                                progressPercent = nextProgress,
                                progressEtaSeconds = etaInSeconds,
                                progressLine = if (trimmedLine.isNotEmpty()) trimmedLine else current.progressLine,
                                logs = updatedLogs,
                            )
                        }
                    }

                    if (cancelled.get()) {
                        _state.update {
                            it.copy(
                                downloadStatus = DownloadStatus.Error(
                                    message = "Descarga cancelada.",
                                    isCancelled = true,
                                ),
                            )
                        }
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
                        _state.update { current ->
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

                if (cancelled.get()) {
                    _state.update {
                        it.copy(
                            downloadStatus = DownloadStatus.Error(
                                message = "Descarga cancelada.",
                                isCancelled = true,
                            ),
                        )
                    }
                    return@launch
                }

                val producedFiles = workDir.walkTopDown()
                    .filter { it.isFile && !isTempDownloadArtifact(it.name) }
                    .toList()

                if (producedFiles.isEmpty()) {
                    val savedLog = writeErrorLogFile(
                        context = appContext,
                        config = effectiveConfig,
                        url = normalizedUrl,
                        logs = _state.value.logs,
                    )
                    _state.update {
                        it.copy(
                            downloadStatus = DownloadStatus.Error(
                                message = "No se encontró ningún archivo descargado.",
                                errorLogSaved = savedLog,
                            ),
                        )
                    }
                    return@launch
                }

                val platformLabel = DetectedPlatform.detect(normalizedUrl).label
                val savedFiles = exportDownloadedFiles(
                    context = appContext,
                    files = producedFiles,
                    config = effectiveConfig,
                    platformLabel = platformLabel,
                )
                val successMsg = if (savedFiles.size == 1) {
                    "¡Descarga completada!"
                } else {
                    "¡Descarga completada! (${savedFiles.size} archivos guardados)"
                }

                _state.update {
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
                _state.update {
                    it.copy(
                        downloadStatus = DownloadStatus.Error(
                            message = "Descarga cancelada.",
                            isCancelled = true,
                        ),
                    )
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(
                        downloadStatus = DownloadStatus.Error(
                            message = "Descarga cancelada.",
                            isCancelled = true,
                        ),
                    )
                }
            } catch (e: Exception) {
                if (cancelled.get()) {
                    _state.update {
                        it.copy(
                            downloadStatus = DownloadStatus.Error(
                                message = "Descarga cancelada.",
                                isCancelled = true,
                            ),
                        )
                    }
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
                    _state.update { current ->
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
                currentProcessId = null
                currentDownloadJob = null
                workDir.deleteRecursively()
                DownloadForegroundService.stop(appContext)
            }
        }
    }

    fun cancelDownload() {
        cancelled.set(true)
        currentProcessId?.let { id ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(id) }
        }
        currentDownloadJob?.cancel()
    }

    fun startUpdate(context: Context) {
        if (_state.value.updateStatus is UpdateStatus.Updating) return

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

        currentUpdateJob = scope.launch {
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

                    is AppUpdateCheckResult.UpToDate -> {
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
                currentUpdateJob = null
            }
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun dismissUpdateStatus() {
        _state.update { it.copy(updateStatus = UpdateStatus.Idle) }
    }

    fun dismissDownloadStatus() {
        _state.update {
            if (it.downloadStatus is DownloadStatus.Success ||
                it.downloadStatus is DownloadStatus.Error
            ) {
                it.copy(downloadStatus = DownloadStatus.Idle)
            } else {
                it
            }
        }
    }

    private fun isTwitterGifByMetadata(url: String, cookiesFilePath: String?): Boolean {
        return runCatching {
            val probeRequest = YoutubeDLRequest(url).apply {
                addOption("--no-playlist")
                addOption("--playlist-items", "1")
                if (!cookiesFilePath.isNullOrBlank()) {
                    addOption("--cookies", cookiesFilePath)
                }
            }
            val info = YoutubeDL.getInstance().getInfo(probeRequest)
            val directUrlMatch = info.url?.let { YtDlpConfigBuilder.isTwitterGifUrl(it) } == true
            val formatUrlMatch = info.formats?.any { fmt ->
                fmt.url?.let { YtDlpConfigBuilder.isTwitterGifUrl(it) } == true
            } == true
            directUrlMatch || formatUrlMatch
        }.getOrDefault(false)
    }

    private fun writeErrorLogFile(
        context: Context,
        config: DownloadConfig,
        url: String,
        logs: List<String>,
    ): Boolean {
        val content = buildString {
            appendLine("Download Any - Registro de error")
            appendLine("URL: $url")
            appendLine("Fecha (ms): ${System.currentTimeMillis()}")
            appendLine("----------------------------------------")
            if (logs.isEmpty()) {
                appendLine("(Sin salida técnica registrada)")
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
                val rootDoc = DocumentFile.fromTreeUri(context, Uri.parse(treeUriRaw))
                    ?: return@runCatching false
                rootDoc.findFile(fileName)?.delete()
                val doc = rootDoc.createFile("text/plain", fileName) ?: return@runCatching false
                context.contentResolver.openOutputStream(doc.uri)?.use { it.write(bytes) }
                    ?: return@runCatching false
                true
            }.getOrDefault(false)
            if (savedSaf) return true
        }

        // 2. MediaStore Downloads/DownloadAny on Android 10+
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val savedMediaStore = runCatching {
                val resolver = context.contentResolver
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBFOLDER/"
                runCatching {
                    resolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                        arrayOf(fileName, relPath),
                    )
                }
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBFOLDER",
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@runCatching false
                resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return@runCatching false
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                    null,
                    null,
                )
                true
            }.getOrDefault(false)
            if (savedMediaStore) return true
        }

        // 3. Legacy Downloads or app-private external fallback
        return runCatching {
            @Suppress("DEPRECATION")
            val downloadsDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                DOWNLOADS_SUBFOLDER,
            )
            val targetDir = if (downloadsDir.exists() || downloadsDir.mkdirs()) {
                downloadsDir
            } else {
                context.getExternalFilesDir(null) ?: context.filesDir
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

    private fun isTempDownloadArtifact(name: String): Boolean {
        val lower = name.lowercase(Locale.ROOT)
        return lower.endsWith(".part") || lower.endsWith(".ytdl") || lower.endsWith(".temp")
    }

    private fun guessMimeType(file: File): String {
        val ext = file.extension.lowercase(Locale.ROOT)
        if (ext.isEmpty()) return "application/octet-stream"
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            ?: when (ext) {
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "mp4" -> "video/mp4"
                "gif" -> "image/gif"
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "opus" -> "audio/opus"
                "flac" -> "audio/flac"
                "wav" -> "audio/wav"
                "vtt" -> "text/vtt"
                "srt" -> "application/x-subrip"
                else -> "application/octet-stream"
            }
    }

    private fun exportDownloadedFiles(
        context: Context,
        files: List<File>,
        config: DownloadConfig,
        platformLabel: String,
    ): List<SavedFileRef> {
        val saved = mutableListOf<SavedFileRef>()
        val treeUriRaw = config.outputTreeUri.trim()

        if (treeUriRaw.isNotEmpty()) {
            val treeUri = Uri.parse(treeUriRaw)
            val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
                ?: throw IOException("No se pudo acceder a la carpeta seleccionada.")

            for (file in files) {
                val mimeType = guessMimeType(file)
                val targetDoc = rootDoc.createFile(mimeType, file.name)
                    ?: throw IOException("No se pudo crear el archivo ${file.name} en la carpeta elegida.")

                context.contentResolver.openOutputStream(targetDoc.uri)?.use { out ->
                    file.inputStream().use { input ->
                        input.copyTo(out)
                    }
                } ?: throw IOException("No se pudo escribir el archivo ${file.name}.")
                val finalName = targetDoc.name?.takeIf { it.isNotBlank() } ?: file.name
                val uriStr = targetDoc.uri.toString()
                DownloadHistoryStore.record(
                    context = context,
                    uriString = uriStr,
                    fileName = finalName,
                    sizeBytes = file.length(),
                    mimeType = mimeType,
                    platform = platformLabel,
                )
                saved.add(SavedFileRef(uriStr, finalName, mimeType))
            }
            return saved
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            for (file in files) {
                val mimeType = guessMimeType(file)
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBFOLDER",
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("No se pudo guardar ${file.name} en Descargas.")

                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        file.inputStream().use { input ->
                            input.copyTo(out)
                        }
                    } ?: throw IOException("No se pudo escribir ${file.name} en Descargas.")

                    val publishValues = ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, publishValues, null, null)
                    val uriStr = itemUri.toString()
                    DownloadHistoryStore.record(
                        context = context,
                        uriString = uriStr,
                        fileName = file.name,
                        sizeBytes = file.length(),
                        mimeType = mimeType,
                        platform = platformLabel,
                    )
                    saved.add(SavedFileRef(uriStr, file.name, mimeType))
                } catch (e: Exception) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    throw e
                }
            }
            return saved
        }

        @Suppress("DEPRECATION")
        val downloadsRoot = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS,
        )
        val targetDir = File(downloadsRoot, DOWNLOADS_SUBFOLDER)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("No se pudo crear la carpeta de descargas.")
        }

        for (file in files) {
            val mimeType = guessMimeType(file)
            val destFile = resolveUniqueFile(targetDir, file.name)
            file.inputStream().use { input ->
                destFile.outputStream().use { out ->
                    input.copyTo(out)
                }
            }
            val uriStr = Uri.fromFile(destFile).toString()
            DownloadHistoryStore.record(
                context = context,
                uriString = uriStr,
                fileName = destFile.name,
                sizeBytes = destFile.length(),
                mimeType = mimeType,
                platform = platformLabel,
            )
            saved.add(SavedFileRef(uriStr, destFile.name, mimeType))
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

    private fun downloadDirectGifIntoWorkDir(gifUrl: String, workDir: File) {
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
            var downloaded = 0L
            conn.inputStream.use { input ->
                destFile.outputStream().use { out ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        if (cancelled.get()) throw CancellationException("Descarga cancelada.")
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        downloaded += read
                        if (totalBytes > 0L) {
                            val pct = ((downloaded * 100f) / totalBytes).coerceIn(0f, 100f)
                            _state.update {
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
