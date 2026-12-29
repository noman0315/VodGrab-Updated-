package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.data.CutMode
import com.example.data.DownloadStatus
import com.example.data.VideoQuality
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlin.math.abs

data class DownloadProgressUpdate(
    val status: DownloadStatus,
    val progress: Float,
    val partsCompleted: Int,
    val partsTotal: Int,
    val savedBytes: Long,
    val tempReclaimedBytes: Long,
    val lastPartPath: String?,
    val estimatedTotalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val resolvedQualityLabel: String? = null,
    val message: String? = null
)

data class SavedPartInfo(
    val fileName: String,
    val locationPath: String,
    val contentUri: String,
    val sizeBytes: Long,
    val formatLabel: String,
    val partNumber: Int
)

private data class HlsSegment(
    val url: String,
    val durationSeconds: Double,
    val byteRangeHeader: String? = null
)

private data class HlsVariant(val url: String, val height: Int, val bandwidthBps: Long)

private data class ResolvedHlsVariant(val url: String, val label: String)

private data class HlsPlaylistState(
    val segments: List<HlsSegment>,
    val hasEndList: Boolean,
    val targetDurationSec: Double,
    val initMapUrl: String? = null,
    val rawBody: String = "",
    val twitchTotalSeconds: Double = 0.0
)

