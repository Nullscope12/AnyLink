package com.anylink.downloader.engine

import kotlin.math.abs

/**
 * Time-windowed sliding throughput calculator with adaptive EMA smoothing.
 * Prevents erratic instantaneous spikes/drops caused by TCP bursts, fragment boundaries,
 * or noisy yt-dlp stdout rates while staying responsive to real network changes.
 */
internal class SlidingSpeedTracker(
    private val windowNs: Long = 3_000_000_000L,
    private val minWindowNs: Long = 350_000_000L,
    private val stallHoldNs: Long = 2_000_000_000L,
) {
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var lastBytesNs: Long = 0L
    private var lastBytesValue: Long = -1L
    private var smoothedBps: Double = 0.0

    fun currentBps(): Double = smoothedBps

    fun sample(
        cumulativeBytes: Long,
        nowNs: Long = System.nanoTime(),
        reportedBps: Double = 0.0,
    ): Double {
        val safeBytes = cumulativeBytes.coerceAtLeast(0L)
        if (samples.isEmpty()) {
            samples.addLast(nowNs to safeBytes)
            lastBytesNs = nowNs
            lastBytesValue = safeBytes
            if (reportedBps > 0.0) {
                smoothedBps = reportedBps
            }
            return smoothedBps
        }

        if (safeBytes < lastBytesValue) {
            // Reset window on retry/restart so speed doesn't stick at zero
            samples.clear()
            samples.addLast(nowNs to safeBytes)
            lastBytesNs = nowNs
            lastBytesValue = safeBytes
            return smoothedBps
        }

        if (safeBytes > lastBytesValue) {
            lastBytesValue = safeBytes
            lastBytesNs = nowNs
        }

        // Only append distinct timestamps monotonically
        if (nowNs > samples.last().first) {
            samples.addLast(nowNs to safeBytes)
        }
        val cutoffNs = nowNs - windowNs
        while (samples.size > 2 && samples.first().first < cutoffNs) {
            samples.removeFirst()
        }

        val anchor = samples.first()
        val dtNs = nowNs - anchor.first
        val dBytes = safeBytes - anchor.second

        val windowRate = if (dtNs >= minWindowNs && dBytes > 0L) {
            dBytes.toDouble() / (dtNs.toDouble() / 1_000_000_000.0)
        } else {
            0.0
        }

        val candidate = when {
            windowRate > 0.0 && reportedBps > 0.0 -> (windowRate * 0.72) + (reportedBps * 0.28)
            windowRate > 0.0 -> windowRate
            reportedBps > 0.0 && smoothedBps <= 0.0 -> reportedBps
            reportedBps > 0.0 -> (smoothedBps * 0.78) + (reportedBps * 0.22)
            nowNs - lastBytesNs <= stallHoldNs -> smoothedBps
            else -> smoothedBps * 0.55
        }

        if (candidate <= 0.0) {
            return smoothedBps
        }
        if (smoothedBps <= 0.0) {
            smoothedBps = candidate
            return smoothedBps
        }

        // Cap extreme single-sample jumps (>2.5x) so transient bursts never spike the readout
        val clamped = candidate.coerceIn(smoothedBps * 0.45, smoothedBps * 2.2)
        val relChange = abs(clamped - smoothedBps) / smoothedBps
        val alpha = if (relChange > 0.45) 0.30 else 0.20
        smoothedBps = (smoothedBps * (1.0 - alpha)) + (clamped * alpha)
        return smoothedBps
    }
}

/**
 * Locks and stabilizes total download size across:
 * 1) Multi-track yt-dlp downloads (video + audio Destination switches sum instead of dropping).
 * 2) Approximate HLS/DASH "~" fragment estimates (rolling median + upward stabilization).
 * 3) Local remux passes where final combined size is already known exactly.
 */
