package com.anylink.downloader.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.anylink.downloader.AnyLinkApp

class DownloadActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val dm = runCatching { AnyLinkApp.instance.downloadManager }.getOrNull() ?: return
        when (action) {
            ACTION_PAUSE_ALL -> dm.pauseAll()
            ACTION_RESUME_ALL -> dm.resumeAll()
            ACTION_CANCEL_ALL -> dm.cancelActiveAndPaused()
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "com.anylink.downloader.ACTION_PAUSE_ALL"
        const val ACTION_RESUME_ALL = "com.anylink.downloader.ACTION_RESUME_ALL"
        const val ACTION_CANCEL_ALL = "com.anylink.downloader.ACTION_CANCEL_ALL"
    }
}
