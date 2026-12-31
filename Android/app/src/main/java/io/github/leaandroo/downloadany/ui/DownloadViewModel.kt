package io.github.leaandroo.downloadany.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.leaandroo.downloadany.BuildConfig
import io.github.leaandroo.downloadany.core.AutoDeleteAfter
import io.github.leaandroo.downloadany.core.ChangelogParser
import io.github.leaandroo.downloadany.core.ChangelogRelease
import io.github.leaandroo.downloadany.core.ConfigStore
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadHistoryItem
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.service.AppUpdater
import io.github.leaandroo.downloadany.service.DownloadEngine
import io.github.leaandroo.downloadany.service.DownloadEngineState
import io.github.leaandroo.downloadany.service.RuntimeState
import io.github.leaandroo.downloadany.service.UpdateStatus
import io.github.leaandroo.downloadany.stickers.StickerConverter
import io.github.leaandroo.downloadany.stickers.StickerPackState
import io.github.leaandroo.downloadany.stickers.StickerPackStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

data class PendingDownloadTrim(
    val item: DownloadHistoryItem,
    val durationMs: Long,
)

data class PendingStickerTrim(
    val sourceUri: Uri,
    val durationMs: Long,
    val notifyDownloadsFeedback: Boolean,
)

data class AvailableUpdatesInfo(
    val appLatestVersion: String? = null,
    val ytDlpLatestVersion: String? = null,
) {
    val hasAny: Boolean
        get() = appLatestVersion != null || ytDlpLatestVersion != null
}

class DownloadViewModel(application: Application) : AndroidViewModel(application) {

    private val configStore = ConfigStore(application)

    private val _config = MutableStateFlow(configStore.load())
    val config: StateFlow<DownloadConfig> = _config.asStateFlow()

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _downloadYoutubePlaylist = MutableStateFlow(false)
    val downloadYoutubePlaylist: StateFlow<Boolean> = _downloadYoutubePlaylist.asStateFlow()

    private val _asWhatsAppSticker = MutableStateFlow(false)
    val asWhatsAppSticker: StateFlow<Boolean> = _asWhatsAppSticker.asStateFlow()

    private val _downloads = MutableStateFlow<List<DownloadHistoryItem>>(emptyList())
    val downloads: StateFlow<List<DownloadHistoryItem>> = _downloads.asStateFlow()

    private val _downloadsFeedback = MutableStateFlow<Pair<Boolean, String>?>(null)
    val downloadsFeedback: StateFlow<Pair<Boolean, String>?> = _downloadsFeedback.asStateFlow()

    private val _stickerPack = MutableStateFlow(StickerPackState())
    val stickerPack: StateFlow<StickerPackState> = _stickerPack.asStateFlow()

    private val _stickerFeedback = MutableStateFlow<Pair<Boolean, String>?>(null)
    val stickerFeedback: StateFlow<Pair<Boolean, String>?> = _stickerFeedback.asStateFlow()

    private val _stickerBusy = MutableStateFlow(false)
    val stickerBusy: StateFlow<Boolean> = _stickerBusy.asStateFlow()

    private val _stickerProgressText = MutableStateFlow("")
    val stickerProgressText: StateFlow<String> = _stickerProgressText.asStateFlow()

    private val _pendingStickerTrim = MutableStateFlow<PendingStickerTrim?>(null)
    val pendingStickerTrim: StateFlow<PendingStickerTrim?> = _pendingStickerTrim.asStateFlow()

    private val _pendingVideoTrim = MutableStateFlow<PendingDownloadTrim?>(null)
    val pendingVideoTrim: StateFlow<PendingDownloadTrim?> = _pendingVideoTrim.asStateFlow()

    private val _pendingRenameFallback = MutableStateFlow<DownloadHistoryItem?>(null)
    val pendingRenameFallback: StateFlow<DownloadHistoryItem?> = _pendingRenameFallback.asStateFlow()

    private val _videoTrimBusy = MutableStateFlow(false)
    val videoTrimBusy: StateFlow<Boolean> = _videoTrimBusy.asStateFlow()

