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
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class StreamResolver {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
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
        // 1. Twitch Clip resolution (signed direct MP4 URL)
        val clipSlug = extractTwitchClipSlug(url)
        if (clipSlug != null) {
            val clipQuery = JSONObject().apply {
                put("query", """
                    query {
                      clip(slug: "$clipSlug") {
                        id
                        title
                        durationSeconds
                        thumbnailURL
                        broadcaster { displayName }
                        videoQualities { quality sourceURL }
                        playbackAccessToken(params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }) {
                          signature
                          value
                        }
                      }
                    }
                """.trimIndent())
            }
            val body = postTwitchGql(clipQuery)
            val clipObj = body.optJSONObject("data")?.optJSONObject("clip")
            if (clipObj != null) {
                val qualities = clipObj.optJSONArray("videoQualities")
                val best = qualities?.optJSONObject(0)
                val qualityLabel = best?.optString("quality")?.let { "${it}p" } ?: "1080p"
                val baseSourceUrl = best?.optString("sourceURL")?.takeIf { it.isNotBlank() }
                val tokenObj = clipObj.optJSONObject("playbackAccessToken")
                val sig = tokenObj?.optString("signature").orEmpty()
                val tokenVal = tokenObj?.optString("value").orEmpty()
                val signedClipUrl = if (baseSourceUrl != null && sig.isNotBlank() && tokenVal.isNotBlank()) {
                    val encodedToken = URLEncoder.encode(tokenVal, "UTF-8")
                    val sep = if (baseSourceUrl.contains("?")) "&" else "?"
                    "$baseSourceUrl${sep}sig=$sig&token=$encodedToken"
                } else {
                    baseSourceUrl
                }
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
                    streamUrl = signedClipUrl,
                    isClip = true
                )
            }
        }

        // 2. Twitch VOD resolution (real signed HLS .m3u8 URL from usher.ttvnw.net)
        val vodId = Regex("videos/(\\d+)").find(url)?.groupValues?.getOrNull(1)
        if (vodId != null) {
            val vodQuery = JSONObject().apply {
                put("query", """
                    query {
                      video(id: "$vodId") {
                        id
                        title
                        lengthSeconds
                        previewThumbnailURL(width: 640, height: 360)
                        owner { displayName }
                      }
                      videoPlaybackAccessToken(
                        id: "$vodId",
                        params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }
                      ) {
                        value
                        signature
                      }
                    }
                """.trimIndent())
            }
            val body = postTwitchGql(vodQuery)
            val data = body.optJSONObject("data")
            val video = data?.optJSONObject("video")
            val accessToken = data?.optJSONObject("videoPlaybackAccessToken")
            val tokenValue = accessToken?.optString("value").orEmpty()
            val sig = accessToken?.optString("signature").orEmpty()

            val hlsUrl = if (tokenValue.isNotBlank() && sig.isNotBlank()) {
                val encodedToken = URLEncoder.encode(tokenValue, "UTF-8")
                "https://usher.ttvnw.net/vod/$vodId.m3u8?allow_source=true&allow_audio_only=true&fast_bread=true&p=${(100000..999999).random()}&player=twitchweb&sig=$sig&token=$encodedToken"
            } else {
                null
            }

            if (video != null) {
                val duration = video.optLong("lengthSeconds", 0L)
                return MediaPreviewInfo(
                    sourceUrl = url,
                    title = video.optString("title", "Twitch VOD #$vodId"),
                    channel = video.optJSONObject("owner")?.optString("displayName", "Twitch") ?: "Twitch",
                    platform = PlatformType.TWITCH,
                    durationSeconds = duration,
                    estimatedSizeBytes = duration * 850_000L,
                    resolution = "1080p60 HLS",
                    thumbnailUrl = video.optString("previewThumbnailURL").takeIf { it.isNotBlank() },
                    streamUrl = hlsUrl,
                    isClip = false
                )
            }
        }

        // 3. Twitch Live Channel resolution — with automatic fallback to latest VOD / Clip if offline
        val channelLogin = extractChannelSlug(url)
        if (channelLogin.isNotBlank()) {
            val liveQuery = JSONObject().apply {
                put("query", """
                    query {
                      user(login: "$channelLogin") {
                        displayName
                        stream {
                          title
                          previewImageURL(width: 640, height: 360)
                        }
                        videos(first: 1, type: ARCHIVE, sort: TIME) {
                          edges {
                            node {
                              id
                              title
                              lengthSeconds
                              previewThumbnailURL(width: 640, height: 360)
                            }
                          }
                        }
                        clips(first: 1, criteria: { period: LAST_WEEK }) {
                          edges {
                            node {
                              slug
                              title
                              durationSeconds
                              thumbnailURL
                              videoQualities { sourceURL }
                              playbackAccessToken(params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }) {
                                signature
                                value
                              }
                            }
                          }
                        }
                      }
                      streamPlaybackAccessToken(
                        channelName: "$channelLogin",
                        params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }
                      ) {
                        value
                        signature
                      }
                    }
                """.trimIndent())
            }
            val body = postTwitchGql(liveQuery)
            val data = body.optJSONObject("data")
            val user = data?.optJSONObject("user")
            val displayName = user?.optString("displayName", channelLogin) ?: channelLogin
            val stream = user?.optJSONObject("stream")

            // 3a. If live right now, prefer the active ARCHIVE VOD (starts from 00:00:00!)
            // and fall back to live-edge HLS only if VOD archiving is disabled.
            if (stream != null) {
                val latestVod = user.optJSONObject("videos")
                    ?.optJSONArray("edges")
                    ?.optJSONObject(0)
                    ?.optJSONObject("node")
                val latestVodId = latestVod?.optString("id")?.takeIf { it.isNotBlank() }
                if (latestVodId != null) {
                    val vodTokenQuery = JSONObject().apply {
                        put("query", """
                            query {
                              videoPlaybackAccessToken(
                                id: "$latestVodId",
                                params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }
                              ) {
                                value
                                signature
                              }
                            }
                        """.trimIndent())
                    }
                    val vodTokenBody = postTwitchGql(vodTokenQuery)
                    val vodToken = vodTokenBody.optJSONObject("data")?.optJSONObject("videoPlaybackAccessToken")
                    val vTokenVal = vodToken?.optString("value").orEmpty()
                    val vSig = vodToken?.optString("signature").orEmpty()
                    val liveFromStartUrl = if (vTokenVal.isNotBlank() && vSig.isNotBlank()) {
                        val encodedToken = URLEncoder.encode(vTokenVal, "UTF-8")
                        "https://usher.ttvnw.net/vod/$latestVodId.m3u8?allow_source=true&allow_audio_only=true&fast_bread=true&p=${(100000..999999).random()}&player=twitchweb&sig=$vSig&token=$encodedToken"
                    } else null
                    if (liveFromStartUrl != null) {
                        val duration = latestVod.optLong("lengthSeconds", 0L)
                        return MediaPreviewInfo(
                            sourceUrl = "https://www.twitch.tv/videos/$latestVodId",
                            title = stream.optString("title", latestVod.optString("title", "$displayName Live Stream")),
                            channel = displayName,
                            platform = PlatformType.TWITCH,
                            durationSeconds = duration,
                            estimatedSizeBytes = duration * 850_000L,
                            resolution = "Live From Start",
                            thumbnailUrl = stream.optString("previewImageURL")
                                .takeIf { it.isNotBlank() }
                                ?: latestVod.optString("previewThumbnailURL").takeIf { it.isNotBlank() },
                            streamUrl = liveFromStartUrl,
                            isClip = false
                        )
                    }
                }

                // Fallback: streamer has VOD archiving disabled -> download live-edge HLS
                val accessToken = data.optJSONObject("streamPlaybackAccessToken")
                val tokenValue = accessToken?.optString("value").orEmpty()
                val sig = accessToken?.optString("signature").orEmpty()
                val liveHlsUrl = if (tokenValue.isNotBlank() && sig.isNotBlank()) {
                    val encodedToken = URLEncoder.encode(tokenValue, "UTF-8")
                    "https://usher.ttvnw.net/api/channel/hls/$channelLogin.m3u8?allow_source=true&fast_bread=true&p=${(100000..999999).random()}&sig=$sig&token=$encodedToken"
                } else null
                if (liveHlsUrl != null) {
                    return MediaPreviewInfo(
                        sourceUrl = url,
                        title = stream.optString("title", "$displayName Live Stream"),
                        channel = displayName,
                        platform = PlatformType.TWITCH,
                        durationSeconds = 0L,
                        estimatedSizeBytes = 0L,
                        resolution = "Live HLS",
                        thumbnailUrl = stream.optString("previewImageURL").takeIf { it.isNotBlank() },
                        streamUrl = liveHlsUrl
                    )
                }
            }

            // 3b. Offline fallback: grab the channel's latest past broadcast (VOD)
            val latestVod = user?.optJSONObject("videos")
                ?.optJSONArray("edges")
                ?.optJSONObject(0)
                ?.optJSONObject("node")
            val latestVodId = latestVod?.optString("id")?.takeIf { it.isNotBlank() }
            if (latestVodId != null) {
                val tokenQuery = JSONObject().apply {
                    put("query", """
                        query {
                          videoPlaybackAccessToken(
                            id: "$latestVodId",
                            params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }
                          ) {
                            value
                            signature
                          }
                        }
                    """.trimIndent())
                }
                val tokenBody = postTwitchGql(tokenQuery)
                val accessToken = tokenBody.optJSONObject("data")?.optJSONObject("videoPlaybackAccessToken")
                val tokenValue = accessToken?.optString("value").orEmpty()
                val sig = accessToken?.optString("signature").orEmpty()
                val vodHlsUrl = if (tokenValue.isNotBlank() && sig.isNotBlank()) {
                    val encodedToken = URLEncoder.encode(tokenValue, "UTF-8")
                    "https://usher.ttvnw.net/vod/$latestVodId.m3u8?allow_source=true&allow_audio_only=true&fast_bread=true&p=${(100000..999999).random()}&player=twitchweb&sig=$sig&token=$encodedToken"
                } else null
                val duration = latestVod.optLong("lengthSeconds", 0L)
                if (vodHlsUrl != null) {
                    return MediaPreviewInfo(
                        sourceUrl = "https://www.twitch.tv/videos/$latestVodId",
                        title = latestVod.optString("title", "$displayName Latest VOD"),
                        channel = displayName,
                        platform = PlatformType.TWITCH,
                        durationSeconds = duration,
                        estimatedSizeBytes = duration * 850_000L,
                        resolution = "1080p60 HLS",
                        thumbnailUrl = latestVod.optString("previewThumbnailURL").takeIf { it.isNotBlank() },
                        streamUrl = vodHlsUrl,
                        isClip = false
                    )
                }
            }

            // 3c. Fallback if no VOD archive: grab latest public clip
            val latestClip = user?.optJSONObject("clips")
                ?.optJSONArray("edges")
                ?.optJSONObject(0)
                ?.optJSONObject("node")
            if (latestClip != null) {
                val baseSourceUrl = latestClip.optJSONArray("videoQualities")
                    ?.optJSONObject(0)
                    ?.optString("sourceURL")
                    ?.takeIf { it.isNotBlank() }
                val tokenObj = latestClip.optJSONObject("playbackAccessToken")
                val sig = tokenObj?.optString("signature").orEmpty()
                val tokenVal = tokenObj?.optString("value").orEmpty()
                val signedClipUrl = if (baseSourceUrl != null && sig.isNotBlank() && tokenVal.isNotBlank()) {
                    val encodedToken = URLEncoder.encode(tokenVal, "UTF-8")
                    val sep = if (baseSourceUrl.contains("?")) "&" else "?"
                    "$baseSourceUrl${sep}sig=$sig&token=$encodedToken"
                } else baseSourceUrl
                if (signedClipUrl != null) {
                    val duration = latestClip.optLong("durationSeconds", 30L)
                    return MediaPreviewInfo(
                        sourceUrl = url,
                        title = latestClip.optString("title", "$displayName Latest Clip"),
                        channel = displayName,
                        platform = PlatformType.TWITCH,
                        durationSeconds = duration,
                        estimatedSizeBytes = duration * 750_000L,
                        resolution = "1080p",
                        thumbnailUrl = latestClip.optString("thumbnailURL").takeIf { it.isNotBlank() },
                        streamUrl = signedClipUrl,
                        isClip = true
                    )
                }
            }

            return MediaPreviewInfo(
                sourceUrl = url,
                title = "$displayName (Offline — no public VOD found)",
                channel = displayName,
                platform = PlatformType.TWITCH,
                durationSeconds = 0L,
                estimatedSizeBytes = 0L,
                resolution = "Offline",
                thumbnailUrl = null,
                streamUrl = null
            )
        }

        return MediaPreviewInfo(
            sourceUrl = url,
            title = "Twitch Stream",
            channel = "Twitch",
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
                          playbackAccessToken(params: { platform: "web", playerBackend: "mediaplayer", playerType: "site" }) {
                            signature
                            value
                          }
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
            val basePlayback = qualities?.optJSONObject(0)?.optString("sourceURL")?.takeIf { it.isNotBlank() }
            val tokenObj = node.optJSONObject("playbackAccessToken")
            val sig = tokenObj?.optString("signature").orEmpty()
            val tokenVal = tokenObj?.optString("value").orEmpty()
            val signedPlayback = if (basePlayback != null && sig.isNotBlank() && tokenVal.isNotBlank()) {
                val encodedToken = URLEncoder.encode(tokenVal, "UTF-8")
                val sep = if (basePlayback.contains("?")) "&" else "?"
                "$basePlayback${sep}sig=$sig&token=$encodedToken"
            } else {
                basePlayback
            }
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
                    playbackUrl = signedPlayback,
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
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            .post(payload.toString().toRequestBody(jsonMedia))
            .build()
        client.newCall(request).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            return if (resp.isSuccessful && raw.startsWith("{")) JSONObject(raw) else JSONObject()
        }
    }

    private fun resolveKick(url: String): MediaPreviewInfo {
        // 1. Kick Clip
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

        // 2. Kick VOD (kick.com/video/<uuid>)
        val videoUuid = Regex("/video/([a-fA-F0-9\\-]+)").find(url)?.groupValues?.getOrNull(1)
        if (videoUuid != null) {
            val request = Request.Builder()
                .url("https://kick.com/api/v1/video/$videoUuid")
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
                .build()
            runCatching {
                client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = JSONObject(resp.body?.string().orEmpty())
                        val livestream = obj.optJSONObject("livestream")
                        val source = obj.optString("source").takeIf { it.isNotBlank() }
                        val durationMs = livestream?.optLong("duration", 0L) ?: 0L
                        val durationSec = if (durationMs > 10_000L) durationMs / 1000L else durationMs
                        return MediaPreviewInfo(
                            sourceUrl = url,
                            title = livestream?.optString("session_title", "Kick VOD") ?: "Kick VOD",
                            channel = livestream?.optJSONObject("channel")?.optJSONObject("user")?.optString("username", "Kick") ?: "Kick",
                            platform = PlatformType.KICK,
                            durationSeconds = durationSec,
                            estimatedSizeBytes = durationSec * 800_000L,
                            resolution = "1080p60 HLS",
                            thumbnailUrl = livestream?.optString("thumbnail")?.takeIf { it.isNotBlank() },
                            streamUrl = source,
                            isClip = false
                        )
                    }
                }
            }
        }

        // 3. Kick Live Channel (kick.com/<slug>)
        val slug = extractChannelSlug(url)
        if (slug.isNotBlank()) {
            val request = Request.Builder()
                .url("https://kick.com/api/v2/channels/$slug")
                .header("Accept", "application/json")
                .header("User-Agent", "Mozilla/5.0 (Android 14; VodGrab)")
                .build()
            runCatching {
                client.newCall(request).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val obj = JSONObject(resp.body?.string().orEmpty())
                        val playback = obj.optString("playback_url").takeIf { it.isNotBlank() }
                        val live = obj.optJSONObject("livestream")
                        return MediaPreviewInfo(
                            sourceUrl = url,
                            title = live?.optString("session_title", "$slug on Kick") ?: "$slug on Kick",
                            channel = obj.optJSONObject("user")?.optString("username", slug) ?: slug,
                            platform = PlatformType.KICK,
                            durationSeconds = 0L,
                            estimatedSizeBytes = 0L,
                            resolution = if (playback != null) "Live HLS" else "Offline",
                            thumbnailUrl = live?.optJSONObject("thumbnail")?.optString("url")?.takeIf { it.isNotBlank() },
                            streamUrl = playback
                        )
                    }
                }
            }
        }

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
