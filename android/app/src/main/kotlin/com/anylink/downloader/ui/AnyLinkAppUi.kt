package com.anylink.downloader.ui

import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Clear
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Queue
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.anylink.downloader.R
import com.anylink.downloader.model.AppSettings
import com.anylink.downloader.model.DownloadJob
import com.anylink.downloader.model.DownloadMode
import com.anylink.downloader.model.JobStatus
import com.anylink.downloader.model.PlaylistEntry
import com.anylink.downloader.model.ProbeResult
import com.anylink.downloader.model.ScannedMedia
import com.anylink.downloader.ui.theme.ObsidianBg
import com.anylink.downloader.ui.theme.ObsidianBorder
import com.anylink.downloader.ui.theme.ObsidianSurface
import com.anylink.downloader.ui.theme.ObsidianSurfaceAlt
import com.anylink.downloader.ui.theme.PrismAmber
import com.anylink.downloader.ui.theme.PrismCyan
import com.anylink.downloader.ui.theme.PrismEmerald
import com.anylink.downloader.ui.theme.PrismIndigo
import com.anylink.downloader.ui.theme.PrismRose
import com.anylink.downloader.ui.theme.TextMuted
import com.anylink.downloader.ui.theme.TextPrimary
import com.anylink.downloader.ui.theme.TextSecondary
import kotlin.math.roundToInt

private enum class MainTab { DOWNLOAD, QUEUE, SETTINGS }
private enum class ComposerSubTab { SINGLE, BATCH, SCANNER }
private enum class QueueFilter(val label: String) {
    ALL("All"),
    ACTIVE("Active"),
    PAUSED("Paused"),
    COMPLETED("Done"),
}