    private val _videoTrimProgressText = MutableStateFlow("")
    val videoTrimProgressText: StateFlow<String> = _videoTrimProgressText.asStateFlow()

    private val _whatsNewRelease = MutableStateFlow<ChangelogRelease?>(null)
    val whatsNewRelease: StateFlow<ChangelogRelease?> = _whatsNewRelease.asStateFlow()

    private val _updateAvailableModal = MutableStateFlow<AvailableUpdatesInfo?>(null)
    val updateAvailableModal: StateFlow<AvailableUpdatesInfo?> = _updateAvailableModal.asStateFlow()

    private val startupUpdateSuppressed = AtomicBoolean(false)

    val engineState: StateFlow<DownloadEngineState> = DownloadEngine.state

    init {
        val initialConfig = _config.value
        val latestRelease = ChangelogParser.loadLatestFromAssets(application)
        if (latestRelease != null &&
            initialConfig.lastSeenChangelogVersion.trim() != latestRelease.version
        ) {
            _whatsNewRelease.value = latestRelease
        }
        refreshDownloads()
        refreshStickerPack()
        checkForStartupUpdates()
    }

    fun setUrl(value: String) {
        _url.value = value
    }

    fun setYoutubePlaylist(enabled: Boolean) {
        _downloadYoutubePlaylist.value = enabled
    }

    fun setAsWhatsAppSticker(enabled: Boolean) {
        _asWhatsAppSticker.value = enabled
    }

    fun updateConfig(transform: (DownloadConfig) -> DownloadConfig) {
        val previous = _config.value
        val updated = transform(previous)
        _config.value = updated
        configStore.save(updated)
        if (updated.autoDeleteAfter != previous.autoDeleteAfter &&
            updated.autoDeleteAfter.maxAgeMillis != null
        ) {
            refreshDownloads()
        }
    }

    suspend fun previewExpiredManagedCount(period: AutoDeleteAfter): Int {
        val maxAge = period.maxAgeMillis ?: return 0
        val currentConfig = _config.value
        return withContext(Dispatchers.IO) {
            DownloadHistoryStore.countExpiredManaged(
                context = getApplication(),
                outputTreeUri = currentConfig.outputTreeUri,
                maxAgeMillis = maxAge,
            )
        }
    }

    fun dismissWhatsNew() {
        val release = _whatsNewRelease.value ?: return
        _whatsNewRelease.value = null
        updateConfig { it.copy(lastSeenChangelogVersion = release.version) }
    }

    fun showWhatsNewPreview() {
        val latestRelease = ChangelogParser.loadLatestFromAssets(getApplication()) ?: return
        _whatsNewRelease.value = latestRelease
    }

    fun setOutputFolder(uri: Uri, label: String) {
        val cleanLabel = label.trim().ifEmpty { "Carpeta elegida" }
        updateConfig { current ->
            current.copy(
                outputTreeUri = uri.toString(),
                outputFolderLabel = cleanLabel,
            )
        }
        refreshDownloads()
    }

    fun startDownload() {
        DownloadEngine.startDownload(
            context = getApplication(),
            rawUrl = _url.value,
            config = _config.value,
            downloadYoutubePlaylist = _downloadYoutubePlaylist.value,
            asWhatsAppSticker = _asWhatsAppSticker.value,
        )
    }

    fun cancelDownload() {
        DownloadEngine.cancelDownload()
    }

    fun startUpdate() {
        startupUpdateSuppressed.set(true)
        _updateAvailableModal.value = null
        DownloadEngine.startUpdate(getApplication())
    }

    fun dismissUpdateAvailableModal() {
        startupUpdateSuppressed.set(true)
        _updateAvailableModal.value = null
    }

