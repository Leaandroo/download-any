package io.github.leaandroo.downloadany.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.leaandroo.downloadany.core.ChangelogParser
import io.github.leaandroo.downloadany.core.ChangelogRelease
import io.github.leaandroo.downloadany.core.ConfigStore
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.core.DownloadHistoryItem
import io.github.leaandroo.downloadany.core.DownloadHistoryStore
import io.github.leaandroo.downloadany.service.DownloadEngine
import io.github.leaandroo.downloadany.service.DownloadEngineState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DownloadViewModel(application: Application) : AndroidViewModel(application) {

    private val configStore = ConfigStore(application)

    private val _config = MutableStateFlow(configStore.load())
    val config: StateFlow<DownloadConfig> = _config.asStateFlow()

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _downloadYoutubePlaylist = MutableStateFlow(false)
    val downloadYoutubePlaylist: StateFlow<Boolean> = _downloadYoutubePlaylist.asStateFlow()

    private val _downloads = MutableStateFlow<List<DownloadHistoryItem>>(emptyList())
    val downloads: StateFlow<List<DownloadHistoryItem>> = _downloads.asStateFlow()

    private val _downloadsFeedback = MutableStateFlow<Pair<Boolean, String>?>(null)
    val downloadsFeedback: StateFlow<Pair<Boolean, String>?> = _downloadsFeedback.asStateFlow()

    private val _whatsNewRelease = MutableStateFlow<ChangelogRelease?>(null)
    val whatsNewRelease: StateFlow<ChangelogRelease?> = _whatsNewRelease.asStateFlow()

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
    }

    fun setUrl(value: String) {
        _url.value = value
    }

    fun setYoutubePlaylist(enabled: Boolean) {
        _downloadYoutubePlaylist.value = enabled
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
    }

    fun startDownload() {
        DownloadEngine.startDownload(
            context = getApplication(),
            rawUrl = _url.value,
            config = _config.value,
            downloadYoutubePlaylist = _downloadYoutubePlaylist.value,
        )
    }

    fun cancelDownload() {
        DownloadEngine.cancelDownload()
    }

    fun startUpdate() {
        DownloadEngine.startUpdate(getApplication())
    }

    fun clearLogs() {
        DownloadEngine.clearLogs()
    }

    fun dismissUpdateStatus() {
        DownloadEngine.dismissUpdateStatus()
    }

    fun dismissDownloadStatus() {
        DownloadEngine.dismissDownloadStatus()
    }

    fun refreshDownloads() {
        viewModelScope.launch(Dispatchers.IO) {
            val maxAge = _config.value.autoDeleteAfter.maxAgeMillis
            if (maxAge != null) {
                DownloadHistoryStore.cleanupExpired(getApplication(), maxAge)
            }
            _downloads.value = DownloadHistoryStore.loadExisting(getApplication())
        }
    }

    fun renameDownload(item: DownloadHistoryItem, newName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = DownloadHistoryStore.rename(getApplication(), item, newName)
            _downloads.value = DownloadHistoryStore.loadExisting(getApplication())
            _downloadsFeedback.value = result.fold(
                onSuccess = { true to "Archivo renombrado." },
                onFailure = { err ->
                    false to (err.message?.takeIf { it.isNotBlank() } ?: "No se pudo renombrar el archivo.")
                },
            )
        }
    }

    fun deleteDownload(item: DownloadHistoryItem) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = DownloadHistoryStore.delete(getApplication(), item)
            _downloads.value = DownloadHistoryStore.loadExisting(getApplication())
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
}