@Composable
fun AnyLinkAppUi(vm: AnyLinkViewModel) {
    val jobs by vm.jobs.collectAsState()
    val settings by vm.settings.collectAsState()
    val online by vm.networkOnline.collectAsState()
    val banner by vm.bannerMessage.collectAsState()
    val activeStream by vm.activeStream.collectAsState()
    val availableUpdate by vm.availableUpdate.collectAsState()
    val checkingAppUpdate by vm.checkingAppUpdate.collectAsState()
    val updateProgress by vm.updateDownloadProgress.collectAsState()
    val updateSpeedBps by vm.updateSpeedBps.collectAsState()
    val readyUpdateApk by vm.readyUpdateApk.collectAsState()
    val notificationPanelOpen by vm.notificationPanelOpen.collectAsState()
    val openQueueRequested by vm.openQueueRequested.collectAsState()

    var currentTab by remember { mutableStateOf(MainTab.DOWNLOAD) }
    val activeCount = jobs.count { it.isActive }

    LaunchedEffect(openQueueRequested) {
        if (openQueueRequested) {
            currentTab = MainTab.QUEUE
            vm.consumeOpenQueueRequest()
        }
    }

    LaunchedEffect(banner) {
        if (banner != null) {
            kotlinx.coroutines.delay(3200)
            vm.dismissBanner()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = ObsidianBg,
            topBar = {
                AnyLinkTopBar(
                    online = online,
                    activeCount = activeCount,
                    totalSpeedBps = jobs.filter { it.isActive }.sumOf { it.speedBps },
                    hasUpdate = availableUpdate != null,
                    onNotificationClick = { vm.openNotificationPanel() },
                )
            },
            bottomBar = {
                NavigationBar(
                    containerColor = ObsidianSurface,
                    tonalElevation = 0.dp,
                ) {
                    NavigationBarItem(
                        selected = currentTab == MainTab.DOWNLOAD,
                        onClick = { currentTab = MainTab.DOWNLOAD },
                        icon = { Icon(Icons.Rounded.Download, contentDescription = "Download") },
                        label = { Text("Download") },
                        colors = navItemColors(),
                    )
                    NavigationBarItem(
                        selected = currentTab == MainTab.QUEUE,
                        onClick = { currentTab = MainTab.QUEUE },
                        icon = {
                            BadgedBox(
                                badge = {
                                    if (activeCount > 0) {
                                        Badge(containerColor = PrismCyan, contentColor = ObsidianBg) {
                                            Text(activeCount.toString())
                                        }
                                    }
                                }
                            ) {
                                Icon(Icons.Rounded.Queue, contentDescription = "Queue")
                            }
                        },
                        label = { Text("Queue (${jobs.size})") },
                        colors = navItemColors(),
                    )
                    NavigationBarItem(
                        selected = currentTab == MainTab.SETTINGS,
                        onClick = { currentTab = MainTab.SETTINGS },
                        icon = { Icon(Icons.Rounded.Settings, contentDescription = "Settings") },
                        label = { Text("Settings") },
                        colors = navItemColors(),
                    )
                }
            },
        ) { paddingValues ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(paddingValues)
            ) {
                when (currentTab) {
                    MainTab.DOWNLOAD -> DownloadScreen(
                        vm = vm,
                        settings = settings,
                        onGoToQueue = { currentTab = MainTab.QUEUE },
                    )
                    MainTab.QUEUE -> QueueScreen(vm = vm, jobs = jobs)
                    MainTab.SETTINGS -> SettingsScreen(vm = vm, settings = settings)
                }

                if (banner != null) {
                    Snackbar(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(16.dp),
                        containerColor = ObsidianSurfaceAlt,
                        contentColor = TextPrimary,
                        action = {
                            TextButton(onClick = { vm.dismissBanner() }) {
                                Text("OK", color = PrismCyan)
                            }
                        },
                    ) {
                        Text(banner.orEmpty(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        if (activeStream != null) {
            InlinePlayerOverlay(
                session = activeStream!!,
                onDismiss = { vm.closeStreamPlayer() },
                onSaveOffline = { session ->
                    vm.saveStreamOffline(session)
                    vm.closeStreamPlayer()
                    currentTab = MainTab.QUEUE
                },
                onRecoverStream = { failed -> vm.recoverStream(failed) },
            )
        }

        if (notificationPanelOpen) {
            val upd = availableUpdate
            val (installedCode, installedName) = vm.installedAppVersion
            AlertDialog(
                onDismissRequest = { if (updateProgress == null) vm.closeNotificationPanel() },
                containerColor = ObsidianSurface,
                titleContentColor = TextPrimary,
                textContentColor = TextSecondary,
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = if (upd != null) Icons.Rounded.NotificationsActive else Icons.Rounded.Notifications,
                            contentDescription = null,
                            tint = if (upd != null) PrismCyan else TextSecondary,
                        )
                        Text("Notifications", fontWeight = FontWeight.Bold)
                    }
                },
                text = {
                    if (upd != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(ObsidianSurfaceAlt)
                                .border(1.dp, PrismCyan.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                                .clickable(enabled = updateProgress == null) {
                                    if (readyUpdateApk != null) {
                                        vm.installReadyUpdateApk()
                                    } else {
                                        vm.downloadAndInstallAppUpdate()
                                    }
                                }
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF0D1321))
                                        .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Image(
                                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                                        contentDescription = null,
                                        modifier = Modifier.fillMaxSize().scale(1.45f),
                                    )
                                }
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "New Update Available · v${upd.versionName}",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = TextPrimary,
                                    )
                                    Text(
                                        when {
                                            updateProgress != null -> {
                                                val pct = ((updateProgress ?: 0f) * 100f).roundToInt().coerceIn(0, 100)
                                                val spd = if (updateSpeedBps > 0.0) " · ${formatSpeed(updateSpeedBps)}" else ""
                                                "Downloading update (16x): $pct%$spd"
                                            }
                                            readyUpdateApk != null -> "Download complete — tap to install"
                                            else -> "Tap here to update now"
                                        },
                                        style = MaterialTheme.typography.labelSmall,
                                        color = PrismCyan,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            if (upd.notes.isNotBlank()) {
                                Text(
                                    upd.notes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                )
                            }
                            if (updateProgress != null) {
                                LinearProgressIndicator(
                                    progress = { (updateProgress ?: 0f).coerceIn(0f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(99.dp)),
                                    color = PrismCyan,
                                    trackColor = ObsidianBorder,
                                )
                            }
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (checkingAppUpdate) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = PrismCyan)
                                    Text("Checking for new updates...", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                                }
                            } else {
                                Text(
                                    "You are up to date (v$installedName · build $installedCode).",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = TextSecondary,
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    if (upd != null) {
                        Button(
                            enabled = updateProgress == null,
                            onClick = {
                                if (readyUpdateApk != null) {
                                    vm.installReadyUpdateApk()
                                } else {
                                    vm.downloadAndInstallAppUpdate()
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = PrismCyan, contentColor = ObsidianBg),
                        ) {
                            Text(
                                when {
                                    updateProgress != null -> "Updating..."
                                    readyUpdateApk != null -> "Install"
                                    else -> "Update Now"
                                },
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    } else {
                        TextButton(
                            enabled = !checkingAppUpdate,
                            onClick = { vm.checkForAppUpdates(manual = true) },
                        ) {
                            Text("Check Again", color = PrismCyan)
                        }
                    }
                },
                dismissButton = {
                    if (updateProgress == null) {
                        TextButton(onClick = { vm.closeNotificationPanel() }) {
                            Text("Close", color = TextSecondary)
                        }
                    }
                },
            )
        }
    }
}

@Composable
private fun navItemColors() = NavigationBarItemDefaults.colors(
    selectedIconColor = PrismCyan,
    selectedTextColor = PrismCyan,
    indicatorColor = PrismCyan.copy(alpha = 0.14f),
    unselectedIconColor = TextSecondary,
    unselectedTextColor = TextMuted,
)

@Composable
private fun AnyLinkTopBar(
    online: Boolean,
    activeCount: Int,
    totalSpeedBps: Double,
    hasUpdate: Boolean,
    onNotificationClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ObsidianBg)
            .statusBarsPadding()
            .padding(horizontal = 18.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xFF0D1321))
                        .border(1.dp, ObsidianBorder, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = "AnyLink Logo",
                        modifier = Modifier
                            .fillMaxSize()
                            .scale(1.45f),
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    "AnyLink",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (activeCount > 0 && totalSpeedBps > 0.0) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(20.dp))
                            .background(PrismCyan.copy(alpha = 0.15f))
                            .border(1.dp, PrismCyan.copy(alpha = 0.35f), RoundedCornerShape(20.dp))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            formatSpeed(totalSpeedBps),
                            style = MaterialTheme.typography.labelMedium,
                            color = PrismCyan,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                IconButton(onClick = onNotificationClick) {
                    BadgedBox(
                        badge = {
                            if (hasUpdate) {
                                Badge(
                                    containerColor = PrismRose,
                                    contentColor = Color.White,
                                ) {
                                    Text("1")
                                }
                            }
                        }
                    ) {
                        Icon(
                            imageVector = if (hasUpdate) Icons.Rounded.NotificationsActive else Icons.Rounded.Notifications,
                            contentDescription = "Notifications",
                            tint = if (hasUpdate) PrismCyan else TextSecondary,
                        )
                    }
                }
            }
        }

        AnimatedVisibility(visible = !online) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(PrismAmber.copy(alpha = 0.15f))
                    .border(1.dp, PrismAmber.copy(alpha = 0.4f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.WifiOff, contentDescription = null, tint = PrismAmber, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    "Offline — active downloads will auto-resume when network returns",
                    style = MaterialTheme.typography.bodySmall,
                    color = PrismAmber,
                )
            }
        }
    }
}

