package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.data.CutMode
import com.example.data.DownloadStatus
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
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
    val message: String? = null
)

private data class HlsSegment(val url: String, val durationSeconds: Double)

class ChunkedDownloadEngine(private val context: Context) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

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
        durationSeconds: Long,
        instantTempCleanup: Boolean,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): Result<DownloadProgressUpdate> = withContext(Dispatchers.IO) {
        runCatching {
            val isHls = downloadUrl.lowercase(Locale.US).contains(".m3u8")
            if (isHls) {
                downloadHlsWithSplitting(
                    playlistUrl = downloadUrl,
                    title = title,
                    cutMode = cutMode,
                    maxPartSizeMb = maxPartSizeMb,
                    timeStartText = timeStartText,
                    timeEndText = timeEndText,
                    instantTempCleanup = instantTempCleanup,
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
                    durationSeconds = durationSeconds,
                    instantTempCleanup = instantTempCleanup,
                    onProgress = onProgress
                )
            }
        }
    }

    private suspend fun downloadHlsWithSplitting(
        playlistUrl: String,
        title: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStartText: String,
        timeEndText: String,
        instantTempCleanup: Boolean,
        onProgress: suspend (DownloadProgressUpdate) -> Unit
    ): DownloadProgressUpdate {
        val safeName = Formatters.sanitizeFileName(title)
        val mediaPlaylistUrl = resolveBestMediaPlaylist(playlistUrl)
        val allSegments = fetchHlsSegments(mediaPlaylistUrl)
        require(allSegments.isNotEmpty()) { "No playable HLS video segments found in stream." }

        val selectedSegments = if (cutMode == CutMode.TIME) {
            val startSec = (Formatters.parseTimeToSeconds(timeStartText) ?: 0L).toDouble()
            val endSec = (Formatters.parseTimeToSeconds(timeEndText) ?: Double.MAX_VALUE.toLong()).toDouble()
            var elapsed = 0.0
            val filtered = mutableListOf<HlsSegment>()
            for (seg in allSegments) {
                val segEnd = elapsed + seg.durationSeconds
                if (segEnd >= startSec && elapsed <= endSec) {
                    filtered.add(seg)
                }
                elapsed = segEnd
            }
            filtered.ifEmpty { allSegments }
        } else {
            allSegments
        }

        val maxPartBytes = maxPartSizeMb.coerceAtLeast(1) * 1024L * 1024L
        var totalSaved = 0L
        var totalReclaimed = 0L
        var lastUriString: String? = null
        var partNumber = 1
        var currentTempFile = newTempFile(safeName, partNumber, "ts")
        var currentOut = FileOutputStream(currentTempFile)
        var currentPartBytes = 0L
        var estimatedTotalParts = 1

        try {
            val totalSegments = selectedSegments.size
            for ((index, segment) in selectedSegments.withIndex()) {
                coroutineContext.ensureActive()

                val segReq = Request.Builder()
                    .url(segment.url)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
                    .build()

                client.newCall(segReq).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        error("Segment HTTP ${resp.code} while downloading stream part $partNumber.")
                    }
                    val input = resp.body?.byteStream() ?: error("Empty segment body.")
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val read = input.read(buffer)
                        if (read == -1) break
                        currentOut.write(buffer, 0, read)
                        currentPartBytes += read
                    }
                }

                val progressFraction = (index + 1).toFloat() / totalSegments
                onProgress(
                    DownloadProgressUpdate(
                        status = DownloadStatus.DOWNLOADING,
                        progress = progressFraction.coerceIn(0f, 0.98f),
                        partsCompleted = partNumber - 1,
                        partsTotal = estimatedTotalParts.coerceAtLeast(partNumber),
                        savedBytes = totalSaved + currentPartBytes,
                        tempReclaimedBytes = totalReclaimed,
                        lastPartPath = lastUriString
                    )
                )

                val shouldSplitBySize = cutMode == CutMode.SIZE && currentPartBytes >= maxPartBytes && index < totalSegments - 1
                if (shouldSplitBySize) {
                    currentOut.flush()
                    currentOut.close()

                    val partLabel = "_part${partNumber.toString().padStart(2, '0')}"
                    lastUriString = savePartToMediaStore(
                        tempFile = currentTempFile,
                        displayName = "${safeName}${partLabel}.ts",
                        mimeType = "video/mp2t"
                    )
                    totalSaved += currentPartBytes

                    if (instantTempCleanup && currentTempFile.exists()) {
                        onProgress(
                            DownloadProgressUpdate(
                                status = DownloadStatus.CLEANING_TEMP,
                                progress = progressFraction.coerceIn(0f, 0.98f),
                                partsCompleted = partNumber,
                                partsTotal = partNumber + 1,
                                savedBytes = totalSaved,
                                tempReclaimedBytes = totalReclaimed,
                                lastPartPath = lastUriString
                            )
                        )
                        val tmpSize = currentTempFile.length()
                        if (currentTempFile.delete()) {
                            totalReclaimed += tmpSize
                        }
                    }

                    partNumber++
                    estimatedTotalParts = partNumber
                    currentTempFile = newTempFile(safeName, partNumber, "ts")
                    currentOut = FileOutputStream(currentTempFile)
                    currentPartBytes = 0L
                }
            }

            // Flush final part
            currentOut.flush()
            currentOut.close()
            if (currentPartBytes > 0L && currentTempFile.exists()) {
                val partLabel = if (partNumber > 1) "_part${partNumber.toString().padStart(2, '0')}" else ""
                lastUriString = savePartToMediaStore(
                    tempFile = currentTempFile,
                    displayName = "${safeName}${partLabel}.ts",
                    mimeType = "video/mp2t"
                )
                totalSaved += currentPartBytes
                if (instantTempCleanup) {
                    val tmpSize = currentTempFile.length()
                    if (currentTempFile.delete()) {
                        totalReclaimed += tmpSize
                    }
                }
            }
        } finally {
            runCatching { currentOut.close() }
            if (instantTempCleanup && currentTempFile.exists()) {
                val rem = currentTempFile.length()
                if (currentTempFile.delete()) {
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
            lastPartPath = lastUriString
        )
        onProgress(finalState)
        return finalState
    }

    private fun resolveBestMediaPlaylist(masterUrl: String): String {
        val req = Request.Builder()
            .url(masterUrl)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build()
        val body = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Could not fetch HLS playlist (HTTP ${resp.code}).")
            resp.body?.string().orEmpty()
        }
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
        return bestUrl ?: masterUrl
    }

    private fun fetchHlsSegments(mediaPlaylistUrl: String): List<HlsSegment> {
        val req = Request.Builder()
            .url(mediaPlaylistUrl)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .build()
        val body = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("Could not fetch media segments (HTTP ${resp.code}).")
            resp.body?.string().orEmpty()
        }
        val segments = mutableListOf<HlsSegment>()
        var lastDuration = 5.0
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("#EXTINF:")) {
                lastDuration = line.removePrefix("#EXTINF:")
                    .substringBefore(",")
                    .trim()
                    .toDoubleOrNull() ?: 5.0
            } else if (line.isNotBlank() && !line.startsWith("#")) {
                segments.add(
                    HlsSegment(
                        url = resolveRelativeUrl(mediaPlaylistUrl, line),
                        durationSeconds = lastDuration
                    )
                )
            }
        }
        return segments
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
        durationSeconds: Long,
        instantTempCleanup: Boolean,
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
            durationSeconds = durationSeconds
        )

        var totalSaved = 0L
        var totalReclaimed = 0L
        var lastUriString: String? = null
        val partsTotal = ranges.size.coerceAtLeast(1)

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
                    .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
                if (supportsRange && range.first >= 0 && range.second >= range.first) {
                    reqBuilder.header("Range", "bytes=${range.first}-${range.second}")
                }

                val expectedPartBytes = if (range.second >= range.first && range.first >= 0) {
                    (range.second - range.first) + 1L
                } else {
                    totalLength
                }

                var partWritten = 0L
                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful && response.code != 206) {
                        error("Server returned HTTP ${response.code} for part $partNumber.")
                    }
                    val body = response.body ?: error("Empty response stream for part $partNumber.")
                    body.byteStream().use { input ->
                        FileOutputStream(tempFile).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var lastReport = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                partWritten += read
                                val now = System.currentTimeMillis()
                                if (now - lastReport > 220L) {
                                    lastReport = now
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
                                            savedBytes = totalSaved + partWritten,
                                            tempReclaimedBytes = totalReclaimed,
                                            lastPartPath = lastUriString
                                        )
                                    )
                                }
                            }
                            output.flush()
                        }
                    }
                }

                val savedPath = savePartToMediaStore(
                    tempFile = tempFile,
                    displayName = "${safeName}${partLabel}.mp4",
                    mimeType = "video/mp4"
                )
                lastUriString = savedPath
                totalSaved += partWritten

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
                .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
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
                    val startByte = ((startSec.toDouble() / durationSeconds) * totalLength).toLong()
                        .coerceIn(0L, totalLength - 1L)
                    val endByte = ((endSec.toDouble() / durationSeconds) * totalLength).toLong()
                        .coerceIn(startByte, totalLength - 1L)
                    listOf(startByte to endByte)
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
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/VodGrab")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: return tempFile.absolutePath
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempFile).use { input ->
                    input.copyTo(out, bufferSize = 64 * 1024)
                }
            }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri.toString()
        } else {
            val outDir = File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "VodGrab")
                .apply { mkdirs() }
            val dest = File(outDir, displayName)
            tempFile.copyTo(dest, overwrite = true)
            dest.toURI().toString()
        }
    }
}
