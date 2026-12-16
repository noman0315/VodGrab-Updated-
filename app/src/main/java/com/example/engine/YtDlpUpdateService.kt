package com.example.engine

import com.example.data.CutMode
import com.example.data.YtDlpChannel
import com.example.data.YtDlpReleaseInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class YtDlpUpdateService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedEtag: String? = null

    @Volatile
    private var cachedRelease: YtDlpReleaseInfo? = null

    suspend fun checkLatestRelease(channel: YtDlpChannel): Result<YtDlpReleaseInfo> =
        withContext(Dispatchers.IO) {
            runCatching {
                val url = "https://api.github.com/repos/${channel.repoPath}/releases/latest"
                val builder = Request.Builder()
                    .url(url)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "ClipForge-Android-Optimizer")
                cachedEtag?.takeIf { cachedRelease?.channel == channel }?.let {
                    builder.header("If-None-Match", it)
                }

                client.newCall(builder.build()).execute().use { resp ->
                    if (resp.code == 304 && cachedRelease != null && cachedRelease?.channel == channel) {
                        return@runCatching cachedRelease!!.copy(checkedAtMillis = System.currentTimeMillis())
                    }
                    if (!resp.isSuccessful) {
                        error("Release check returned HTTP ${resp.code}.")
                    }
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val assets = json.optJSONArray("assets")
                    var binSize = 0L
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val asset = assets.optJSONObject(i) ?: continue
                            val name = asset.optString("name")
                            if (name == "yt-dlp" || name.endsWith(".whl")) {
                                binSize = asset.optLong("size", 0L)
                                break
                            }
                        }
                    }
                    val info = YtDlpReleaseInfo(
                        version = json.optString("tag_name", "unknown"),
                        channel = channel,
                        publishedAt = json.optString("published_at", "").take(10),
                        notes = json.optString("body", "Performance and extractor improvements.")
                            .lineSequence()
                            .filter { it.isNotBlank() }
                            .take(4)
                            .joinToString("\n"),
                        assetSizeBytes = binSize,
                        htmlUrl = json.optString("html_url", "https://github.com/${channel.repoPath}/releases")
                    )
                    cachedEtag = resp.header("ETag")
                    cachedRelease = info
                    info
                }
            }
        }

    fun buildOptimizedCommand(
        sourceUrl: String,
        cutMode: CutMode,
        maxPartSizeMb: Int,
        timeStart: String,
        timeEnd: String,
        segmentSeconds: Int,
        instantCleanup: Boolean
    ): String {
        val url = sourceUrl.trim().ifBlank { "<VIDEO_OR_CLIP_URL>" }
        val flags = mutableListOf(
            "yt-dlp",
            "--no-mtime",
            "--concurrent-fragments 8",
            "--retries 5",
            "--fragment-retries 5",
            "--rm-cache-dir"
        )
        if (instantCleanup) {
            flags += "--no-keep-fragments"
            flags += "--no-keep-video"
        }
        when (cutMode) {
            CutMode.NONE -> {
                flags += "-f \"bv*+ba/b\""
            }
            CutMode.SIZE -> {
                flags += "--max-filesize ${maxPartSizeMb}M"
                flags += "--downloader ffmpeg"
                flags += "--downloader-args \"ffmpeg:-fs ${maxPartSizeMb}M\""
            }
            CutMode.TIME -> {
                val safeStart = timeStart.trim().ifBlank { "00:00:00" }
                val safeEnd = timeEnd.trim().ifBlank { "00:05:00" }
                flags += "--download-sections \"*$safeStart-$safeEnd\""
                flags += "--force-keyframes-at-cuts"
                if (segmentSeconds > 0) {
                    flags += "--postprocessor-args \"ffmpeg:-f segment -segment_time $segmentSeconds -reset_timestamps 1\""
                }
            }
        }
        flags += "-o \"ClipForge_%(title).50s_part%(autonumber)02d.%(ext)s\""
        flags += "\"$url\""
        return flags.joinToString(" \\\n  ")
    }
}
