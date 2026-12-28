package com.example.engine

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Persists per-download progress checkpoints so any interrupted HLS or direct
 * HTTP download resumes cleanly from the exact segment / byte offset instead of
 * restarting from zero.
 */
data class DownloadCheckpoint(
    val jobId: Long,
    val isHls: Boolean,
    val mediaPlaylistUrl: String = "",
    val resolvedQualityLabel: String = "",
    val partNumber: Int = 1,
    val totalSaved: Long = 0L,
    val totalReclaimed: Long = 0L,
    val lastUriString: String? = null,
    val currentPartBytes: Long = 0L,
    val currentPartDuration: Double = 0.0,
    val downloadedSegmentCount: Int = 0,
    val hasInitMap: Boolean = false,
    val directPartIndex: Int = 0,
    val totalLength: Long = 0L,
    val initialSegmentTotal: Int = 0,
    val rawDownloadedBytes: Long = 0L,
    val lastSegmentKey: String = "",
    val playlistHasEndList: Boolean = false
)

class DownloadCheckpointStore(context: Context) {

    val baseTempDir: File = File(context.cacheDir, "vodgrab_tmp").apply { mkdirs() }

    fun jobDir(jobId: Long): File = File(baseTempDir, "job_$jobId").apply { mkdirs() }

    fun checkpointFile(jobId: Long): File = File(jobDir(jobId), "checkpoint.json")

    fun seenSegmentsFile(jobId: Long): File = File(jobDir(jobId), "seen_segments.txt")

    fun playlistCacheFile(jobId: Long): File = File(jobDir(jobId), "playlist_cache.m3u8")

    fun initMapFile(jobId: Long): File = File(jobDir(jobId), "init_map.bin")

    fun activePartFile(jobId: Long, partNumber: Int, ext: String): File {
        return File(jobDir(jobId), "active_part_${partNumber.toString().padStart(2, '0')}.$ext.tmp")
    }

    fun load(jobId: Long): DownloadCheckpoint? {
        if (jobId <= 0L) return null
        val file = checkpointFile(jobId)
        if (!file.exists()) return null
        return runCatching {
            val json = JSONObject(file.readText())
            DownloadCheckpoint(
                jobId = jobId,
                isHls = json.optBoolean("isHls", true),
                mediaPlaylistUrl = json.optString("mediaPlaylistUrl", ""),
                resolvedQualityLabel = json.optString("resolvedQualityLabel", ""),
                partNumber = json.optInt("partNumber", 1).coerceAtLeast(1),
                totalSaved = json.optLong("totalSaved", 0L).coerceAtLeast(0L),
                totalReclaimed = json.optLong("totalReclaimed", 0L).coerceAtLeast(0L),
                lastUriString = json.optString("lastUriString", "").takeIf { it.isNotBlank() },
                currentPartBytes = json.optLong("currentPartBytes", 0L).coerceAtLeast(0L),
                currentPartDuration = json.optDouble("currentPartDuration", 0.0).coerceAtLeast(0.0),
                downloadedSegmentCount = json.optInt("downloadedSegmentCount", 0).coerceAtLeast(0),
                hasInitMap = json.optBoolean("hasInitMap", false),
                directPartIndex = json.optInt("directPartIndex", 0).coerceAtLeast(0),
                totalLength = json.optLong("totalLength", 0L).coerceAtLeast(0L),
                initialSegmentTotal = json.optInt("initialSegmentTotal", 0).coerceAtLeast(0),
                rawDownloadedBytes = json.optLong("rawDownloadedBytes", 0L).coerceAtLeast(0L),
                lastSegmentKey = json.optString("lastSegmentKey", ""),
                playlistHasEndList = json.optBoolean("playlistHasEndList", false)
            )
        }.getOrNull()
    }

