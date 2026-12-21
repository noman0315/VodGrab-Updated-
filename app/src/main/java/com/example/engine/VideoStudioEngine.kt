package com.example.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.example.util.Formatters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class VideoMediaInfo(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val fps: Float,
    val bitrateBps: Long,
    val videoMime: String,
    val audioMime: String,
    val aspectLabel: String,
    val isPortrait: Boolean,
    val hasAudio: Boolean
) {
    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width}×${height}" else "Unknown"

    val durationSeconds: Long
        get() = (durationMs / 1000L).coerceAtLeast(0L)
}

enum class SocialPreset(
    val label: String,
    val subtitle: String,
    val targetMb: Int? = null,
    val maxSeconds: Int? = null
) {
    DISCORD_8("Discord 8 MB", "Free upload limit", targetMb = 8),
    WHATSAPP_16("WhatsApp 16 MB", "Chat media limit", targetMb = 16),
    DISCORD_25("Discord 25 MB", "Boosted / server limit", targetMb = 25),
    REELS_60("Reels 60s", "Instagram / TikTok cut", maxSeconds = 60),
    SHORTS_90("Shorts 90s", "Short-form highlight cut", maxSeconds = 90)
}

data class SocialPlanResult(
    val fitsWithoutSplit: Boolean,
    val partCount: Int,
    val estimatedPartMb: Double,
    val estimatedPartDurationSec: Long,
    val videoBitrateMbps: Double,
    val summary: String
)

class VideoStudioEngine(private val context: Context) {

    private val tempDir: File
        get() = File(context.cacheDir, "clipforge_studio_tmp").apply { mkdirs() }

