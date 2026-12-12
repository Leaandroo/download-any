package io.github.leaandroo.downloadany

import android.app.Application
import io.github.leaandroo.downloadany.service.DownloadEngine

class DownloadAnyApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        DownloadEngine.initRuntime(this)
    }
}
