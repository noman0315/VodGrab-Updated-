package com.example.engine

import com.example.data.CutMode
import com.example.data.StreamQualityOption
import com.example.data.VideoQuality
import com.example.util.Formatters
import java.net.URI
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Result of matching a user's requested target bitrate against the actual
 * active variants advertised by an HLS master playlist.
 */
sealed class BitrateMatchResult {
    data class ExactMatch(val variant: StreamQualityOption) : BitrateMatchResult()
    data class NoBitrateFilter(val variant: StreamQualityOption) : BitrateMatchResult()
    data class Unavailable(
        val requestedMbps: Float,
        val activeOptions: List<StreamQualityOption>,
        val closestOption: StreamQualityOption,
        val message: String
    ) : BitrateMatchResult()
}

/**
 * Thrown when strict bitrate enforcement is requested and the stream does not
 * advertise a variant matching the user's target bitrate.
 */
class BitrateUnavailableException(
    val requestedMbps: Float,
    val activeOptions: List<StreamQualityOption>,
    override val message: String
) : IllegalStateException(message)

object DownloadRules {
    const val MIN_CONCURRENT_DOWNLOADS = 1
    const val MAX_CONCURRENT_DOWNLOADS = 5

    /** Strictly clamps concurrent downloads to 1..5 per app policy. */
    fun clampConcurrentLimit(requested: Int): Int =
        requested.coerceIn(MIN_CONCURRENT_DOWNLOADS, MAX_CONCURRENT_DOWNLOADS)

    /**
     * Given the currently running job IDs, queued job IDs in FIFO order, and
     * the user's max concurrency limit (1..5), returns the exact ordered list
     * of queued job IDs that may start right now.
     */
    fun pickJobsToStart(
        runningJobIds: Collection<Long>,
        queuedJobIdsInOrder: List<Long>,
        maxConcurrent: Int
    ): List<Long> {
        val limit = clampConcurrentLimit(maxConcurrent)
        val openSlots = (limit - runningJobIds.size).coerceAtLeast(0)
        if (openSlots == 0) return emptyList()
        val runningSet = runningJobIds.toSet()
        return queuedJobIdsInOrder
            .filterNot { it in runningSet }
            .distinct()
            .take(openSlots)
    }