@Composable
private fun DownloadScreen(
    vm: AnyLinkViewModel,
    settings: AppSettings,
    onGoToQueue: () -> Unit,
) {
    val context = LocalContext.current
    val urlInput by vm.urlInput.collectAsState()
    val batchInput by vm.batchInput.collectAsState()
    val probing by vm.probing.collectAsState()
    val streamingLoading by vm.streamingLoading.collectAsState()
    val probeResult by vm.probeResult.collectAsState()
    val probeError by vm.probeError.collectAsState()
    val scanUrlInput by vm.scanUrlInput.collectAsState()
    val scanning by vm.scanning.collectAsState()
    val scannedMedia by vm.scannedMedia.collectAsState()

    var subTab by remember { mutableStateOf(ComposerSubTab.SINGLE) }
    var batchMode by remember { mutableStateOf(DownloadMode.VIDEO) }

    LaunchedEffect(settings.siteScannerEnabled) {
        if (!settings.siteScannerEnabled && subTab == ComposerSubTab.SCANNER) {
            subTab = ComposerSubTab.SINGLE
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ComposerSubTab.entries
                    .filter { it != ComposerSubTab.SCANNER || settings.siteScannerEnabled }
                    .forEach { tab ->
                        val selected = subTab == tab
                        if (tab == ComposerSubTab.SCANNER) {
                            val badgeBorder = if (selected) PrismCyan else Color(0xFF3E639B)
                            val cardBg = if (selected) PrismCyan.copy(alpha = 0.18f) else Color(0xFF192234)
                            Box(
                                modifier = Modifier
                                    .padding(vertical = 8.dp)
                                    .clickable { subTab = tab },
                                contentAlignment = Alignment.TopCenter,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .height(32.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(cardBg)
                                        .border(1.dp, badgeBorder, RoundedCornerShape(8.dp))
                                        .padding(horizontal = 14.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Site Scanner",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) PrismCyan else TextSecondary,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .offset(y = (-10).dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(Color(0xFF161E2E))
                                        .border(1.dp, badgeBorder, RoundedCornerShape(6.dp))
                                        .padding(horizontal = 8.dp, vertical = 1.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Beta",
                                        color = if (selected) PrismCyan else TextPrimary,
                                        fontSize = 10.sp,
                                        lineHeight = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        softWrap = false,
                                    )
                                }
                            }
                        } else {
                            val label = when (tab) {
                                ComposerSubTab.SINGLE -> "Single Link"
                                ComposerSubTab.BATCH -> "Batch Links"
                                else -> ""
                            }
                            FilterChip(
                                selected = selected,
                                onClick = { subTab = tab },
                                label = { Text(label, maxLines = 1, softWrap = false) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = PrismCyan.copy(alpha = 0.18f),
                                    selectedLabelColor = PrismCyan,
                                ),
                            )
                        }
                    }
            }
        }

        when (subTab) {
            ComposerSubTab.SINGLE -> {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                "Paste Any Video, Music, or File Link",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary,
                            )
                            OutlinedTextField(
                                value = urlInput,
                                onValueChange = { vm.setUrlInput(it) },
                                modifier = Modifier.fillMaxWidth(),
                                placeholder = { Text("https://youtube.com/... or direct link", color = TextMuted) },
                                singleLine = true,
                                leadingIcon = {
                                    Icon(Icons.Rounded.Link, contentDescription = null, tint = PrismCyan)
                                },
                                trailingIcon = {
                                    Row {
                                        if (urlInput.isNotEmpty()) {
                                            IconButton(onClick = { vm.setUrlInput("") }) {
                                                Icon(Icons.Rounded.Clear, contentDescription = "Clear", tint = TextSecondary)
                                            }
                                        }
                                        IconButton(onClick = {
                                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                            val text = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                            if (!text.isNullOrBlank()) {
                                                val clean = Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE).find(text)?.value ?: text
                                                vm.setUrlInput(clean, immediate = true)
                                            }
                                        }) {
                                            Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste", tint = PrismCyan)
                                        }
                                    }
                                },
                                colors = fieldColors(),
                            )

                            if (probing) {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    LinearProgressIndicator(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(3.dp)
                                            .clip(RoundedCornerShape(99.dp)),
                                        color = PrismCyan,
                                        trackColor = ObsidianBorder,
                                    )
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        CircularProgressIndicator(modifier = Modifier.size(13.dp), strokeWidth = 2.dp, color = PrismCyan)
                                        Text(
                                            "Auto-analyzing link & fetching file details...",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = PrismCyan,
                                        )
                                    }
                                }
                            }

                            if (!probeError.isNullOrBlank()) {
                                Text(
                                    probeError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = PrismRose,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                OutlinedButton(
                                    onClick = { vm.streamUrlInline() },
                                    enabled = !streamingLoading,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (streamingLoading) {
                                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = PrismCyan)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Loading")
                                    } else {
                                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = PrismCyan, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Stream", color = PrismCyan, fontWeight = FontWeight.SemiBold)
                                    }
                                }
                                OutlinedButton(
                                    onClick = {
                                        vm.instantDownloadCurrentUrl(DownloadMode.AUDIO_MP3)
                                        onGoToQueue()
                                    },
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Icon(Icons.Rounded.Audiotrack, contentDescription = null, tint = PrismIndigo, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("MP3 ${settings.defaultMp3Bitrate}k")
                                }
                            }

                            Button(
                                onClick = {
                                    vm.instantDownloadCurrentUrl(DownloadMode.VIDEO)
                                    onGoToQueue()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = PrismCyan, contentColor = ObsidianBg),
                            ) {
                                Icon(Icons.Rounded.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Quick Download", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }

                if (probeResult != null) {
                    item {
                        ProbeOptionsCard(
                            probe = probeResult!!,
                            settings = settings,
                            streamingLoading = streamingLoading,
                            onStreamInline = { isAudio ->
                                val pr = probeResult!!
                                val lowerUrl = pr.url.lowercase()
                                vm.streamUrlInline(
                                    rawUrl = pr.sourceUrl,
                                    audioOnly = isAudio,
                                    directStreamUrl = if (
                                        pr.megaSpec == null && (
                                            pr.kind == "direct" ||
                                                ".m3u8" in lowerUrl ||
                                                "share/streaming" in lowerUrl ||
                                                "api/streaming" in lowerUrl
                                            )
                                    ) pr.url else null,
                                    alternateStreamUrl = pr.alternateStreamUrl,
                                    overrideTitle = pr.title,
                                    overrideHeaders = pr.requestHeaders,
                                    megaSpec = pr.megaSpec,
                                )
                            },
                            onStreamEpisode = { entry, isAudio ->
                                vm.streamPlaylistEntry(entry, audioOnly = isAudio)
                            },
                            onStart = { mode, fmtId, fname, bitrate, tStart, tEnd, subs, thumb, playlistItems ->
                                vm.startFromProbe(mode, fmtId, fname, bitrate, tStart, tEnd, subs, thumb, playlistItems)
                                onGoToQueue()
                            },
                            onDismiss = { vm.clearProbe() },
                        )
                    }
                }
            }

            ComposerSubTab.BATCH -> {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                "Multi-Link Batch Downloader",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = TextPrimary,
                            )
                            Text(
                                "Paste multiple links below (one per line) to queue them all simultaneously.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                            )
                            OutlinedTextField(
                                value = batchInput,
                                onValueChange = { vm.setBatchInput(it) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(160.dp),
                                placeholder = { Text("https://...\nhttps://...\nhttps://...", color = TextMuted) },
                                colors = fieldColors(),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                DownloadMode.entries.forEach { m ->
                                    FilterChip(
                                        selected = batchMode == m,
                                        onClick = { batchMode = m },
                                        label = { Text(m.label) },
                                    )
                                }
                            }
                            Button(
                                onClick = {
                                    vm.startBatchDownload(batchMode)
                                    onGoToQueue()
                                },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = PrismCyan, contentColor = ObsidianBg),
                            ) {
                                Text("Queue All Links", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            ComposerSubTab.SCANNER -> {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(Icons.Rounded.Radar, contentDescription = null, tint = PrismIndigo)
                                Text(
                                    "WebView Site Video Scanner",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                BetaBadge()
                            }
                            Text(
                                "Loads the webpage in Android WebView to sniff .m3u8, .mpd, and .mp4 video streams.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondary,
                            )
                            OutlinedTextField(
                                value = scanUrlInput,
                                onValueChange = { vm.setScanUrlInput(it) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                placeholder = { Text("https://example.com/watch", color = TextMuted) },
                                colors = fieldColors(),
                            )
                            Button(
                                onClick = { vm.runSiteScan() },
                                enabled = !scanning,
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = PrismIndigo, contentColor = TextPrimary),
                            ) {
                                if (scanning) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = TextPrimary)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Scanning streams...")
                                } else {
                                    Text("Scan Webpage for Videos", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                items(scannedMedia, key = { it.url }) { item ->
                    ScannedMediaCard(
                        item = item,
                        onStream = {
                            val hdrs = if (item.requestHeaders.isNotEmpty()) {
                                item.requestHeaders
                            } else if (item.referer.isNotBlank()) {
                                mapOf("Referer" to item.referer)
                            } else {
                                emptyMap()
                            }
                            vm.streamUrlInline(
                                rawUrl = item.url,
                                audioOnly = false,
                                directStreamUrl = item.url,
                                overrideTitle = item.title,
                                overrideHeaders = hdrs,
                            )
                        },
                        onDownload = { mode ->
                            vm.downloadScannedItem(item, mode)
                            onGoToQueue()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ProbeOptionsCard(
    probe: ProbeResult,
    settings: AppSettings,
    streamingLoading: Boolean,
    onStreamInline: (Boolean) -> Unit,
    onStreamEpisode: (PlaylistEntry, Boolean) -> Unit,
    onStart: (DownloadMode, String?, String?, String, String?, String?, Boolean, Boolean, List<Pair<String, String>>) -> Unit,
    onDismiss: () -> Unit,
) {
    val isVideoLike = remember(probe.url, probe.kind, probe.filename) {
        val ext = probe.filename.substringAfterLast('.', "").lowercase()
        probe.kind == "video" || ext in setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts")
    }
    var mode by remember(probe.url) {
        mutableStateOf(if (probe.kind == "direct" && !isVideoLike) DownloadMode.DIRECT else DownloadMode.VIDEO)
    }
    var selectedFormatId by remember(probe.url) {
        mutableStateOf(probe.formats.firstOrNull()?.formatId ?: "bestvideo+bestaudio/best")
    }
    var customFilename by remember(probe.url) { mutableStateOf(probe.filename) }
    var mp3Bitrate by remember(probe.url) { mutableStateOf(settings.defaultMp3Bitrate) }
    var trimStart by remember(probe.url) { mutableStateOf("") }
    var trimEnd by remember(probe.url) { mutableStateOf("") }
    var downloadSubs by remember(probe.url) { mutableStateOf(false) }
    var saveThumb by remember(probe.url) { mutableStateOf(false) }
    val selectedPlaylist = remember(probe.url) {
        mutableStateListOf<String>().apply {
            addAll(probe.playlistEntries.map { it.url })
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, PrismCyan.copy(alpha = 0.4f), RoundedCornerShape(18.dp)),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!probe.thumbnail.isNullOrBlank()) {
                        AsyncImage(
                            model = probe.thumbnail,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(10.dp)),
                        )
                        Spacer(Modifier.width(12.dp))
                    } else {
                        Box(
                            modifier = Modifier
                                .size(56.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(ObsidianSurfaceAlt)
                                .border(1.dp, ObsidianBorder, RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = if (isVideoLike) Icons.Rounded.Movie else Icons.Rounded.Download,
                                contentDescription = null,
                                tint = PrismCyan,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Spacer(Modifier.width(12.dp))
                    }
                    Column {
                        Text(
                            probe.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val meta = buildString {
                            append(probe.extractor.uppercase())
                            if (probe.filesize != null && probe.filesize > 0) {
                                append(" · ${formatBytes(probe.filesize)}")
                            }
                            if (probe.supportsResume) append(" · Resumable")
                        }
                        Text(meta, style = MaterialTheme.typography.labelSmall, color = PrismCyan)
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Clear, contentDescription = "Close", tint = TextSecondary)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DownloadMode.entries.forEach { m ->
                    FilterChip(
                        selected = mode == m,
                        onClick = { mode = m },
                        label = { Text(m.label, maxLines = 1, softWrap = false) },
                    )
                }
            }

            if (mode == DownloadMode.VIDEO && probe.formats.isNotEmpty()) {
                Text("Quality", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(probe.formats) { fmt ->
                        FilterChip(
                            selected = selectedFormatId == fmt.formatId,
                            onClick = { selectedFormatId = fmt.formatId },
                            label = {
                                val sz = fmt.filesize?.let { " · ${formatBytes(it)}" } ?: ""
                                Text("${fmt.label}$sz")
                            },
                        )
                    }
                }
            }

            if (mode == DownloadMode.AUDIO_MP3) {
                Text("MP3 Bitrate", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("128", "192", "320").forEach { br ->
                        FilterChip(
                            selected = mp3Bitrate == br,
                            onClick = { mp3Bitrate = br },
                            label = { Text("$br kbps") },
                        )
                    }
                }
            }

            if (!probe.isPlaylist) {
                OutlinedTextField(
                    value = customFilename,
                    onValueChange = { customFilename = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Filename") },
                    colors = fieldColors(),
                )
            }

            if (isVideoLike && !probe.isPlaylist) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = trimStart,
                        onValueChange = { trimStart = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Trim start (00:30)") },
                        colors = fieldColors(),
                    )
                    OutlinedTextField(
                        value = trimEnd,
                        onValueChange = { trimEnd = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        label = { Text("Trim end (01:45)") },
                        colors = fieldColors(),
                    )
                }
                if (mode == DownloadMode.VIDEO) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = downloadSubs, onCheckedChange = { downloadSubs = it })
                        Text("Embed Subtitles", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                        Spacer(Modifier.width(12.dp))
                        Checkbox(checked = saveThumb, onCheckedChange = { saveThumb = it })
                        Text("Save Cover", style = MaterialTheme.typography.bodySmall, color = TextPrimary)
                    }
                }
            }

            if (probe.isPlaylist && probe.playlistEntries.isNotEmpty()) {
                val videoExts = remember { setOf("mp4", "mkv", "webm", "mov", "avi", "m4v", "ts", "3gp", "flv") }
                val playableExts = remember { videoExts + setOf("mp3", "m4a", "aac", "ogg", "opus", "flac", "wav") }
                val hasFolders = remember(probe.playlistEntries) {
                    probe.playlistEntries.any { it.folderPath.isNotBlank() }
                }
                val isStreamServerList = remember(probe.extractor) {
                    probe.extractor.lowercase() == "vidbox"
                }
                val isFileCollection = remember(probe.extractor, probe.kind, hasFolders, isStreamServerList) {
                    !isStreamServerList && (
                        hasFolders ||
                            probe.kind == "direct" ||
                            probe.extractor.lowercase() in setOf(
                                "mega", "mediafire", "gofile", "pixeldrain", "hubcloud", "hubdrive", "4khdhub",
                                "gdflix", "filepress", "vcloud", "fastdl", "filebin",
                                "bunkr", "cyberdrop", "terabox", "yandex", "wetransfer",
                                "swisstransfer", "upload.ee", "fileditch", "vikingfile",
                                "akirabox", "mixdrop", "voe",
                            )
                        )
                }
                val videoOnlyEntries = remember(probe.playlistEntries) {
                    probe.playlistEntries.filter { it.title.substringAfterLast('.', "").lowercase() in videoExts }
                }
                val showVideosFilter = videoOnlyEntries.isNotEmpty() && videoOnlyEntries.size < probe.playlistEntries.size
                val grouped = remember(probe.playlistEntries) {
                    probe.playlistEntries.groupBy { it.folderPath.ifBlank { "Files" } }
                        .entries.sortedBy { if (it.key == "Files") "" else it.key.lowercase() }
                }
                val expandedFolders = remember(probe.url) {
                    mutableStateListOf<String>().apply { addAll(grouped.map { it.key }) }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${when {
                            isStreamServerList -> "Streaming Servers"
                            isFileCollection -> "Files & Folders"
                            else -> "Episodes"
                        }} (${selectedPlaylist.size}/${probe.playlistEntries.size})",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = PrismCyan,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(
                            onClick = {
                                selectedPlaylist.clear()
                                selectedPlaylist.addAll(probe.playlistEntries.map { it.url })
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text("All", style = MaterialTheme.typography.labelMedium, color = PrismCyan)
                        }
                        if (showVideosFilter) {
                            TextButton(
                                onClick = {
                                    selectedPlaylist.clear()
                                    selectedPlaylist.addAll(videoOnlyEntries.map { it.url })
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                            ) {
                                Text("Videos", style = MaterialTheme.typography.labelMedium, color = PrismEmerald)
                            }
                        }
                        TextButton(
                            onClick = { selectedPlaylist.clear() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                        ) {
                            Text("Clear", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                        }
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 300.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(ObsidianSurfaceAlt.copy(alpha = 0.55f))
                        .border(1.dp, ObsidianBorder, RoundedCornerShape(12.dp))
                        .verticalScroll(rememberScrollState())
                        .padding(6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    var runningIdx = 0
                    grouped.forEach { (folderLabel, entriesInFolder) ->
                        val isExpanded = !hasFolders || folderLabel in expandedFolders
                        if (hasFolders) {
                            val allFolderSelected = entriesInFolder.all { it.url in selectedPlaylist }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(ObsidianSurface.copy(alpha = 0.85f))
                                    .clickable {
                                        if (isExpanded) expandedFolders.remove(folderLabel)
                                        else expandedFolders.add(folderLabel)
                                    }
                                    .padding(horizontal = 4.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = allFolderSelected,
                                    onCheckedChange = { want ->
                                        if (want) {
                                            entriesInFolder.forEach { if (it.url !in selectedPlaylist) selectedPlaylist.add(it.url) }
                                        } else {
                                            entriesInFolder.forEach { selectedPlaylist.remove(it.url) }
                                        }
                                    },
                                )
                                Icon(
                                    Icons.Rounded.Folder,
                                    contentDescription = null,
                                    tint = PrismAmber,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "$folderLabel (${entriesInFolder.size})",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    if (isExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                    contentDescription = null,
                                    tint = TextSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        if (isExpanded) {
                            entriesInFolder.forEach { entry ->
                                runningIdx++
                                val checked = entry.url in selectedPlaylist
                                val ext = entry.title.substringAfterLast('.', "").lowercase()
                                val canWatch = isStreamServerList ||
                                    ext in playableExts ||
                                    '.' !in entry.title ||
                                    !entry.alternateStreamUrl.isNullOrBlank() ||
                                    (!entry.isDirect && !isFileCollection)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = if (hasFolders) 14.dp else 0.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(if (checked) PrismCyan.copy(alpha = 0.08f) else Color.Transparent)
                                        .clickable {
                                            if (checked) selectedPlaylist.remove(entry.url)
                                            else selectedPlaylist.add(entry.url)
                                        }
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Checkbox(
                                        checked = checked,
                                        onCheckedChange = {
                                            if (it) {
                                                if (entry.url !in selectedPlaylist) selectedPlaylist.add(entry.url)
                                            } else {
                                                selectedPlaylist.remove(entry.url)
                                            }
                                        },
                                    )
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            if (hasFolders) entry.title else "${runningIdx.toString().padStart(2, '0')} · ${entry.title}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextPrimary,
                                            fontWeight = if (checked) FontWeight.Medium else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        val sz = entry.filesize
                                        if (sz != null && sz > 0L) {
                                            Text(
                                                formatBytes(sz),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TextMuted,
                                            )
                                        }
                                    }
                                    if (canWatch) {
                                        IconButton(
                                            onClick = { onStreamEpisode(entry, mode == DownloadMode.AUDIO_MP3) },
                                            enabled = !streamingLoading,
                                            modifier = Modifier.size(34.dp),
                                        ) {
                                            Icon(
                                                Icons.Rounded.PlayArrow,
                                                contentDescription = "Watch ${entry.title}",
                                                tint = PrismCyan,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!probe.isPlaylist) {
                    OutlinedButton(
                        onClick = { onStreamInline(mode == DownloadMode.AUDIO_MP3) },
                        enabled = !streamingLoading,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = PrismCyan)
                        Spacer(Modifier.width(4.dp))
                        Text("Stream", color = PrismCyan, fontWeight = FontWeight.SemiBold)
                    }
                }
                Button(
                    onClick = {
                        val chosenPlaylist = probe.playlistEntries
                            .filter { it.url in selectedPlaylist }
                            .map { it.title to it.url }
                        onStart(
                            mode,
                            selectedFormatId,
                            customFilename,
                            mp3Bitrate,
                            trimStart,
                            trimEnd,
                            downloadSubs,
                            saveThumb,
                            chosenPlaylist,
                        )
                    },
                    enabled = !probe.isPlaylist || selectedPlaylist.isNotEmpty(),
                    modifier = Modifier.weight(1.3f),
                    colors = ButtonDefaults.buttonColors(containerColor = PrismCyan, contentColor = ObsidianBg),
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    val selectedTotalBytes = probe.playlistEntries
                        .filter { it.url in selectedPlaylist }
                        .sumOf { it.filesize ?: 0L }
                    val dlLabel = if (probe.isPlaylist) {
                        if (selectedTotalBytes > 0L) {
                            "Download (${selectedPlaylist.size} · ${formatBytes(selectedTotalBytes)})"
                        } else {
                            "Download (${selectedPlaylist.size})"
                        }
                    } else {
                        "Download"
                    }
                    Text(
                        dlLabel,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScannedMediaCard(
    item: ScannedMedia,
    onStream: () -> Unit,
    onDownload: (DownloadMode) -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, ObsidianBorder, RoundedCornerShape(14.dp)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                item.title,
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                item.url,
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onStream) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = PrismCyan, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Stream", color = PrismCyan)
                }
                Button(
                    onClick = { onDownload(DownloadMode.VIDEO) },
                    colors = ButtonDefaults.buttonColors(containerColor = PrismCyan, contentColor = ObsidianBg),
                ) {
                    Icon(Icons.Rounded.Movie, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Save")
                }
                OutlinedButton(onClick = { onDownload(DownloadMode.AUDIO_MP3) }) {
                    Icon(Icons.Rounded.Audiotrack, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("MP3")
                }
            }
        }
    }
}

@Composable
private fun QueueScreen(vm: AnyLinkViewModel, jobs: List<DownloadJob>) {
    var filter by remember { mutableStateOf(QueueFilter.ALL) }
    val filtered = remember(jobs, filter) {
        when (filter) {
            QueueFilter.ALL -> jobs
            QueueFilter.ACTIVE -> jobs.filter { it.isActive }
            QueueFilter.PAUSED -> jobs.filter { it.status == JobStatus.PAUSED }
            QueueFilter.COMPLETED -> jobs.filter { it.status == JobStatus.COMPLETED }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(QueueFilter.entries) { f ->
                    FilterChip(
                        selected = filter == f,
                        onClick = { filter = f },
                        label = { Text(f.label) },
                    )
                }
            }
        }

        if (jobs.isNotEmpty()) {
            item {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    item {
                        OutlinedButton(onClick = { vm.manager.pauseAll() }) {
                            Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Pause All")
                        }
                    }
                    item {
                        OutlinedButton(onClick = { vm.manager.resumeAll() }) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Resume All")
                        }
                    }
                    item {
                        OutlinedButton(onClick = { vm.manager.retryAllFailed() }) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Retry Failed")
                        }
                    }
                    item {
                        OutlinedButton(onClick = { vm.manager.clearCompleted() }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Clear Done")
                        }
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, tint = TextMuted, modifier = Modifier.size(40.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("No downloads here yet", color = TextSecondary, fontWeight = FontWeight.Medium)
                        Text(
                            "Paste a link or share from YouTube/Chrome into AnyLink",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMuted,
                        )
                    }
                }
            }
        } else {
            items(filtered, key = { it.id }) { job ->
                DownloadJobCard(
                    job = job,
                    onPause = { vm.manager.pauseDownload(job.id) },
                    onResume = { vm.manager.resumeDownload(job.id) },
                    onCancel = { vm.manager.cancelDownload(job.id) },
                    onRemove = { vm.manager.removeDownload(job.id) },
                    onOpen = { vm.openDownloadedFile(job) },
                    onShare = { vm.shareDownloadedFile(job) },
                )
            }
        }
    }
}

@Composable
private fun DownloadJobCard(
    job: DownloadJob,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRemove: () -> Unit,
    onOpen: () -> Unit,
    onShare: () -> Unit,
) {
    val accent = when (job.status) {
        JobStatus.COMPLETED -> PrismEmerald
        JobStatus.FAILED, JobStatus.CANCELLED -> PrismRose
        JobStatus.PAUSED -> PrismAmber
        else -> PrismCyan
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, ObsidianBorder, RoundedCornerShape(16.dp)),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = when {
                            job.status == JobStatus.COMPLETED -> Icons.Rounded.CheckCircle
                            job.mode == DownloadMode.AUDIO_MP3 -> Icons.Rounded.Audiotrack
                            job.mode == DownloadMode.VIDEO -> Icons.Rounded.Movie
                            else -> Icons.Rounded.FolderOpen
                        },
                        contentDescription = null,
                        tint = accent,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        job.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        job.statusDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    "${job.progress.roundToInt()}%",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = accent,
                )
            }

            if (job.status != JobStatus.COMPLETED && job.status != JobStatus.FAILED && job.status != JobStatus.CANCELLED) {
                LinearProgressIndicator(
                    progress = { (job.progress / 100f).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(CircleShape),
                    color = accent,
                    trackColor = ObsidianSurfaceAlt,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val stats = buildString {
                    if (job.totalBytes > 0) {
                        append("${formatBytes(job.downloadedBytes)} / ${formatBytes(job.totalBytes)}")
                    } else if (job.downloadedBytes > 0) {
                        append(formatBytes(job.downloadedBytes))
                    } else {
                        append(job.engine.uppercase())
                    }
                    if (job.speedBps > 0.0) append(" · ${formatSpeed(job.speedBps)}")
                    if (job.etaSeconds != null && job.etaSeconds > 0) append(" · ${formatEta(job.etaSeconds)}")
                }
                Text(
                    stats,
                    style = MaterialTheme.typography.labelSmall,
                    color = TextSecondary,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )

                Row {
                    if (job.status == JobStatus.DOWNLOADING || job.status == JobStatus.QUEUED || job.status == JobStatus.PROBING) {
                        IconButton(onClick = onPause) {
                            Icon(Icons.Rounded.Pause, contentDescription = "Pause", tint = PrismAmber)
                        }
                        IconButton(onClick = onCancel) {
                            Icon(Icons.Rounded.Cancel, contentDescription = "Cancel", tint = PrismRose)
                        }
                    } else if (job.status == JobStatus.PAUSED || job.status == JobStatus.FAILED || job.status == JobStatus.CANCELLED) {
                        IconButton(onClick = onResume) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume", tint = PrismCyan)
                        }
                        IconButton(onClick = onRemove) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete", tint = TextSecondary)
                        }
                    } else if (job.status == JobStatus.COMPLETED) {
                        IconButton(onClick = onOpen) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = "Open", tint = PrismEmerald)
                        }
                        IconButton(onClick = onShare) {
                            Icon(Icons.Rounded.Share, contentDescription = "Share", tint = PrismCyan)
                        }
                        IconButton(onClick = onRemove) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Remove", tint = TextMuted)
                        }
                    }
                }
            }

            if (!job.error.isNullOrBlank()) {
                Text(
                    text = formatConciseJobError(job.error),
                    style = MaterialTheme.typography.bodySmall,
                    color = PrismRose,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SettingsScreen(vm: AnyLinkViewModel, settings: AppSettings) {
    val engineVersion by vm.engineVersion.collectAsState()
    val updatingEngine by vm.updatingEngine.collectAsState()
    val checkingAppUpdate by vm.checkingAppUpdate.collectAsState()
    val downloadRoot = remember { vm.manager.getPublicDownloadRoot().absolutePath }
    val (installedCode, installedName) = vm.installedAppVersion
    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            vm.setCustomSaveFolder(uri)
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Storage & Organization", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(
                        "Save Location: ${settings.customSaveLabel ?: downloadRoot}",
                        style = MaterialTheme.typography.bodySmall,
                        color = PrismCyan,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = { folderPickerLauncher.launch(null) },
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = PrismCyan, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Choose Folder", color = PrismCyan)
                        }
                        if (!settings.customSaveTreeUri.isNullOrBlank()) {
                            TextButton(onClick = { vm.resetCustomSaveFolder() }) {
                                Text("Reset Default", color = TextSecondary)
                            }
                        }
                    }
                    HorizontalDivider(color = ObsidianBorder)
                    SettingSwitchRow(
                        title = "Auto-Sort Media Folders",
                        subtitle = "Sort into Videos, Music, Pictures, and Files subfolders",
                        checked = settings.autoSortFolders,
                        onCheckedChange = { v -> vm.manager.updateSettings { it.copy(autoSortFolders = v) } },
                    )
                    HorizontalDivider(color = ObsidianBorder)
                    SettingSwitchRow(
                        title = "Auto-Resume on Network Switch",
                        subtitle = "Continue downloads automatically when Wi-Fi / Mobile Data changes",
                        checked = settings.autoResumeOnNetwork,
                        onCheckedChange = { v -> vm.manager.updateSettings { it.copy(autoResumeOnNetwork = v) } },
                    )
                    HorizontalDivider(color = ObsidianBorder)
                    SettingSwitchRow(
                        title = "Clipboard Link Watcher",
                        subtitle = "Detect copied links when opening AnyLink",
                        checked = settings.clipboardWatcher,
                        onCheckedChange = { v -> vm.manager.updateSettings { it.copy(clipboardWatcher = v) } },
                    )
                    HorizontalDivider(color = ObsidianBorder)
                    SettingSwitchRow(
                        title = "WebView Site Video Scanner",
                        subtitle = "Enable webpage video sniffing tab",
                        badge = "Beta",
                        checked = settings.siteScannerEnabled,
                        onCheckedChange = { v -> vm.manager.updateSettings { it.copy(siteScannerEnabled = v) } },
                    )
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("Speed & Quality", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = TextPrimary)

                    val turboGreen = Color(0xFF22C55E)
                    val turboBlue = Color(0xFF38BDF8)
                    val turboPurple = Color(0xFFA855F7)
                    val curThreads = settings.turboThreads.coerceIn(1, 16)
                    val activeTurboColor = when {
                        curThreads <= 4 -> turboGreen
                        curThreads <= 8 -> turboBlue
                        else -> turboPurple
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "Turbo Parallel Streams: ${curThreads}x",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextPrimary,
                        )
                        Text(
                            when {
                                curThreads <= 4 -> "Standard"
                                curThreads <= 8 -> "Fast"
                                else -> "Turbo"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = activeTurboColor,
                        )
                    }
                    Box(
                        modifier = Modifier.fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp)
                                .height(6.dp),
                        ) {
                            val h = size.height
                            val r = CornerRadius(h / 2f, h / 2f)
                            val curFrac = ((curThreads - 1).toFloat() / 15f).coerceIn(0f, 1f)
                            val z1End = 3f / 15f // 1..4
                            val z2End = 7f / 15f // 4..8

                            // Full muted multi-color zone rail
                            drawRoundRect(color = turboGreen.copy(alpha = 0.25f), topLeft = Offset(0f, 0f), size = Size(size.width * z1End, h), cornerRadius = r)
                            drawRect(color = turboBlue.copy(alpha = 0.25f), topLeft = Offset(size.width * z1End, 0f), size = Size(size.width * (z2End - z1End), h))
                            drawRoundRect(color = turboPurple.copy(alpha = 0.25f), topLeft = Offset(size.width * z2End, 0f), size = Size(size.width * (1f - z2End), h), cornerRadius = r)

                            // Vivid filled segments up to curFrac
                            val seg1Fill = minOf(curFrac, z1End)
                            if (seg1Fill > 0f) {
                                drawRoundRect(color = turboGreen, topLeft = Offset(0f, 0f), size = Size(size.width * seg1Fill, h), cornerRadius = r)
                            }
                            if (curFrac > z1End) {
                                val seg2Fill = minOf(curFrac, z2End) - z1End
                                drawRect(color = turboBlue, topLeft = Offset(size.width * z1End, 0f), size = Size(size.width * seg2Fill, h))
                            }
                            if (curFrac > z2End) {
                                val seg3Fill = curFrac - z2End
                                drawRoundRect(color = turboPurple, topLeft = Offset(size.width * z2End, 0f), size = Size(size.width * seg3Fill, h), cornerRadius = r)
                            }
                        }
                        Slider(
                            value = curThreads.toFloat(),
                            onValueChange = { v -> vm.manager.updateSettings { it.copy(turboThreads = v.roundToInt().coerceIn(1, 16)) } },
                            valueRange = 1f..16f,
                            steps = 14,
                            colors = SliderDefaults.colors(
                                thumbColor = activeTurboColor,
                                activeTrackColor = Color.Transparent,
                                inactiveTrackColor = Color.Transparent,
                                activeTickColor = Color.Transparent,
                                inactiveTickColor = Color.Transparent,
                            ),
                        )
                    }

                    Text("Concurrent Downloads: ${settings.maxConcurrent.coerceIn(1, 10)}", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                    Slider(
                        value = settings.maxConcurrent.coerceIn(1, 10).toFloat(),
                        onValueChange = { v -> vm.manager.updateSettings { it.copy(maxConcurrent = v.roundToInt().coerceIn(1, 10)) } },
                        valueRange = 1f..10f,
                        steps = 8,
                        colors = SliderDefaults.colors(thumbColor = PrismIndigo, activeTrackColor = PrismIndigo),
                    )

                    Text("Default MP3 Bitrate", style = MaterialTheme.typography.bodyMedium, color = TextPrimary)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("128", "192", "320").forEach { br ->
                            FilterChip(
                                selected = settings.defaultMp3Bitrate == br,
                                onClick = { vm.manager.updateSettings { it.copy(defaultMp3Bitrate = br) } },
                                label = { Text("$br kbps") },
                            )
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Engine", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text("Version: $engineVersion", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    SettingSwitchRow(
                        title = "Auto-Update yt-dlp",
                        subtitle = "Keep extraction engine updated safely when idle",
                        checked = settings.autoUpdateEngine,
                        onCheckedChange = { v -> vm.manager.updateSettings { it.copy(autoUpdateEngine = v) } },
                    )
                    Button(
                        onClick = { vm.updateYtDlpEngine() },
                        enabled = !updatingEngine,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(containerColor = PrismCyan, contentColor = ObsidianBg),
                    ) {
                        if (updatingEngine) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = ObsidianBg)
                            Spacer(Modifier.width(8.dp))
                            Text("Updating engine...")
                        } else {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text("Check & Update Engine", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = ObsidianSurface),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(18.dp)),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("App Updates", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text("Installed: v$installedName (build $installedCode)", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    OutlinedButton(
                        onClick = { vm.checkForAppUpdates(manual = true) },
                        enabled = !checkingAppUpdate,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (checkingAppUpdate) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = PrismCyan)
                            Spacer(Modifier.width(8.dp))
                            Text("Checking for updates...")
                        } else {
                            Icon(Icons.Rounded.SystemUpdate, contentDescription = null, tint = PrismCyan)
                            Spacer(Modifier.width(8.dp))
                            Text("Check for App Updates", color = PrismCyan, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BetaBadge(label: String = "Beta") {
    Text(
        text = label,
        color = TextPrimary,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        fontWeight = FontWeight.Medium,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0xFF161E2E))
            .border(1.dp, Color(0xFF3E639B), RoundedCornerShape(6.dp))
            .padding(horizontal = 7.dp, vertical = 1.dp),
    )
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    badge: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!badge.isNullOrBlank()) {
                    BetaBadge(badge)
                }
            }
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = TextMuted)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedThumbColor = ObsidianBg, checkedTrackColor = PrismCyan),
        )
    }
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = PrismCyan,
    unfocusedBorderColor = ObsidianBorder,
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    cursorColor = PrismCyan,
)

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    val mb = kb / 1024.0
    val gb = mb / 1024.0
    return when {
        gb >= 1.0 -> String.format("%.2f GB", gb)
        mb >= 1.0 -> String.format("%.1f MB", mb)
        kb >= 1.0 -> String.format("%.0f KB", kb)
        else -> "$bytes B"
    }
}

private fun formatSpeed(bps: Double): String {
    if (bps <= 0.0) return "0 B/s"
    val kb = bps / 1024.0
    val mb = kb / 1024.0
    return when {
        mb >= 1.0 -> String.format("%.1f MB/s", mb)
        kb >= 1.0 -> String.format("%.0f KB/s", kb)
        else -> "${bps.toInt()} B/s"
    }
}

private fun formatEta(seconds: Long): String {
    val mins = seconds / 60
    val secs = seconds % 60
    return if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
}

private fun formatConciseJobError(raw: String): String {
    val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
    val interesting = lines.lastOrNull {
        it.startsWith("ERROR:", ignoreCase = true) ||
            "ZipImportError" in it ||
            "Exception" in it ||
            "Error:" in it
    }
    return interesting?.take(220) ?: lines.takeLast(3).joinToString(" ").take(220)
}
