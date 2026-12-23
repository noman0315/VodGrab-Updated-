package com.example.engine

import android.content.Context
import com.example.data.ClipItem
import com.example.data.MediaPreviewInfo
import com.example.data.PlatformType
import com.example.data.StreamQualityOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

class StreamResolver(private val context: Context? = null) {
    private val client = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(8, 3, TimeUnit.MINUTES))
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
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
            val rawInfo = when (detectPlatform(url)) {
                PlatformType.TWITCH -> resolveTwitch(url)
                PlatformType.KICK -> resolveKick(url)
                PlatformType.HLS -> resolveDirectOrHls(url, PlatformType.HLS)
                PlatformType.DIRECT -> resolveDirectOrHls(url, PlatformType.DIRECT)
            }
            enrichWithQualityOptions(rawInfo)
        }
    }

    private fun enrichWithQualityOptions(info: MediaPreviewInfo): MediaPreviewInfo {
        val streamUrl = info.streamUrl?.trim().orEmpty()
        if (streamUrl.isBlank()) return info

        val lower = streamUrl.lowercase(Locale.US)
        val isHls = info.platform == PlatformType.HLS ||
            lower.contains(".m3u8") ||
            lower.contains("format=m3u8") ||
            lower.contains("usher.ttvnw.net") ||
            lower.contains("live-video.net/api/video/v1")

        if (isHls) {
            val variants = fetchHlsQualityOptions(streamUrl, info.platform, info.durationSeconds)
            if (variants.isNotEmpty()) {
                val top = variants.first()
                val estSize = if (top.estimatedSizeBytes > 0L) top.estimatedSizeBytes else info.estimatedSizeBytes
                return info.copy(
                    resolution = top.label,
                    estimatedSizeBytes = estSize,
                    qualityOptions = variants,
                    isValidated = true
                )
            }
        }

        val fallbackOption = StreamQualityOption(
            id = "direct_source",
            label = info.resolution.ifBlank { "Source" },
            height = Regex("(\\d{3,4})p").find(info.resolution)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0,
            bandwidthBps = if (info.durationSeconds > 0L && info.estimatedSizeBytes > 0L) {
                (info.estimatedSizeBytes * 8L) / info.durationSeconds
            } else 0L,
            estimatedSizeBytes = info.estimatedSizeBytes,
            playlistUrl = streamUrl,
            fps = if (info.resolution.contains("60")) 60 else 0
        )
        return info.copy(
            qualityOptions = listOf(fallbackOption),
            isValidated = true
        )
    }

    private fun fetchHlsQualityOptions(
        masterUrl: String,
        platform: PlatformType,
        durationSeconds: Long
    ): List<StreamQualityOption> {
        val headersToTry = listOf(true, false)
        for (includeOrigin in headersToTry) {
            val reqBuilder = Request.Builder()
                .url(masterUrl)
                .header("User-Agent", KickWebResolver.CHROME_UA)
                .header("Accept", "*/*")
            if (includeOrigin) {
                when (platform) {
                    PlatformType.KICK -> {
                        reqBuilder.header("Origin", "https://kick.com")
                        reqBuilder.header("Referer", "https://kick.com/")
                    }
                    PlatformType.TWITCH -> {
                        reqBuilder.header("Origin", "https://www.twitch.tv")
                        reqBuilder.header("Referer", "https://www.twitch.tv/")
                    }
                    else -> {}
                }
            }
            if (masterUrl.contains("kick.com", ignoreCase = true)) {
                KickWebResolver.getKickCookies()?.let { reqBuilder.header("Cookie", it) }
            }
            val parsed = runCatching {
                client.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList()
                    val body = resp.body?.string().orEmpty().removePrefix("\uFEFF")
                    if (!body.contains("#EXT-X-STREAM-INF")) return@use emptyList()
                    DownloadRules.parseHlsMasterVariants(masterUrl, body, durationSeconds)
                }
            }.getOrDefault(emptyList())
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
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

    private fun buildKickRequest(targetUrl: String, expectJson: Boolean): Request {
        val builder = Request.Builder()
            .url(targetUrl)
            .header(
                "Accept",
                if (expectJson) "application/json, text/plain, */*" else "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
            )
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Referer", "https://kick.com/")
            .header("Origin", "https://kick.com")
            .header("Sec-Fetch-Dest", if (expectJson) "empty" else "document")
            .header("Sec-Fetch-Mode", if (expectJson) "cors" else "navigate")
            .header("Sec-Fetch-Site", if (expectJson) "same-origin" else "none")
            .header("Cache-Control", "no-cache")
            .header("User-Agent", KickWebResolver.CHROME_UA)
        KickWebResolver.getKickCookies()?.let { cookie ->
            builder.header("Cookie", cookie)
        }
        return builder.build()
    }

    private fun isCloudflareChallenge(code: Int, body: String): Boolean {
        if (code == 403 || code == 503) {
            if (body.contains("cf-", ignoreCase = true) ||
                body.contains("cloudflare", ignoreCase = true) ||
                body.contains("Just a moment", ignoreCase = true) ||
                body.contains("__cf_chl", ignoreCase = true) ||
                body.contains("<!DOCTYPE html", ignoreCase = true) ||
                body.isBlank()
            ) {
                return true
            }
        }
        return body.contains("Just a moment...", ignoreCase = true) ||
            body.contains("cf-browser-verification", ignoreCase = true) ||
            body.contains("Enable JavaScript and cookies to continue", ignoreCase = true)
    }

    private suspend fun fetchKickText(
        targetUrl: String,
        expectJson: Boolean,
        onError: (String) -> Unit
    ): String? {
        var needWebFallback = false
        for (attempt in 1..3) {
            try {
                client.newCall(buildKickRequest(targetUrl, expectJson)).execute().use { resp ->
                    val body = resp.body?.string().orEmpty().removePrefix("\uFEFF").trim()
                    if (isCloudflareChallenge(resp.code, body)) {
                        needWebFallback = true
                        onError("Kick Cloudflare security check (HTTP ${resp.code}).")
                        return@use
                    }
                    if (resp.isSuccessful) {
                        if (expectJson && !(body.startsWith("{") || body.startsWith("["))) {
                            needWebFallback = true
                            onError("Kick returned unexpected HTML instead of stream data.")
                            return@use
                        }
                        if (body.isNotBlank()) return body
                    }
                    when (resp.code) {
                        404 -> {
                            onError("Kick video/channel not found (HTTP 404).")
                            return null
                        }
                        401 -> {
                            onError("Kick requires login/subscriber access for this content (HTTP 401).")
                            return null
                        }
                        429, in 500..599 -> {
                            onError("Kick server busy (HTTP ${resp.code}).")
                            if (attempt < 3) delay(700L * attempt)
                        }
                        else -> {
                            onError("Kick request failed (HTTP ${resp.code}).")
                            if (attempt < 3) delay(500L * attempt)
                        }
                    }
                }
                if (needWebFallback) break
            } catch (_: SocketTimeoutException) {
                onError("Kick connection timed out — please retry.")
                if (attempt < 3) delay(700L * attempt)
            } catch (e: Throwable) {
                onError("Kick connection error: ${e.message ?: "network issue"}")
                if (attempt < 3) delay(600L * attempt)
            }
        }

        // Automatic Chromium WebView fallback for Cloudflare 403 / JS challenges
        val ctx = context
        if (needWebFallback && ctx != null) {
            val webResult = KickWebResolver.fetchWithWebView(
                context = ctx,
                targetUrl = targetUrl,
                expectJson = expectJson
            )
            if (!webResult.isNullOrBlank()) {
                return webResult
            }
        }
        return null
    }

    private fun unescapeStreamUrl(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .removeSurrounding("\"")
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("&amp;", "&")
            .trim()
        return cleaned.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun extractM3u8FromHtml(html: String): String? {
        val unescaped = html
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")
            .replace("&amp;", "&")
        val patterns = listOf(
            Regex("\"source\"\\s*:\\s*\"(https?://[^\"\\s]+\\.m3u8[^\"\\s]*)\""),
            Regex("\"playback_url\"\\s*:\\s*\"(https?://[^\"\\s]+\\.m3u8[^\"\\s]*)\""),
            Regex("(https?://[a-zA-Z0-9._\\-]*live-video\\.net/[^\"'\\s<>]+\\.m3u8[^\"'\\s<>]*)"),
            Regex("(https?://[a-zA-Z0-9._\\-]*(?:kick\\.com|kickcdn\\.com)/[^\"'\\s<>]+\\.m3u8[^\"'\\s<>]*)")
        )
        for (p in patterns) {
            val match = p.find(unescaped)?.groupValues?.getOrNull(1)
            val valid = unescapeStreamUrl(match)
            if (valid != null) return valid
        }
        return null
    }

    private fun parseVideosArray(raw: String): JSONArray? {
        val trimmed = raw.trim()
        return runCatching {
            when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("data") ?: obj.optJSONArray("videos")
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun extractKickVideoUuid(url: String): String? {
        return Regex("/videos?/([a-fA-F0-9\\-]{8,})").find(url)?.groupValues?.getOrNull(1)
            ?: Regex("[?&]video=([a-fA-F0-9\\-]{8,})").find(url)?.groupValues?.getOrNull(1)
    }

    private suspend fun resolveKick(url: String): MediaPreviewInfo {
        var lastError = ""
        var subscriberOnly = false

        fun extractThumb(obj: JSONObject?): String? {
            if (obj == null) return null
            val asObj = obj.optJSONObject("thumbnail")
            if (asObj != null) {
                return unescapeStreamUrl(asObj.optString("url"))
                    ?: unescapeStreamUrl(asObj.optString("src"))
            }
            return unescapeStreamUrl(obj.optString("thumbnail"))
        }

        // 1. Kick Clip (supports ?clip=ID or /clips/ID)
        val clipId = Regex("[?&]clip=([\\w\\-]+)").find(url)?.groupValues?.getOrNull(1)
            ?: Regex("/clips/([\\w\\-]+)").find(url)?.groupValues?.getOrNull(1)
        if (clipId != null) {
            val rawClip = fetchKickText("https://kick.com/api/v2/clips/$clipId", expectJson = true) { lastError = it }
            if (!rawClip.isNullOrBlank()) {
                val clip = runCatching { JSONObject(rawClip).optJSONObject("clip") ?: JSONObject(rawClip) }.getOrNull()
                if (clip != null) {
                    val duration = clip.optLong("duration", 30L)
                    val streamUrl = unescapeStreamUrl(clip.optString("clip_url"))
                        ?: unescapeStreamUrl(clip.optString("video_url"))
                    if (streamUrl != null) {
                        return MediaPreviewInfo(
                            sourceUrl = url,
                            title = clip.optString("title", "Kick Clip"),
                            channel = clip.optJSONObject("channel")?.optString("username", "Kick") ?: "Kick",
                            platform = PlatformType.KICK,
                            durationSeconds = duration,
                            estimatedSizeBytes = duration * 700_000L,
                            resolution = "1080p",
                            thumbnailUrl = unescapeStreamUrl(clip.optString("thumbnail_url")),
                            streamUrl = streamUrl,
                            isClip = true
                        )
                    }
                }
            }
        }

        // 2. Kick VOD (supports /video/<uuid>, /<channel>/videos/<uuid>, ?video=<uuid>)
        val videoUuid = extractKickVideoUuid(url)
        val slug = extractChannelSlug(url)
        if (videoUuid != null) {
            val rawVod = fetchKickText("https://kick.com/api/v1/video/$videoUuid", expectJson = true) { lastError = it }
            if (!rawVod.isNullOrBlank()) {
                val obj = runCatching { JSONObject(rawVod) }.getOrNull()
                if (obj != null) {
                    val livestream = obj.optJSONObject("livestream")
                    val channelObj = livestream?.optJSONObject("channel") ?: obj.optJSONObject("channel")
                    val isSubOnly = obj.optBoolean("subscribers_only", false) ||
                        obj.optBoolean("is_subscriber_only", false) ||
                        channelObj?.optBoolean("subscription_enabled", false) == true &&
                        obj.optString("source").isBlank() &&
                        livestream?.optString("is_mature") == "sub_only"
                    if (isSubOnly) subscriberOnly = true

                    val source = unescapeStreamUrl(obj.optString("source"))
                        ?: unescapeStreamUrl(obj.optString("playback_url"))
                        ?: unescapeStreamUrl(livestream?.optString("source"))
                        ?: unescapeStreamUrl(livestream?.optString("playback_url"))
                        ?: unescapeStreamUrl(obj.optJSONObject("video")?.optString("source"))
                        ?: unescapeStreamUrl(channelObj?.optString("playback_url"))
                    val durationMs = livestream?.optLong("duration", 0L) ?: obj.optLong("duration", 0L)
                    val durationSec = if (durationMs > 10_000L) durationMs / 1000L else durationMs
                    if (source != null) {
                        return MediaPreviewInfo(
                            sourceUrl = url,
                            title = livestream?.optString("session_title")?.takeIf { it.isNotBlank() }
                                ?: obj.optString("title", "Kick VOD"),
                            channel = channelObj?.optJSONObject("user")?.optString("username")
                                ?: channelObj?.optString("slug")
                                ?: slug.ifBlank { "Kick" },
                            platform = PlatformType.KICK,
                            durationSeconds = durationSec,
                            estimatedSizeBytes = durationSec * 800_000L,
                            resolution = "1080p60 HLS",
                            thumbnailUrl = extractThumb(livestream) ?: extractThumb(obj),
                            streamUrl = source,
                            isClip = false
                        )
                    }
                }
            }

            // 2b. Exact UUID lookup inside channel videos list (in case api/v1/video failed or returned 403/404)
            if (slug.isNotBlank() && !slug.equals(videoUuid, ignoreCase = true)) {
                val rawList = fetchKickText("https://kick.com/api/v2/channels/$slug/videos", expectJson = true) { lastError = it }
                val arr = rawList?.let { parseVideosArray(it) }
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val itemUuid = item.optJSONObject("video")?.optString("uuid")
                            ?: item.optString("uuid")
                        if (itemUuid.equals(videoUuid, ignoreCase = true)) {
                            val source = unescapeStreamUrl(item.optString("source"))
                                ?: unescapeStreamUrl(item.optJSONObject("video")?.optString("source"))
                                ?: unescapeStreamUrl(item.optString("playback_url"))
                            if (source != null) {
                                val durationMs = item.optLong("duration", 0L)
                                val durationSec = if (durationMs > 10_000L) durationMs / 1000L else durationMs
                                return MediaPreviewInfo(
                                    sourceUrl = url,
                                    title = item.optString("session_title", "Kick VOD"),
                                    channel = slug,
                                    platform = PlatformType.KICK,
                                    durationSeconds = durationSec,
                                    estimatedSizeBytes = durationSec * 800_000L,
                                    resolution = "1080p60 HLS",
                                    thumbnailUrl = extractThumb(item),
                                    streamUrl = source,
                                    isClip = false
                                )
                            }
                        }
                    }
                }
            }

            // 2c. Direct HTML scrape fallback for this exact VOD page
            val html = fetchKickText(url, expectJson = false) { lastError = it }
            val scraped = html?.let { extractM3u8FromHtml(it) }
            if (scraped != null) {
                return MediaPreviewInfo(
                    sourceUrl = url,
                    title = "Kick VOD",
                    channel = slug.ifBlank { "Kick" },
                    platform = PlatformType.KICK,
                    durationSeconds = 0L,
                    estimatedSizeBytes = 0L,
                    resolution = "HLS",
                    thumbnailUrl = null,
                    streamUrl = scraped,
                    isClip = false
                )
            }

            val reason = when {
                subscriberOnly -> "This Kick VOD appears to be subscriber-only."
                lastError.isNotBlank() -> lastError
                else -> "Could not locate a playable playlist for this Kick VOD."
            }
            error(reason)
        }

        // 3. Kick Live Channel (kick.com/<slug>) with automatic fallback to latest VOD / Clip
        if (slug.isNotBlank()) {
            val rawChannel = fetchKickText("https://kick.com/api/v2/channels/$slug", expectJson = true) { lastError = it }
            if (!rawChannel.isNullOrBlank()) {
                val obj = runCatching { JSONObject(rawChannel) }.getOrNull()
                if (obj != null) {
                    val live = obj.optJSONObject("livestream")
                    val channelName = obj.optJSONObject("user")?.optString("username")
                        ?.takeIf { it.isNotBlank() } ?: slug
                    val playback = unescapeStreamUrl(obj.optString("playback_url"))
                        ?: unescapeStreamUrl(live?.optString("playback_url"))
                        ?: unescapeStreamUrl(live?.optString("source"))

                    if (live != null) {
                        // Prefer active VOD recording for live-from-start when available
                        val activeVodSource = run {
                            val rawList = fetchKickText("https://kick.com/api/v2/channels/$slug/videos", expectJson = true) {}
                            val arr = rawList?.let { parseVideosArray(it) } ?: return@run null
                            val first = arr.optJSONObject(0) ?: return@run null
                            val isLiveVod = first.optBoolean("is_live", false) ||
                                first.optInt("livestream_id", -1) == live.optInt("id", -2)
                            if (isLiveVod) {
                                unescapeStreamUrl(first.optString("source"))
                                    ?: unescapeStreamUrl(first.optJSONObject("video")?.optString("source"))
                            } else null
                        }

                        val finalStreamUrl = activeVodSource ?: playback
                        if (!finalStreamUrl.isNullOrBlank()) {
                            return MediaPreviewInfo(
                                sourceUrl = url,
                                title = live.optString("session_title", "$channelName Live Stream"),
                                channel = channelName,
                                platform = PlatformType.KICK,
                                durationSeconds = 0L,
                                estimatedSizeBytes = 0L,
                                resolution = if (activeVodSource != null) "Live From Start" else "Live HLS",
                                thumbnailUrl = extractThumb(live),
                                streamUrl = finalStreamUrl
                            )
                        }
                    }
                }
            }

            // 3b. Offline fallback: latest public Kick VOD
            val rawVideos = fetchKickText("https://kick.com/api/v2/channels/$slug/videos", expectJson = true) { lastError = it }
            val arr = rawVideos?.let { parseVideosArray(it) }
            val latest = arr?.optJSONObject(0)
            if (latest != null) {
                val source = unescapeStreamUrl(latest.optString("source"))
                    ?: unescapeStreamUrl(latest.optJSONObject("video")?.optString("source"))
                    ?: unescapeStreamUrl(latest.optString("playback_url"))
                val durationMs = latest.optLong("duration", 0L)
                val durationSec = if (durationMs > 10_000L) durationMs / 1000L else durationMs
                val vodUuid = latest.optJSONObject("video")?.optString("uuid")
                    ?: latest.optString("uuid")
                if (!source.isNullOrBlank()) {
                    return MediaPreviewInfo(
                        sourceUrl = if (!vodUuid.isNullOrBlank()) "https://kick.com/$slug/videos/$vodUuid" else url,
                        title = latest.optString("session_title", "$slug Latest VOD"),
                        channel = slug,
                        platform = PlatformType.KICK,
                        durationSeconds = durationSec,
                        estimatedSizeBytes = durationSec * 800_000L,
                        resolution = "1080p60 HLS",
                        thumbnailUrl = extractThumb(latest),
                        streamUrl = source,
                        isClip = false
                    )
                }
            }

            // 3c. Fallback: latest public Kick clip
            val latestClip = runCatching { fetchKickClips(slug).firstOrNull() }.getOrNull()
            if (latestClip != null && !latestClip.playbackUrl.isNullOrBlank()) {
                return MediaPreviewInfo(
                    sourceUrl = latestClip.clipUrl,
                    title = latestClip.title,
                    channel = latestClip.channel,
                    platform = PlatformType.KICK,
                    durationSeconds = latestClip.durationSeconds,
                    estimatedSizeBytes = latestClip.durationSeconds * 700_000L,
                    resolution = "1080p",
                    thumbnailUrl = latestClip.thumbnailUrl,
                    streamUrl = latestClip.playbackUrl,
                    isClip = true
                )
            }

            // 3d. Final HTML scrape fallback for live/VOD page
            val html = fetchKickText(url, expectJson = false) { lastError = it }
            val scraped = html?.let { extractM3u8FromHtml(it) }
            if (scraped != null) {
                return MediaPreviewInfo(
                    sourceUrl = url,
                    title = "$slug on Kick",
                    channel = slug,
                    platform = PlatformType.KICK,
                    durationSeconds = 0L,
                    estimatedSizeBytes = 0L,
                    resolution = "HLS",
                    thumbnailUrl = null,
                    streamUrl = scraped
                )
            }
        }

        val finalReason = when {
            subscriberOnly -> "This Kick stream/VOD is subscriber-only."
            lastError.isNotBlank() -> lastError
            else -> "Kick channel appears offline with no public VOD or clip available."
        }
        error(finalReason)
    }

    private suspend fun fetchKickClips(channelSlug: String): List<ClipItem> {
        val raw = fetchKickText(
            targetUrl = "https://kick.com/api/v2/channels/$channelSlug/clips?cursor=0&sort=view&time=week",
            expectJson = true
        ) {} ?: return emptyList()

        return runCatching {
            val root = JSONObject(raw)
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
                        thumbnailUrl = unescapeStreamUrl(obj.optString("thumbnail_url")),
                        clipUrl = "https://kick.com/$channelSlug?clip=$id",
                        playbackUrl = unescapeStreamUrl(obj.optString("clip_url")),
                        createdAt = obj.optString("created_at", "").take(10)
                    )
                )
            }
            list
        }.getOrDefault(emptyList())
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
