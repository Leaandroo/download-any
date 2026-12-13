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
import io.github.leaandroo.downloadany.BuildConfig
import io.github.leaandroo.downloadany.core.CookiesManager
import io.github.leaandroo.downloadany.core.DetectedPlatform
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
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
    data class Error(val message: String) : DownloadStatus()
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

                val request = YtDlpConfigBuilder.buildYoutubeDLRequest(
                    url = normalizedUrl,
                    config = effectiveConfig,
                    workDirPath = workDir.absolutePath,
                    cookiesFilePath = CookiesManager.cookiesFilePath(appContext),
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
                        it.copy(downloadStatus = DownloadStatus.Error("Descarga cancelada."))
                    }
                    return@launch
                }

                if (response.exitCode != 0) {
                    val stderrLines = response.err.orEmpty()
                        .lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .toList()
                    _state.update { current ->
                        var logs = current.logs
                        for (line in stderrLines) {
                            if (logs.lastOrNull() != line) {
                                logs = appendLog(logs, line)
                            }
                        }
                        current.copy(
                            logs = logs,
                            downloadStatus = DownloadStatus.Error(
                                YtDlpConfigBuilder.classifyDownloadError(logs),
                            ),
                        )
                    }
                    return@launch
                }

                val producedFiles = workDir.walkTopDown()
                    .filter { it.isFile && !isTempDownloadArtifact(it.name) }
                    .toList()

                if (producedFiles.isEmpty()) {
                    _state.update {
                        it.copy(
                            downloadStatus = DownloadStatus.Error(
                                "No se encontró ningún archivo descargado. Abrí el registro para ver el detalle.",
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
                    it.copy(downloadStatus = DownloadStatus.Error("Descarga cancelada."))
                }
            } catch (_: CancellationException) {
                _state.update {
                    it.copy(downloadStatus = DownloadStatus.Error("Descarga cancelada."))
                }
            } catch (e: Exception) {
                if (cancelled.get()) {
                    _state.update {
                        it.copy(downloadStatus = DownloadStatus.Error("Descarga cancelada."))
                    }
                } else {
                    val errText = e.message?.trim().orEmpty()
                    _state.update { current ->
                        val updatedLogs = if (errText.isNotEmpty()) {
                            appendLog(current.logs, errText)
                        } else {
                            current.logs
                        }
                        current.copy(
                            logs = updatedLogs,
                            downloadStatus = DownloadStatus.Error(
                                YtDlpConfigBuilder.classifyDownloadError(updatedLogs),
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
            if (it.downloadStatus is DownloadStatus.Success) {
                it.copy(downloadStatus = DownloadStatus.Idle)
            } else {
                it
            }
        }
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
