package com.anylink.downloader.ui

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Audiotrack
import androidx.compose.material.icons.rounded.Brightness6
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.TextButton
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import com.anylink.downloader.engine.HostResolvers
import com.anylink.downloader.engine.MegaStreamProxy
import com.anylink.downloader.engine.TeraBoxHlsProxy
import com.anylink.downloader.model.StreamSession
import com.anylink.downloader.ui.theme.ObsidianBg
import com.anylink.downloader.ui.theme.ObsidianBorder
import com.anylink.downloader.ui.theme.ObsidianSurface
import com.anylink.downloader.ui.theme.ObsidianSurfaceAlt
import com.anylink.downloader.ui.theme.PrismCyan
import com.anylink.downloader.ui.theme.PrismIndigo
import com.anylink.downloader.ui.theme.PrismRose
import com.anylink.downloader.ui.theme.TextMuted
import com.anylink.downloader.ui.theme.TextPrimary
import com.anylink.downloader.ui.theme.TextSecondary
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private val MxBlue = Color(0xFF14B8FF)

@Composable
private fun SlimMxSeekBar(
    fraction: Float,
    bufferedFraction: Float = 0f,
    durationMs: Long,
    onScrub: (Float) -> Unit,
    onScrubFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var activeDrag by remember { mutableStateOf(false) }
    val clamped = fraction.coerceIn(0f, 1f)
    val clampedBuf = bufferedFraction.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .height(22.dp)
            .pointerInput(durationMs) {
                detectTapGestures { offset ->
                    if (durationMs > 0L && size.width > 0) {
                        val f = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        onScrub(f)
                        onScrubFinished()
                    }
                }
            }
            .pointerInput(durationMs) {
                detectHorizontalDragGestures(
                    onDragStart = { startOffset ->
                        if (durationMs > 0L && size.width > 0) {
                            activeDrag = true
                            val f = (startOffset.x / size.width.toFloat()).coerceIn(0f, 1f)
                            onScrub(f)
                        }
                    },
                    onHorizontalDrag = { change, _ ->
                        if (durationMs > 0L && size.width > 0) {
                            change.consume()
                            val f = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                            onScrub(f)
                        }
                    },
                    onDragEnd = {
                        activeDrag = false
                        onScrubFinished()
                    },
                    onDragCancel = {
                        activeDrag = false
                        onScrubFinished()
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(22.dp)) {
            val trackH = (if (activeDrag) 4.dp else 2.75.dp).toPx()
            val yTop = (size.height - trackH) / 2f
            val corner = CornerRadius(trackH / 2f, trackH / 2f)

            // Base rail
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, yTop),
                size = Size(size.width, trackH),
                cornerRadius = corner,
            )

            // Buffered portion
            if (clampedBuf > 0f) {
                drawRoundRect(
                    color = Color.White.copy(alpha = 0.35f),
                    topLeft = Offset(0f, yTop),
                    size = Size(size.width * clampedBuf, trackH),
                    cornerRadius = corner,
                )
            }

            // Active progress
            val activeW = size.width * clamped
            if (activeW > 0f) {
                drawRoundRect(
                    color = MxBlue,
                    topLeft = Offset(0f, yTop),
                    size = Size(activeW, trackH),
                    cornerRadius = corner,
                )
            }

            // Crisp small MX thumb dot
            val thumbR = (if (activeDrag) 7.dp else 5.dp).toPx()
            val thumbX = activeW.coerceIn(thumbR, (size.width - thumbR).coerceAtLeast(thumbR))
            drawCircle(
                color = MxBlue.copy(alpha = 0.4f),
                radius = thumbR + 2.5.dp.toPx(),
                center = Offset(thumbX, size.height / 2f),
            )
            drawCircle(
                color = Color.White,
                radius = thumbR,
                center = Offset(thumbX, size.height / 2f),
            )
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
fun InlinePlayerOverlay(
    session: StreamSession,
    onDismiss: () -> Unit,
    onSaveOffline: (StreamSession) -> Unit,
    onRecoverStream: (suspend (StreamSession) -> StreamSession?)? = null,
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val config = LocalConfiguration.current
    val isDeviceLandscape = config.orientation == Configuration.ORIENTATION_LANDSCAPE
    val audioManager = remember { context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }

    var isPlaying by remember { mutableStateOf(true) }
    var isBuffering by remember { mutableStateOf(true) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var bufferedPct by remember { mutableFloatStateOf(0f) }
    var isSeeking by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var playbackSpeed by remember { mutableFloatStateOf(1f) }
    var muted by remember { mutableStateOf(false) }
    var userFullscreen by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var resizeModeIdx by remember { mutableIntStateOf(0) } // 0=Fit, 1=Crop, 2=Stretch
    var gestureHudText by remember { mutableStateOf<String?>(null) }
    var gestureKind by remember { mutableStateOf<String?>(null) } // "bright" | "vol" | "seek" | "skip"
    var gestureFraction by remember { mutableFloatStateOf(0f) }
    var skipNotice by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    val immersive = session.isVideo && (isDeviceLandscape || userFullscreen)

    // Back press exits landscape fullscreen/lock first, or dismisses player cleanly
    BackHandler {
        if (isLocked) {
            isLocked = false
            controlsVisible = true
        } else if (userFullscreen) {
            userFullscreen = false
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            onDismiss()
        }
    }

    // Immersive bars in landscape fullscreen; dark status/nav bars cleanly restored on exit
    DisposableEffect(immersive) {
        val window = activity?.window
        if (window != null) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (immersive) {
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else {
                controller.show(WindowInsetsCompat.Type.systemBars())
            }
        }
        onDispose {
            if (window != null) {
                WindowCompat.getInsetsController(window, window.decorView)
                    .show(WindowInsetsCompat.Type.systemBars())
                val lp = window.attributes
                lp.screenBrightness = -1f
                window.attributes = lp
            }
        }
    }

    var currentPlayUrl by remember(session.streamUrl) { mutableStateOf(session.streamUrl) }
    var currentHeaders by remember(session.streamUrl) {
        mutableStateOf(HostResolvers.withOriginIfNeeded(session.requestHeaders))
    }
    var currentMimeType by remember(session.streamUrl) {
        val lower = session.streamUrl.lowercase()
        val initial = when {
            !session.mimeType.isNullOrBlank() -> session.mimeType
            session.isHls || ".m3u8" in lower -> MimeTypes.APPLICATION_M3U8
            ".mpd" in lower -> MimeTypes.APPLICATION_MPD
            else -> null
        }
        mutableStateOf(initial)
    }
    var triedSniffSwitch by remember(session.streamUrl) { mutableStateOf(false) }
    var retriedFallback by remember(session.streamUrl) { mutableStateOf(false) }
    var retriedRecover by remember(session.streamUrl) { mutableStateOf(false) }
    val playerScope = rememberCoroutineScope()

    fun buildMediaSourceSetup(customHeaders: Map<String, String>): DefaultMediaSourceFactory {
        val headersMap = if (customHeaders.isEmpty()) {
            mapOf("User-Agent" to HostResolvers.USER_AGENT)
        } else {
            HostResolvers.withOriginIfNeeded(customHeaders)
        }
        val dsFactory = OkHttpDataSource.Factory(HostResolvers.httpClient)
            .setDefaultRequestProperties(headersMap)
        return DefaultMediaSourceFactory(dsFactory)
    }

    val mediaSourceSetup = remember(session.streamUrl, session.audioStreamUrl) {
        buildMediaSourceSetup(session.requestHeaders)
    }

    fun applyPlaybackSources(
        player: ExoPlayer,
        mimeType: String?,
        overrideUrl: String? = null,
        customSetup: DefaultMediaSourceFactory = mediaSourceSetup,
    ) {
        fun buildMediaItem(url: String, itemMime: String?): MediaItem {
            val b = MediaItem.Builder().setUri(url)
            if (!itemMime.isNullOrBlank()) {
                b.setMimeType(itemMime)
            }
            return b.build()
        }
        val mainUrl = overrideUrl ?: currentPlayUrl
        val vidSrc = customSetup.createMediaSource(buildMediaItem(mainUrl, mimeType))
        val audUrl = if (overrideUrl == null) session.audioStreamUrl else null
        if (!audUrl.isNullOrBlank()) {
            val audSrc = customSetup.createMediaSource(buildMediaItem(audUrl, null))
            player.setMediaSource(MergingMediaSource(vidSrc, audSrc))
        } else {
            player.setMediaSource(vidSrc)
        }
        player.prepare()
        player.playWhenReady = true
    }

    val exoPlayer = remember(session.streamUrl, session.audioStreamUrl) {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(mediaSourceSetup)
            .build()
            .apply {
                applyPlaybackSources(this, currentMimeType)
            }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                isBuffering = playbackState == Player.STATE_BUFFERING
                if (exoPlayer.duration > 0L) {
                    durationMs = exoPlayer.duration
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val causeMsg = error.cause?.message ?: error.errorCodeName
                val lowerCause = causeMsg.lowercase()
                val isFormatOrExtractorError = "extm3u" in lowerCause ||
                    "none of the available extractors" in lowerCause ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
                    error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED

                fun finishWithFriendlyError() {
                    isBuffering = false
                    errorMsg = if ("none of the available extractors" in lowerCause || "extm3u" in lowerCause) {
                        "Stream format not directly playable — tap Save to download offline instead."
                    } else {
                        "Stream error ($causeMsg) — tap Save to download offline instead."
                    }
                }

                fun tryFallbackOrRecover() {
                    val fbUrl = session.fallbackStreamUrl
                    if (!fbUrl.isNullOrBlank() && !retriedFallback) {
                        retriedFallback = true
                        isBuffering = true
                        errorMsg = null
                        playerScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val nextPlayUrl = runCatching {
                                if (session.fallbackIsHls || "share/streaming" in fbUrl.lowercase() || "m3u8_auto" in fbUrl.lowercase()) {
                                    TeraBoxHlsProxy.startVodPlaylistProxy(fbUrl, session.fallbackHeaders)
                                } else fbUrl
                            }.getOrNull()
                            if (!nextPlayUrl.isNullOrBlank()) {
                                val nextHdrs = if ("127.0.0.1" in nextPlayUrl) emptyMap() else session.fallbackHeaders
                                val nextMime = when {
                                    session.fallbackIsHls || ".m3u8" in nextPlayUrl.lowercase() -> MimeTypes.APPLICATION_M3U8
                                    ".mpd" in nextPlayUrl.lowercase() -> MimeTypes.APPLICATION_MPD
                                    else -> null
                                }
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    currentPlayUrl = nextPlayUrl
                                    currentHeaders = nextHdrs
                                    currentMimeType = nextMime
                                    applyPlaybackSources(exoPlayer, nextMime, overrideUrl = nextPlayUrl, customSetup = buildMediaSourceSetup(nextHdrs))
                                }
                            } else {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                    finishWithFriendlyError()
                                }
                            }
                        }
                        return
                    }
                    if (onRecoverStream != null && !retriedRecover && "127.0.0.1" !in currentPlayUrl) {
                        retriedRecover = true
                        isBuffering = true
                        errorMsg = null
                        playerScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                            val recovered = runCatching { onRecoverStream(session) }.getOrNull()
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                if (recovered != null && recovered.streamUrl != currentPlayUrl) {
                                    val recMime = when {
                                        !recovered.mimeType.isNullOrBlank() -> recovered.mimeType
                                        recovered.isHls || ".m3u8" in recovered.streamUrl.lowercase() -> MimeTypes.APPLICATION_M3U8
                                        ".mpd" in recovered.streamUrl.lowercase() -> MimeTypes.APPLICATION_MPD
                                        else -> null
                                    }
                                    currentPlayUrl = recovered.streamUrl
                                    currentHeaders = recovered.requestHeaders
                                    currentMimeType = recMime
                                    applyPlaybackSources(
                                        exoPlayer,
                                        recMime,
                                        overrideUrl = recovered.streamUrl,
                                        customSetup = buildMediaSourceSetup(recovered.requestHeaders),
                                    )
                                } else {
                                    finishWithFriendlyError()
                                }
                            }
                        }
                        return
                    }
                    finishWithFriendlyError()
                }

                // Dynamically sniff stream type on extractor/parsing errors (Progressive <-> HLS <-> DASH)
                if (isFormatOrExtractorError && !triedSniffSwitch && "127.0.0.1" !in currentPlayUrl) {
                    triedSniffSwitch = true
                    isBuffering = true
                    errorMsg = null
                    playerScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                        val insp = HostResolvers.inspectStreamUrl(currentPlayUrl, currentHeaders)
                        val candidateMime: String? = when (insp.kind) {
                            HostResolvers.StreamKind.HLS -> MimeTypes.APPLICATION_M3U8
                            HostResolvers.StreamKind.DASH -> MimeTypes.APPLICATION_MPD
                            HostResolvers.StreamKind.MEDIA -> null
                            else -> if (currentMimeType != null) null else MimeTypes.APPLICATION_M3U8
                        }
                        val switchedUrl = if (insp.kind != HostResolvers.StreamKind.DEAD) insp.finalUrl else currentPlayUrl
                        if (insp.kind != HostResolvers.StreamKind.HTML && insp.kind != HostResolvers.StreamKind.DEAD &&
                            (candidateMime != currentMimeType || switchedUrl != currentPlayUrl)
                        ) {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                currentPlayUrl = switchedUrl
                                currentMimeType = candidateMime
                                applyPlaybackSources(
                                    exoPlayer,
                                    candidateMime,
                                    overrideUrl = switchedUrl,
                                    customSetup = buildMediaSourceSetup(currentHeaders),
                                )
                            }
                        } else {
                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                tryFallbackOrRecover()
                            }
                        }
                    }
                    return
                }
                tryFallbackOrRecover()
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            exoPlayer.release()
            TeraBoxHlsProxy.stop()
            MegaStreamProxy.stop()
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    LaunchedEffect(exoPlayer) {
        while (true) {
            if (!isSeeking) {
                positionMs = exoPlayer.currentPosition.coerceAtLeast(0L)
            }
            if (exoPlayer.duration > 0L) {
                durationMs = exoPlayer.duration
                bufferedPct = (exoPlayer.bufferedPosition.toFloat() / exoPlayer.duration.toFloat()).coerceIn(0f, 1f)
            }
            delay(300)
        }
    }

    // Auto-hide MX overlay HUD after 3s during active video playback
    LaunchedEffect(controlsVisible, isPlaying, isSeeking, isLocked) {
        if (controlsVisible && isPlaying && session.isVideo && !isSeeking && !isLocked) {
            delay(3000)
            controlsVisible = false
        }
    }

    LaunchedEffect(skipNotice) {
        if (skipNotice != null) {
            delay(650)
            skipNotice = null
        }
    }

    fun toggleLandscapeFullscreen() {
        val next = !(userFullscreen || isDeviceLandscape)
        userFullscreen = next
        activity?.requestedOrientation = if (next) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    fun applyBrightness(frac: Float) {
        val nextB = frac.coerceIn(0.02f, 1f)
        activity?.window?.let { win ->
            val lp = win.attributes
            lp.screenBrightness = nextB
            win.attributes = lp
        }
    }

    fun applyVolume(frac: Float) {
        val nextVF = frac.coerceIn(0f, 1f)
        if (audioManager != null) {
            val maxV = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val targetIdx = (nextVF * maxV).roundToInt().coerceIn(0, maxV)
            audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, targetIdx, 0)
            muted = (targetIdx == 0)
        } else {
            muted = nextVF <= 0.01f
        }
        exoPlayer.volume = if (muted) 0f else 1f
    }

    fun seekRelative(deltaMs: Long) {
        val next = (exoPlayer.currentPosition + deltaMs).coerceAtLeast(0L)
        val capped = if (durationMs > 0L) next.coerceAtMost(durationMs) else next
        exoPlayer.seekTo(capped)
        positionMs = capped
        skipNotice = if (deltaMs < 0) "« ${-deltaMs / 1000}s" else "${deltaMs / 1000}s »"
    }

    // =========================================================================
    // MX Player Edge-to-Edge Video Mode (Portrait & Landscape)
    // =========================================================================
    if (session.isVideo) {
        val resizeMode = when (resizeModeIdx) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        val resizeLabel = when (resizeModeIdx) {
            1 -> "Crop"
            2 -> "Stretch"
            else -> "Fit"
        }
        val tapScope = rememberCoroutineScope()
        var pendingTapJob by remember { mutableStateOf<Job?>(null) }
        var lastTapUpMs by remember { mutableLongStateOf(0L) }
        var lastTapX by remember { mutableFloatStateOf(0f) }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
                .pointerInput(isLocked, durationMs) {
                    val slop = viewConfiguration.touchSlop
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startPos = down.position
                        var accumX = 0f
                        var accumY = 0f
                        var mode = "" // "" | "horiz" | "bright" | "vol"
                        val seekStartMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                        var pendingTargetMs = seekStartMs
                        val winBright = activity?.window?.attributes?.screenBrightness ?: -1f
                        val startBrightness = if (winBright in 0f..1f) winBright else 0.5f
                        val maxV = audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC)?.coerceAtLeast(1) ?: 15
                        val curV = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: (maxV / 2)
                        val startVolFloat = curV.toFloat() / maxV.toFloat()
                        var upPos = startPos
                        var draggingStarted = false

                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull() ?: break
                            if (!change.pressed) {
                                upPos = change.position
                                break
                            }
                            val delta = change.positionChange()
                            accumX += delta.x
                            accumY += delta.y

                            if (!draggingStarted && hypot(accumX, accumY) > slop) {
                                draggingStarted = true
                                pendingTapJob?.cancel()
                                mode = if (isLocked) {
                                    "locked_drag"
                                } else if (abs(accumX) > abs(accumY)) {
                                    "horiz"
                                } else if (startPos.x < size.width / 2f) {
                                    "bright"
                                } else {
                                    "vol"
                                }
                            }

                            if (draggingStarted) {
                                change.consume()
                                when (mode) {
                                    "horiz" -> if (size.width > 0) {
                                        isSeeking = true
                                        val fullSpanMs = if (durationMs > 0L) {
                                            durationMs.toFloat().coerceIn(45_000f, 150_000f)
                                        } else {
                                            90_000f
                                        }
                                        val deltaMs = ((accumX / size.width.toFloat()) * fullSpanMs).toLong()
                                        pendingTargetMs = if (durationMs > 0L) {
                                            (seekStartMs + deltaMs).coerceIn(0L, durationMs)
                                        } else {
                                            (seekStartMs + deltaMs).coerceAtLeast(0L)
                                        }
                                        if (durationMs > 0L) {
                                            dragFraction = (pendingTargetMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                                        }
                                        val diffSec = (pendingTargetMs - seekStartMs) / 1000L
                                        val sign = if (diffSec >= 0) "+" else ""
                                        gestureKind = "seek"
                                        gestureHudText = "${formatTimeMs(pendingTargetMs)} ($sign${diffSec}s)"
                                    }
                                    "bright" -> if (size.height > 0) {
                                        val nextB = (startBrightness - accumY / (size.height * 0.7f)).coerceIn(0.02f, 1f)
                                        applyBrightness(nextB)
                                        gestureKind = "bright"
                                        gestureFraction = nextB
                                        gestureHudText = "${(nextB * 100).roundToInt()}%"
                                    }
                                    "vol" -> if (size.height > 0) {
                                        val nextVF = (startVolFloat - accumY / (size.height * 0.7f)).coerceIn(0f, 1f)
                                        applyVolume(nextVF)
                                        gestureKind = "vol"
                                        gestureFraction = nextVF
                                        gestureHudText = "${(nextVF * 100).roundToInt()}%"
                                    }
                                }
                            }
                        }

                        if (draggingStarted) {
                            if (mode == "horiz") {
                                positionMs = pendingTargetMs
                                exoPlayer.seekTo(pendingTargetMs)
                            }
                            isSeeking = false
                            gestureHudText = null
                            gestureKind = null
                        } else {
                            // Tap vs Double-Tap (-10s left / +10s right)
                            val now = android.os.SystemClock.uptimeMillis()
                            val isDouble = !isLocked && (now - lastTapUpMs) < 280L && abs(upPos.x - lastTapX) < size.width * 0.45f
                            if (isDouble) {
                                pendingTapJob?.cancel()
                                lastTapUpMs = 0L
                                val leftHalf = upPos.x < size.width / 2f
                                seekRelative(if (leftHalf) -10_000L else 10_000L)
                            } else {
                                lastTapUpMs = now
                                lastTapX = upPos.x
                                pendingTapJob?.cancel()
                                pendingTapJob = tapScope.launch {
                                    delay(260)
                                    controlsVisible = !controlsVisible
                                }
                            }
                        }
                    }
                },
        ) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        useController = false
                        player = exoPlayer
                        this.resizeMode = resizeMode
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                },
                update = { view ->
                    if (view.player !== exoPlayer) view.player = exoPlayer
                    if (view.resizeMode != resizeMode) view.resizeMode = resizeMode
                },
                modifier = Modifier.fillMaxSize(),
            )

            if (isBuffering) {
                CircularProgressIndicator(
                    color = MxBlue,
                    modifier = Modifier.align(Alignment.Center),
                )
            }

            // Transient MX Gesture Slider / Indicator (ONLY visible while user is sliding, shown on OPPOSITE side)
            if (gestureKind == "bright" || gestureKind == "vol") {
                val isBright = gestureKind == "bright"
                val pct = (gestureFraction.coerceIn(0f, 1f) * 100f).roundToInt()
                Column(
                    modifier = Modifier
                        .align(if (isBright) Alignment.CenterEnd else Alignment.CenterStart)
                        .padding(horizontal = 22.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black.copy(alpha = 0.68f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 10.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "$pct%",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Canvas(modifier = Modifier.width(12.dp).height(126.dp)) {
                        val trackW = 3.5.dp.toPx()
                        val xLeft = (size.width - trackW) / 2f
                        val corner = CornerRadius(trackW / 2f, trackW / 2f)
                        drawRoundRect(
                            color = Color.White.copy(alpha = 0.25f),
                            topLeft = Offset(xLeft, 0f),
                            size = Size(trackW, size.height),
                            cornerRadius = corner,
                        )
                        val fillH = size.height * gestureFraction.coerceIn(0f, 1f)
                        if (fillH > 0f) {
                            drawRoundRect(
                                color = MxBlue,
                                topLeft = Offset(xLeft, size.height - fillH),
                                size = Size(trackW, fillH),
                                cornerRadius = corner,
                            )
                        }
                        val thumbR = 5.dp.toPx()
                        val thumbY = (size.height - fillH).coerceIn(thumbR, (size.height - thumbR).coerceAtLeast(thumbR))
                        drawCircle(
                            color = Color.White,
                            radius = thumbR,
                            center = Offset(size.width / 2f, thumbY),
                        )
                    }
                    Icon(
                        imageVector = if (isBright) {
                            Icons.Rounded.Brightness6
                        } else if (gestureFraction <= 0.01f) {
                            Icons.AutoMirrored.Rounded.VolumeOff
                        } else {
                            Icons.AutoMirrored.Rounded.VolumeUp
                        },
                        contentDescription = null,
                        tint = MxBlue,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else if (!gestureHudText.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.78f))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        gestureHudText.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            } else if (!skipNotice.isNullOrBlank()) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(999.dp))
                        .background(Color.Black.copy(alpha = 0.74f))
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                ) {
                    Text(
                        skipNotice.orEmpty(),
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            // Floating Unlock button when Screen Lock is enabled
            if (isLocked) {
                AnimatedVisibility(
                    visible = controlsVisible,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .then(if (!immersive) Modifier.statusBarsPadding() else Modifier)
                        .padding(16.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.7f))
                            .border(1.dp, MxBlue.copy(alpha = 0.6f), CircleShape)
                            .clickable {
                                isLocked = false
                                controlsVisible = true
                            }
                            .padding(10.dp),
                    ) {
                        Icon(Icons.Rounded.LockOpen, contentDescription = "Unlock", tint = MxBlue, modifier = Modifier.size(22.dp))
                    }
                }
            }

            // MX Translucent Overlay HUD
            AnimatedVisibility(
                visible = !isLocked && (controlsVisible || errorMsg != null || !isPlaying),
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier.fillMaxSize(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    // Top MX gradient header
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.TopCenter)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent),
                                )
                            )
                            .then(if (!immersive) Modifier.statusBarsPadding() else Modifier)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = "Back",
                                tint = Color.White,
                            )
                        }
                        Text(
                            session.title,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(end = 6.dp),
                        )
                        IconButton(onClick = { onSaveOffline(session) }) {
                            Icon(Icons.Rounded.Download, contentDescription = "Save offline", tint = MxBlue)
                        }
                        IconButton(onClick = { toggleLandscapeFullscreen() }) {
                            Icon(
                                imageVector = if (immersive) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                                contentDescription = "Rotate/Fullscreen",
                                tint = Color.White,
                            )
                        }
                    }

                    // Bottom MX translucent bar with SLIM seekbar + controls (video surface kept unobstructed)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.BottomCenter)
                            .background(
                                Brush.verticalGradient(
                                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.88f)),
                                )
                            )
                            .then(if (!immersive) Modifier.navigationBarsPadding() else Modifier)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        if (!errorMsg.isNullOrBlank()) {
                            Text(
                                errorMsg.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                color = PrismRose,
                                modifier = Modifier.padding(bottom = 4.dp),
                            )
                        }

                        val shownPos = if (isSeeking && durationMs > 0L) (dragFraction * durationMs).toLong() else positionMs
                        val frac = if (durationMs > 0L) {
                            if (isSeeking) dragFraction else (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                        } else 0f

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text(
                                formatTimeMs(shownPos),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                            )
                            SlimMxSeekBar(
                                fraction = frac,
                                bufferedFraction = bufferedPct,
                                durationMs = durationMs,
                                onScrub = { f ->
                                    isSeeking = true
                                    dragFraction = f
                                },
                                onScrubFinished = {
                                    if (durationMs > 0L) {
                                        val target = (dragFraction * durationMs).toLong()
                                        positionMs = target
                                        exoPlayer.seekTo(target)
                                    }
                                    isSeeking = false
                                },
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                formatTimeMs(durationMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White.copy(alpha = 0.8f),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                                    },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        contentDescription = "Play/Pause",
                                        tint = Color.White,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        isLocked = true
                                        controlsVisible = true
                                    },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(Icons.Rounded.Lock, contentDescription = "Lock", tint = Color.White, modifier = Modifier.size(19.dp))
                                }
                                IconButton(
                                    onClick = {
                                        val next = !muted
                                        muted = next
                                        exoPlayer.volume = if (next) 0f else 1f
                                    },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(
                                        imageVector = if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                                        contentDescription = "Mute",
                                        tint = Color.White,
                                        modifier = Modifier.size(19.dp),
                                    )
                                }
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                TextButton(
                                    onClick = { resizeModeIdx = (resizeModeIdx + 1) % 3 },
                                ) {
                                    Text(
                                        resizeLabel,
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                                TextButton(
                                    onClick = {
                                        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
                                        val next = speeds[(speeds.indexOf(playbackSpeed) + 1) % speeds.size]
                                        playbackSpeed = next
                                        exoPlayer.setPlaybackSpeed(next)
                                    },
                                ) {
                                    Text(
                                        "${playbackSpeed}x",
                                        color = MxBlue,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold,
                                    )
                                }
                                IconButton(
                                    onClick = { toggleLandscapeFullscreen() },
                                    modifier = Modifier.size(36.dp),
                                ) {
                                    Icon(Icons.Rounded.ScreenRotation, contentDescription = "Rotate", tint = MxBlue, modifier = Modifier.size(19.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        return
    }

    // =========================================================================
    // Compact Audio / Music Card Overlay with Slim Duration Bar
    // =========================================================================
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.78f))
            .statusBarsPadding()
            .navigationBarsPadding()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onDismiss() }
            .padding(horizontal = 14.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) {},
            shape = RoundedCornerShape(22.dp),
            color = ObsidianSurface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(22.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            session.title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "Audio Stream · ${session.extractor}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MxBlue,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = TextSecondary)
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Brush.linearGradient(listOf(ObsidianBg, ObsidianSurfaceAlt)))
                        .border(1.dp, ObsidianBorder, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (!session.thumbnail.isNullOrBlank()) {
                        AsyncImage(
                            model = session.thumbnail,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(12.dp)),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(PrismIndigo.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Rounded.Audiotrack, contentDescription = null, tint = MxBlue, modifier = Modifier.size(32.dp))
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Now Playing", style = MaterialTheme.typography.labelMedium, color = MxBlue)
                        Text(
                            session.title,
                            style = MaterialTheme.typography.titleSmall,
                            color = TextPrimary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (isBuffering) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = MxBlue)
                    }
                }

                if (!errorMsg.isNullOrBlank()) {
                    Text(errorMsg.orEmpty(), style = MaterialTheme.typography.bodySmall, color = PrismRose)
                }

                val shownPos = if (isSeeking && durationMs > 0L) (dragFraction * durationMs).toLong() else positionMs
                val frac = if (durationMs > 0L) {
                    if (isSeeking) dragFraction else (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
                } else 0f

                Column {
                    SlimMxSeekBar(
                        fraction = frac,
                        bufferedFraction = bufferedPct,
                        durationMs = durationMs,
                        onScrub = { f ->
                            isSeeking = true
                            dragFraction = f
                        },
                        onScrubFinished = {
                            if (durationMs > 0L) {
                                val target = (dragFraction * durationMs).toLong()
                                positionMs = target
                                exoPlayer.seekTo(target)
                            }
                            isSeeking = false
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(formatTimeMs(shownPos), style = MaterialTheme.typography.labelSmall, color = TextMuted)
                        Text(formatTimeMs(durationMs), style = MaterialTheme.typography.labelSmall, color = TextMuted)
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    OutlinedButton(
                        onClick = {
                            val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
                            val next = speeds[(speeds.indexOf(playbackSpeed) + 1) % speeds.size]
                            playbackSpeed = next
                            exoPlayer.setPlaybackSpeed(next)
                        },
                    ) {
                        Text("${playbackSpeed}x", color = MxBlue, fontWeight = FontWeight.SemiBold)
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { seekRelative(-10_000L) }) {
                            Icon(Icons.Rounded.Replay10, contentDescription = "Back 10s", tint = TextPrimary)
                        }
                        Spacer(Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(CircleShape)
                                .background(MxBlue),
                            contentAlignment = Alignment.Center,
                        ) {
                            IconButton(onClick = {
                                if (exoPlayer.isPlaying) exoPlayer.pause() else exoPlayer.play()
                            }) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    contentDescription = "Play/Pause",
                                    tint = ObsidianBg,
                                    modifier = Modifier.size(28.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(4.dp))
                        IconButton(onClick = { seekRelative(10_000L) }) {
                            Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s", tint = TextPrimary)
                        }
                    }

                    Button(
                        onClick = { onSaveOffline(session) },
                        colors = ButtonDefaults.buttonColors(containerColor = PrismIndigo, contentColor = TextPrimary),
                    ) {
                        Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Save")
                    }
                }
            }
        }
    }
}

private fun formatTimeMs(ms: Long): String {
    if (ms <= 0L) return "0:00"
    val totalSec = ms / 1000L
    val h = totalSec / 3600L
    val m = (totalSec % 3600L) / 60L
    val s = totalSec % 60L
    return if (h > 0L) String.format("%d:%02d:%02d", h, m, s) else String.format("%d:%02d", m, s)
}
