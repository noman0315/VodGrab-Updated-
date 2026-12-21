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
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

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

private data class HlsSegment(val url: String, val durationSeconds: Double)

private data class HlsPlaylistState(
    val segments: List<HlsSegment>,
    val hasEndList: Boolean,
    val targetDurationSec: Double,
    val initMapUrl: String? = null
)

class ChunkedDownloadEngine(private val context: Context) {
    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .build()

    private val ioBufferSize = 128 * 1024

    private val tempDir: File
        get() = File(context.cacheDir, "vodgrab_tmp").apply { mkdirs() }

    fun getTempCacheSizeBytes(): Long {
        return tempDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun purgeTempCache(): Long {
        var deletedBytes = 0L
        tempDir.listFiles()?.forEach { file ->
            if (file.isFile) {
                deletedBytes += file.length()
                file.delete()
            } else if (file.isDirectory) {
                deletedBytes += file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                file.deleteRecursively()
            }
        }
        return deletedBytes
    }

    suspend fun downloadWithSplitting(
        downloadUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        segmentDurationSeconds: Int,
        durationSeconds: Long,
        instantTempCleanup: Boolean,
        isPaused: () -> Boolean,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): Result<DownloadProgressUpdate> = withContext(Dispatchers.IO) {
        runCatching {
            val lowerUrl = downloadUrl.lowercase(Locale.US)
            val isHls = lowerUrl.contains(".m3u8") ||
                lowerUrl.contains("format=m3u8") ||
                lowerUrl.contains("live-video.net/api/video/v1") ||
                lowerUrl.contains("usher.ttvnw.net")
            if (isHls) {
                downloadHlsWithSplitting(
                    playlistUrl = downloadUrl,
                    title = title,
                    cutMode = cutMode,
                    maxPartSizeMb = maxPartSizeMb,
                    timeStartText = timeStartText,
                    timeEndText = timeEndText,
                    segmentDurationSeconds = segmentDurationSeconds,
                    instantTempCleanup = instantTempCleanup,
                    isPaused = isPaused,
                    onPartSaved = onPartSaved,
                    onProgress = onProgress
                )
            } else {
                downloadDirectWithSplitting(
                    downloadUrl = downloadUrl,
                    title = title,
                    cutMode = cutMode,
                    maxPartSizeMb = maxPartSizeMb,
                    timeStartText = timeStartText,
                    timeEndText = timeEndText,
                    segmentDurationSeconds = segmentDurationSeconds,
                    durationSeconds = durationSeconds,
                    instantTempCleanup = instantTempCleanup,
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
                lastPartPath = lastPartPath
            )
        )
        while (isPaused()) {
            coroutineContext.ensureActive()
            delay(180L)
        }
    }

    private suspend fun downloadHlsWithSplitting(
        playlistUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        segmentDurationSeconds: Int,
        instantTempCleanup: Boolean,
        isPaused: () -> Boolean,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): DownloadProgressUpdate {
        val safeName = Formatters.sanitizeFileName(title)
        val mediaPlaylistUrl = resolveBestMediaPlaylist(playlistUrl)
        var initialPlaylist = fetchHlsPlaylistState(mediaPlaylistUrl)
        if (initialPlaylist.segments.isEmpty()) {
            // One retry after short pause for live Kick/IVS edge playlists just starting up
            delay(1_200L)
            val retryUrl = resolveBestMediaPlaylist(mediaPlaylistUrl)
            initialPlaylist = fetchHlsPlaylistState(retryUrl)
        }
        require(initialPlaylist.segments.isNotEmpty()) {
            "No playable HLS video segments found. Stream may be offline, subscriber-only, or still starting."
        }
        val cachedInitMapBytes: ByteArray? = initialPlaylist.initMapUrl?.let { mapUrl ->
            runCatching {
                client.newCall(buildHlsRequest(mapUrl, noCache = false)).execute().use { resp ->
                    if (resp.isSuccessful) resp.body?.bytes() else null
                }
            }.getOrNull()
        }

        val isLiveStream = !initialPlaylist.hasEndList
        val maxPartBytes = maxPartSizeMb.coerceAtLeast(1) * 1024L * 1024L
        val splitSeconds = segmentDurationSeconds.coerceAtLeast(0).toDouble()

        val initialTargetSegments = if (!isLiveStream && cutMode == CutMode.TIME) {
            val startSec = (Formatters.parseTimeToSeconds(timeStartText) ?: 0L).toDouble()
            val endSec = (Formatters.parseTimeToSeconds(timeEndText) ?: Double.MAX_VALUE.toLong()).toDouble()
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

        // Instant estimate so live & VOD UI never freezes on "Calculating..."
        val defaultBitrateBytesPerSec = 800_000L
        var estimatedPartBytes: Long = when (cutMode) {
            CutMode.SIZE -> maxPartBytes
            CutMode.TIME -> if (splitSeconds > 0.0) (splitSeconds * defaultBitrateBytesPerSec).toLong() else 50L * 1024L * 1024L
            CutMode.NONE -> if (!isLiveStream) {
                (initialTargetSegments.sumOf { it.durationSeconds } * defaultBitrateBytesPerSec).toLong()
            } else {
                100L * 1024L * 1024L
            }
        }

        var totalSaved = 0L
        var totalReclaimed = 0L
        var lastUriString: String? = null
        var partNumber = 1
        var currentTempTs = newTempFile(safeName, partNumber, if (cachedInitMapBytes != null) "mp4" else "ts")
        var currentOut = FileOutputStream(currentTempTs)
        if (cachedInitMapBytes != null) {
            currentOut.write(cachedInitMapBytes)
        }
        var currentPartBytes = cachedInitMapBytes?.size?.toLong() ?: 0L
        var currentPartDuration = 0.0
        var estimatedTotalParts = if (!isLiveStream && cutMode == CutMode.TIME && splitSeconds > 0.0) {
            val totalDur = initialTargetSegments.sumOf { it.durationSeconds }
            kotlin.math.ceil(totalDur / splitSeconds).toInt().coerceAtLeast(1)
        } else 1

        val buffer = ByteArray(ioBufferSize)
        val startedAtMs = System.currentTimeMillis()
        var lastReportMs = 0L
        val seenSegmentUrls = HashSet<String>(initialTargetSegments.size * 2)
        val pendingSegments = ArrayDeque<HlsSegment>(initialTargetSegments)
        var streamEnded = initialPlaylist.hasEndList
        var emptyPollRetries = 0
        var downloadedSegmentCount = 0

        try {
            while (true) {
                coroutineContext.ensureActive()

                if (pendingSegments.isEmpty()) {
                    if (streamEnded) break
                    // Live stream still active: poll playlist quickly for newly published segments
                    awaitWhilePaused(
                        isPaused = isPaused,
                        currentProgress = if (estimatedPartBytes > 0L) (currentPartBytes.toFloat() / estimatedPartBytes).coerceIn(0.05f, 0.95f) else 0.5f,
                        partsCompleted = partNumber - 1,
                        partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                        savedBytes = totalSaved + currentPartBytes,
                        tempReclaimedBytes = totalReclaimed,
                        lastPartPath = lastUriString,
                        onProgress = onProgress
                    )
                    delay(1_150L)
                    val refreshed = runCatching { fetchHlsPlaylistState(mediaPlaylistUrl) }.getOrNull()
                    if (refreshed != null) {
                        streamEnded = refreshed.hasEndList
                        var added = 0
                        for (seg in refreshed.segments) {
                            if (seenSegmentUrls.add(seg.url)) {
                                pendingSegments.addLast(seg)
                                added++
                            }
                        }
                        if (added > 0) {
                            emptyPollRetries = 0
                        } else {
                            emptyPollRetries++
                            if (emptyPollRetries > 90) { // ~100s with no new segments -> assume stream ended
                                streamEnded = true
                            }
                        }
                    } else {
                        emptyPollRetries++
                        if (emptyPollRetries > 12) {
                            streamEnded = true
                        }
                    }
                    continue
                }

                val segment = pendingSegments.removeFirst()
                seenSegmentUrls.add(segment.url)

                val knownTotal = if (!isLiveStream) {
                    (downloadedSegmentCount + pendingSegments.size + 1).coerceAtLeast(1)
                } else 0

                val partFraction = if (isLiveStream) {
                    when (cutMode) {
                        CutMode.SIZE -> (currentPartBytes.toFloat() / maxPartBytes).coerceIn(0f, 0.98f)
                        CutMode.TIME -> if (splitSeconds > 0.0) (currentPartDuration.toFloat() / splitSeconds.toFloat()).coerceIn(0f, 0.98f) else 0.5f
                        CutMode.NONE -> 0.5f
                    }
                } else {
                    ((downloadedSegmentCount + 1).toFloat() / knownTotal).coerceIn(0f, 0.98f)
                }

                awaitWhilePaused(
                    isPaused = isPaused,
                    currentProgress = partFraction,
                    partsCompleted = partNumber - 1,
                    partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                    savedBytes = totalSaved + currentPartBytes,
                    tempReclaimedBytes = totalReclaimed,
                    lastPartPath = lastUriString,
                    onProgress = onProgress
                )

                val segReq = buildHlsRequest(segment.url, noCache = false)

                client.newCall(segReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Segment HTTP ${resp.code} while downloading stream part $partNumber.")
                    }
                    val input = resp.body?.byteStream() ?: error("Empty segment body.")
                    while (true) {
                        coroutineContext.ensureActive()
                        awaitWhilePaused(
                            isPaused = isPaused,
                            currentProgress = partFraction,
                            partsCompleted = partNumber - 1,
                            partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                            savedBytes = totalSaved + currentPartBytes,
                            tempReclaimedBytes = totalReclaimed,
                            lastPartPath = lastUriString,
                            onProgress = onProgress
                        )
                        val read = input.read(buffer)
                        if (read == -1) break
                        currentOut.write(buffer, 0, read)
                        currentPartBytes += read

                        val now = System.currentTimeMillis()
                        if (now - lastReportMs >= 200L) {
                            lastReportMs = now
                            val downloadedSoFar = totalSaved + currentPartBytes
                            val elapsedSec = ((now - startedAtMs) / 1000.0).coerceAtLeast(0.25)
                            val speedBps = (downloadedSoFar / elapsedSec).toLong()
                            val estTotal = if (!isLiveStream && knownTotal > 0) {
                                val avgSeg = downloadedSoFar.toDouble() / (downloadedSegmentCount + 0.5).coerceAtLeast(0.5)
                                (avgSeg * knownTotal).toLong().coerceAtLeast(downloadedSoFar)
                            } else {
                                (totalSaved + estimatedPartBytes).coerceAtLeast(downloadedSoFar)
                            }
                            val eta = if (speedBps > 0L && estTotal > downloadedSoFar) {
                                (estTotal - downloadedSoFar) / speedBps
                            } else -1L
                            val liveProgress = if (isLiveStream) {
                                when (cutMode) {
                                    CutMode.SIZE -> (currentPartBytes.toFloat() / maxPartBytes).coerceIn(0f, 0.98f)
                                    CutMode.TIME -> if (splitSeconds > 0.0) (currentPartDuration.toFloat() / splitSeconds.toFloat()).coerceIn(0f, 0.98f) else 0.5f
                                    CutMode.NONE -> 0.5f
                                }
                            } else {
                                partFraction
                            }
                            onProgress(
                                DownloadProgressUpdate(
                                    status = DownloadStatus.DOWNLOADING,
                                    progress = liveProgress,
                                    partsCompleted = partNumber - 1,
                                    partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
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
                }

                downloadedSegmentCount++
                currentPartDuration += segment.durationSeconds

                // Smoothly refine bitrate estimate for live TIME cuts using actual downloaded bytes
                if (currentPartDuration > 1.0 && currentPartBytes > 0L && cutMode == CutMode.TIME && splitSeconds > 0.0) {
                    val measuredBps = currentPartBytes / currentPartDuration
                    estimatedPartBytes = (measuredBps * splitSeconds).toLong().coerceAtLeast(currentPartBytes)
                }

                val hasMoreComing = pendingSegments.isNotEmpty() || !streamEnded
                val shouldSplitBySize = cutMode == CutMode.SIZE && currentPartBytes >= maxPartBytes && hasMoreComing
                val shouldSplitByTime = cutMode == CutMode.TIME && splitSeconds > 0.0 && currentPartDuration >= splitSeconds && hasMoreComing
                if (shouldSplitBySize || shouldSplitByTime) {
                    currentOut.flush()
                    currentOut.close()

                    val finalizeResult = convertAndSaveHlsPart(
                        tempTs = currentTempTs,
                        safeName = safeName,
                        partNumber = partNumber,
                        progressFraction = 0.99f,
                        totalSavedSoFar = totalSaved,
                        totalReclaimedSoFar = totalReclaimed,
                        estimatedParts = estimatedTotalParts.coerceAtLeast(partNumber + 1),
                        instantTempCleanup = instantTempCleanup,
                        onPartSaved = onPartSaved,
                        onProgress = onProgress
                    )
                    totalSaved = finalizeResult.first
                    totalReclaimed = finalizeResult.second
                    lastUriString = finalizeResult.third

                    partNumber++
                    estimatedTotalParts = estimatedTotalParts.coerceAtLeast(partNumber)
                    currentTempTs = newTempFile(safeName, partNumber, if (cachedInitMapBytes != null) "mp4" else "ts")
                    currentOut = FileOutputStream(currentTempTs)
                    if (cachedInitMapBytes != null) {
                        currentOut.write(cachedInitMapBytes)
                    }
                    currentPartBytes = cachedInitMapBytes?.size?.toLong() ?: 0L
                    currentPartDuration = 0.0
                }
            }

            // Stream finished (#EXT-X-ENDLIST) or VOD done: convert and save final part at full speed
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
                    onPartSaved = onPartSaved,
                    onProgress = onProgress
                )
                totalSaved = finalizeResult.first
                totalReclaimed = finalizeResult.second
                lastUriString = finalizeResult.third
            }
        } finally {
            runCatching { currentOut.close() }
            if (instantTempCleanup && currentTempTs.exists()) {
                val rem = currentTempTs.length()
                if (currentTempTs.delete()) {
                    totalReclaimed += rem
                }
            }
        }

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
            etaSeconds = 0L
        )
        onProgress(finalState)
        return finalState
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
                lastPartPath = null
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
                    lastPartPath = savedUri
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

    /**
     * Lossless native Android remuxer (MediaExtractor -> MediaMuxer).
     * Normalizes MPEG-TS timestamps monotonically per track so cut Twitch/Kick segments
     * reliably save as clean .mp4 files playable in CapCut, VN, and gallery players.
     */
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
                        // Skip unsupported auxiliary tracks (e.g., timed metadata)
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

    private fun buildHlsRequest(url: String, noCache: Boolean): Request {
        val lower = url.lowercase(Locale.US)
        val builder = Request.Builder()
            .url(url)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            )
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")

        when {
            lower.contains("kick.com") || lower.contains("live-video.net") || lower.contains("kickcdn") -> {
                builder.header("Origin", "https://kick.com")
                builder.header("Referer", "https://kick.com/")
            }
            lower.contains("ttvnw.net") || lower.contains("twitch.tv") -> {
                builder.header("Origin", "https://www.twitch.tv")
                builder.header("Referer", "https://www.twitch.tv/")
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
        for (attempt in 1..3) {
            try {
                val req = buildHlsRequest(url, noCache = noCache)
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Could not fetch HLS playlist (HTTP ${resp.code}).")
                    }
                    val text = resp.body?.string().orEmpty().removePrefix("\uFEFF")
                    if (text.isBlank()) error("Empty HLS playlist returned.")
                    return text
                }
            } catch (e: Throwable) {
                lastError = e
                if (attempt < 3) delay(450L * attempt)
            }
        }
        throw (lastError ?: IllegalStateException("Could not fetch HLS playlist."))
    }

    private suspend fun resolveBestMediaPlaylist(masterUrl: String, depth: Int = 0): String {
        if (depth >= 3) return masterUrl
        val body = fetchPlaylistTextWithRetry(masterUrl, noCache = false)
        if (!body.contains("#EXT-X-STREAM-INF")) return masterUrl

        var bestBandwidth = -1L
        var bestUrl: String? = null
        val lines = body.lineSequence().map { it.trim() }.toList()
        for (i in lines.indices) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                val bw = Regex("BANDWIDTH=(\\d+)").find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                val nextUrl = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }
                if (nextUrl != null && bw >= bestBandwidth) {
                    bestBandwidth = bw
                    bestUrl = resolveRelativeUrl(masterUrl, nextUrl)
                }
            }
        }
        val chosen = bestUrl ?: return masterUrl
        return if (chosen != masterUrl) resolveBestMediaPlaylist(chosen, depth + 1) else chosen
    }

