package com.anylink.downloader

import android.app.Application
import com.anylink.downloader.engine.AppUpdater
import com.anylink.downloader.engine.DownloadManager
import com.anylink.downloader.engine.LinkEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class AnyLinkApp : Application() {
    lateinit var downloadManager: DownloadManager
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        instance = this
        downloadManager = DownloadManager(this)
        AppUpdater.schedulePeriodicChecks(this)
        // Safely initialize / self-heal yt-dlp, apply any staged update, and auto-update when enabled
        appScope.launch {
            LinkEngine.autoUpdateInBackground(
                context = this@AnyLinkApp,
                autoUpdateEnabled = downloadManager.settings.value.autoUpdateEngine,
            )
        }
        appScope.launch {
            AppUpdater.checkForUpdate(this@AnyLinkApp, notifyIfAvailable = true)
        }
    }

    companion object {
        lateinit var instance: AnyLinkApp
            private set
    }
}
