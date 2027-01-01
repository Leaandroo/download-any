package io.github.leaandroo.downloadany

import android.app.Application
import io.github.leaandroo.downloadany.service.DownloadEngine
import io.github.leaandroo.downloadany.ui.ThumbnailCache

class DownloadAnyApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        DownloadEngine.purgeStaleCacheDirsAsync(this)
        DownloadEngine.initRuntime(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ThumbnailCache.onTrimMemory(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        ThumbnailCache.clear()
    }
}