    /**
     * Parses an HLS master playlist (#EXT-X-STREAM-INF entries) into concrete
     * selectable quality/bitrate options with estimated total file sizes.
     */
    fun parseHlsMasterVariants(
        masterUrl: String,
        playlistBody: String,
        durationSeconds: Long = 0L
    ): List<StreamQualityOption> {
        if (!playlistBody.contains("#EXT-X-STREAM-INF")) return emptyList()
        val lines = playlistBody.lineSequence().map { it.trim() }.toList()
        val parsed = mutableListOf<StreamQualityOption>()

        for (i in lines.indices) {
            val line = lines[i]
            if (!line.startsWith("#EXT-X-STREAM-INF")) continue

            val bandwidth = Regex("AVERAGE-BANDWIDTH=(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull()
                ?: 0L

            val resHeight = Regex("RESOLUTION=\\d+x(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: Regex("NAME=\"?[^\",]*?(\\d{3,4})p").find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?: 0

            val fpsFloat = Regex("FRAME-RATE=([\\d.]+)").find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            val fps = if (fpsFloat >= 50.0) 60 else if (fpsFloat > 0.0) fpsFloat.roundToInt() else 0

            val videoAttr = Regex("VIDEO=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1).orEmpty()
            val isAudioOnly = resHeight == 0 && videoAttr.contains("audio", ignoreCase = true)

            val nextUrl = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") } ?: continue
            val resolvedUrl = resolveRelativeUrl(masterUrl, nextUrl)

            val label = when {
                isAudioOnly -> "Audio Only"
                resHeight > 0 && fps >= 50 -> "${resHeight}p60"
                resHeight > 0 -> "${resHeight}p"
                bandwidth > 0L -> String.format(Locale.US, "%.1f Mbps", bandwidth / 1_000_000.0)
                else -> "Source"
            }

            val estSize = estimateSizeBytes(durationSeconds, bandwidth)
            val id = "${resHeight}_${fps}_${bandwidth}_${parsed.size}"

            parsed.add(
                StreamQualityOption(
                    id = id,
                    label = label,
                    height = resHeight,
                    bandwidthBps = bandwidth,
                    estimatedSizeBytes = estSize,
                    playlistUrl = resolvedUrl,
                    fps = fps
                )
            )
        }

        return parsed
            .distinctBy { "${it.height}_${it.fps}_${it.bandwidthBps / 100_000L}_${it.label}" }
            .sortedWith(
                compareByDescending<StreamQualityOption> { it.height }
                    .thenByDescending { it.fps }
                    .thenByDescending { it.bandwidthBps }
            )
    }

    fun estimateSizeBytes(durationSeconds: Long, bandwidthBps: Long): Long {
        if (durationSeconds <= 0L || bandwidthBps <= 0L) return 0L
        return ((durationSeconds.toDouble() * bandwidthBps.toDouble()) / 8.0).toLong()
    }

    /**
     * Checks whether a user's preferred resolution + target bitrate matches
     * an active variant in the stream. If not, returns Unavailable with the
     * closest option and a user-facing list of active bitrates.
     */
    fun matchBitrateVariant(
        variants: List<StreamQualityOption>,
        preferredQuality: VideoQuality,
        targetBitrateMbps: Float
    ): BitrateMatchResult {
        require(variants.isNotEmpty()) { "No stream variants available." }

        val resPool = filterByResolution(variants, preferredQuality)
        val defaultBest = resPool.maxByOrNull { it.bandwidthBps } ?: variants.first()

        if (targetBitrateMbps <= 0f) {
            return BitrateMatchResult.NoBitrateFilter(defaultBest)
        }

        val targetBps = (targetBitrateMbps * 1_000_000f).toLong()
        val toleranceBps = max(450_000L, (targetBps * 0.12).toLong())

        // Prefer a match within the requested resolution pool first; fallback to any variant matching exact bitrate.
        val exactInPool = resPool
            .filter { it.bandwidthBps > 0L && abs(it.bandwidthBps - targetBps) <= toleranceBps }
            .minByOrNull { abs(it.bandwidthBps - targetBps) }
        if (exactInPool != null) {
            return BitrateMatchResult.ExactMatch(exactInPool)
        }

        val exactAny = variants
            .filter { it.bandwidthBps > 0L && abs(it.bandwidthBps - targetBps) <= toleranceBps }
            .minByOrNull { abs(it.bandwidthBps - targetBps) }
        if (exactAny != null && preferredQuality == VideoQuality.AUTO) {
            return BitrateMatchResult.ExactMatch(exactAny)
        }

        val closestPool = if (exactAny != null) exactAny else {
            resPool.filter { it.bandwidthBps > 0L }.minByOrNull { abs(it.bandwidthBps - targetBps) }
                ?: variants.filter { it.bandwidthBps > 0L }.minByOrNull { abs(it.bandwidthBps - targetBps) }
                ?: defaultBest
        }

        val reqStr = formatMbps(targetBitrateMbps)
        val activeSummary = variants
            .filter { it.bandwidthBps > 0L }
            .sortedByDescending { it.bandwidthBps }
            .take(5)
            .joinToString(", ") { opt ->
                "${formatMbps(opt.mbps)} (${opt.label})"
            }
            .ifBlank { "Auto bitrate only" }

        val msg = if (preferredQuality != VideoQuality.AUTO) {
            "$reqStr Mbps at ${preferredQuality.displayName} is not available in this stream. Active bitrates: $activeSummary."
        } else {
            "$reqStr Mbps is not available in this stream. Active bitrates: $activeSummary."
        }

        return BitrateMatchResult.Unavailable(
            requestedMbps = targetBitrateMbps,
            activeOptions = variants,
            closestOption = closestPool,
            message = msg
        )
    }

    fun filterByResolution(
        variants: List<StreamQualityOption>,
        preferredQuality: VideoQuality
    ): List<StreamQualityOption> {
        if (variants.isEmpty()) return emptyList()
        if (preferredQuality == VideoQuality.AUTO) {
            val maxH = variants.maxOfOrNull { it.height } ?: 0
            return if (maxH > 0) variants.filter { it.height == maxH } else variants
        }
        val targetH = preferredQuality.maxHeight
        val exact = variants.filter { it.height == targetH }
        if (exact.isNotEmpty()) return exact

        val lowerOrEqual = variants.filter { it.height in 1..targetH }
        if (lowerOrEqual.isNotEmpty()) {
            val closestH = lowerOrEqual.maxOf { it.height }
            return lowerOrEqual.filter { it.height == closestH }
        }
        val closest = variants.minByOrNull { abs(it.height - targetH) }
        return if (closest != null) variants.filter { it.height == closest.height } else variants
    }

    fun formatMbps(mbps: Float): String {
        return String.format(Locale.US, "%.1f", mbps)
    }

    /**
     * Resolves an optional [startText, endText] time range in seconds for both
     * TIME mode and SIZE mode. Returns null if no effective range trim is set.
     */
    fun parseRangeSeconds(
        cutMode: CutMode,
        timeStartText: String,
        timeEndText: String,
        sizeStartText: String,
        sizeEndText: String
    ): Pair<Long?, Long?>? {
        val rawStart = when (cutMode) {
            CutMode.TIME -> timeStartText
            CutMode.SIZE -> sizeStartText
            CutMode.NONE -> return null
        }.trim()
        val rawEnd = when (cutMode) {
            CutMode.TIME -> timeEndText
            CutMode.SIZE -> sizeEndText
            CutMode.NONE -> return null
        }.trim()

        if (rawStart.isEmpty() && rawEnd.isEmpty()) return null

        val startSec = rawStart.takeIf { it.isNotEmpty() }?.let { Formatters.parseTimeToSeconds(it) }
        val endSec = rawEnd.takeIf { it.isNotEmpty() }?.let { Formatters.parseTimeToSeconds(it) }
        if (startSec == null && endSec == null) return null
        if (startSec != null && endSec != null && endSec <= startSec) {
            return startSec to null
        }
        return startSec to endSec
    }

    /**
     * Builds HTTP byte ranges for direct MP4 downloads supporting Start/End
     * trimming in BOTH Size Split and Time Cut modes.
     */
    fun buildDirectByteRanges(
        totalLength: Long,
        supportsRange: Boolean,
        cutMode: CutMode,
        maxPartSizeBytes: Long,
        startSec: Long?,
        endSec: Long?,
        segmentDurationSeconds: Int,
        durationSeconds: Long
    ): List<Pair<Long, Long>> {
        if (!supportsRange || totalLength <= 0L || cutMode == CutMode.NONE) {
            return listOf(-1L to -1L)
        }

        return when (cutMode) {
            CutMode.SIZE -> {
                val (windowStart, windowEnd) = computeByteWindow(
                    totalLength = totalLength,
                    durationSeconds = durationSeconds,
                    startSec = startSec,
                    endSec = endSec
                )
                val step = maxPartSizeBytes.coerceAtLeast(1L)
                val list = mutableListOf<Pair<Long, Long>>()
                var cursor = windowStart
                while (cursor <= windowEnd) {
                    val end = (cursor + step - 1L).coerceAtMost(windowEnd)
                    list.add(cursor to end)
                    cursor = end + 1L
                }
                list
            }
            CutMode.TIME -> {
                if (durationSeconds <= 0L) {
                    listOf(0L to totalLength - 1L)
                } else {
                    val sSec = (startSec ?: 0L).coerceIn(0L, durationSeconds)
                    val eSec = (endSec ?: durationSeconds).coerceIn(sSec + 1L, durationSeconds)
                    val (rangeStartByte, rangeEndByte) = computeByteWindow(
                        totalLength = totalLength,
                        durationSeconds = durationSeconds,
                        startSec = sSec,
                        endSec = eSec
                    )
                    val stepSec = segmentDurationSeconds.toLong()
                    if (stepSec > 0L && (eSec - sSec) > stepSec) {
                        val list = mutableListOf<Pair<Long, Long>>()
                        var cursorSec = sSec
                        while (cursorSec < eSec) {
                            val nextSec = (cursorSec + stepSec).coerceAtMost(eSec)
                            val bStart = ((cursorSec.toDouble() / durationSeconds) * totalLength).toLong()
                                .coerceIn(rangeStartByte, rangeEndByte)
                            val bEnd = ((nextSec.toDouble() / durationSeconds) * totalLength).toLong()
                                .coerceIn(bStart, rangeEndByte)
                            list.add(bStart to bEnd)
                            cursorSec = nextSec
                        }
                        list
                    } else {
                        listOf(rangeStartByte to rangeEndByte)
                    }
                }
            }
            CutMode.NONE -> listOf(0L to totalLength - 1L)
        }
    }

    private fun computeByteWindow(
        totalLength: Long,
        durationSeconds: Long,
        startSec: Long?,
        endSec: Long?
    ): Pair<Long, Long> {
        if (durationSeconds <= 0L || (startSec == null && endSec == null)) {
            return 0L to (totalLength - 1L)
        }
        val s = (startSec ?: 0L).coerceIn(0L, (durationSeconds - 1L).coerceAtLeast(0L))
        val e = (endSec ?: durationSeconds).coerceIn(s + 1L, durationSeconds)
        val startByte = ((s.toDouble() / durationSeconds) * totalLength).toLong()
            .coerceIn(0L, totalLength - 1L)
        val endByte = ((e.toDouble() / durationSeconds) * totalLength).toLong()
            .coerceIn(startByte, totalLength - 1L)
        return startByte to endByte
    }

    fun resolveRelativeUrl(baseUrl: String, candidate: String): String {
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) return candidate
        return runCatching { URI(baseUrl).resolve(candidate).toString() }.getOrDefault(candidate)
    }

    /**
     * Produces a stable key for an HLS media segment URL that ignores rotating
     * CDN edge hosts or expiring auth tokens (?token=..., ?sig=...), while
     * preserving identity params (?range=..., ?offset=..., ?seg=...) and optional
     * #EXT-X-BYTERANGE values so distinct chunks never collide and get skipped.
     */
    fun canonicalSegmentKey(url: String, byteRange: String? = null): String {
        val trimmed = url.trim()
        if (trimmed.isEmpty()) return ""
        val withoutHash = trimmed.substringBefore("#")
        val base = withoutHash.substringBefore("?")
        val query = withoutHash.substringAfter("?", "")
        val identityQuery = if (query.isNotBlank()) {
            query.split("&")
                .mapNotNull { pair ->
                    val name = pair.substringBefore("=").lowercase(Locale.US)
                    if (name in SEGMENT_IDENTITY_QUERY_KEYS) pair else null
                }
                .sorted()
                .joinToString("&")
        } else ""

        val pathKey = runCatching {
            val uri = URI(base)
            val path = uri.path?.takeIf { it.isNotBlank() } ?: base
            // Keep the last 2 path segments (e.g. "chunked/00042.ts") so different VOD
            // paths never collide while rotating CDN edge subdomains match reliably.
            val parts = path.split("/").filter { it.isNotBlank() }
            when {
                parts.size >= 2 -> "${parts[parts.size - 2]}/${parts.last()}"
                parts.size == 1 -> parts.last()
                else -> base
            }
        }.getOrDefault(base)

        return buildString {
            append(pathKey)
            if (identityQuery.isNotBlank()) {
                append("?")
                append(identityQuery)
            }
            if (!byteRange.isNullOrBlank()) {
                append("@")
                append(byteRange.trim())
            }
        }
    }

    private val SEGMENT_IDENTITY_QUERY_KEYS = setOf(
        "range", "offset", "start", "end", "byte", "bytes", "seg", "segment", "chunk", "part", "index", "sq"
    )

    /**
     * Returns true when a cached or fetched VOD playlist is significantly shorter
     * than the platform's reported VOD duration (e.g., 2.5h cached vs 9h actual),
     * signalling that the playlist must be re-fetched fresh instead of stopping early.
     */
    fun isPlaylistShortForDuration(
        playlistDurationSeconds: Double,
        expectedDurationSeconds: Long
    ): Boolean {
        if (expectedDurationSeconds <= 120L) return false
        val tolerance = max(60.0, expectedDurationSeconds * 0.05)
        return playlistDurationSeconds + tolerance < expectedDurationSeconds.toDouble()
    }

    /**
     * Computes a stable VOD estimated total size that never explodes after reload.
     * Prefers exact measured average * real playlist segment count, anchored to the
     * locked previous estimate when resuming or measuring early chunks.
     */
    fun computeStableEstimatedTotalBytes(
        downloadedBytes: Long,
        downloadedSegmentCount: Int,
        totalSegmentCount: Int,
        previousLockedEstimate: Long
    ): Long {
        if (totalSegmentCount <= 0) {
            return max(previousLockedEstimate, downloadedBytes)
        }
        if (downloadedSegmentCount <= 0 || downloadedBytes <= 0L) {
            return max(previousLockedEstimate, downloadedBytes)
        }
        val measuredAvg = downloadedBytes.toDouble() / downloadedSegmentCount.toDouble()
        val rawMeasuredTotal = (measuredAvg * totalSegmentCount.toDouble()).toLong()
        if (previousLockedEstimate <= 0L) {
            return rawMeasuredTotal.coerceAtLeast(downloadedBytes)
        }
        // Smooth gently toward the measured total (max ±15% shift relative to prior lock)
        // so early short segments or reload checkpoints never jump 7 GB -> 13 GB.
        val blended = ((previousLockedEstimate * 0.65) + (rawMeasuredTotal * 0.35)).toLong()
        val minBound = (previousLockedEstimate * 0.85).toLong()
        val maxBound = (previousLockedEstimate * 1.15).toLong()
        return blended.coerceIn(minBound, maxBound).coerceAtLeast(downloadedBytes)
    }

    /**
     * Quickly computes the first remaining segment index to fetch on resume.
     * Uses [lastSegmentKey] as an O(n) fast cursor jump when present, skipping
     * everything already processed without recomputing URL hashes for prior parts.
     * Falls back to filtering with [seenKeys] if the playlist rotated or shifted.
     */
    fun <T> slicePendingSegmentsFast(
        segments: List<T>,
        lastSegmentKey: String,
        seenKeys: Set<String>,
        keyOf: (T) -> String
    ): List<T> {
        if (segments.isEmpty()) return emptyList()
        val cursorIndex = if (lastSegmentKey.isNotBlank()) {
            segments.indexOfLast { keyOf(it) == lastSegmentKey }
        } else {
            -1
        }
        val startIndex = if (cursorIndex >= 0) cursorIndex + 1 else 0
        if (startIndex >= segments.size) return emptyList()
        if (seenKeys.isEmpty()) return segments.subList(startIndex, segments.size)
        return segments.subList(startIndex, segments.size).filterNot { seg ->
            val key = keyOf(seg)
            seenKeys.contains(key)
        }
    }

    /** Overload kept for URL-only callers and unit tests. */
    fun <T> slicePendingSegmentsFast(
        segments: List<T>,
        lastSegmentKey: String,
        seenKeys: Set<String>,
        urlOf: (T) -> String,
        byteRangeOf: ((T) -> String?)? = null
    ): List<T> {
        return slicePendingSegmentsFast(
            segments = segments,
            lastSegmentKey = lastSegmentKey,
            seenKeys = seenKeys,
            keyOf = { seg -> canonicalSegmentKey(urlOf(seg), byteRangeOf?.invoke(seg)) }
        )
    }

    /**
     * Computes live ETA in seconds using raw remaining bytes and live throughput,
     * returning -1 if speed is not yet stabilized or remaining bytes unknown.
     */
    fun computeEtaSeconds(
        estimatedTotalBytes: Long,
        downloadedBytes: Long,
        speedBytesPerSec: Long
    ): Long {
        if (speedBytesPerSec <= 0L || estimatedTotalBytes <= downloadedBytes) return -1L
        return (estimatedTotalBytes - downloadedBytes) / speedBytesPerSec
    }

    /**
     * Returns true when a record shows QUEUED ("Waiting slot") in the database
     * but has neither an active coroutine nor an entry in the pending queue.
     */
    fun isOrphanedQueuedJob(
        statusIsQueued: Boolean,
        hasRunningJob: Boolean,
        isInPendingQueue: Boolean
    ): Boolean = statusIsQueued && !hasRunningJob && !isInPendingQueue

    /**
     * On Twitch VODs, DMCA-muted segments often switch between "-unmuted.ts" and "-muted.ts".
     * Returns the sibling fallback URL when a chunk URL matches that pattern, or null otherwise.
     */
    fun twitchMutedFallbackUrl(url: String): String? {
        val base = url.substringBefore("?")
        val query = url.substringAfter("?", "")
        val suffix = if (query.isNotEmpty()) "?$query" else ""
        return when {
            base.endsWith("-unmuted.ts", ignoreCase = true) ->
                base.dropLast("-unmuted.ts".length) + "-muted.ts" + suffix
            base.contains("-unmuted.", ignoreCase = true) ->
                base.replace(Regex("-unmuted\\.", RegexOption.IGNORE_CASE), "-muted.") + suffix
            else -> null
        }
    }

    /**
     * Computes accurate total part count for a VOD using the latest recalibrated
     * total byte estimate (for SIZE mode) or total playlist duration (for TIME mode).
     */
    fun computeEstimatedParts(
        cutMode: CutMode,
        totalDurationSeconds: Double,
        totalEstimatedBytes: Long,
        maxPartBytes: Long,
        splitSeconds: Double,
        minPartNumber: Int = 1
    ): Int {
        val raw = when {
            cutMode == CutMode.TIME && splitSeconds > 0.0 && totalDurationSeconds > 0.0 ->
                kotlin.math.ceil(totalDurationSeconds / splitSeconds).toInt()
            cutMode == CutMode.SIZE && maxPartBytes > 0L && totalEstimatedBytes > 0L ->
                kotlin.math.ceil(totalEstimatedBytes.toDouble() / maxPartBytes.toDouble()).toInt()
            else -> 1
        }
        return raw.coerceAtLeast(minPartNumber.coerceAtLeast(1))
    }

    /**
     * Builds a short, user-facing diagnostic summary showing segment progress,
     * playlist duration, and any skipped muted/missing segments.
     */
    fun formatSegmentSummary(
        doneSegments: Int,
        totalSegments: Int,
        playlistSeconds: Double,
        skippedSegments: Int = 0
    ): String {
        return buildString {
            if (totalSegments > 0) {
                append("$doneSegments/$totalSegments segs")
            } else if (doneSegments > 0) {
                append("$doneSegments segs")
            }
            if (playlistSeconds > 0.0) {
                if (isNotEmpty()) append(" • ")
                append(Formatters.formatDuration(playlistSeconds.toLong()))
            }
            if (skippedSegments > 0) {
                if (isNotEmpty()) append(" • ")
                append("$skippedSegments muted/skipped")
            }
        }
    }
}

/**
 * Sliding-window throughput meter that reports live download speed over the
 * recent [windowMs] milliseconds rather than a stale cumulative session average.
 * Supports high-frequency streaming byte updates (every ~250-300 ms) so speed
 * and ETA stay accurate and responsive right from the first chunk.
 */
class DownloadSpeedMeter(private val windowMs: Long = 2_500L) {
    private data class Sample(val timeMs: Long, val bytes: Long)