    private fun checkForStartupUpdates() {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val appCheck = async {
                    AppUpdater.checkForAppUpdate(BuildConfig.VERSION_NAME)
                }
                val ytDlpCheck = async {
                    val settledState = withTimeoutOrNull(15_000L) {
                        DownloadEngine.state.first { it.runtimeState !is RuntimeState.Preparing }
                    }
                    if (settledState?.runtimeState is RuntimeState.Ready) {
                        DownloadEngine.checkForYtDlpUpdate(getApplication())
                    } else {
                        null
                    }
                }
                val info = AvailableUpdatesInfo(
                    appLatestVersion = appCheck.await(),
                    ytDlpLatestVersion = ytDlpCheck.await(),
                )
                if (
                    info.hasAny &&
                    !startupUpdateSuppressed.get() &&
                    DownloadEngine.state.value.updateStatus is UpdateStatus.Idle
                ) {
                    _updateAvailableModal.value = info
                }
            }
        }
    }

    fun clearLogs() {
        DownloadEngine.clearLogs()
    }

    fun dismissDownloadStatus() {
        DownloadEngine.dismissDownloadStatus()
    }

    fun refreshDownloads() {
        viewModelScope.launch(Dispatchers.IO) {
            val currentConfig = _config.value
            val maxAge = currentConfig.autoDeleteAfter.maxAgeMillis
            if (maxAge != null) {
                DownloadHistoryStore.cleanupExpired(
                    context = getApplication(),
                    outputTreeUri = currentConfig.outputTreeUri,
                    maxAgeMillis = maxAge,
                )
            }
            _downloads.value = DownloadHistoryStore.listDownloadsInFolder(
                context = getApplication(),
                outputTreeUri = currentConfig.outputTreeUri,
            )
        }
    }

    fun renameDownload(
        item: DownloadHistoryItem,
        newName: String,
        successMessage: (DownloadHistoryItem) -> String = { "Archivo renombrado." },
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val result = DownloadHistoryStore.rename(app, item, newName)
            _downloads.value = DownloadHistoryStore.listDownloadsInFolder(
                context = app,
                outputTreeUri = _config.value.outputTreeUri,
            )
            _downloadsFeedback.value = result.fold(
                onSuccess = { renamed -> true to successMessage(renamed) },
                onFailure = { err ->
                    false to (err.message?.takeIf { it.isNotBlank() } ?: "No se pudo renombrar el archivo.")
                },
            )
        }
    }

    fun deleteDownload(item: DownloadHistoryItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = DownloadHistoryStore.delete(getApplication(), item)
            _downloads.value = DownloadHistoryStore.listDownloadsInFolder(
                context = getApplication(),
                outputTreeUri = _config.value.outputTreeUri,
            )
            _downloadsFeedback.value = result.fold(
                onSuccess = { true to "Archivo borrado." },
                onFailure = { err ->
                    false to (err.message?.takeIf { it.isNotBlank() } ?: "No se pudo borrar el archivo.")
                },
            )
        }
    }

    fun dismissDownloadsFeedback() {
        _downloadsFeedback.value = null
    }

    fun refreshStickerPack() {
        viewModelScope.launch(Dispatchers.IO) {
            _stickerPack.value = StickerPackStore.loadPack(getApplication())
        }
    }

    fun removeSticker(stickerId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _stickerPack.value = StickerPackStore.removeSticker(getApplication(), stickerId)
            _stickerFeedback.value = true to "Sticker eliminado del paquete."
        }
    }

    fun renameStickerPack(newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _stickerPack.value = StickerPackStore.renamePack(getApplication(), newName)
            _stickerFeedback.value = true to "Nombre del paquete actualizado."
        }
    }

    fun setStickerFeedback(isSuccess: Boolean, message: String) {
        _stickerFeedback.value = isSuccess to message
    }

    fun dismissStickerFeedback() {
        _stickerFeedback.value = null
    }

    fun createStickerFromDownload(item: DownloadHistoryItem) {
        startStickerCreationFromUri(
            sourceUri = Uri.parse(item.uriString),
            notifyDownloadsFeedback = true,
        )
    }

    fun createStickerFromDevice(sourceUri: Uri) {
        startStickerCreationFromUri(
            sourceUri = sourceUri,
            notifyDownloadsFeedback = false,
        )
    }

    private fun startStickerCreationFromUri(
        sourceUri: Uri,
        notifyDownloadsFeedback: Boolean,
    ) {
        if (_stickerBusy.value || _videoTrimBusy.value) return
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val currentPack = StickerPackStore.loadPack(app)
            if (currentPack.stickers.size >= StickerPackStore.MAX_STICKERS_PER_PACK) {
                val msg = "El paquete llegó al máximo de ${StickerPackStore.MAX_STICKERS_PER_PACK} stickers de WhatsApp. Borrá alguno para agregar más."
                if (notifyDownloadsFeedback) {
                    _downloadsFeedback.value = false to msg
                }
                _stickerFeedback.value = false to msg
                return@launch
            }
            val durationMs = StickerConverter.probeDurationMs(app, sourceUri)
            if (durationMs > StickerConverter.TRIM_THRESHOLD_MS) {
                _pendingStickerTrim.value = PendingStickerTrim(
                    sourceUri = sourceUri,
                    durationMs = durationMs,
                    notifyDownloadsFeedback = notifyDownloadsFeedback,
                )
            } else {
                convertUriToSticker(
                    sourceUri = sourceUri,
                    startSeconds = 0f,
                    durationSeconds = StickerConverter.MAX_DURATION_SECONDS.toFloat(),
                    notifyDownloadsFeedback = notifyDownloadsFeedback,
                )
            }
        }
    }

    fun confirmStickerTrim(startSeconds: Float, durationSeconds: Float) {
        val pending = _pendingStickerTrim.value ?: return
        _pendingStickerTrim.value = null
        if (_stickerBusy.value) return
        viewModelScope.launch(Dispatchers.IO) {
            convertUriToSticker(
                sourceUri = pending.sourceUri,
                startSeconds = startSeconds,
                durationSeconds = durationSeconds,
                notifyDownloadsFeedback = pending.notifyDownloadsFeedback,
            )
        }
    }

    fun cancelStickerTrim() {
        _pendingStickerTrim.value = null
    }

    fun consumePendingRenameFallback() {
        _pendingRenameFallback.value = null
    }

    fun requestTrimVideo(item: DownloadHistoryItem) {
        if (_videoTrimBusy.value || _stickerBusy.value) return
        viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val durationMs = StickerConverter.probeDurationMs(app, Uri.parse(item.uriString))
            if (durationMs < 1_500L) {
                _pendingRenameFallback.value = item
            } else {
                _pendingVideoTrim.value = PendingDownloadTrim(item = item, durationMs = durationMs)
            }
        }
    }

    fun confirmVideoTrim(
        startSeconds: Float,
        durationSeconds: Float,
        newFileName: String? = null,
    ) {
        val pending = _pendingVideoTrim.value ?: return
        _pendingVideoTrim.value = null
        if (_videoTrimBusy.value) return

        val totalDurationSec = (pending.durationMs / 1000f).coerceAtLeast(1f)
        val isTrimmed = startSeconds > 0.05f ||
            (startSeconds + durationSeconds) < (totalDurationSec - 0.05f)
        val requestedName = newFileName?.trim()?.takeIf { it.isNotEmpty() }
        val sanitizedName = requestedName?.let {
            DownloadHistoryStore.sanitizeNewFileName(it, pending.item.fileName).getOrNull()
        }
        val isRenamed = sanitizedName != null && sanitizedName != pending.item.fileName

        if (!isTrimmed) {
            val targetName = sanitizedName?.takeIf { it != pending.item.fileName } ?: return
            renameDownload(pending.item, targetName) { renamed ->
                "Archivo renombrado a ${renamed.fileName}."
            }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            _videoTrimBusy.value = true
            _videoTrimProgressText.value = "Recortando video..."
            val app = getApplication<Application>()
            val workDir = File(app.cacheDir, "video-trim-work/${UUID.randomUUID()}")
            try {
                val trimmedFile = StickerConverter.trimVideoFromUri(
                    context = app,
                    sourceUri = Uri.parse(pending.item.uriString),
                    originalFileName = pending.item.fileName,
                    workDir = workDir,
                    startSeconds = startSeconds,
                    durationSeconds = durationSeconds,
                    customOutputName = if (isRenamed) requestedName else null,
                ) { logLine ->
                    _videoTrimProgressText.value = logLine
                }.getOrElse { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "No se pudo recortar el video."
                    _downloadsFeedback.value = false to msg
                    return@launch
                }

                val saved = runCatching {
                    DownloadEngine.exportFileToDownloads(
                        context = app,
                        file = trimmedFile,
                        config = _config.value,
                    )
                }.getOrElse { err ->
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "No se pudo guardar el video recortado."
                    _downloadsFeedback.value = false to msg
                    return@launch
                }

                _downloads.value = DownloadHistoryStore.listDownloadsInFolder(
                    context = app,
                    outputTreeUri = _config.value.outputTreeUri,
                )
                _downloadsFeedback.value = true to "Video recortado guardado: ${saved.fileName}"
            } finally {
                workDir.deleteRecursively()
                _videoTrimBusy.value = false
                _videoTrimProgressText.value = ""
            }
        }
    }

    fun cancelVideoTrim() {
        _pendingVideoTrim.value = null
    }

    fun confirmEngineStickerTrim(
        sourceFilePath: String,
        startSeconds: Float,
        durationSeconds: Float,
    ) {
        DownloadEngine.finalizePendingStickerTrim(
            context = getApplication(),
            sourceFilePath = sourceFilePath,
            startSeconds = startSeconds,
            durationSeconds = durationSeconds,
        )
    }

    fun cancelEngineStickerTrim(sourceFilePath: String) {
        DownloadEngine.cancelPendingStickerTrim(sourceFilePath)
    }

    private fun convertUriToSticker(
        sourceUri: Uri,
        startSeconds: Float,
        durationSeconds: Float,
        notifyDownloadsFeedback: Boolean,
    ) {
        _stickerBusy.value = true
        _stickerProgressText.value = "Optimizando animación y audio para WhatsApp..."
        val app = getApplication<Application>()
        val workDir = File(app.cacheDir, "sticker-work/${UUID.randomUUID()}")
        try {
            val converted = StickerConverter.convertFromUri(
                context = app,
                sourceUri = sourceUri,
                workDir = workDir,
                startSeconds = startSeconds,
                requestedDurationSeconds = durationSeconds,
            ) { logLine ->
                _stickerProgressText.value = logLine
            }.getOrElse { err ->
                val msg = err.message?.takeIf { it.isNotBlank() }
                    ?: "No se pudo convertir el archivo a sticker."
                if (notifyDownloadsFeedback) {
                    _downloadsFeedback.value = false to msg
                }
                _stickerFeedback.value = false to msg
                return
            }
            val entry = StickerPackStore.addSticker(
                context = app,
                webpTempFile = converted.webpFile,
                opusTempFile = converted.opusFile,
                fps = converted.fps,
                internalSizePx = converted.internalSizePx,
                durationSeconds = converted.durationSeconds,
                webpQuality = converted.webpQuality,
            ).getOrElse { err ->
                val msg = err.message?.takeIf { it.isNotBlank() }
                    ?: "No se pudo agregar el sticker al paquete."
                if (notifyDownloadsFeedback) {
                    _downloadsFeedback.value = false to msg
                }
                _stickerFeedback.value = false to msg
                return
            }
            _stickerPack.value = StickerPackStore.loadPack(app)
            val label = if (entry.soundFileName != null) {
                "Sticker con audio agregado a tu paquete de WhatsApp."
            } else {
                "Sticker agregado a tu paquete de WhatsApp."
            }
            if (notifyDownloadsFeedback) {
                _downloadsFeedback.value = true to label
            }
            _stickerFeedback.value = true to label
        } finally {
            workDir.deleteRecursively()
            _stickerBusy.value = false
            _stickerProgressText.value = ""
        }
    }
}
