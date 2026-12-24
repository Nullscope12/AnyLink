package com.anylink.downloader

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import com.anylink.downloader.engine.AppUpdater
import com.anylink.downloader.ui.AnyLinkAppUi
import com.anylink.downloader.ui.AnyLinkViewModel
import com.anylink.downloader.ui.theme.AnyLinkTheme

class MainActivity : ComponentActivity() {

    private val viewModel: AnyLinkViewModel by viewModels()
    private var lastClipboardSeen: String = ""

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()
        handleShareIntent(intent)

        setContent {
            AnyLinkTheme {
                AnyLinkAppUi(vm = viewModel)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        if (AppUpdater.waitingForInstallPermission &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            packageManager.canRequestPackageInstalls()
        ) {
            AppUpdater.waitingForInstallPermission = false
            viewModel.installReadyUpdateApk()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && viewModel.settings.value.clipboardWatcher && viewModel.urlInput.value.isBlank()) {
            checkClipboardForNewLink()
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(AppUpdater.EXTRA_OPEN_UPDATE, false) == true) {
            viewModel.openNotificationPanel()
            viewModel.checkForAppUpdates(manual = false)
        }
        if (intent?.getBooleanExtra("open_queue_tab", false) == true) {
            viewModel.requestOpenQueueTab()
        }
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!sharedText.isNullOrBlank()) {
                viewModel.handleIncomingSharedUrl(sharedText, autoAnalyze = true)
            }
        }
    }

    private fun checkClipboardForNewLink() {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clipText = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
            val foundUrl = Regex("""https?://[^\s]+""").find(clipText)?.value?.trim().orEmpty()
            if (foundUrl.isNotBlank() && foundUrl != lastClipboardSeen) {
                lastClipboardSeen = foundUrl
                viewModel.handleIncomingSharedUrl(foundUrl, autoAnalyze = true)
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