    private suspend fun fetchHlsPlaylistState(mediaPlaylistUrl: String): HlsPlaylistState {
        val body = fetchPlaylistTextWithRetry(mediaPlaylistUrl, noCache = true)
        val segments = mutableListOf<HlsSegment>()
        var lastDuration = 4.0
        var targetDuration = 4.0
        var hasEndList = false
        var initMapUrl: String? = null

        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            when {
                line.startsWith("#EXT-X-ENDLIST") -> hasEndList = true
                line.startsWith("#EXT-X-TARGETDURATION:") -> {
                    targetDuration = line.removePrefix("#EXT-X-TARGETDURATION:").trim().toDoubleOrNull() ?: 4.0
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val uri = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.getOrNull(1)
                    if (!uri.isNullOrBlank()) {
                        initMapUrl = resolveRelativeUrl(mediaPlaylistUrl, uri)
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
                            durationSeconds = lastDuration
                        )
                    )
                }
            }
        }
        return HlsPlaylistState(
            segments = segments,
            hasEndList = hasEndList,
            targetDurationSec = targetDuration,
            initMapUrl = initMapUrl
        )
    }

    private fun resolveRelativeUrl(baseUrl: String, candidate: String): String {
        if (candidate.startsWith("http://") || candidate.startsWith("https://")) return candidate
        return runCatching { URI(baseUrl).resolve(candidate).toString() }.getOrDefault(candidate)
    }

    private suspend fun downloadDirectWithSplitting(
        downloadUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        segmentDurationSeconds: Int,
        durationSeconds: Long,
        instantTempCleanup: Boolean,
        isPaused: () -> Boolean,
        onPartSaved: suspend (SavedPartInfo) -> Unit,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): DownloadProgressUpdate {
        val safeName = Formatters.sanitizeFileName(title)
        val probe = probeRemoteFile(downloadUrl)
        val totalLength = probe.contentLength
        val supportsRange = probe.acceptRanges

        val ranges: List<Pair<Long, Long>> = buildByteRanges(
            totalLength = totalLength,
            supportsRange = supportsRange,
            cutMode = cutMode,
            maxPartSizeBytes = maxPartSizeMb.coerceAtLeast(1) * 1024L * 1024L,
            timeStartText = timeStartText,
            timeEndText = timeEndText,
            segmentDurationSeconds = segmentDurationSeconds,
            durationSeconds = durationSeconds
        )

        var totalSaved = 0L
        var totalReclaimed = 0L
        var lastUriString: String? = null
        val partsTotal = ranges.size.coerceAtLeast(1)
        val buffer = ByteArray(ioBufferSize)

        for ((index, range) in ranges.withIndex()) {
            coroutineContext.ensureActive()
            val partNumber = index + 1
            val partLabel = if (partsTotal > 1) "_part${partNumber.toString().padStart(2, '0')}" else ""
            val tempFile = newTempFile(safeName, partNumber, "mp4")

            try {
                onProgress(
                    DownloadProgressUpdate(
                        status = if (partsTotal > 1) DownloadStatus.SPLITTING else DownloadStatus.DOWNLOADING,
                        progress = index.toFloat() / partsTotal,
                        partsCompleted = index,
                        partsTotal = partsTotal,
                        savedBytes = totalSaved,
                        tempReclaimedBytes = totalReclaimed,
                        lastPartPath = lastUriString
                    )
                )

                val reqBuilder = Request.Builder()
                    .url(downloadUrl)
                    .header("User-Agent", "Mozilla/5.0 (Android 14; ClipForge)")
                if (supportsRange && range.first >= 0 && range.second >= range.first) {
                    reqBuilder.header("Range", "bytes=${range.first}-${range.second}")
                }

                val expectedPartBytes = if (range.second >= range.first && range.first >= 0) {
                    (range.second - range.first) + 1L
                } else {
                    totalLength
                }

                var partWritten = 0L
                val partStartedAtMs = System.currentTimeMillis()
                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        error("Server returned HTTP ${response.code} for part $partNumber.")
                    }
                    val body = response.body ?: error("Empty response stream for part $partNumber.")
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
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
                                    onProgress = onProgress
                                )
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                partWritten += read
                                val now = System.currentTimeMillis()
                                if (now - lastReport > 200L) {
                                    lastReport = now
                                    val downloadedSoFar = totalSaved + partWritten
                                    val elapsedSec = ((now - partStartedAtMs) / 1000.0).coerceAtLeast(0.25)
                                    val speedBps = (partWritten / elapsedSec).toLong()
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
                    onProgress(
                        DownloadProgressUpdate(
                            status = DownloadStatus.CLEANING_TEMP,
                            progress = (partNumber.toFloat() / partsTotal).coerceIn(0f, 0.99f),
                            partsCompleted = partNumber,
                            partsTotal = partsTotal,
                            savedBytes = totalSaved,
                            tempReclaimedBytes = totalReclaimed,
                            lastPartPath = lastUriString
                        )
                    )
                    val tmpSize = tempFile.length()
                    if (tempFile.delete()) {
                        totalReclaimed += tmpSize
                    }
                }
            } finally {
                if (instantTempCleanup && tempFile.exists()) {
                    val remaining = tempFile.length()
                    if (tempFile.delete()) {
                        totalReclaimed += remaining
                    }
                }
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

    private fun newTempFile(safeName: String, partNumber: Int, ext: String): File {
        val partLabel = "_part${partNumber.toString().padStart(2, '0')}"
        return File(tempDir, "${safeName}${partLabel}_${System.currentTimeMillis()}.$ext.tmp")
    }

    private data class RemoteProbe(val contentLength: Long, val acceptRanges: Boolean)

    private fun probeRemoteFile(url: String): RemoteProbe {
        return runCatching {
            val req = Request.Builder()
                .url(url)
                .head()
                .header("User-Agent", "Mozilla/5.0 (Android 14; ClipForge)")
                .build()
            client.newCall(req).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                val ranges = resp.header("Accept-Ranges")?.equals("bytes", ignoreCase = true) == true
                RemoteProbe(len, ranges)
            }
        }.getOrDefault(RemoteProbe(0L, false))
    }

    private fun buildByteRanges(
        totalLength: Long,
        supportsRange: Boolean,
        cutMode: CutMode,
        maxPartSizeBytes: Long,
        timeStartText: String,
        timeEndText: String,
        segmentDurationSeconds: Int,
        durationSeconds: Long
    ): List<Pair<Long, Long>> {
        if (!supportsRange || totalLength <= 0L || cutMode == CutMode.NONE) {
            return listOf(-1L to -1L)
        }
        return when (cutMode) {
            CutMode.SIZE -> {
                val list = mutableListOf<Pair<Long, Long>>()
                var start = 0L
                while (start < totalLength) {
                    val end = (start + maxPartSizeBytes - 1L).coerceAtMost(totalLength - 1L)
                    list.add(start to end)
                    start = end + 1L
                }
                list
            }
            CutMode.TIME -> {
                if (durationSeconds <= 0L) {
                    listOf(0L to totalLength - 1L)
                } else {
                    val startSec = (Formatters.parseTimeToSeconds(timeStartText) ?: 0L)
                        .coerceIn(0L, durationSeconds)
                    val endSec = (Formatters.parseTimeToSeconds(timeEndText) ?: durationSeconds)
                        .coerceIn(startSec + 1L, durationSeconds)
                    val rangeStartByte = ((startSec.toDouble() / durationSeconds) * totalLength).toLong()
                        .coerceIn(0L, totalLength - 1L)
                    val rangeEndByte = ((endSec.toDouble() / durationSeconds) * totalLength).toLong()
                        .coerceIn(rangeStartByte, totalLength - 1L)

                    val stepSec = segmentDurationSeconds.toLong()
                    if (stepSec > 0L && (endSec - startSec) > stepSec) {
                        val list = mutableListOf<Pair<Long, Long>>()
                        var cursorSec = startSec
                        while (cursorSec < endSec) {
                            val nextSec = (cursorSec + stepSec).coerceAtMost(endSec)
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
                ?: return tempFile.absolutePath
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempFile).use { input ->
                    input.copyTo(out, bufferSize = ioBufferSize)
                }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri.toString()
        } else {
            val outDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "ClipForge")
                .apply { mkdirs() }
            val dest = File(outDir, displayName)
            tempFile.copyTo(dest, overwrite = true)
            dest.toURI().toString()
        }
    }
}
