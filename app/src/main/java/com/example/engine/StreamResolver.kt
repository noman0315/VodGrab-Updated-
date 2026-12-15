package com.example.engine

import com.example.data.ClipItem
import com.example.data.MediaPreviewInfo
import com.example.data.PlatformType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

class StreamResolver {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val twitchClientId = "kimne78kx3ncx6brgo4mv6wki5h1ko"

    fun detectPlatform(url: String): PlatformType {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains("twitch.tv") || lower.contains("clips.twitch.tv") -> PlatformType.TWITCH
            lower.contains("kick.com") -> PlatformType.KICK
            lower.contains(".m3u8") -> PlatformType.HLS
            else -> PlatformType.DIRECT
        }
    }

    suspend fun resolvePreview(rawUrl: String): Result<MediaPreviewInfo> = withContext(Dispatchers.IO) {
        runCatching {
            val url = rawUrl.trim()
            require(url.startsWith("http://") || url.startsWith("https://")) {
                "Please enter a valid http:// or https:// URL."
            }
            when (detectPlatform(url)) {
                PlatformType.TWITCH -> resolveTwitch(url)
                PlatformType.KICK -> resolveKick(url)
                PlatformType.HLS -> resolveDirectOrHls(url, PlatformType.HLS)
                PlatformType.DIRECT -> resolveDirectOrHls(url, PlatformType.DIRECT)
            }
        }
    }

    suspend fun fetchChannelClips(
        platform: PlatformType,
        channelOrUrl: String
    ): Result<List<ClipItem>> = withContext(Dispatchers.IO) {
        runCatching {
            val cleaned = channelOrUrl.trim()
            require(cleaned.isNotBlank()) { "Enter a channel name or clip URL." }
            val slug = extractChannelSlug(cleaned)
            when (platform) {
                PlatformType.TWITCH -> fetchTwitchClips(slug)
                PlatformType.KICK -> fetchKickClips(slug)
                else -> emptyList()
            }
        }
    }

    private fun extractChannelSlug(input: String): String {
        val trimmed = input.trim().trimEnd('/')
        if (!trimmed.startsWith("http")) return trimmed.removePrefix("@").lowercase(Locale.US)
        return runCatching {
            val pathSegments = URI(trimmed).path.split("/").filter { it.isNotBlank() }
            pathSegments.firstOrNull { it != "video" && it != "videos" && it != "clip" }
                ?.lowercase(Locale.US)
                ?: trimmed
        }.getOrDefault(trimmed)
    }

    private fun resolveTwitch(url: String): MediaPreviewInfo {
        val clipSlug = extractTwitchClipSlug(url)
        if (clipSlug != null) {
            val query = JSONObject().apply {
                put("query", """
                    query {
                      clip(slug: "$clipSlug") {
                        id
                        title
                        durationSeconds
                        thumbnailURL
                        broadcaster { displayName }
                        videoQualities { quality sourceURL }
                      }
                    }
                """.trimIndent())
            }
            val body = postTwitchGql(query)
            val clipObj = body.optJSONObject("data")?.optJSONObject("clip")
            if (clipObj != null) {
                val qualities = clipObj.optJSONArray("videoQualities")
                val best = qualities?.optJSONObject(0)
                val qualityLabel = best?.optString("quality")?.let { "${it}p" } ?: "1080p"
                val streamUrl = best?.optString("sourceURL")?.takeIf { it.isNotBlank() }
                val duration = clipObj.optLong("durationSeconds", 30L)
                return MediaPreviewInfo(
                    sourceUrl = url,
                    title = clipObj.optString("title", "Twitch Clip"),
                    channel = clipObj.optJSONObject("broadcaster")?.optString("displayName", "Twitch") ?: "Twitch",
                    platform = PlatformType.TWITCH,
                    durationSeconds = duration,
                    estimatedSizeBytes = duration * 750_000L,
                    resolution = qualityLabel,
                    thumbnailUrl = clipObj.optString("thumbnailURL").takeIf { it.isNotBlank() },
                    streamUrl = streamUrl,
                    isClip = true
                )
            }
        }

        val vodId = Regex("videos/(\\d+)").find(url)?.groupValues?.getOrNull(1)
        if (vodId != null) {
            val query = JSONObject().apply {
                put("query", """
                    query {
                      video(id: "$vodId") {
                        id
                        title
                        lengthSeconds
                        previewThumbnailURL(width: 640, height: 360)
                        owner { displayName }
                      }
                    }
                """.trimIndent())
            }
            val body = postTwitchGql(query)
            val video = body.optJSONObject("data")?.optJSONObject("video")
            if (video != null) {
                val duration = video.optLong("lengthSeconds", 0L)
                return MediaPreviewInfo(
                    sourceUrl = url,
                    title = video.optString("title", "Twitch VOD #$vodId"),
                    channel = video.optJSONObject("owner")?.optString("displayName", "Twitch") ?: "Twitch",
                    platform = PlatformType.TWITCH,
                    durationSeconds = duration,
                    estimatedSizeBytes = duration * 900_000L,
                    resolution = "1080p60",
                    thumbnailUrl = video.optString("previewThumbnailURL").takeIf { it.isNotBlank() },
                    streamUrl = null,
                    isClip = false
                )
            }
        }

        return MediaPreviewInfo(
            sourceUrl = url,
            title = "Twitch Stream / VOD",
            channel = extractChannelSlug(url),
            platform = PlatformType.TWITCH,
            durationSeconds = 0L,
            estimatedSizeBytes = 0L,
            resolution = "Source",
            thumbnailUrl = null,
            streamUrl = null
        )
    }

    private fun fetchTwitchClips(channelSlug: String): List<ClipItem> {
        val query = JSONObject().apply {
            put("query", """
                query {
                  user(login: "$channelSlug") {
                    displayName
                    clips(first: 15, criteria: { period: LAST_WEEK }) {
                      edges {
                        node {
                          id
                          slug
                          title
                          viewCount
                          durationSeconds
                          thumbnailURL
                          url
                          createdAt
                          curator { displayName }
                          videoQualities { sourceURL }
                        }
                      }
                    }
                  }
                }
            """.trimIndent())
        }
        val body = postTwitchGql(query)
        val user = body.optJSONObject("data")?.optJSONObject("user") ?: return emptyList()
        val displayName = user.optString("displayName", channelSlug)
        val edges = user.optJSONObject("clips")?.optJSONArray("edges") ?: JSONArray()
        val list = mutableListOf<ClipItem>()
        for (i in 0 until edges.length()) {
            val node = edges.optJSONObject(i)?.optJSONObject("node") ?: continue
            val qualities = node.optJSONArray("videoQualities")
            val playback = qualities?.optJSONObject(0)?.optString("sourceURL")?.takeIf { it.isNotBlank() }
            list.add(
                ClipItem(
                    id = node.optString("slug", node.optString("id")),
                    title = node.optString("title", "Untitled Clip"),
                    creator = node.optJSONObject("curator")?.optString("displayName", "Viewer") ?: "Viewer",
                    channel = displayName,
                    platform = PlatformType.TWITCH,
                    durationSeconds = node.optLong("durationSeconds", 30L),
                    viewCount = node.optLong("viewCount", 0L),
                    thumbnailUrl = node.optString("thumbnailURL").takeIf { it.isNotBlank() },
                    clipUrl = node.optString("url", "https://clips.twitch.tv/${node.optString("slug")}"),
                    playbackUrl = playback,
                    createdAt = node.optString("createdAt", "").take(10)
                )
            )
        }
        return list
    }

    private fun postTwitchGql(payload: JSONObject): JSONObject {
        val request = Request.Builder()
            .url("https://gql.twitch.tv/gql")
            .header("Client-ID", twitchClientId)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            return if (resp.isSuccessful && raw.startsWith("{")) JSONObject(raw) else JSONObject()
        }
    }

    private fun resolveKick(url: String): MediaPreviewInfo {
        val clipId = Regex("[?&]clip=([\\w\\-]+)").find(url)?.groupValues?.getOrNull(1)
            ?: Regex("clips/([\\w\\-]+)").find(url)?.groupValues?.getOrNull(1)
        if (clipId != null) {
            val request = Request.Builder()
                .url("https://kick.com/api/v2/clips/$clipId")
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
                .build()
            client.newCall(request).execute().use { resp ->
                if (resp.isSuccessful) {
                    val clip = JSONObject(resp.body?.string().orEmpty()).optJSONObject("clip")
                    if (clip != null) {
                        val duration = clip.optLong("duration", 30L)
                        return MediaPreviewInfo(
                            sourceUrl = url,
                            title = clip.optString("title", "Kick Clip"),
                            channel = clip.optJSONObject("channel")?.optString("username", "Kick") ?: "Kick",
                            platform = PlatformType.KICK,
                            durationSeconds = duration,
                            estimatedSizeBytes = duration * 700_000L,
                            resolution = "1080p",
                            thumbnailUrl = clip.optString("thumbnail_url").takeIf { it.isNotBlank() },
                            streamUrl = clip.optString("clip_url").takeIf { it.isNotBlank() },
                            isClip = true
                        )
                    }
                }
            }
        }

        val slug = extractChannelSlug(url)
        return MediaPreviewInfo(
            sourceUrl = url,
            title = "Kick Stream / VOD",
            channel = slug,
            platform = PlatformType.KICK,
            durationSeconds = 0L,
            estimatedSizeBytes = 0L,
            resolution = "1080p60",
            thumbnailUrl = null,
            streamUrl = null
        )
    }

    private fun fetchKickClips(channelSlug: String): List<ClipItem> {
        val request = Request.Builder()
            .url("https://kick.com/api/v2/channels/$channelSlug/clips?cursor=0&sort=view&time=week")
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
            .build()
        client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            val root = JSONObject(resp.body?.string().orEmpty())
            val clips = root.optJSONArray("clips") ?: JSONArray()
            val list = mutableListOf<ClipItem>()
            for (i in 0 until clips.length()) {
                val obj = clips.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                list.add(
                    ClipItem(
                        id = id,
                        title = obj.optString("title", "Kick Clip"),
                        creator = obj.optJSONObject("creator")?.optString("username", "Viewer") ?: "Viewer",
                        channel = obj.optJSONObject("channel")?.optString("username", channelSlug) ?: channelSlug,
                        platform = PlatformType.KICK,
                        durationSeconds = obj.optLong("duration", 30L),
                        viewCount = obj.optLong("views", 0L),
                        thumbnailUrl = obj.optString("thumbnail_url").takeIf { it.isNotBlank() },
                        clipUrl = "https://kick.com/$channelSlug?clip=$id",
                        playbackUrl = obj.optString("clip_url").takeIf { it.isNotBlank() },
                        createdAt = obj.optString("created_at", "").take(10)
                    )
                )
            }
            return list
        }
    }

    private fun resolveDirectOrHls(url: String, platform: PlatformType): MediaPreviewInfo {
        val headRequest = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
            .build()
        var contentLength = 0L
        var mimeType = ""
        runCatching {
            client.newCall(headRequest).execute().use { resp ->
                contentLength = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                mimeType = resp.header("Content-Type").orEmpty()
            }
        }
        val uriName = runCatching {
            URI(url).path.substringAfterLast("/").takeIf { it.isNotBlank() }
        }.getOrNull() ?: if (platform == PlatformType.HLS) "HLS Stream" else "Video File"

        return MediaPreviewInfo(
            sourceUrl = url,
            title = uriName,
            channel = if (mimeType.isNotBlank()) mimeType.substringBefore(";") else platform.displayName,
            platform = platform,
            durationSeconds = 0L,
            estimatedSizeBytes = contentLength,
            resolution = if (platform == PlatformType.HLS) "Adaptive" else "Original",
            thumbnailUrl = null,
            streamUrl = url,
            isClip = false
        )
    }

    private fun extractTwitchClipSlug(url: String): String? {
        return Regex("clips\\.twitch\\.tv/([\\w\\-]+)").find(url)?.groupValues?.getOrNull(1)
            ?: Regex("twitch\\.tv/[^/]+/clip/([\\w\\-]+)").find(url)?.groupValues?.getOrNull(1)
    }
}
