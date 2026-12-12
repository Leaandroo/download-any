package io.github.leaandroo.downloadany.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import io.github.leaandroo.downloadany.core.ConfigStore
import io.github.leaandroo.downloadany.core.DownloadConfig
import io.github.leaandroo.downloadany.service.DownloadEngine
import io.github.leaandroo.downloadany.service.DownloadEngineState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class DownloadViewModel(application: Application) : AndroidViewModel(application) {

    private val configStore = ConfigStore(application)

    private val _config = MutableStateFlow(configStore.load())
    val config: StateFlow<DownloadConfig> = _config.asStateFlow()

    private val _url = MutableStateFlow("")
    val url: StateFlow<String> = _url.asStateFlow()

    private val _downloadYoutubePlaylist = MutableStateFlow(false)
    val downloadYoutubePlaylist: StateFlow<Boolean> = _downloadYoutubePlaylist.asStateFlow()

    val engineState: StateFlow<DownloadEngineState> = DownloadEngine.state

    fun setUrl(value: String) {
        _url.value = value
    }

    fun setYoutubePlaylist(enabled: Boolean) {
        _downloadYoutubePlaylist.value = enabled
    }

    fun updateConfig(transform: (DownloadConfig) -> DownloadConfig) {
        val updated = transform(_config.value)
        _config.value = updated
        configStore.save(updated)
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
}