    fun save(checkpoint: DownloadCheckpoint) {
        if (checkpoint.jobId <= 0L) return
        runCatching {
            val json = JSONObject().apply {
                put("isHls", checkpoint.isHls)
                put("mediaPlaylistUrl", checkpoint.mediaPlaylistUrl)
                put("resolvedQualityLabel", checkpoint.resolvedQualityLabel)
                put("partNumber", checkpoint.partNumber)
                put("totalSaved", checkpoint.totalSaved)
                put("totalReclaimed", checkpoint.totalReclaimed)
                put("lastUriString", checkpoint.lastUriString.orEmpty())
                put("currentPartBytes", checkpoint.currentPartBytes)
                put("currentPartDuration", checkpoint.currentPartDuration)
                put("downloadedSegmentCount", checkpoint.downloadedSegmentCount)
                put("hasInitMap", checkpoint.hasInitMap)
                put("directPartIndex", checkpoint.directPartIndex)
                put("totalLength", checkpoint.totalLength)
                put("initialSegmentTotal", checkpoint.initialSegmentTotal)
                put("rawDownloadedBytes", checkpoint.rawDownloadedBytes)
                put("lastSegmentKey", checkpoint.lastSegmentKey)
                put("playlistHasEndList", checkpoint.playlistHasEndList)
            }
            val tmp = File(jobDir(checkpoint.jobId), "checkpoint.json.tmp")
            tmp.writeText(json.toString())
            tmp.renameTo(checkpointFile(checkpoint.jobId))
        }
    }

    fun loadSeenSegments(jobId: Long): LinkedHashSet<String> {
        val set = LinkedHashSet<String>()
        if (jobId <= 0L) return set
        val file = seenSegmentsFile(jobId)
        if (!file.exists()) return set
        runCatching {
            file.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    set.add(trimmed)
                    set.add(DownloadRules.canonicalSegmentKey(trimmed))
                }
            }
        }
        return set
    }

    fun appendSeenSegment(jobId: Long, url: String) {
        if (jobId <= 0L) return
        runCatching {
            seenSegmentsFile(jobId).appendText("$url\n")
        }
    }

    fun appendSeenSegments(jobId: Long, keys: Collection<String>) {
        if (jobId <= 0L || keys.isEmpty()) return
        runCatching {
            val payload = buildString(keys.size * 24) {
                for (k in keys) {
                    append(k)
                    append('\n')
                }
            }
            seenSegmentsFile(jobId).appendText(payload)
        }
    }

    fun savePlaylistCache(jobId: Long, playlistBody: String) {
        if (jobId <= 0L || playlistBody.isBlank()) return
        runCatching {
            val tmp = File(jobDir(jobId), "playlist_cache.m3u8.tmp")
            tmp.writeText(playlistBody)
            tmp.renameTo(playlistCacheFile(jobId))
        }
    }

    fun loadPlaylistCache(jobId: Long): String? {
        if (jobId <= 0L) return null
        val file = playlistCacheFile(jobId)
        return if (file.exists() && file.length() > 0L) {
            runCatching { file.readText() }.getOrNull()?.takeIf { it.isNotBlank() }
        } else null
    }

    fun saveInitMap(jobId: Long, bytes: ByteArray) {
        if (jobId <= 0L) return
        runCatching {
            initMapFile(jobId).writeBytes(bytes)
        }
    }

    fun loadInitMap(jobId: Long): ByteArray? {
        if (jobId <= 0L) return null
        val file = initMapFile(jobId)
        return if (file.exists() && file.length() > 0L) runCatching { file.readBytes() }.getOrNull() else null
    }

    fun clearJob(jobId: Long): Long {
        if (jobId <= 0L) return 0L
        val dir = File(baseTempDir, "job_$jobId")
        if (!dir.exists()) return 0L
        val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        dir.deleteRecursively()
        return bytes
    }

    fun totalCacheSizeBytes(): Long {
        return baseTempDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    fun purgeAll(): Long {
        var deletedBytes = 0L
        baseTempDir.listFiles()?.forEach { file ->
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
}