internal class TotalSizeStabilizer(
    initialTotal: Long = 0L,
    initialExact: Boolean = false,
    private val lockTotal: Boolean = false,
) {
    private val initialExactTotal: Long = if (initialExact && initialTotal > 0L) initialTotal else 0L
    private val softInitialTotal: Long = if (!initialExact && initialTotal > 0L) initialTotal else 0L

    private val seenDestinations = LinkedHashSet<String>()
    private var currentDest: String? = null
    private var currentTrackExact: Long = 0L
    private var currentTrackApprox: Long = 0L
    private var completedTracksBytes: Long = 0L

    private var stabilizedExactTotal: Long = initialExactTotal
    private val approxSamples = ArrayDeque<Long>()
    private var stabilizedApproxTotal: Long = 0L

    val trackCount: Int
        get() = seenDestinations.size

    fun onDestination(destPath: String, existingFileSize: Long = 0L) {
        if (lockTotal) return
        val normalized = destPath.trim()
        if (normalized.isEmpty() || normalized == currentDest) return
        if (normalized in seenDestinations) return

        if (currentDest != null) {
            val prevTrackSize = maxOf(currentTrackExact, currentTrackApprox)
            completedTracksBytes += prevTrackSize
        }
        seenDestinations.add(normalized)
        currentDest = normalized
        currentTrackExact = existingFileSize.coerceAtLeast(0L)
        currentTrackApprox = 0L
        approxSamples.clear()
        recomputeExact()
    }

    fun onReportedTotal(bytes: Long, isApproximate: Boolean): Long {
        if (lockTotal) return initialExactTotal.takeIf { it > 0L } ?: softInitialTotal
        if (bytes <= 0L) return currentTotal()

        if (!isApproximate) {
            if (bytes > currentTrackExact) {
                currentTrackExact = bytes
            }
            recomputeExact()
            return currentTotal()
        }

        // Ignore noisy "~" approximate estimates whenever an exact size is already known
        if (stabilizedExactTotal > 0L || currentTrackExact > 0L) {
            return currentTotal()
        }

        approxSamples.addLast(bytes)
        while (approxSamples.size > 7) {
            approxSamples.removeFirst()
        }
        val sorted = approxSamples.sorted()
        val median = sorted[sorted.size / 2]

        if (stabilizedApproxTotal <= 0L) {
            stabilizedApproxTotal = completedTracksBytes + median
        } else {
            val candidate = completedTracksBytes + median
            // Only adjust approximate total upward when meaningfully larger (>10%) so it stays calm
            if (candidate > (stabilizedApproxTotal * 1.10).toLong()) {
                stabilizedApproxTotal = candidate
            }
        }
        return currentTotal()
    }

    private fun recomputeExact() {
        val exactSum = completedTracksBytes + currentTrackExact
        if (exactSum > 0L) {
            stabilizedExactTotal = maxOf(initialExactTotal, exactSum, stabilizedExactTotal)
        }
    }

    fun currentTotal(liveDownloaded: Long = 0L): Long {
        val base = when {
            stabilizedExactTotal > 0L -> stabilizedExactTotal
            stabilizedApproxTotal > 0L -> stabilizedApproxTotal
            softInitialTotal > 0L -> softInitialTotal
            else -> 0L
        }
        if (lockTotal && base > 0L) return base
        return if (base > 0L && liveDownloaded > base) liveDownloaded else base
    }

    fun computeDownloadedAndProgress(
        pctFromLine: Float?,
        diskBytes: Long,
        prevDownloaded: Long,
    ): Pair<Long, Float> {
        val trackSize = maxOf(currentTrackExact, currentTrackApprox)
        val estTrackDownloaded = if (pctFromLine != null && pctFromLine > 0f && trackSize > 0L) {
            ((pctFromLine.coerceIn(0f, 100f) / 100.0) * trackSize).toLong()
        } else 0L
        val estTotalDownloaded = completedTracksBytes + estTrackDownloaded
        val liveDownloaded = maxOf(estTotalDownloaded, diskBytes, prevDownloaded)
        val total = currentTotal(liveDownloaded)
        val pct = when {
            total > 0L && liveDownloaded > 0L -> ((liveDownloaded * 100.0) / total).toFloat().coerceIn(0f, 100f)
            pctFromLine != null && pctFromLine >= 0f && seenDestinations.size <= 1 -> pctFromLine.coerceIn(0f, 100f)
            else -> 0f
        }
        return liveDownloaded to pct
    }
}

/**
 * Selects an effective parallel stream count that avoids HTTP/TLS overhead on small files
 * and avoids triggering aggressive 429/503 throttling on rate-limited cloud hosts.
 */
internal fun optimalTurboThreads(url: String, totalSize: Long, userMax: Int): Int {
    val maxAllowed = userMax.coerceIn(1, 16)
    if (totalSize in 1L until 512L * 1024L) return 1
    val sizeCap = when {
        totalSize <= 0L -> maxAllowed.coerceAtMost(8)
        totalSize < 2L * 1024L * 1024L -> 2
        totalSize < 12L * 1024L * 1024L -> 6
        totalSize < 40L * 1024L * 1024L -> 10
        else -> maxAllowed
    }
    val lower = url.lowercase()
    val hostCap = when {
        listOf("pixeldrain.").any { it in lower } -> 4
        listOf("gofile.io", "mediafire.com", "1fichier.com", "krakenfiles.com", "mega.nz", "mega.co.nz").any { it in lower } -> 6
        listOf("buzzheavier.com", "bzzhr.co", "workupload.com", "terabox", "1024tera").any { it in lower } -> 8
        else -> maxAllowed
    }
    return minOf(maxAllowed, sizeCap, hostCap).coerceAtLeast(1)
}

internal fun stepDownTurboThreads(currentThreads: Int): Int = when {
    currentThreads > 8 -> 8
    currentThreads > 4 -> 4
    currentThreads > 2 -> 2
    else -> 1
}