    private val samples = ArrayDeque<Sample>()
    private var smoothedBps: Double = 0.0
    private var lastSampleMs: Long = 0L

    fun record(nowMs: Long, bytesDelta: Long): Long {
        if (bytesDelta > 0L) {
            samples.addLast(Sample(nowMs, bytesDelta))
            lastSampleMs = nowMs
        }
        val cutoff = nowMs - windowMs
        while (samples.isNotEmpty() && samples.first().timeMs < cutoff) {
            samples.removeFirst()
        }
        if (samples.isEmpty()) {
            // If stalled longer than the window, smoothly decay instead of freezing forever
            if (lastSampleMs > 0L && nowMs - lastSampleMs > windowMs) {
                smoothedBps *= 0.5
                if (smoothedBps < 1_024.0) smoothedBps = 0.0
            }
            return smoothedBps.toLong()
        }

        val totalBytes = samples.sumOf { it.bytes }
        val spanMs = (nowMs - samples.first().timeMs).coerceAtLeast(250L)
        val instantBps = (totalBytes.toDouble() * 1000.0) / spanMs.toDouble()
        smoothedBps = if (smoothedBps <= 0.0) {
            instantBps
        } else {
            // Fast upward/downward response (0.65 new / 0.35 old)
            (smoothedBps * 0.35) + (instantBps * 0.65)
        }
        return smoothedBps.toLong()
    }

    fun currentBps(): Long = smoothedBps.toLong()

    fun reset() {
        samples.clear()
        smoothedBps = 0.0
        lastSampleMs = 0L
    }
}