class ChunkedDownloadEngine(private val context: Context) {
    private val dispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 16
    }

    private val client = OkHttpClient.Builder()
        .dispatcher(dispatcher)
        .connectionPool(ConnectionPool(16, 3, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val checkpoints = DownloadCheckpointStore(context)
    private val ioBufferSize = 128 * 1024
    private val tempDir: File
        get() = checkpoints.baseTempDir

    fun getTempCacheSizeBytes(): Long = checkpoints.totalCacheSizeBytes()

    fun purgeTempCache(): Long = checkpoints.purgeAll()

    fun clearJobCheckpoint(jobId: Long): Long = checkpoints.clearJob(jobId)

    /**
     * Immediately aborts all queued & running HTTP sockets belonging to [jobId]
     * so pausing/cancelling releases bandwidth to remaining active jobs instantly.
     */
    fun cancelJobCalls(jobId: Long) {
        val tag = jobTag(jobId)
        dispatcher.queuedCalls().forEach { call ->
            if (call.request().tag(String::class.java) == tag) call.cancel()
        }
        dispatcher.runningCalls().forEach { call ->
            if (call.request().tag(String::class.java) == tag) call.cancel()
        }
    }

    private fun jobTag(jobId: Long): String = "job_$jobId"

    suspend fun downloadWithSplitting(
        jobId: Long,
        downloadUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        sizeStartText: String = "",
        sizeEndText: String = "",
        segmentDurationSeconds: Int,
        durationSeconds: Long,
        instantTempCleanup: Boolean,
        preferredQuality: VideoQuality = VideoQuality.AUTO,
        targetBitrateMbps: Float = 0f,
        exactVariantUrl: String? = null,
        exactQualityLabel: String? = null,
        strictTargetBitrate: Boolean = false,
        initialEstimatedTotalBytes: Long = 0L,
        resumeExisting: Boolean = false,
        activeJobCountProvider: () -> Int = { 1 },
        isPaused: () -> Boolean,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): Result<DownloadProgressUpdate> = withContext(Dispatchers.IO) {
        runCatching {
            val cleanUrl = downloadUrl.trim()
                .replace("\\/", "/")
                .replace("\\u0026", "&")
                .replace("&amp;", "&")
            val existingCp = if (resumeExisting) checkpoints.load(jobId) else null
            val lowerUrl = cleanUrl.lowercase(Locale.US)
            val isHls = existingCp?.isHls ?: (
                lowerUrl.contains(".m3u8") ||
                    lowerUrl.contains("format=m3u8") ||
                    lowerUrl.contains("live-video.net/api/video/v1") ||
                    lowerUrl.contains("usher.ttvnw.net") ||
                    lowerUrl.contains("stream.kick.com") ||
                    lowerUrl.contains("video.kick.com") ||
                    lowerUrl.contains("kickcdn.com")
                )
            if (isHls) {
                downloadHlsWithSplitting(
                    jobId = jobId,
                    playlistUrl = exactVariantUrl?.takeIf { it.isNotBlank() } ?: cleanUrl,
                    title = title,
                    cutMode = cutMode,
                    maxPartSizeMb = maxPartSizeMb,
                    timeStartText = timeStartText,
                    timeEndText = timeEndText,
                    sizeStartText = sizeStartText,
                    sizeEndText = sizeEndText,
                    segmentDurationSeconds = segmentDurationSeconds,
                    expectedDurationSeconds = durationSeconds,
                    instantTempCleanup = instantTempCleanup,
                    preferredQuality = preferredQuality,
                    targetBitrateMbps = if (!exactVariantUrl.isNullOrBlank()) 0f else targetBitrateMbps,
                    forcedQualityLabel = exactQualityLabel,
                    strictTargetBitrate = strictTargetBitrate && exactVariantUrl.isNullOrBlank(),
                    initialEstimatedTotalBytes = initialEstimatedTotalBytes,
                    existingCheckpoint = existingCp,
                    activeJobCountProvider = activeJobCountProvider,
                    isPaused = isPaused,
                    onPartSaved = onPartSaved,
                    onProgress = onProgress
                )
            } else {
                downloadDirectWithSplitting(
                    jobId = jobId,
                    downloadUrl = cleanUrl,
                    title = title,
                    cutMode = cutMode,
                    maxPartSizeMb = maxPartSizeMb,
                    timeStartText = timeStartText,
                    timeEndText = timeEndText,
                    sizeStartText = sizeStartText,
                    sizeEndText = sizeEndText,
                    segmentDurationSeconds = segmentDurationSeconds,
                    durationSeconds = durationSeconds,
                    instantTempCleanup = instantTempCleanup,
                    existingCheckpoint = existingCp,
                    isPaused = isPaused,
                    onPartSaved = onPartSaved,
                    onProgress = onProgress
                )
            }
        }
    }

    private suspend fun awaitWhilePaused(
        isPaused: () -> Boolean,
        currentProgress: Float,
        partsCompleted: Int,
        partsTotal: Int,
        savedBytes: Long,
        tempReclaimedBytes: Long,
        lastPartPath: String?,
        qualityLabel: String?,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ) {
        if (!isPaused()) return
        onProgress(
            DownloadProgressUpdate(
                status = DownloadStatus.PAUSED,
                progress = currentProgress,
                partsCompleted = partsCompleted,
                partsTotal = partsTotal,
                savedBytes = savedBytes,
                tempReclaimedBytes = tempReclaimedBytes,
                lastPartPath = lastPartPath,
                resolvedQualityLabel = qualityLabel
            )
        )
        while (isPaused()) {
            coroutineContext.ensureActive()
            delay(180L)
        }
    }

    private suspend fun downloadHlsWithSplitting(
        jobId: Long,
        playlistUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        sizeStartText: String,
        sizeEndText: String,
        segmentDurationSeconds: Int,
        expectedDurationSeconds: Long,
        instantTempCleanup: Boolean,
        preferredQuality: VideoQuality,
        targetBitrateMbps: Float,
        forcedQualityLabel: String?,
        strictTargetBitrate: Boolean,
        initialEstimatedTotalBytes: Long,
        existingCheckpoint: DownloadCheckpoint?,
        activeJobCountProvider: () -> Int,
        isPaused: () -> Boolean,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): DownloadProgressUpdate {
        val safeName = Formatters.sanitizeFileName(title)

        // Instant Resume: reuse local cached VOD playlist (<5 ms, zero network wait!)
        // ONLY if its duration matches expectedDurationSeconds (prevents stale 2.5h cache on a 9h VOD!).
        var usedCachedPlaylist = false
        val cachedPlaylistState: HlsPlaylistState? = if (
            existingCheckpoint != null &&
            existingCheckpoint.playlistHasEndList &&
            existingCheckpoint.mediaPlaylistUrl.isNotBlank()
        ) {
            checkpoints.loadPlaylistCache(jobId)?.let { cachedBody ->
                val parsed = parseHlsPlaylistState(existingCheckpoint.mediaPlaylistUrl, cachedBody)
                val cachedDur = parsed.segments.sumOf { it.durationSeconds }
                val targetDur = maxOf(expectedDurationSeconds, parsed.twitchTotalSeconds.toLong())
                val isShort = DownloadRules.isPlaylistShortForDuration(cachedDur, targetDur)
                if (parsed.segments.isNotEmpty() && !isShort) {
                    usedCachedPlaylist = true
                    parsed
                } else {
                    if (isShort) runCatching { checkpoints.playlistCacheFile(jobId).delete() }
                    null
                }
            }
        } else null

        var mediaPlaylistUrl: String
        var qualityLabel: String?
        var initialPlaylist: HlsPlaylistState

        if (cachedPlaylistState != null && existingCheckpoint != null) {
            mediaPlaylistUrl = existingCheckpoint.mediaPlaylistUrl
            qualityLabel = forcedQualityLabel?.takeIf { it.isNotBlank() }
                ?: existingCheckpoint.resolvedQualityLabel.ifBlank { null }
            initialPlaylist = cachedPlaylistState
        } else if (existingCheckpoint != null && existingCheckpoint.mediaPlaylistUrl.isNotBlank()) {
            val savedLabel = existingCheckpoint.resolvedQualityLabel
            val probeState = runCatching { fetchHlsPlaylistState(existingCheckpoint.mediaPlaylistUrl) }.getOrNull()
            val probeDur = probeState?.segments?.sumOf { it.durationSeconds } ?: 0.0
            val probeTarget = maxOf(expectedDurationSeconds, probeState?.twitchTotalSeconds?.toLong() ?: 0L)
            val probeIsShort = probeState != null &&
                probeState.hasEndList &&
                DownloadRules.isPlaylistShortForDuration(probeDur, probeTarget)
            if (probeState != null && probeState.segments.isNotEmpty() && !probeIsShort) {
                // Reuse probeState directly — eliminates the old redundant double network fetch!
                mediaPlaylistUrl = existingCheckpoint.mediaPlaylistUrl
                qualityLabel = forcedQualityLabel?.takeIf { it.isNotBlank() } ?: savedLabel.ifBlank { null }
                initialPlaylist = probeState
            } else {
                val resolved = resolveBestMediaPlaylist(playlistUrl, preferredQuality, targetBitrateMbps, strictTargetBitrate)
                mediaPlaylistUrl = resolved.url
                qualityLabel = forcedQualityLabel?.takeIf { it.isNotBlank() } ?: resolved.label.ifBlank { null }
                initialPlaylist = fetchHlsPlaylistState(mediaPlaylistUrl)
            }
        } else {
            val resolved = resolveBestMediaPlaylist(playlistUrl, preferredQuality, targetBitrateMbps, strictTargetBitrate)
            mediaPlaylistUrl = resolved.url
            qualityLabel = forcedQualityLabel?.takeIf { it.isNotBlank() } ?: resolved.label.ifBlank { null }
            initialPlaylist = fetchHlsPlaylistState(mediaPlaylistUrl)
        }

        // Guard: if a freshly fetched VOD playlist is shorter than expected duration (e.g., 2.5h vs 9h),
        // retry fresh once against the master URL in case a CDN edge returned a truncated/stale manifest.
        run {
            val fetchedDur = initialPlaylist.segments.sumOf { it.durationSeconds }
            val targetDur = maxOf(expectedDurationSeconds, initialPlaylist.twitchTotalSeconds.toLong())
            if (initialPlaylist.segments.isEmpty() ||
                DownloadRules.isPlaylistShortForDuration(fetchedDur, targetDur)
            ) {
                delay(1_200L)
                val retryVariant = runCatching {
                    resolveBestMediaPlaylist(playlistUrl, preferredQuality, targetBitrateMbps, strictTargetBitrate)
                }.getOrNull()
                if (retryVariant != null) {
                    val retriedState = runCatching { fetchHlsPlaylistState(retryVariant.url) }.getOrNull()
                    if (retriedState != null && retriedState.segments.size >= initialPlaylist.segments.size) {
                        mediaPlaylistUrl = retryVariant.url
                        if (qualityLabel.isNullOrBlank() && retryVariant.label.isNotBlank()) {
                            qualityLabel = retryVariant.label
                        }
                        initialPlaylist = retriedState
                    }
                }
            }
        }
        require(initialPlaylist.segments.isNotEmpty()) {
            "No playable HLS video segments found. Stream may be offline, subscriber-only, or still starting."
        }

        // Persist finalized VOD playlist text locally so future resumes are instant.
        if (initialPlaylist.hasEndList && !usedCachedPlaylist && initialPlaylist.rawBody.isNotBlank()) {
            checkpoints.savePlaylistCache(jobId, initialPlaylist.rawBody)
        }

        val cachedInitMapBytes: ByteArray? = checkpoints.loadInitMap(jobId) ?: initialPlaylist.initMapUrl?.let { mapUrl ->
            runCatching { downloadBytesWithRetry(mapUrl, isHls = true, maxAttempts = 4) }.getOrNull()?.also {
                checkpoints.saveInitMap(jobId, it)
            }
        }
        val activeExt = if (cachedInitMapBytes != null) "mp4" else "ts"

        val isLiveStream = !initialPlaylist.hasEndList
        val maxPartBytes = maxPartSizeMb.coerceAtLeast(1) * 1024L * 1024L
        val splitSeconds = segmentDurationSeconds.coerceAtLeast(0).toDouble()

        val rangePair = DownloadRules.parseRangeSeconds(
            cutMode = cutMode,
            timeStartText = timeStartText,
            timeEndText = timeEndText,
            sizeStartText = sizeStartText,
            sizeEndText = sizeEndText
        )
        val initialTargetSegments = if (!isLiveStream && rangePair != null) {
            val startSec = (rangePair.first ?: 0L).toDouble()
            val endSec = rangePair.second?.toDouble() ?: Double.MAX_VALUE
            var elapsed = 0.0
            val filtered = mutableListOf<HlsSegment>()
            for (seg in initialPlaylist.segments) {
                val segEnd = elapsed + seg.durationSeconds
                if (segEnd >= startSec && elapsed <= endSec) {
                    filtered.add(seg)
                }
                elapsed = segEnd
            }
            filtered.ifEmpty { initialPlaylist.segments }
        } else {
            initialPlaylist.segments
        }

        val seenSegmentUrls = if (existingCheckpoint != null) {
            checkpoints.loadSeenSegments(jobId)
        } else {
            LinkedHashSet<String>()
        }

        var totalSaved = existingCheckpoint?.totalSaved ?: 0L
        var totalReclaimed = existingCheckpoint?.totalReclaimed ?: 0L
        var lastUriString: String? = existingCheckpoint?.lastUriString
        var partNumber = existingCheckpoint?.partNumber?.coerceAtLeast(1) ?: 1
        var currentPartDuration = existingCheckpoint?.currentPartDuration ?: 0.0
        var downloadedSegmentCount = existingCheckpoint?.downloadedSegmentCount ?: 0
        var lastSegmentKey = existingCheckpoint?.lastSegmentKey.orEmpty()

        var currentTempTs = checkpoints.activePartFile(jobId, partNumber, activeExt)
        val resumingActiveFile = existingCheckpoint != null && currentTempTs.exists() && currentTempTs.length() > 0L
        var currentOut = BufferedOutputStream(FileOutputStream(currentTempTs, resumingActiveFile), 256 * 1024)
        var currentPartBytes = if (resumingActiveFile) {
            currentTempTs.length()
        } else {
            if (cachedInitMapBytes != null) {
                currentOut.write(cachedInitMapBytes)
                currentOut.flush()
            }
            cachedInitMapBytes?.size?.toLong() ?: 0L
        }

        // Track pure raw downloaded bytes separately from remuxed MP4 sizes so
        // TS->MP4 container shrinkage (~5-8%) never wobbles estimates or ETA.
        var rawDownloadedBytes = if ((existingCheckpoint?.rawDownloadedBytes ?: 0L) > 0L) {
            existingCheckpoint!!.rawDownloadedBytes
        } else {
            (totalSaved + currentPartBytes).coerceAtLeast(0L)
        }

        // Fast-skip all already-completed segments in O(n) via lastSegmentKey cursor + seen set
        // (preserving byte-range & offset params so distinct segments never collide!).
        val pendingSegments = ArrayDeque<HlsSegment>(
            DownloadRules.slicePendingSegmentsFast(
                segments = initialTargetSegments,
                lastSegmentKey = lastSegmentKey,
                seenKeys = seenSegmentUrls,
                keyOf = { DownloadRules.canonicalSegmentKey(it.url, it.byteRangeHeader) }
            )
        )

        val rawPlaylistDurationSec = initialPlaylist.segments.sumOf { it.durationSeconds }
        val fullTargetDurationSec = maxOf(expectedDurationSeconds, initialPlaylist.twitchTotalSeconds.toLong())
        val playlistStillShort = DownloadRules.isPlaylistShortForDuration(rawPlaylistDurationSec, fullTargetDurationSec)

        val totalPlaylistSeconds = initialTargetSegments.sumOf { it.durationSeconds }
            .let { segDur ->
                if (rangePair != null) segDur
                else segDur.coerceAtLeast(initialPlaylist.twitchTotalSeconds).coerceAtLeast(expectedDurationSeconds.toDouble())
            }
        val defaultBitrateBytesPerSec = 850_000L
        val fullVodBaselineBytes = if (!isLiveStream && totalPlaylistSeconds > 0.0) {
            (totalPlaylistSeconds * defaultBitrateBytesPerSec).toLong()
        } else 0L
        var estimatedPartBytes: Long = when (cutMode) {
            CutMode.SIZE -> maxPartBytes
            CutMode.TIME -> if (splitSeconds > 0.0) (splitSeconds * defaultBitrateBytesPerSec).toLong() else 50L * 1024L * 1024L
            CutMode.NONE -> if (fullVodBaselineBytes > 0L) fullVodBaselineBytes else 100L * 1024L * 1024L
        }

        // Lock the real VOD segment count & baseline estimated total bytes (never stuck at 6 GB for a 9h 30 GB VOD!)
        val lockedVodSegmentTotal = if (!isLiveStream) {
            val cpTotal = existingCheckpoint?.initialSegmentTotal ?: 0
            when {
                initialTargetSegments.isNotEmpty() -> initialTargetSegments.size
                cpTotal > 0 -> cpTotal
                else -> (downloadedSegmentCount + pendingSegments.size).coerceAtLeast(1)
            }
        } else 0
        if (!isLiveStream && lockedVodSegmentTotal > 0) {
            val inferredDone = (lockedVodSegmentTotal - pendingSegments.size).coerceIn(0, lockedVodSegmentTotal)
            if (inferredDone > downloadedSegmentCount) {
                downloadedSegmentCount = inferredDone
            }
            if (downloadedSegmentCount > lockedVodSegmentTotal) {
                downloadedSegmentCount = lockedVodSegmentTotal
            }
        }
        val cpTotalLen = existingCheckpoint?.totalLength ?: 0L
        var lockedEstimatedTotalBytes = when {
            cpTotalLen > 0L && (rangePair != null || fullVodBaselineBytes <= 0L || cpTotalLen >= (fullVodBaselineBytes * 0.6).toLong()) ->
                cpTotalLen
            initialEstimatedTotalBytes > 0L && (rangePair != null || fullVodBaselineBytes <= 0L || initialEstimatedTotalBytes >= (fullVodBaselineBytes * 0.6).toLong()) ->
                initialEstimatedTotalBytes
            fullVodBaselineBytes > 0L -> fullVodBaselineBytes
            cpTotalLen > 0L -> cpTotalLen
            else -> initialEstimatedTotalBytes
        }
        var estimatedTotalParts = if (!isLiveStream) {
            DownloadRules.computeEstimatedParts(
                cutMode = cutMode,
                totalDurationSeconds = totalPlaylistSeconds,
                totalEstimatedBytes = lockedEstimatedTotalBytes,
                maxPartBytes = maxPartBytes,
                splitSeconds = splitSeconds,
                minPartNumber = partNumber
            )
        } else {
            partNumber.coerceAtLeast(1)
        }

        val speedMeter = DownloadSpeedMeter(windowMs = 2_500L)
        var lastReportMs = 0L
        // If a playlist is still shorter than expectedDurationSeconds and not explicitly range-trimmed,
        // keep polling rather than falsely marking a 9h stream complete at 2.5h.
        var streamEnded = initialPlaylist.hasEndList && (rangePair != null || !playlistStillShort)
        var emptyPollRetries = 0
        var errorPollRetries = 0
        var skippedSegmentsCount = 0
        var completedCleanly = false
        val batchNewKeys = mutableListOf<String>()

        fun persistCheckpoint() {
            checkpoints.save(
                DownloadCheckpoint(
                    jobId = jobId,
                    isHls = true,
                    mediaPlaylistUrl = mediaPlaylistUrl,
                    resolvedQualityLabel = qualityLabel.orEmpty(),
                    partNumber = partNumber,
                    totalSaved = totalSaved,
                    totalReclaimed = totalReclaimed,
                    lastUriString = lastUriString,
                    currentPartBytes = currentPartBytes,
                    currentPartDuration = currentPartDuration,
                    downloadedSegmentCount = downloadedSegmentCount,
                    hasInitMap = cachedInitMapBytes != null,
                    totalLength = lockedEstimatedTotalBytes,
                    initialSegmentTotal = lockedVodSegmentTotal,
                    rawDownloadedBytes = rawDownloadedBytes,
                    lastSegmentKey = lastSegmentKey,
                    playlistHasEndList = initialPlaylist.hasEndList
                )
            )
        }

        // Persist initial/resumed checkpoint right away so UI + future reloads stay consistent
        persistCheckpoint()

        val initialKnownTotal = lockedVodSegmentTotal
        if (existingCheckpoint != null && (downloadedSegmentCount > 0 || rawDownloadedBytes > 0L)) {
            val instantProgress = if (!isLiveStream && initialKnownTotal > 0) {
                (downloadedSegmentCount.toFloat() / initialKnownTotal).coerceIn(0.01f, 0.99f)
            } else if (lockedEstimatedTotalBytes > 0L) {
                (rawDownloadedBytes.toFloat() / lockedEstimatedTotalBytes).coerceIn(0.01f, 0.99f)
            } else {
                0.05f
            }
            onProgress(
                DownloadProgressUpdate(
                    status = DownloadStatus.DOWNLOADING,
                    progress = instantProgress,
                    partsCompleted = partNumber - 1,
                    partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                    savedBytes = totalSaved + currentPartBytes,
                    estimatedTotalBytes = lockedEstimatedTotalBytes,
                    tempReclaimedBytes = totalReclaimed,
                    lastPartPath = lastUriString,
                    resolvedQualityLabel = qualityLabel,
                    message = if (initialKnownTotal > 0) {
                        "Resuming Part $partNumber (Seg ${downloadedSegmentCount + 1}/$initialKnownTotal)"
                    } else {
                        "Resuming Part $partNumber"
                    }
                )
            )
        }

        try {
            while (true) {
                coroutineContext.ensureActive()

                if (pendingSegments.isEmpty()) {
                    if (streamEnded) break
                    awaitWhilePaused(
                        isPaused = isPaused,
                        currentProgress = if (estimatedPartBytes > 0L) (currentPartBytes.toFloat() / estimatedPartBytes).coerceIn(0.05f, 0.95f) else 0.5f,
                        partsCompleted = partNumber - 1,
                        partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                        savedBytes = totalSaved + currentPartBytes,
                        tempReclaimedBytes = totalReclaimed,
                        lastPartPath = lastUriString,
                        qualityLabel = qualityLabel,
                        onProgress = onProgress
                    )
                    delay(1_500L)
                    val refreshed = runCatching { fetchHlsPlaylistState(mediaPlaylistUrl) }.getOrNull()
                    if (refreshed != null) {
                        errorPollRetries = 0
                        streamEnded = refreshed.hasEndList
                        var added = 0
                        for (seg in refreshed.segments) {
                            val key = DownloadRules.canonicalSegmentKey(seg.url, seg.byteRangeHeader)
                            if (!seenSegmentUrls.contains(key) &&
                                pendingSegments.none { DownloadRules.canonicalSegmentKey(it.url, it.byteRangeHeader) == key }
                            ) {
                                pendingSegments.addLast(seg)
                                added++
                            }
                        }
                        if (added > 0) {
                            emptyPollRetries = 0
                        } else {
                            emptyPollRetries++
                            // Only treat an un-terminated playlist as ended after ~4 minutes with zero new segments
                            if (emptyPollRetries > 160) streamEnded = true
                        }
                    } else {
                        errorPollRetries++
                        // Never falsely mark an unfinished 9h stream COMPLETED on temporary network errors!
                        if (errorPollRetries > 60) {
                            error("Connection interrupted while refreshing stream playlist — checkpoint saved. Tap Resume to continue.")
                        }
                    }
                    continue
                }

                // Dynamically scale concurrency: 5 parallel segments when alone, 3 when sharing bandwidth.
                val batchSize = if (isLiveStream) 1 else if (activeJobCountProvider() <= 1) 5 else 3
                val batch = mutableListOf<HlsSegment>()
                repeat(batchSize) {
                    if (pendingSegments.isNotEmpty()) batch.add(pendingSegments.removeFirst())
                }

                awaitWhilePaused(
                    isPaused = isPaused,
                    currentProgress = if (!isLiveStream && initialKnownTotal > 0) {
                        (downloadedSegmentCount.toFloat() / initialKnownTotal).coerceIn(0f, 0.98f)
                    } else 0.5f,
                    partsCompleted = partNumber - 1,
                    partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                    savedBytes = totalSaved + currentPartBytes,
                    tempReclaimedBytes = totalReclaimed,
                    lastPartPath = lastUriString,
                    qualityLabel = qualityLabel,
                    onProgress = onProgress
                )

                val tag = jobTag(jobId)
                val liveBatchBytes = AtomicLong(0L)
                val lastObservedLiveRef = AtomicLong(0L)
                val knownTotalForBatch = if (!isLiveStream) {
                    lockedVodSegmentTotal.coerceAtLeast(downloadedSegmentCount + batch.size + pendingSegments.size)
                } else 0
                val avgSegBytesForTicker = if (downloadedSegmentCount > 0 && rawDownloadedBytes > 0L) {
                    (rawDownloadedBytes / downloadedSegmentCount).coerceAtLeast(64 * 1024L)
                } else if (lockedEstimatedTotalBytes > 0L && knownTotalForBatch > 0) {
                    (lockedEstimatedTotalBytes / knownTotalForBatch).coerceAtLeast(64 * 1024L)
                } else {
                    2L * 1024L * 1024L
                }

                val batchTempFiles = ArrayList<File>(batch.size)
                val fetchedBatch: List<Pair<HlsSegment, File?>> = try {
                    coroutineScope {
                        // Real-time ~280ms telemetry ticker so speed/ETA/bytes NEVER freeze during big .ts chunks!
                        val tickerJob = launch {
                            while (isActive) {
                                delay(280L)
                                if (isPaused()) continue
                                val now = System.currentTimeMillis()
                                val currentLive = liveBatchBytes.get()
                                val prevObserved = lastObservedLiveRef.getAndSet(currentLive)
                                val delta = (currentLive - prevObserved).coerceAtLeast(0L)
                                val liveSpeed = speedMeter.record(now, delta)
                                if (currentLive <= 0L && liveSpeed <= 0L) continue

                                val liveRawTotal = rawDownloadedBytes + currentLive
                                val liveSavedTotal = totalSaved + currentPartBytes + currentLive
                                val liveEstimate = if (!isLiveStream && knownTotalForBatch > 0) {
                                    lockedEstimatedTotalBytes.coerceAtLeast(liveRawTotal)
                                } else {
                                    (totalSaved + estimatedPartBytes).coerceAtLeast(liveSavedTotal)
                                }
                                val liveEta = DownloadRules.computeEtaSeconds(
                                    estimatedTotalBytes = liveEstimate,
                                    downloadedBytes = liveRawTotal,
                                    speedBytesPerSec = liveSpeed
                                )
                                val partialSegs = (currentLive.toFloat() / avgSegBytesForTicker.toFloat())
                                    .coerceIn(0f, batch.size.toFloat())
                                val liveProgress = if (isLiveStream) {
                                    when (cutMode) {
                                        CutMode.SIZE -> ((currentPartBytes + currentLive).toFloat() / maxPartBytes).coerceIn(0f, 0.98f)
                                        CutMode.TIME -> if (splitSeconds > 0.0) (currentPartDuration.toFloat() / splitSeconds.toFloat()).coerceIn(0f, 0.98f) else 0.5f
                                        CutMode.NONE -> 0.5f
                                    }
                                } else {
                                    ((downloadedSegmentCount.toFloat() + partialSegs) / knownTotalForBatch.coerceAtLeast(1))
                                        .coerceIn(0f, 0.98f)
                                }
                                lastReportMs = now
                                onProgress(
                                    DownloadProgressUpdate(
                                        status = DownloadStatus.DOWNLOADING,
                                        progress = liveProgress,
                                        partsCompleted = partNumber - 1,
                                        partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                                        savedBytes = liveSavedTotal,
                                        tempReclaimedBytes = totalReclaimed,
                                        lastPartPath = lastUriString,
                                        estimatedTotalBytes = liveEstimate,
                                        speedBytesPerSec = liveSpeed,
                                        etaSeconds = liveEta,
                                        resolvedQualityLabel = qualityLabel
                                    )
                                )
                            }
                        }
                        try {
                            batch.mapIndexed { segIdx, seg ->
                                val segTmp = File(checkpoints.jobDir(jobId), "seg_b_${segIdx}.tmp")
                                batchTempFiles.add(segTmp)
                                async(Dispatchers.IO) {
                                    try {
                                        downloadSegmentToFileWithFallback(
                                            url = seg.url,
                                            destFile = segTmp,
                                            isHls = true,
                                            maxAttempts = 5,
                                            requestTag = tag,
                                            byteRangeHeader = seg.byteRangeHeader,
                                            onBytesRead = { chunkDelta -> liveBatchBytes.addAndGet(chunkDelta) }
                                        )
                                        seg to segTmp
                                    } catch (e: NonRetryableHttpException) {
                                        segTmp.delete()
                                        // Allow skipping isolated DMCA-muted/missing chunks on long VODs,
                                        // while aborting if 3+ consecutive chunks fail (expired signed token).
                                        val isFirstSegment = downloadedSegmentCount == 0 && segIdx == 0
                                        if (!isFirstSegment && (e.code == 404 || e.code == 410)) {
                                            seg to null
                                        } else {
                                            throw e
                                        }
                                    }
                                }
                            }.awaitAll()
                        } finally {
                            tickerJob.cancel()
                        }
                    }
                } catch (e: NonRetryableHttpException) {
                    batchTempFiles.forEach { runCatching { it.delete() } }
                    // Signed URLs inside cached playlist may have expired — clear cache so fresh retry refreshes it.
                    if (usedCachedPlaylist) {
                        runCatching { checkpoints.playlistCacheFile(jobId).delete() }
                    }
                    for (i in batch.indices.reversed()) {
                        pendingSegments.addFirst(batch[i])
                    }
                    throw e
                } catch (e: Throwable) {
                    batchTempFiles.forEach { runCatching { it.delete() } }
                    // Put unfetched batch back in order so resume stays exact
                    for (i in batch.indices.reversed()) {
                        pendingSegments.addFirst(batch[i])
                    }
                    throw e
                }
                // Flush any remaining bytes from fast batches (<280ms) into the speed meter.
                val finalLive = liveBatchBytes.get()
                val remainingDelta = (finalLive - lastObservedLiveRef.getAndSet(finalLive)).coerceAtLeast(0L)
                if (remainingDelta > 0L) {
                    speedMeter.record(System.currentTimeMillis(), remainingDelta)
                }

                // Append strictly in segment order from temp files (low RAM!) & commit canonical keys in one batch!
                val copyBuf = ByteArray(128 * 1024)
                for ((idx, pair) in fetchedBatch.withIndex()) {
                    coroutineContext.ensureActive()
                    val (segment, segFile) = pair
                    val segKey = DownloadRules.canonicalSegmentKey(segment.url, segment.byteRangeHeader)
                    if (seenSegmentUrls.contains(segKey)) {
                        segFile?.delete()
                        continue
                    }

                    if (segFile != null && segFile.exists()) {
                        var writtenFromSeg = 0L
                        FileInputStream(segFile).use { input ->
                            while (true) {
                                val read = input.read(copyBuf)
                                if (read == -1) break
                                currentOut.write(copyBuf, 0, read)
                                writtenFromSeg += read
                            }
                        }
                        segFile.delete()
                        currentPartBytes += writtenFromSeg
                        rawDownloadedBytes += writtenFromSeg
                    } else {
                        skippedSegmentsCount++
                    }

                    downloadedSegmentCount++
                    currentPartDuration += segment.durationSeconds
                    lastSegmentKey = segKey
                    seenSegmentUrls.add(segKey)
                    batchNewKeys.add(segKey)

                    val now = System.currentTimeMillis()
                    val speedBps = speedMeter.currentBps()

                    val knownTotal = if (!isLiveStream) {
                        lockedVodSegmentTotal.coerceAtLeast(downloadedSegmentCount + pendingSegments.size)
                    } else 0

                    val partFraction = if (isLiveStream) {
                        when (cutMode) {
                            CutMode.SIZE -> (currentPartBytes.toFloat() / maxPartBytes).coerceIn(0f, 0.98f)
                            CutMode.TIME -> if (splitSeconds > 0.0) (currentPartDuration.toFloat() / splitSeconds.toFloat()).coerceIn(0f, 0.98f) else 0.5f
                            CutMode.NONE -> 0.5f
                        }
                    } else {
                        (downloadedSegmentCount.toFloat() / knownTotal.coerceAtLeast(1)).coerceIn(0f, 0.98f)
                    }

                    val isLastInBatch = idx == fetchedBatch.lastIndex
                    if (isLastInBatch || pendingSegments.isEmpty()) {
                        currentOut.flush()
                        if (batchNewKeys.isNotEmpty()) {
                            checkpoints.appendSeenSegments(jobId, batchNewKeys)
                            batchNewKeys.clear()
                        }
                        persistCheckpoint()
                    }

                    if (now - lastReportMs >= 220L || pendingSegments.isEmpty() || isLastInBatch) {
                        lastReportMs = now
                        val downloadedSoFar = totalSaved + currentPartBytes
                        // Estimate uses consistent rawDownloadedBytes so TS->MP4 remux never wobbles total size!
                        lockedEstimatedTotalBytes = if (!isLiveStream && knownTotal > 0) {
                            val measuredAvg = rawDownloadedBytes.toDouble() / downloadedSegmentCount.coerceAtLeast(1).toDouble()
                            val measuredTotal = (measuredAvg * knownTotal.toDouble()).toLong()
                            if (downloadedSegmentCount in 10..40 &&
                                lockedEstimatedTotalBytes > 0L &&
                                (measuredTotal > lockedEstimatedTotalBytes * 1.4 || measuredTotal < lockedEstimatedTotalBytes * 0.6)
                            ) {
                                // Recalibrate if initial metadata guess was wildly off (e.g. 6 GB vs 30 GB on 9h VOD)
                                measuredTotal.coerceAtLeast(rawDownloadedBytes)
                            } else {
                                DownloadRules.computeStableEstimatedTotalBytes(
                                    downloadedBytes = rawDownloadedBytes,
                                    downloadedSegmentCount = downloadedSegmentCount,
                                    totalSegmentCount = knownTotal,
                                    previousLockedEstimate = lockedEstimatedTotalBytes
                                )
                            }
                        } else {
                            (totalSaved + estimatedPartBytes).coerceAtLeast(downloadedSoFar)
                        }
                        if (!isLiveStream) {
                            estimatedTotalParts = DownloadRules.computeEstimatedParts(
                                cutMode = cutMode,
                                totalDurationSeconds = totalPlaylistSeconds,
                                totalEstimatedBytes = lockedEstimatedTotalBytes,
                                maxPartBytes = maxPartBytes,
                                splitSeconds = splitSeconds,
                                minPartNumber = partNumber
                            )
                        }
                        val eta = DownloadRules.computeEtaSeconds(
                            estimatedTotalBytes = lockedEstimatedTotalBytes,
                            downloadedBytes = rawDownloadedBytes,
                            speedBytesPerSec = speedBps
                        )
                        onProgress(
                            DownloadProgressUpdate(
                                status = DownloadStatus.DOWNLOADING,
                                progress = partFraction,
                                partsCompleted = partNumber - 1,
                                partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                                savedBytes = downloadedSoFar,
                                tempReclaimedBytes = totalReclaimed,
                                lastPartPath = lastUriString,
                                estimatedTotalBytes = lockedEstimatedTotalBytes,
                                speedBytesPerSec = speedBps,
                                etaSeconds = eta,
                                resolvedQualityLabel = qualityLabel,
                                message = DownloadRules.formatSegmentSummary(
                                    doneSegments = downloadedSegmentCount,
                                    totalSegments = knownTotal,
                                    playlistSeconds = totalPlaylistSeconds,
                                    skippedSegments = skippedSegmentsCount
                                )
                            )
                        )
                    }

                    if (currentPartDuration > 1.0 && currentPartBytes > 0L && cutMode == CutMode.TIME && splitSeconds > 0.0) {
                        val measuredBps = currentPartBytes / currentPartDuration
                        estimatedPartBytes = (measuredBps * splitSeconds).toLong().coerceAtLeast(currentPartBytes)
                    }

                    val hasMoreComing = idx < fetchedBatch.lastIndex || pendingSegments.isNotEmpty() || !streamEnded
                    val shouldSplitBySize = cutMode == CutMode.SIZE && currentPartBytes >= maxPartBytes && hasMoreComing
                    val shouldSplitByTime = cutMode == CutMode.TIME && splitSeconds > 0.0 && currentPartDuration >= splitSeconds && hasMoreComing
                    if (shouldSplitBySize || shouldSplitByTime) {
                        currentOut.flush()
                        currentOut.close()
                        if (batchNewKeys.isNotEmpty()) {
                            checkpoints.appendSeenSegments(jobId, batchNewKeys)
                            batchNewKeys.clear()
                        }

                        val finalizeResult = convertAndSaveHlsPart(
                            tempTs = currentTempTs,
                            safeName = safeName,
                            partNumber = partNumber,
                            progressFraction = partFraction,
                            totalSavedSoFar = totalSaved,
                            totalReclaimedSoFar = totalReclaimed,
                            estimatedParts = estimatedTotalParts.coerceAtLeast(partNumber + 1),
                            instantTempCleanup = instantTempCleanup,
                            qualityLabel = qualityLabel,
                            onPartSaved = onPartSaved,
                            onProgress = onProgress
                        )
                        totalSaved = finalizeResult.first
                        totalReclaimed = finalizeResult.second
                        lastUriString = finalizeResult.third

                        partNumber++
                        estimatedTotalParts = estimatedTotalParts.coerceAtLeast(partNumber)
                        currentTempTs = checkpoints.activePartFile(jobId, partNumber, activeExt)
                        currentOut = BufferedOutputStream(FileOutputStream(currentTempTs, false), 256 * 1024)
                        if (cachedInitMapBytes != null) {
                            currentOut.write(cachedInitMapBytes)
                            currentOut.flush()
                        }
                        currentPartBytes = cachedInitMapBytes?.size?.toLong() ?: 0L
                        currentPartDuration = 0.0
                        persistCheckpoint()
                    }
                }
            }

            currentOut.flush()
            currentOut.close()
            if (currentPartBytes > 0L && currentTempTs.exists()) {
                val finalizeResult = convertAndSaveHlsPart(
                    tempTs = currentTempTs,
                    safeName = safeName,
                    partNumber = partNumber,
                    progressFraction = 0.99f,
                    totalSavedSoFar = totalSaved,
                    totalReclaimedSoFar = totalReclaimed,
                    estimatedParts = partNumber,
                    instantTempCleanup = instantTempCleanup,
                    qualityLabel = qualityLabel,
                    onPartSaved = onPartSaved,
                    onProgress = onProgress
                )
                totalSaved = finalizeResult.first
                totalReclaimed = finalizeResult.second
                lastUriString = finalizeResult.third
            }
            completedCleanly = true
        } finally {
            runCatching {
                currentOut.flush()
                currentOut.close()
            }
            if (batchNewKeys.isNotEmpty()) {
                checkpoints.appendSeenSegments(jobId, batchNewKeys)
                batchNewKeys.clear()
            }
            if (completedCleanly) {
                // Only wipe checkpoint & temp folder after the entire download finishes cleanly
                totalReclaimed += checkpoints.clearJob(jobId)
            } else {
                // Preserve exact progress & temp file so Reload resumes right where it stopped!
                persistCheckpoint()
            }
        }

        val doneSummary = DownloadRules.formatSegmentSummary(
            doneSegments = downloadedSegmentCount,
            totalSegments = lockedVodSegmentTotal,
            playlistSeconds = totalPlaylistSeconds,
            skippedSegments = skippedSegmentsCount
        )
        val finalState = DownloadProgressUpdate(
            status = DownloadStatus.COMPLETED,
            progress = 1f,
            partsCompleted = partNumber,
            partsTotal = partNumber,
            savedBytes = totalSaved,
            tempReclaimedBytes = totalReclaimed,
            lastPartPath = lastUriString,
            estimatedTotalBytes = totalSaved,
            speedBytesPerSec = 0L,
            etaSeconds = 0L,
            resolvedQualityLabel = qualityLabel,
            message = doneSummary.ifBlank { null }
        )
        onProgress(finalState)
        return finalState
    }

    private suspend fun downloadSegmentToFileWithFallback(
        url: String,
        destFile: File,
        isHls: Boolean,
        maxAttempts: Int = 5,
        requestTag: String? = null,
        byteRangeHeader: String? = null,
        onBytesRead: ((Long) -> Unit)? = null
    ) {
        var lastError: Throwable? = null
        var activeUrl = url
        var triedMutedFallback = false
        var sendOriginHeaders = true
        for (attempt in 1..maxAttempts) {
            coroutineContext.ensureActive()
            var reportedOnAttempt = 0L
            try {
                val baseReq = if (isHls) {
                    buildHlsRequest(activeUrl, noCache = false, includeOriginReferer = sendOriginHeaders)
                } else {
                    Request.Builder()
                        .url(activeUrl)
                        .header("User-Agent", KickWebResolver.CHROME_UA)
                        .build()
                }
                val reqBuilder = baseReq.newBuilder()
                if (!byteRangeHeader.isNullOrBlank()) {
                    reqBuilder.header("Range", byteRangeHeader)
                }
                if (!requestTag.isNullOrBlank()) {
                    reqBuilder.tag(String::class.java, requestTag)
                }
                val req = reqBuilder.build()
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 403 && isHls && sendOriginHeaders && attempt < maxAttempts) {
                        sendOriginHeaders = false
                        delay(250L)
                        return@use
                    }
                    if ((resp.code == 403 || resp.code == 404) && !triedMutedFallback) {
                        val mutedUrl = DownloadRules.twitchMutedFallbackUrl(activeUrl)
                        if (mutedUrl != null && mutedUrl != activeUrl) {
                            triedMutedFallback = true
                            activeUrl = mutedUrl
                            sendOriginHeaders = true
                            delay(150L)
                            return@use
                        }
                    }
                    if (resp.code == 401 || resp.code == 403 || resp.code == 404 || resp.code == 410) {
                        throw NonRetryableHttpException(resp.code, "HTTP ${resp.code} while downloading stream chunk.")
                    }
                    if (!resp.isSuccessful && resp.code != 206) {
                        error("HTTP ${resp.code} while downloading stream chunk.")
                    }
                    val body = resp.body ?: error("Empty response body.")
                    val buf = ByteArray(64 * 1024)
                    body.byteStream().use { input ->
                        BufferedOutputStream(FileOutputStream(destFile, false), 128 * 1024).use { output ->
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buf)
                                if (read == -1) break
                                output.write(buf, 0, read)
                                reportedOnAttempt += read
                                onBytesRead?.invoke(read.toLong())
                            }
                            output.flush()
                        }
                    }
                    return
                }
            } catch (e: NonRetryableHttpException) {
                if (reportedOnAttempt > 0L) onBytesRead?.invoke(-reportedOnAttempt)
                destFile.delete()
                throw e
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (reportedOnAttempt > 0L) onBytesRead?.invoke(-reportedOnAttempt)
                destFile.delete()
                throw e
            } catch (e: Throwable) {
                if (reportedOnAttempt > 0L) onBytesRead?.invoke(-reportedOnAttempt)
                destFile.delete()
                lastError = e
                if (attempt < maxAttempts) {
                    val backoffMs = (600L * (1L shl (attempt - 1))).coerceAtMost(6_000L)
                    delay(backoffMs)
                }
            }
        }
        throw (lastError ?: IllegalStateException("Network error while downloading segment."))
    }

    private suspend fun downloadBytesWithRetry(
        url: String,
        isHls: Boolean,
        maxAttempts: Int = 5,
        requestTag: String? = null,
        byteRangeHeader: String? = null,
        onBytesRead: ((Long) -> Unit)? = null
    ): ByteArray {
        val tmp = File(tempDir, "init_${System.nanoTime()}.tmp")
        return try {
            downloadSegmentToFileWithFallback(
                url = url,
                destFile = tmp,
                isHls = isHls,
                maxAttempts = maxAttempts,
                requestTag = requestTag,
                byteRangeHeader = byteRangeHeader,
                onBytesRead = onBytesRead
            )
            tmp.readBytes()
        } finally {
            tmp.delete()
        }
    }

    private suspend fun convertAndSaveHlsPart(
        tempTs: File,
        safeName: String,
        partNumber: Int,
        progressFraction: Float,
        totalSavedSoFar: Long,
        totalReclaimedSoFar: Long,
        estimatedParts: Int,
        instantTempCleanup: Boolean,
        qualityLabel: String?,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): Triple<Long, Long, String?> {
        var reclaimed = totalReclaimedSoFar
        val partLabel = "_part${partNumber.toString().padStart(2, '0')}"
        val tempMp4 = File(tempDir, "${safeName}${partLabel}_${System.currentTimeMillis()}.converted.mp4.tmp")

        onProgress(
            DownloadProgressUpdate(
                status = DownloadStatus.CONVERTING_MP4,
                progress = progressFraction,
                partsCompleted = partNumber - 1,
                partsTotal = estimatedParts,
                savedBytes = totalSavedSoFar + tempTs.length(),
                tempReclaimedBytes = reclaimed,
                lastPartPath = null,
                resolvedQualityLabel = qualityLabel
            )
        )

        val remuxedOk = remuxToMp4(inputFile = tempTs, outputMp4 = tempMp4) && tempMp4.exists() && tempMp4.length() > 0L
        val fileToSave = if (remuxedOk) tempMp4 else tempTs
        val ext = if (remuxedOk) "mp4" else "ts"
        val mimeType = if (remuxedOk) "video/mp4" else "video/mp2t"
        val displayName = "${safeName}${partLabel}.$ext"
        val finalSize = fileToSave.length()

        val savedUri = savePartToMediaStore(
            tempFile = fileToSave,
            displayName = displayName,
            mimeType = mimeType
        )
        val locationPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "Movies/ClipForge/$displayName"
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ClipForge/$displayName").absolutePath
        }

        onPartSaved(
            SavedPartInfo(
                fileName = displayName,
                locationPath = locationPath,
                contentUri = savedUri,
                sizeBytes = finalSize,
                formatLabel = ext.uppercase(Locale.US),
                partNumber = partNumber
            )
        )

        if (instantTempCleanup) {
            onProgress(
                DownloadProgressUpdate(
                    status = DownloadStatus.CLEANING_TEMP,
                    progress = progressFraction,
                    partsCompleted = partNumber,
                    partsTotal = estimatedParts,
                    savedBytes = totalSavedSoFar + finalSize,
                    tempReclaimedBytes = reclaimed,
                    lastPartPath = savedUri,
                    resolvedQualityLabel = qualityLabel
                )
            )
            if (tempTs.exists()) {
                val sz = tempTs.length()
                if (tempTs.delete()) reclaimed += sz
            }
            if (tempMp4.exists()) {
                val sz = tempMp4.length()
                if (tempMp4.delete()) reclaimed += sz
            }
        }

        return Triple(totalSavedSoFar + finalSize, reclaimed, savedUri)
    }

    private fun remuxToMp4(inputFile: File, outputMp4: File): Boolean {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        return try {
            extractor = MediaExtractor().apply { setDataSource(inputFile.absolutePath) }
            val trackCount = extractor.trackCount
            if (trackCount == 0) return false

            muxer = MediaMuxer(outputMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val trackIndexMap = mutableMapOf<Int, Int>()
            var maxBufferSize = 1024 * 1024

            for (i in 0 until trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                    try {
                        val dstIndex = muxer.addTrack(format)
                        extractor.selectTrack(i)
                        trackIndexMap[i] = dstIndex
                        if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            val size = format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                            if (size > maxBufferSize) maxBufferSize = size
                        }
                    } catch (_: Throwable) {
                    }
                }
            }

            if (trackIndexMap.isEmpty()) return false
            muxer.start()

            val buffer = ByteBuffer.allocate(maxBufferSize)
            val bufferInfo = MediaCodec.BufferInfo()
            var basePtsUs: Long? = null
            val lastPtsPerTrack = HashMap<Int, Long>()
            var samplesWritten = 0

            while (true) {
                bufferInfo.offset = 0
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val trackIndex = extractor.sampleTrackIndex
                val dstTrack = trackIndexMap[trackIndex]
                if (dstTrack != null && sampleSize > 0) {
                    val rawPts = extractor.sampleTime.coerceAtLeast(0L)
                    if (basePtsUs == null) basePtsUs = rawPts
                    val normalizedPts = (rawPts - basePtsUs).coerceAtLeast(0L)
                    val prevPts = lastPtsPerTrack[dstTrack]
                    val safePts = if (prevPts != null && normalizedPts <= prevPts) {
                        prevPts + 1000L
                    } else {
                        normalizedPts
                    }
                    lastPtsPerTrack[dstTrack] = safePts

                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = safePts
                    bufferInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                    samplesWritten++
                }
                extractor.advance()
            }

            if (samplesWritten == 0) {
                if (outputMp4.exists()) outputMp4.delete()
                return false
            }

            muxer.stop()
            true
        } catch (_: Throwable) {
            if (outputMp4.exists()) outputMp4.delete()
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
        }
    }

    private fun buildHlsRequest(
        url: String,
        noCache: Boolean,
        includeOriginReferer: Boolean = true
    ): Request {
        val lower = url.lowercase(Locale.US)
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", KickWebResolver.CHROME_UA)
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")

        val isKickHost = lower.contains("kick.com") || lower.contains("live-video.net") ||
            lower.contains("kickcdn") || lower.contains("stream.kick") || lower.contains("video.kick")
        val isTwitchHost = lower.contains("ttvnw.net") || lower.contains("twitch.tv")

        if (includeOriginReferer) {
            when {
                isKickHost -> {
                    builder.header("Origin", "https://kick.com")
                    builder.header("Referer", "https://kick.com/")
                }
                isTwitchHost -> {
                    builder.header("Origin", "https://www.twitch.tv")
                    builder.header("Referer", "https://www.twitch.tv/")
                }
            }
        }
        if (isKickHost && lower.contains("kick.com")) {
            KickWebResolver.getKickCookies()?.let { cookie ->
                builder.header("Cookie", cookie)
            }
        }
        if (noCache) {
            builder.header("Cache-Control", "no-cache")
            builder.header("Pragma", "no-cache")
        }
        return builder.build()
    }

    private suspend fun fetchPlaylistTextWithRetry(url: String, noCache: Boolean): String {
        var lastError: Throwable? = null
        var includeOrigin = true
        for (attempt in 1..4) {
            coroutineContext.ensureActive()
            try {
                val req = buildHlsRequest(url, noCache = noCache, includeOriginReferer = includeOrigin)
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty().removePrefix("\uFEFF")
                    if (resp.code == 403 && includeOrigin && attempt < 4) {
                        // CloudFront/IVS signed playlists sometimes reject mismatched Origin headers
                        includeOrigin = false
                        lastError = IllegalStateException("Playlist HTTP 403 — retrying with direct headers.")
                        delay(300L)
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        error("Could not fetch HLS playlist (HTTP ${resp.code}).")
                    }
                    val trimmed = text.trim()
                    if (trimmed.isBlank()) error("Empty HLS playlist returned.")
                    if (trimmed.startsWith("<!DOCTYPE html", ignoreCase = true) ||
                        trimmed.startsWith("<html", ignoreCase = true)
                    ) {
                        error("Kick/CDN returned a security page instead of an HLS playlist.")
                    }
                    return text
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                lastError = e
                if (attempt < 4) delay(600L * attempt)
            }
        }
        throw (lastError ?: IllegalStateException("Could not fetch HLS playlist."))
    }

    private suspend fun resolveBestMediaPlaylist(
        masterUrl: String,
        preferredQuality: VideoQuality,
        targetBitrateMbps: Float,
        strictTargetBitrate: Boolean = false,
        depth: Int = 0
    ): ResolvedHlsVariant {
        if (depth >= 3) return ResolvedHlsVariant(masterUrl, "")
        val body = fetchPlaylistTextWithRetry(masterUrl, noCache = false)
        if (!body.contains("#EXT-X-STREAM-INF")) {
            return ResolvedHlsVariant(masterUrl, "")
        }

        val variants = DownloadRules.parseHlsMasterVariants(masterUrl, body, durationSeconds = 0L)
        if (variants.isEmpty()) return ResolvedHlsVariant(masterUrl, "")

        val match = DownloadRules.matchBitrateVariant(variants, preferredQuality, targetBitrateMbps)
        val chosen = when (match) {
            is BitrateMatchResult.ExactMatch -> match.variant
            is BitrateMatchResult.NoBitrateFilter -> match.variant
            is BitrateMatchResult.Unavailable -> {
                if (strictTargetBitrate) {
                    throw BitrateUnavailableException(
                        requestedMbps = match.requestedMbps,
                        activeOptions = match.activeOptions,
                        message = match.message
                    )
                }
                match.closestOption
            }
        }

        val label = buildString {
            append(chosen.label)
            if (chosen.bandwidthBps > 0L && !chosen.label.contains("Mbps")) {
                append(" • ")
                append(String.format(Locale.US, "%.1f Mbps", chosen.bandwidthBps / 1_000_000.0))
            }
        }

        return if (chosen.playlistUrl != masterUrl) {
            val deeper = resolveBestMediaPlaylist(
                masterUrl = chosen.playlistUrl,
                preferredQuality = preferredQuality,
                targetBitrateMbps = 0f,
                strictTargetBitrate = false,
                depth = depth + 1
            )
            if (deeper.label.isBlank()) ResolvedHlsVariant(deeper.url, label) else deeper
        } else {
            ResolvedHlsVariant(chosen.playlistUrl, label)
        }
    }

    private suspend fun fetchHlsPlaylistState(mediaPlaylistUrl: String): HlsPlaylistState {
        val body = fetchPlaylistTextWithRetry(mediaPlaylistUrl, noCache = true)
        return parseHlsPlaylistState(mediaPlaylistUrl, body)
    }

    private fun parseHlsPlaylistState(mediaPlaylistUrl: String, body: String): HlsPlaylistState {
        val segments = mutableListOf<HlsSegment>()
        var lastDuration = 4.0
        var targetDuration = 4.0
        var hasEndList = false
        var initMapUrl: String? = null
        var twitchTotalSecs = 0.0
        var pendingByteRange: String? = null
        var lastByteRangeEnd = 0L

        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-ENDLIST") -> hasEndList = true
                line.startsWith("#EXT-X-TWITCH-TOTAL-SECS:") -> {
                    twitchTotalSecs = line.removePrefix("#EXT-X-TWITCH-TOTAL-SECS:")
                        .trim().toDoubleOrNull() ?: 0.0
                }
                line.startsWith("#EXT-X-TARGETDURATION:") -> {
                    targetDuration = line.removePrefix("#EXT-X-TARGETDURATION:").trim().toDoubleOrNull() ?: 4.0
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    if (!uri.isNullOrBlank()) {
                        initMapUrl = resolveRelativeUrl(mediaPlaylistUrl, uri)
                    }
                }
                line.startsWith("#EXT-X-BYTERANGE:") -> {
                    val spec = line.removePrefix("#EXT-X-BYTERANGE:").trim()
                    val length = spec.substringBefore("@").toLongOrNull()
                    val explicitOffset = if (spec.contains("@")) spec.substringAfter("@").toLongOrNull() else null
                    if (length != null && length > 0L) {
                        val start = explicitOffset ?: lastByteRangeEnd
                        val end = start + length - 1L
                        pendingByteRange = "bytes=$start-$end"
                        lastByteRangeEnd = end + 1L
                    }
                }
                line.startsWith("#EXTINF:") -> {
                    lastDuration = line.removePrefix("#EXTINF:")
                        .substringBefore(",")
                        .trim()
                        .toDoubleOrNull() ?: targetDuration
                }
                line.isNotBlank() && !line.startsWith("#") -> {
                    segments.add(
                        HlsSegment(
                            url = resolveRelativeUrl(mediaPlaylistUrl, line),
                            durationSeconds = lastDuration,
                            byteRangeHeader = pendingByteRange
                        )
                    )
                    pendingByteRange = null
                }
            }
        }
        return HlsPlaylistState(
            segments = segments,
            hasEndList = hasEndList,
            targetDurationSec = targetDuration,
            initMapUrl = initMapUrl,
            rawBody = body,
            twitchTotalSeconds = twitchTotalSecs
        )
    }

    private fun resolveRelativeUrl(baseUrl: String, candidate: String): String {
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) return candidate
        return runCatching { URI(baseUrl).resolve(candidate).toString() }.getOrDefault(candidate)
    }

    private suspend fun downloadDirectWithSplitting(
        jobId: Long,
        downloadUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        sizeStartText: String,
        sizeEndText: String,
        segmentDurationSeconds: Int,
        durationSeconds: Long,
        instantTempCleanup: Boolean,
        existingCheckpoint: DownloadCheckpoint?,
        isPaused: () -> Boolean,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): DownloadProgressUpdate {
        val safeName = Formatters.sanitizeFileName(title)
        val probe = probeRemoteFile(downloadUrl)
        val totalLength = probe.contentLength.takeIf { it > 0L } ?: existingCheckpoint?.totalLength ?: 0L
        val supportsRange = probe.acceptRanges

        val rangePair = DownloadRules.parseRangeSeconds(
            cutMode = cutMode,
            timeStartText = timeStartText,
            timeEndText = timeEndText,
            sizeStartText = sizeStartText,
            sizeEndText = sizeEndText
        )
        val ranges: List<Pair<Long, Long>> = DownloadRules.buildDirectByteRanges(
            totalLength = totalLength,
            supportsRange = supportsRange,
            cutMode = cutMode,
            maxPartSizeBytes = maxPartSizeMb.coerceAtLeast(1) * 1024L * 1024L,
            startSec = rangePair?.first,
            endSec = rangePair?.second,
            segmentDurationSeconds = segmentDurationSeconds,
            durationSeconds = durationSeconds
        )

        var totalSaved = existingCheckpoint?.totalSaved ?: 0L
        var totalReclaimed = existingCheckpoint?.totalReclaimed ?: 0L
        var lastUriString: String? = existingCheckpoint?.lastUriString
        val startPartIndex = (existingCheckpoint?.directPartIndex ?: 0).coerceIn(0, (ranges.size - 1).coerceAtLeast(0))
        val partsTotal = ranges.size.coerceAtLeast(1)
        val buffer = ByteArray(ioBufferSize)
        var completedCleanly = false

        try {
            for (index in startPartIndex until ranges.size) {
                coroutineContext.ensureActive()
                val range = ranges[index]
                val partNumber = index + 1
                val partLabel = if (partsTotal > 1) "_part${partNumber.toString().padStart(2, '0')}" else ""
                val tempFile = checkpoints.activePartFile(jobId, partNumber, "mp4")

                val expectedPartBytes = if (range.second >= range.first && range.first >= 0) {
                    (range.second - range.first) + 1L
                } else {
                    totalLength
                }

                var partWritten = if (tempFile.exists() && supportsRange) tempFile.length() else 0L
                val speedMeter = DownloadSpeedMeter(windowMs = 2_500L)
                var bytesSinceSpeedSample = 0L
                var attempts = 0
                val maxAttempts = 5

                while (true) {
                    coroutineContext.ensureActive()
                    try {
                        val resumeOffset = if (supportsRange && partWritten > 0L) {
                            if (range.first >= 0L) range.first + partWritten else partWritten
                        } else {
                            if (range.first >= 0L) range.first else -1L
                        }

                        if (expectedPartBytes > 0L && supportsRange && partWritten >= expectedPartBytes) {
                            break
                        }

                        val reqBuilder = Request.Builder()
                            .url(downloadUrl)
                            .tag(String::class.java, jobTag(jobId))
                            .header("User-Agent", CHROME_UA)
                        if (resumeOffset >= 0L) {
                            val headerValue = if (range.second >= resumeOffset) {
                                "bytes=$resumeOffset-${range.second}"
                            } else {
                                "bytes=$resumeOffset-"
                            }
                            reqBuilder.header("Range", headerValue)
                        }

                        client.newCall(reqBuilder.build()).execute().use { response ->
                            if (response.code == 416 && expectedPartBytes > 0L && partWritten >= expectedPartBytes) {
                                return@use
                            }
                            if (response.code == 401 || response.code == 403 || response.code == 404 || response.code == 410) {
                                throw NonRetryableHttpException(response.code, "HTTP ${response.code} for part $partNumber.")
                            }
                            if (!response.isSuccessful && response.code != 206) {
                                error("Server returned HTTP ${response.code} for part $partNumber.")
                            }
                            val isAppending = response.code == 206 && partWritten > 0L && supportsRange
                            if (!isAppending) partWritten = 0L

                            val body = response.body ?: error("Empty response stream for part $partNumber.")
                            body.byteStream().use { input ->
                                FileOutputStream(tempFile, isAppending).use { output ->
                                    var lastReport = 0L
                                    while (true) {
                                        coroutineContext.ensureActive()
                                        awaitWhilePaused(
                                            isPaused = isPaused,
                                            currentProgress = (index.toFloat() / partsTotal).coerceIn(0f, 0.99f),
                                            partsCompleted = index,
                                            partsTotal = partsTotal,
                                            savedBytes = totalSaved + partWritten,
                                            tempReclaimedBytes = totalReclaimed,
                                            lastPartPath = lastUriString,
                                            qualityLabel = null,
                                            onProgress = onProgress
                                        )
                                        val read = input.read(buffer)
                                        if (read == -1) break
                                        output.write(buffer, 0, read)
                                        partWritten += read
                                        bytesSinceSpeedSample += read
                                        val now = System.currentTimeMillis()
                                        if (now - lastReport > 220L) {
                                            lastReport = now
                                            checkpoints.save(
                                                DownloadCheckpoint(
                                                    jobId = jobId,
                                                    isHls = false,
                                                    partNumber = partNumber,
                                                    totalSaved = totalSaved,
                                                    totalReclaimed = totalReclaimed,
                                                    lastUriString = lastUriString,
                                                    currentPartBytes = partWritten,
                                                    directPartIndex = index,
                                                    totalLength = totalLength
                                                )
                                            )
                                            val downloadedSoFar = totalSaved + partWritten
                                            val speedBps = speedMeter.record(now, bytesSinceSpeedSample)
                                            bytesSinceSpeedSample = 0L
                                            val estTotal = totalLength.coerceAtLeast(downloadedSoFar)
                                            val eta = if (speedBps > 0L && estTotal > downloadedSoFar) {
                                                (estTotal - downloadedSoFar) / speedBps
                                            } else -1L
                                            val partFraction = if (expectedPartBytes > 0) {
                                                (partWritten.toFloat() / expectedPartBytes).coerceIn(0f, 1f)
                                            } else 0.5f
                                            val overall = (index + partFraction) / partsTotal
                                            onProgress(
                                                DownloadProgressUpdate(
                                                    status = DownloadStatus.DOWNLOADING,
                                                    progress = overall.coerceIn(0f, 0.99f),
                                                    partsCompleted = index,
                                                    partsTotal = partsTotal,
                                                    savedBytes = downloadedSoFar,
                                                    tempReclaimedBytes = totalReclaimed,
                                                    lastPartPath = lastUriString,
                                                    estimatedTotalBytes = estTotal,
                                                    speedBytesPerSec = speedBps,
                                                    etaSeconds = eta
                                                )
                                            )
                                        }
                                    }
                                    output.flush()
                                }
                            }
                        }
                        break
                    } catch (e: NonRetryableHttpException) {
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        attempts++
                        checkpoints.save(
                            DownloadCheckpoint(
                                jobId = jobId,
                                isHls = false,
                                partNumber = partNumber,
                                totalSaved = totalSaved,
                                totalReclaimed = totalReclaimed,
                                lastUriString = lastUriString,
                                currentPartBytes = partWritten,
                                directPartIndex = index,
                                totalLength = totalLength
                            )
                        )
                        if (attempts >= maxAttempts) throw e
                        delay((600L * (1L shl (attempts - 1))).coerceAtMost(6_000L))
                    }
                }

                val displayName = "${safeName}${partLabel}.mp4"
                val savedPath = savePartToMediaStore(
                    tempFile = tempFile,
                    displayName = displayName,
                    mimeType = "video/mp4"
                )
                val locationPath = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    "Movies/ClipForge/$displayName"
                } else {
                    File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ClipForge/$displayName").absolutePath
                }
                lastUriString = savedPath
                totalSaved += partWritten

                onPartSaved(
                    SavedPartInfo(
                        fileName = displayName,
                        locationPath = locationPath,
                        contentUri = savedPath,
                        sizeBytes = partWritten,
                        formatLabel = "MP4",
                        partNumber = partNumber
                    )
                )

                if (instantTempCleanup && tempFile.exists()) {
                    val tmpSize = tempFile.length()
                    if (tempFile.delete()) {
                        totalReclaimed += tmpSize
                    }
                }
                checkpoints.save(
                    DownloadCheckpoint(
                        jobId = jobId,
                        isHls = false,
                        partNumber = partNumber + 1,
                        totalSaved = totalSaved,
                        totalReclaimed = totalReclaimed,
                        lastUriString = lastUriString,
                        currentPartBytes = 0L,
                        directPartIndex = index + 1,
                        totalLength = totalLength
                    )
                )
            }
            completedCleanly = true
        } finally {
            if (completedCleanly) {
                totalReclaimed += checkpoints.clearJob(jobId)
            }
        }

        val finalState = DownloadProgressUpdate(
            status = DownloadStatus.COMPLETED,
            progress = 1f,
            partsCompleted = partsTotal,
            partsTotal = partsTotal,
            savedBytes = totalSaved,
            tempReclaimedBytes = totalReclaimed,
            lastPartPath = lastUriString
        )
        onProgress(finalState)
        return finalState
    }

    private data class RemoteProbe(val contentLength: Long, val acceptRanges: Boolean)

    private fun probeRemoteFile(url: String): RemoteProbe {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", CHROME_UA)
                .build()
            client.newCall(req).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                val ranges = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                RemoteProbe(len, ranges)
            }
        }.getOrDefault(RemoteProbe(0L, false))
    }

    // Byte range slicing lives in DownloadRules.buildDirectByteRanges for unit testability.

    private fun savePartToMediaStore(tempFile: File, displayName: String, mimeType: String): String {
        val resolver = context.contentResolver
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, mimeType)
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ClipForge")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Could not create MediaStore entry for $displayName. Check available storage space.")
            try {
                val outStream = resolver.openOutputStream(uri)
                    ?: error("Could not open output stream for $displayName. Check available storage space.")
                outStream.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = ioBufferSize)
                    }
                }
                values.clear()
                values.put(MediaStore.Video.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                uri.toString()
            } catch (e: Throwable) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val outDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ClipForge")
                .apply { mkdirs() }
            val dest = File(outDir, displayName)
            tempFile.copyTo(dest, overwrite = true)
            dest.toURI().toString()
        }
    }

    class NonRetryableHttpException(val code: Int, message: String) : IllegalStateException(message)

    companion object {
        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
