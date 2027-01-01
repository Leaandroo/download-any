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
import io.github.leaandroo.downloadany.core.DetectedPlatform
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadHistoryItem
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.core.YtDlpConfigBuilder
import io.github.leaandroo.downloadany.service.AppUpdater
import io.github.leaandroo.downloadany.service.DiagnosticReport
import io.github.leaandroo.downloadany.service.DownloadEngine
import io.github.leaandroo.downloadany.service.DownloadEngineState
import io.github.leaandroo.downloadany.service.DownloadStatus
import io.github.leaandroo.downloadany.service.HealthDiagnostics
import io.github.leaandroo.downloadany.service.RuntimeState
import io.github.leaandroo.downloadany.service.UpdateStatus
import io.github.leaandroo.downloadany.stickers.ExclusiveOperationGate
import io.github.leaandroo.downloadany.stickers.StickerConverter
import io.github.leaandroo.downloadany.stickers.StickerPackState
import io.github.leaandroo.downloadany.stickers.StickerPackStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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

    private val _inputFeedback = MutableStateFlow<String?>(null)
    val inputFeedback: StateFlow<String?> = _inputFeedback.asStateFlow()

    private val _downloadYoutubePlaylist = MutableStateFlow(false)
    val downloadYoutubePlaylist: StateFlow<Boolean> = _downloadYoutubePlaylist.asStateFlow()

    private val _asWhatsAppSticker = MutableStateFlow(false)
    val asWhatsAppSticker: StateFlow<Boolean> = _asWhatsAppSticker.asStateFlow()

    private val _downloads = MutableStateFlow<List<DownloadHistoryItem>>(emptyList())
    val downloads: StateFlow<List<DownloadHistoryItem>> = _downloads.asStateFlow()

    private val _downloadsFeedback = MutableStateFlow<Pair<Boolean, String>?>(null)
    val downloadsFeedback: StateFlow<Pair<Boolean, String>?> = _downloadsFeedback.asStateFlow()

    private val _settingsFeedback = MutableStateFlow<Pair<Boolean, String>?>(null)
    val settingsFeedback: StateFlow<Pair<Boolean, String>?> = _settingsFeedback.asStateFlow()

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

    private val clipboardTracker = YtDlpConfigBuilder.ClipboardSuggestionTracker()
    private val _clipboardSuggestion = MutableStateFlow<Pair<String, DetectedPlatform>?>(null)
    val clipboardSuggestion: StateFlow<Pair<String, DetectedPlatform>?> =
        _clipboardSuggestion.asStateFlow()

    private val _diagnosticReport = MutableStateFlow<DiagnosticReport?>(null)
    val diagnosticReport: StateFlow<DiagnosticReport?> = _diagnosticReport.asStateFlow()

    private val _diagnosticRunning = MutableStateFlow(false)
    val diagnosticRunning: StateFlow<Boolean> = _diagnosticRunning.asStateFlow()

    private var diagnosticJob: Job? = null

    private enum class MediaOpKind {
        STICKER,
        VIDEO_TRIM,
        PROBE,
    }

    private class ActiveMediaOperation(
        val token: ExclusiveOperationGate.Token,
        val kind: MediaOpKind,
        val notifyDownloadsFeedback: Boolean,
    ) {
        private val cancelledFlag = AtomicBoolean(false)
        private val feedbackEmitted = AtomicBoolean(false)
        private val jobRef = AtomicReference<Job?>(null)

        val isCancelled: Boolean
            get() = cancelledFlag.get()

        fun attachJob(job: Job) {
            jobRef.set(job)
            if (cancelledFlag.get()) {
                job.cancel()
            }
        }

        fun cancel() {
            cancelledFlag.set(true)
            jobRef.get()?.cancel()
        }

        fun claimCancelFeedback(): Boolean = feedbackEmitted.compareAndSet(false, true)
    }

    private val startupUpdateSuppressed = AtomicBoolean(false)
    private val mediaOperationGate = ExclusiveOperationGate()
    private val activeMediaOp = AtomicReference<ActiveMediaOperation?>(null)

    val engineState: StateFlow<DownloadEngineState> = DownloadEngine.state

    override fun onCleared() {
        activeMediaOp.get()?.cancel()
        super.onCleared()
    }

    init {
        DownloadEngine.setMaxConcurrentDownloads(
            application,
            _config.value.effectiveMaxConcurrentDownloads(),
        )
        loadWhatsNewIfUnseen()
        refreshDownloads()
        refreshStickerPack()
        checkForStartupUpdates()
    }

    private fun loadWhatsNewIfUnseen() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val latestRelease = ChangelogParser.loadLatestFromAssets(app) ?: return@launch
            if (_config.value.lastSeenChangelogVersion.trim() != latestRelease.version) {
                _whatsNewRelease.value = latestRelease
            }
        }
    }

    fun setUrl(value: String) {
        _url.value = value
        if (_inputFeedback.value != null) {
            _inputFeedback.value = null
        }
    }

    fun dismissInputFeedback() {
        _inputFeedback.value = null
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
        if (!updated.autoDetectClipboard) {
            clipboardTracker.clearPending()
            _clipboardSuggestion.value = null
        }
        if (updated.effectiveMaxConcurrentDownloads() != previous.effectiveMaxConcurrentDownloads()) {
            DownloadEngine.setMaxConcurrentDownloads(
                getApplication(),
                updated.effectiveMaxConcurrentDownloads(),
            )
        }
        if (updated.autoDeleteAfter != previous.autoDeleteAfter &&
            updated.autoDeleteAfter.maxAgeMillis != null
        ) {
            refreshDownloads()
        }
    }

    fun evaluateClipboardText(rawText: CharSequence?) {
        if (!_config.value.autoDetectClipboard) {
            clipboardTracker.clearPending()
            _clipboardSuggestion.value = null
            return
        }
        _clipboardSuggestion.value = clipboardTracker.evaluate(rawText, _url.value)
    }

    fun acceptClipboardSuggestion() {
        val suggestedUrl = clipboardTracker.accept() ?: return
        _clipboardSuggestion.value = null
        val updating = engineState.value.updateStatus is UpdateStatus.Updating
        if (!updating) {
            enqueueUrl(suggestedUrl, clearInputOnSuccess = false)
        }
    }

    fun dismissClipboardSuggestion() {
        clipboardTracker.dismiss()
        _clipboardSuggestion.value = null
    }

    fun markClipboardUrlHandled(rawUrl: String) {
        clipboardTracker.markHandledUrl(rawUrl)
        _clipboardSuggestion.value = clipboardTracker.pending()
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
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val latestRelease = ChangelogParser.loadLatestFromAssets(app) ?: return@launch
            _whatsNewRelease.value = latestRelease
        }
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
        enqueueUrl(_url.value, clearInputOnSuccess = true)
    }

    private fun enqueueUrl(rawUrl: String, clearInputOnSuccess: Boolean) {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            _inputFeedback.value = "Pegá un enlace antes de descargar."
            return
        }
        markClipboardUrlHandled(trimmed)
        val result = DownloadEngine.enqueueDownload(
            context = getApplication(),
            rawUrl = trimmed,
            config = _config.value,
            downloadYoutubePlaylist = _downloadYoutubePlaylist.value,
            asWhatsAppSticker = _asWhatsAppSticker.value,
        )
        result.fold(
            onSuccess = {
                _inputFeedback.value = null
                if (clearInputOnSuccess) {
                    _url.value = ""
                }
            },
            onFailure = { err ->
                _inputFeedback.value = err.message?.takeIf { it.isNotBlank() }
                    ?: "No se pudo agregar la descarga a la cola."
            },
        )
    }

    fun cancelQueueItem(itemId: String) {
        DownloadEngine.cancelQueueItem(getApplication(), itemId)
    }

    fun retryQueueItem(itemId: String) {
        val res = DownloadEngine.retryQueueItem(getApplication(), itemId, _config.value)
        res.onFailure { err ->
            _inputFeedback.value = err.message?.takeIf { it.isNotBlank() }
                ?: "No se pudo reintentar la descarga."
        }
    }

    fun removeQueueItem(itemId: String) {
        DownloadEngine.removeQueueItem(itemId)
    }

    fun clearFinishedQueueItems() {
        DownloadEngine.clearFinishedQueueItems()
    }

    fun cancelDownload() {
        DownloadEngine.cancelDownload()
    }

    fun cancelMediaOperation() {
        val op = activeMediaOp.get() ?: return
        op.cancel()
        when (op.kind) {
            MediaOpKind.STICKER -> {
                _stickerBusy.value = false
                _stickerProgressText.value = ""
            }

            MediaOpKind.VIDEO_TRIM -> {
                _videoTrimBusy.value = false
                _videoTrimProgressText.value = ""
            }

            MediaOpKind.PROBE -> Unit
        }
        emitCancelledFeedback(op)
    }

    fun cancelActiveOperation() {
        if (activeMediaOp.get() != null) {
            cancelMediaOperation()
        }
        if (
            engineState.value.downloadStatus is DownloadStatus.Running ||
            DownloadEngine.hasActiveOperation()
        ) {
            DownloadEngine.cancelActiveOperation()
        }
    }

    private fun emitCancelledFeedback(op: ActiveMediaOperation) {
        if (!op.claimCancelFeedback()) return
        val msg = "Operación cancelada."
        when (op.kind) {
            MediaOpKind.STICKER -> {
                if (op.notifyDownloadsFeedback) {
                    _downloadsFeedback.value = false to msg
                }
                _stickerFeedback.value = false to msg
            }

            MediaOpKind.VIDEO_TRIM -> {
                _downloadsFeedback.value = false to msg
            }

            MediaOpKind.PROBE -> Unit
        }
    }

    fun setSettingsFeedback(isSuccess: Boolean, message: String) {
        _settingsFeedback.value = isSuccess to message
    }

    fun dismissSettingsFeedback() {
        _settingsFeedback.value = null
    }

    fun retryInitRuntime() {
        DownloadEngine.retryInitRuntime(getApplication())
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
            try {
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
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                // Non-fatal startup check
            }
        }
    }

    fun clearLogs() {
        DownloadEngine.clearLogs()
    }

    fun runHealthDiagnostics() {
        if (_diagnosticRunning.value) return
        diagnosticJob?.cancel()
        _diagnosticRunning.value = true
        diagnosticJob = viewModelScope.launch {
            try {
                val report = HealthDiagnostics.runDiagnostics(
                    context = getApplication(),
                    config = _config.value,
                    engineState = DownloadEngine.state.value,
                )
                _diagnosticReport.value = report
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                _diagnosticRunning.value = false
            }
        }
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
        val token = mediaOperationGate.tryAcquire("sticker_create") ?: return
        val op = ActiveMediaOperation(
            token = token,
            kind = MediaOpKind.STICKER,
            notifyDownloadsFeedback = notifyDownloadsFeedback,
        )
        activeMediaOp.set(op)

        val job = viewModelScope.launch(Dispatchers.IO) {
            try {
                currentCoroutineContext().ensureActive()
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
                currentCoroutineContext().ensureActive()
                val durationMs = StickerConverter.probeDurationMs(app, sourceUri)
                currentCoroutineContext().ensureActive()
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
                        isCancelled = { op.isCancelled },
                    )
                }
            } catch (ce: CancellationException) {
                _stickerBusy.value = false
                _stickerProgressText.value = ""
                emitCancelledFeedback(op)
                throw ce
            } finally {
                activeMediaOp.compareAndSet(op, null)
                mediaOperationGate.release(token)
            }
        }
        job.invokeOnCompletion {
            activeMediaOp.compareAndSet(op, null)
            mediaOperationGate.release(token)
        }
        op.attachJob(job)
    }

    fun confirmStickerTrim(
        startSeconds: Float,
        durationSeconds: Float,
        speedUpToFit: Boolean = false,
    ) {
        val token = mediaOperationGate.tryAcquire("sticker_trim") ?: return
        val pending = _pendingStickerTrim.getAndUpdate { null } ?: run {
            mediaOperationGate.release(token)
            return
        }
        val op = ActiveMediaOperation(
            token = token,
            kind = MediaOpKind.STICKER,
            notifyDownloadsFeedback = pending.notifyDownloadsFeedback,
        )
        activeMediaOp.set(op)

        val job = viewModelScope.launch(Dispatchers.IO) {
            try {
                currentCoroutineContext().ensureActive()
                convertUriToSticker(
                    sourceUri = pending.sourceUri,
                    startSeconds = startSeconds,
                    durationSeconds = durationSeconds,
                    speedUpToFit = speedUpToFit,
                    notifyDownloadsFeedback = pending.notifyDownloadsFeedback,
                    isCancelled = { op.isCancelled },
                )
            } catch (ce: CancellationException) {
                _stickerBusy.value = false
                _stickerProgressText.value = ""
                emitCancelledFeedback(op)
                throw ce
            } finally {
                activeMediaOp.compareAndSet(op, null)
                mediaOperationGate.release(token)
            }
        }
        job.invokeOnCompletion {
            activeMediaOp.compareAndSet(op, null)
            mediaOperationGate.release(token)
        }
        op.attachJob(job)
    }

    fun cancelStickerTrim() {
        _pendingStickerTrim.value = null
    }

    fun consumePendingRenameFallback() {
        _pendingRenameFallback.value = null
    }

    fun requestTrimVideo(item: DownloadHistoryItem) {
        val token = mediaOperationGate.tryAcquire("video_trim_probe") ?: return
        val op = ActiveMediaOperation(
            token = token,
            kind = MediaOpKind.PROBE,
            notifyDownloadsFeedback = true,
        )
        activeMediaOp.set(op)

        val job = viewModelScope.launch(Dispatchers.IO) {
            try {
                currentCoroutineContext().ensureActive()
                val app = getApplication<Application>()
                val durationMs = StickerConverter.probeDurationMs(app, Uri.parse(item.uriString))
                currentCoroutineContext().ensureActive()
                if (durationMs < 1_500L) {
                    _pendingRenameFallback.value = item
                } else {
                    _pendingVideoTrim.value = PendingDownloadTrim(item = item, durationMs = durationMs)
                }
            } finally {
                activeMediaOp.compareAndSet(op, null)
                mediaOperationGate.release(token)
            }
        }
        job.invokeOnCompletion {
            activeMediaOp.compareAndSet(op, null)
            mediaOperationGate.release(token)
        }
        op.attachJob(job)
    }

    fun confirmVideoTrim(
        startSeconds: Float,
        durationSeconds: Float,
        newFileName: String? = null,
    ) {
        val token = mediaOperationGate.tryAcquire("video_trim") ?: return
        val pending = _pendingVideoTrim.getAndUpdate { null } ?: run {
            mediaOperationGate.release(token)
            return
        }

        val totalDurationSec = (pending.durationMs / 1000f).coerceAtLeast(1f)
        val isTrimmed = startSeconds > 0.05f ||
            (startSeconds + durationSeconds) < (totalDurationSec - 0.05f)
        val requestedName = newFileName?.trim()?.takeIf { it.isNotEmpty() }
        val sanitizedName = requestedName?.let {
            DownloadHistoryStore.sanitizeNewFileName(it, pending.item.fileName).getOrNull()
        }
        val isRenamed = sanitizedName != null && sanitizedName != pending.item.fileName

        if (!isTrimmed) {
            mediaOperationGate.release(token)
            val targetName = sanitizedName?.takeIf { it != pending.item.fileName } ?: return
            renameDownload(pending.item, targetName) { renamed ->
                "Archivo renombrado a ${renamed.fileName}."
            }
            return
        }

        val op = ActiveMediaOperation(
            token = token,
            kind = MediaOpKind.VIDEO_TRIM,
            notifyDownloadsFeedback = true,
        )
        activeMediaOp.set(op)
        _videoTrimBusy.value = true
        _videoTrimProgressText.value = "Recortando video..."

        val job = viewModelScope.launch(Dispatchers.IO) {
            val app = getApplication<Application>()
            val workDir = File(app.cacheDir, "video-trim-work/${UUID.randomUUID()}")
            try {
                currentCoroutineContext().ensureActive()
                val trimmedFile = StickerConverter.trimVideoFromUri(
                    context = app,
                    sourceUri = Uri.parse(pending.item.uriString),
                    originalFileName = pending.item.fileName,
                    workDir = workDir,
                    startSeconds = startSeconds,
                    durationSeconds = durationSeconds,
                    customOutputName = if (isRenamed) requestedName else null,
                    isCancelled = { op.isCancelled },
                ) { logLine ->
                    _videoTrimProgressText.value = logLine
                }.getOrElse { err ->
                    if (err is CancellationException) throw err
                    val msg = err.message?.takeIf { it.isNotBlank() }
                        ?: "No se pudo recortar el video."
                    _downloadsFeedback.value = false to msg
                    return@launch
                }

                currentCoroutineContext().ensureActive()
                val saved = try {
                    DownloadEngine.exportFileToDownloads(
                        context = app,
                        file = trimmedFile,
                        config = _config.value,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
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
            } catch (ce: CancellationException) {
                emitCancelledFeedback(op)
                throw ce
            } finally {
                workDir.deleteRecursively()
                _videoTrimBusy.value = false
                _videoTrimProgressText.value = ""
                activeMediaOp.compareAndSet(op, null)
                mediaOperationGate.release(token)
            }
        }
        job.invokeOnCompletion {
            _videoTrimBusy.value = false
            _videoTrimProgressText.value = ""
            activeMediaOp.compareAndSet(op, null)
            mediaOperationGate.release(token)
        }
        op.attachJob(job)
    }

    fun cancelVideoTrim() {
        _pendingVideoTrim.value = null
    }

    fun confirmEngineStickerTrim(
        sourceFilePath: String,
        startSeconds: Float,
        durationSeconds: Float,
        speedUpToFit: Boolean = false,
    ) {
        DownloadEngine.finalizePendingStickerTrim(
            context = getApplication(),
            sourceFilePath = sourceFilePath,
            startSeconds = startSeconds,
            durationSeconds = durationSeconds,
            speedUpToFit = speedUpToFit,
        )
    }

    fun cancelEngineStickerTrim(sourceFilePath: String) {
        DownloadEngine.cancelPendingStickerTrim(sourceFilePath)
    }

    private suspend fun convertUriToSticker(
        sourceUri: Uri,
        startSeconds: Float,
        durationSeconds: Float,
        notifyDownloadsFeedback: Boolean,
        speedUpToFit: Boolean = false,
        isCancelled: () -> Boolean = { false },
    ) {
        currentCoroutineContext().ensureActive()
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
                speedUpToFit = speedUpToFit,
                isCancelled = isCancelled,
            ) { logLine ->
                _stickerProgressText.value = logLine
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                val msg = err.message?.takeIf { it.isNotBlank() }
                    ?: "No se pudo convertir el archivo a sticker."
                if (notifyDownloadsFeedback) {
                    _downloadsFeedback.value = false to msg
                }
                _stickerFeedback.value = false to msg
                return
            }
            currentCoroutineContext().ensureActive()
            val entry = StickerPackStore.addSticker(
                context = app,
                webpTempFile = converted.webpFile,
                opusTempFile = converted.opusFile,
                fps = converted.fps,
                internalSizePx = converted.internalSizePx,
                durationSeconds = converted.durationSeconds,
                webpQuality = converted.webpQuality,
            ).getOrElse { err ->
                if (err is CancellationException) throw err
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
