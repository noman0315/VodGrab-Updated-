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
                val tempFile = File(tempDir, "${safeName}${partLabel}_${System.currentTimeMillis()}.part.tmp")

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

                    // Atomically commit finished part into MediaStore Movies/VodGrab
                    val savedPath = savePartToMediaStore(
                        tempFile = tempFile,
                        displayName = "${safeName}${partLabel}.mp4"
                    )
                    lastUriString = savedPath
                    totalSaved += partWritten

                    // Immediately delete temp file for this part to free disk space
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
                    // Safety guarantee: never leave orphan temporary files behind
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
            finalState
        }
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

    private fun savePartToMediaStore(tempFile: File, displayName: String): String {
        val resolver = context.contentResolver
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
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