    suspend fun inspectVideo(uri: Uri): Result<VideoMediaInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val (name, queriedSize) = queryDisplayNameAndSize(uri)
            val resolvedSize = if (queriedSize > 0L) {
                queriedSize
            } else {
                runCatching {
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.coerceAtLeast(0L) } ?: 0L
                }.getOrDefault(0L)
            }

            val retriever = MediaMetadataRetriever()
            var durationMs = 0L
            var rawW = 0
            var rawH = 0
            var rotation = 0
            var bitrate = 0L
            var retrieverFps = 0f

            try {
                retriever.setDataSource(context, uri)
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
                rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
                rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    retrieverFps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)?.toFloatOrNull() ?: 0f
                }
            } finally {
                runCatching { retriever.release() }
            }

            var videoMime = "Unknown"
            var audioMime = "None"
            var hasAudio = false
            var extractorFps = 0f

            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(context, uri, null)
                for (i in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                    if (mime.startsWith("video/") && videoMime == "Unknown") {
                        videoMime = formatCodecLabel(mime)
                        if (rawW == 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                            rawW = format.getInteger(MediaFormat.KEY_WIDTH)
                        }
                        if (rawH == 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                            rawH = format.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                            extractorFps = runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                                .getOrElse { runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(0f) }
                        }
                    } else if (mime.startsWith("audio/") && !hasAudio) {
                        hasAudio = true
                        audioMime = formatCodecLabel(mime)
                    }
                }
            } catch (_: Exception) {
                // Keep retriever metadata if extractor fails on unusual URI
            } finally {
                runCatching { extractor.release() }
            }

            val rotated = rotation == 90 || rotation == 270
            val dispW = if (rotated) rawH else rawW
            val dispH = if (rotated) rawW else rawH
            val finalFps = if (extractorFps > 1f) extractorFps else retrieverFps
            val finalBitrate = if (bitrate > 0L) {
                bitrate
            } else if (resolvedSize > 0L && durationMs > 0L) {
                (resolvedSize * 8L * 1000L) / durationMs
            } else {
                0L
            }

            VideoMediaInfo(
                uri = uri,
                displayName = name.ifBlank { "Selected Video" },
                sizeBytes = resolvedSize,
                durationMs = durationMs,
                width = dispW,
                height = dispH,
                rotation = rotation,
                fps = finalFps,
                bitrateBps = finalBitrate,
                videoMime = videoMime,
                audioMime = audioMime,
                aspectLabel = computeAspectRatioLabel(dispW, dispH),
                isPortrait = dispH > dispW && dispW > 0,
                hasAudio = hasAudio
            )
        }
    }

    suspend fun extractFrame(uri: Uri, timeUs: Long, maxWidthPx: Int = 960): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val safeTimeUs = timeUs.coerceAtLeast(0L)
            val raw = retriever.getFrameAtTime(safeTimeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(safeTimeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: return@withContext null
            scaleBitmapIfNeeded(raw, maxWidthPx)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    fun calculateSocialPlan(info: VideoMediaInfo, preset: SocialPreset): SocialPlanResult {
        val sizeMb = info.sizeBytes / (1024.0 * 1024.0)
        val durationSec = info.durationSeconds.coerceAtLeast(1L)
        val bitrateMbps = info.bitrateBps / 1_000_000.0

        val targetMb = preset.targetMb
        if (targetMb != null) {
            val safeTargetMb = targetMb * 0.94
            if (sizeMb <= targetMb && sizeMb > 0.0) {
                return SocialPlanResult(
                    fitsWithoutSplit = true,
                    partCount = 1,
                    estimatedPartMb = sizeMb,
                    estimatedPartDurationSec = durationSec,
                    videoBitrateMbps = bitrateMbps,
                    summary = "Fits ${preset.label} as-is (${String.format(Locale.US, "%.1f", sizeMb)} MB)."
                )
            }
            val parts = max(2, ceil(sizeMb / safeTargetMb).toInt())
            val partMb = sizeMb / parts
            val partDur = max(1L, durationSec / parts)
            return SocialPlanResult(
                fitsWithoutSplit = false,
                partCount = parts,
                estimatedPartMb = partMb,
                estimatedPartDurationSec = partDur,
                videoBitrateMbps = bitrateMbps,
                summary = "Split into $parts parts (~${String.format(Locale.US, "%.1f", partMb)} MB, ~${Formatters.formatDuration(partDur)} each)."
            )
        }

        val maxSec = preset.maxSeconds ?: 60
        if (durationSec <= maxSec) {
            return SocialPlanResult(
                fitsWithoutSplit = true,
                partCount = 1,
                estimatedPartMb = sizeMb,
                estimatedPartDurationSec = durationSec,
                videoBitrateMbps = bitrateMbps,
                summary = "Fits ${preset.label} (${Formatters.formatDuration(durationSec)} ≤ ${maxSec}s)."
            )
        }
        val parts = max(2, ceil(durationSec.toDouble() / maxSec.toDouble()).toInt())
        val partDur = max(1L, ceil(durationSec.toDouble() / parts.toDouble()).toLong())
        val partMb = sizeMb / parts
        return SocialPlanResult(
            fitsWithoutSplit = false,
            partCount = parts,
            estimatedPartMb = partMb,
            estimatedPartDurationSec = partDur,
            videoBitrateMbps = bitrateMbps,
            summary = "Split into $parts clips (~${Formatters.formatDuration(partDur)}, ~${String.format(Locale.US, "%.1f", partMb)} MB each)."
        )
    }

    suspend fun trimVideoLossless(
        uri: Uri,
        title: String,
        startMs: Long,
        endMs: Long,
        partNumber: Int = 1,
        fileTag: String = "trim",
        onProgress: suspend (Float) -> Unit = {}
    ): Result<SavedPartInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val safeStartMs = startMs.coerceAtLeast(0L)
            val safeEndMs = endMs.coerceAtLeast(safeStartMs + 500L)
            val tempOut = File(tempDir, "studio_${fileTag}_${System.currentTimeMillis()}_p$partNumber.mp4")

            try {
                val writtenSamples = remuxSegmentToMp4(
                    sourceUri = uri,
                    outputFile = tempOut,
                    startUs = safeStartMs * 1000L,
                    endUs = safeEndMs * 1000L,
                    includeVideo = true,
                    includeAudio = true,
                    onProgress = onProgress
                )
                if (writtenSamples <= 0 || !tempOut.exists() || tempOut.length() == 0L) {
                    throw IllegalStateException("No playable frames found in the selected range.")
                }

                val safeTitle = Formatters.sanitizeFileName(title.substringBeforeLast("."))
                val fileName = "${safeTitle}_${fileTag}_${safeStartMs / 1000}s-${safeEndMs / 1000}s.mp4"
                saveToMediaStoreVideo(tempOut, fileName, partNumber)
            } finally {
                if (tempOut.exists()) tempOut.delete()
            }
        }
    }

    suspend fun extractAudioLossless(
        uri: Uri,
        title: String,
        startMs: Long,
        endMs: Long,
        onProgress: suspend (Float) -> Unit = {}
    ): Result<SavedPartInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val safeStartMs = startMs.coerceAtLeast(0L)
            val safeEndMs = endMs.coerceAtLeast(safeStartMs + 500L)
            val tempOut = File(tempDir, "studio_audio_${System.currentTimeMillis()}.m4a")

            try {
                val writtenSamples = remuxSegmentToMp4(
                    sourceUri = uri,
                    outputFile = tempOut,
                    startUs = safeStartMs * 1000L,
                    endUs = safeEndMs * 1000L,
                    includeVideo = false,
                    includeAudio = true,
                    onProgress = onProgress
                )
                if (writtenSamples <= 0 || !tempOut.exists() || tempOut.length() == 0L) {
                    throw IllegalStateException("This video does not contain a compatible audio track (AAC/MP4).")
                }

                val safeTitle = Formatters.sanitizeFileName(title.substringBeforeLast("."))
                val fileName = "${safeTitle}_audio.m4a"
                saveToMediaStoreAudio(tempOut, fileName)
            } finally {
                if (tempOut.exists()) tempOut.delete()
            }
        }
    }

    suspend fun exportCoverFrame(
        uri: Uri,
        title: String,
        timeMs: Long
    ): Result<SavedPartInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val retriever = MediaMetadataRetriever()
            val bitmap = try {
                retriever.setDataSource(context, uri)
                val targetUs = timeMs.coerceAtLeast(0L) * 1000L
                retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: retriever.getFrameAtTime(targetUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: throw IllegalStateException("Could not decode frame at selected timestamp.")
            } finally {
                runCatching { retriever.release() }
            }

            val tempOut = File(tempDir, "studio_cover_${System.currentTimeMillis()}.jpg")
            try {
                FileOutputStream(tempOut).use { fos ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, fos)) {
                        throw IllegalStateException("Failed to encode JPEG cover image.")
                    }
                }
                val safeTitle = Formatters.sanitizeFileName(title.substringBeforeLast("."))
                val fileName = "${safeTitle}_cover_${timeMs / 1000}s.jpg"
                saveToMediaStoreImage(tempOut, fileName)
            } finally {
                bitmap.recycle()
                if (tempOut.exists()) tempOut.delete()
            }
        }
    }

    suspend fun splitForSocialPreset(
        info: VideoMediaInfo,
        preset: SocialPreset,
        onProgress: suspend (partIndex: Int, totalParts: Int, fraction: Float) -> Unit = { _, _, _ -> }
    ): Result<List<SavedPartInfo>> = withContext(Dispatchers.IO) {
        runCatching {
            val plan = calculateSocialPlan(info, preset)
            if (info.durationMs <= 1000L) {
                throw IllegalStateException("Video duration is too short to split.")
            }
            val totalParts = plan.partCount.coerceAtLeast(1)
            val partDurationMs = (info.durationMs.toDouble() / totalParts.toDouble()).toLong().coerceAtLeast(1000L)
            val saved = mutableListOf<SavedPartInfo>()
            val tag = preset.name.lowercase(Locale.US)

            for (idx in 0 until totalParts) {
                coroutineContext.ensureActive()
                val startMs = idx * partDurationMs
                val endMs = if (idx == totalParts - 1) info.durationMs else min(info.durationMs, (idx + 1) * partDurationMs)
                val partNum = idx + 1
                val partResult = trimVideoLossless(
                    uri = info.uri,
                    title = info.displayName,
                    startMs = startMs,
                    endMs = endMs,
                    partNumber = partNum,
                    fileTag = "${tag}_p$partNum",
                    onProgress = { frac ->
                        onProgress(partNum, totalParts, (idx + frac) / totalParts.toFloat())
                    }
                ).getOrThrow()
                saved.add(partResult)
            }
            saved
        }
    }

    private suspend fun remuxSegmentToMp4(
        sourceUri: Uri,
        outputFile: File,
        startUs: Long,
        endUs: Long,
        includeVideo: Boolean,
        includeAudio: Boolean,
        onProgress: suspend (Float) -> Unit
    ): Int {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var totalSamples = 0
        val rangeUs = (endUs - startUs).coerceAtLeast(1L)

        try {
            extractor.setDataSource(context, sourceUri, null)
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val trackMap = HashMap<Int, Int>()
            val lastPtsByTrack = HashMap<Int, Long>()
            var basePtsUs = -1L

            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                val wanted = (includeVideo && mime.startsWith("video/")) ||
                    (includeAudio && mime.startsWith("audio/"))
                if (!wanted) continue

                val muxIdx = runCatching { muxer.addTrack(format) }.getOrNull() ?: continue
                extractor.selectTrack(i)
                trackMap[i] = muxIdx
            }

            if (trackMap.isEmpty()) {
                return 0
            }

            // Try preserving orientation metadata on video exports
            if (includeVideo) {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, sourceUri)
                    val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                    if (rot in listOf(90, 180, 270)) {
                        muxer.setOrientationHint(rot)
                    }
                } catch (_: Exception) {
                } finally {
                    runCatching { retriever.release() }
                }
            }

            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            muxer.start()
            muxerStarted = true

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            var lastReportMs = 0L

            while (true) {
                coroutineContext.ensureActive()
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val sampleTime = extractor.sampleTime
                if (sampleTime > endUs) {
                    break
                }

                val srcTrack = extractor.sampleTrackIndex
                val dstTrack = trackMap[srcTrack]
                if (dstTrack != null) {
                    if (basePtsUs < 0L) {
                        basePtsUs = sampleTime
                    }
                    var relPts = (sampleTime - basePtsUs).coerceAtLeast(0L)
                    val prevPts = lastPtsByTrack[dstTrack]
                    if (prevPts != null && relPts <= prevPts) {
                        relPts = prevPts + 1L
                    }
                    lastPtsByTrack[dstTrack] = relPts

                    bufferInfo.offset = 0
                    bufferInfo.size = sampleSize
                    bufferInfo.presentationTimeUs = relPts
                    bufferInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }

                    runCatching {
                        muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                        totalSamples++
                    }

                    val now = System.currentTimeMillis()
                    if (now - lastReportMs >= 120L) {
                        lastReportMs = now
                        val progress = ((sampleTime - startUs).toFloat() / rangeUs.toFloat()).coerceIn(0f, 1f)
                        onProgress(progress)
                    }
                }

                if (!extractor.advance()) break
            }
            onProgress(1f)
        } finally {
            if (muxerStarted) {
                runCatching { muxer?.stop() }
            }
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
        return totalSamples
    }

    private fun saveToMediaStoreVideo(sourceFile: File, displayName: String, partNumber: Int): SavedPartInfo {
        val resolver = context.contentResolver
        val size = sourceFile.length()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/ClipForge")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore video entry.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Could not open output stream for video.")
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = "Movies/ClipForge/$displayName",
                contentUri = uri.toString(),
                sizeBytes = size,
                formatLabel = "MP4",
                partNumber = partNumber
            )
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "ClipForge").apply { mkdirs() }
            val dest = File(dir, displayName)
            sourceFile.copyTo(dest, overwrite = true)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = dest.absolutePath,
                contentUri = Uri.fromFile(dest).toString(),
                sizeBytes = size,
                formatLabel = "MP4",
                partNumber = partNumber
            )
        }
    }

    private fun saveToMediaStoreAudio(sourceFile: File, displayName: String): SavedPartInfo {
        val resolver = context.contentResolver
        val size = sourceFile.length()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
                put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/ClipForge")
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore audio entry.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Could not open output stream for audio.")
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = "Music/ClipForge/$displayName",
                contentUri = uri.toString(),
                sizeBytes = size,
                formatLabel = "M4A",
                partNumber = 1
            )
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "ClipForge").apply { mkdirs() }
            val dest = File(dir, displayName)
            sourceFile.copyTo(dest, overwrite = true)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = dest.absolutePath,
                contentUri = Uri.fromFile(dest).toString(),
                sizeBytes = size,
                formatLabel = "M4A",
                partNumber = 1
            )
        }
    }

    private fun saveToMediaStoreImage(sourceFile: File, displayName: String): SavedPartInfo {
        val resolver = context.contentResolver
        val size = sourceFile.length()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/ClipForge")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create MediaStore image entry.")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(sourceFile).use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("Could not open output stream for cover frame.")
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = "Pictures/ClipForge/$displayName",
                contentUri = uri.toString(),
                sizeBytes = size,
                formatLabel = "JPG",
                partNumber = 1
            )
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "ClipForge").apply { mkdirs() }
            val dest = File(dir, displayName)
            sourceFile.copyTo(dest, overwrite = true)
            return SavedPartInfo(
                fileName = displayName,
                locationPath = dest.absolutePath,
                contentUri = Uri.fromFile(dest).toString(),
                sizeBytes = size,
                formatLabel = "JPG",
                partNumber = 1
            )
        }
    }

    private fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = ""
        var size = 0L
        runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx).orEmpty()
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        return name to size
    }

    private fun formatCodecLabel(mime: String): String = when (mime.lowercase(Locale.US)) {
        "video/avc" -> "H.264"
        "video/hevc" -> "HEVC/H.265"
        "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/av01" -> "AV1"
        "audio/mp4a-latm" -> "AAC"
        "audio/opus" -> "Opus"
        "audio/mpeg" -> "MP3"
        "audio/flac" -> "FLAC"
        else -> mime.substringAfter("/").uppercase(Locale.US)
    }

    private fun computeAspectRatioLabel(w: Int, h: Int): String {
        if (w <= 0 || h <= 0) return "—"
        val ratio = w.toFloat() / h.toFloat()
        return when {
            kotlin.math.abs(ratio - 16f / 9f) < 0.08f -> "16:9"
            kotlin.math.abs(ratio - 9f / 16f) < 0.08f -> "9:16"
            kotlin.math.abs(ratio - 1f) < 0.06f -> "1:1"
            kotlin.math.abs(ratio - 4f / 3f) < 0.08f -> "4:3"
            kotlin.math.abs(ratio - 3f / 4f) < 0.08f -> "3:4"
            kotlin.math.abs(ratio - 21f / 9f) < 0.12f -> "21:9"
            else -> {
                val g = gcd(w, h)
                "${w / g}:${h / g}"
            }
        }
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = a
        var y = b
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return x.coerceAtLeast(1)
    }

    private fun scaleBitmapIfNeeded(bitmap: Bitmap, maxWidthPx: Int): Bitmap {
        if (bitmap.width <= maxWidthPx || maxWidthPx <= 0) return bitmap
        val ratio = maxWidthPx.toFloat() / bitmap.width.toFloat()
        val targetH = (bitmap.height * ratio).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(bitmap, maxWidthPx, targetH, true)
        if (scaled !== bitmap) bitmap.recycle()
        return scaled
    }
}
