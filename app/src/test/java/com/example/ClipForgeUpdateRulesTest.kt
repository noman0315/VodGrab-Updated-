package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.CutMode
import com.example.data.VideoQuality
import com.example.engine.BitrateMatchResult
import com.example.engine.DownloadRules
import com.example.engine.DownloadSpeedMeter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ClipForgeUpdateRulesTest {

    private val sampleMasterPlaylist = """
        #EXTM3U
        #EXT-X-VERSION:3
        #EXT-X-STREAM-INF:BANDWIDTH=6200000,AVERAGE-BANDWIDTH=6000000,RESOLUTION=1920x1080,FRAME-RATE=60.000
        1080p60/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=3200000,AVERAGE-BANDWIDTH=3000000,RESOLUTION=1280x720,FRAME-RATE=30.000
        720p30/index.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=1500000,AVERAGE-BANDWIDTH=1400000,RESOLUTION=854x480,FRAME-RATE=30.000
        480p30/index.m3u8
    """.trimIndent()

    @Test
    fun `version metadata and strings match v1_1`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("ClipForge", context.getString(R.string.app_name))
        assertEquals("v1.1", context.getString(R.string.hero_version_badge))
        assertEquals("1.1", BuildConfig.VERSION_NAME)
        assertTrue(BuildConfig.VERSION_CODE >= 2)
    }

    @Test
    fun `concurrent download limit strictly clamped between 1 and 5`() {
        assertEquals(1, DownloadRules.clampConcurrentLimit(-3))
        assertEquals(1, DownloadRules.clampConcurrentLimit(0))
        assertEquals(1, DownloadRules.clampConcurrentLimit(1))
        assertEquals(3, DownloadRules.clampConcurrentLimit(3))
        assertEquals(5, DownloadRules.clampConcurrentLimit(5))
        assertEquals(5, DownloadRules.clampConcurrentLimit(9))
        assertEquals(5, DownloadRules.clampConcurrentLimit(100))
    }

    @Test
    fun `queue scheduler enforces max concurrent slots in FIFO order`() {
        // Limit 1: only 1st queued job starts when idle
        assertEquals(
            listOf(10L),
            DownloadRules.pickJobsToStart(
                runningJobIds = emptyList(),
                queuedJobIdsInOrder = listOf(10L, 11L, 12L),
                maxConcurrent = 1
            )
        )
        // Limit 1: nothing starts when 1 is already running
        assertEquals(
            emptyList<Long>(),
            DownloadRules.pickJobsToStart(
                runningJobIds = listOf(10L),
                queuedJobIdsInOrder = listOf(11L, 12L),
                maxConcurrent = 1
            )
        )
        // Limit 5: with 2 running, 3 more start (never exceeding 5 even if limit passed is 9)
        assertEquals(
            listOf(3L, 4L, 5L),
            DownloadRules.pickJobsToStart(
                runningJobIds = listOf(1L, 2L),
                queuedJobIdsInOrder = listOf(2L, 3L, 4L, 5L, 6L, 7L),
                maxConcurrent = 9
            )
        )
    }

    @Test
    fun `hls master playlist parser extracts resolution fps bitrate and estimated size`() {
        val options = DownloadRules.parseHlsMasterVariants(
            masterUrl = "https://cdn.example.com/vod/master.m3u8",
            playlistBody = sampleMasterPlaylist,
            durationSeconds = 600L // 10 minutes
        )
        assertEquals(3, options.size)

        val top = options[0]
        assertEquals("1080p60", top.label)
        assertEquals(1080, top.height)
        assertEquals(60, top.fps)
        assertEquals(6_000_000L, top.bandwidthBps)
        assertEquals("https://cdn.example.com/vod/1080p60/index.m3u8", top.playlistUrl)
        // 600s * 6,000,000 bps / 8 = 450,000,000 bytes
        assertEquals(450_000_000L, top.estimatedSizeBytes)

        assertEquals("720p", options[1].label)
        assertEquals("480p", options[2].label)
    }

    @Test
    fun `bitrate matcher reports unavailable with active bitrates when 4 Mbps missing`() {
        val options = DownloadRules.parseHlsMasterVariants(
            masterUrl = "https://cdn.example.com/vod/master.m3u8",
            playlistBody = sampleMasterPlaylist,
            durationSeconds = 600L
        )

        val miss = DownloadRules.matchBitrateVariant(
            variants = options,
            preferredQuality = VideoQuality.P1080,
            targetBitrateMbps = 4.0f
        )
        assertTrue(miss is BitrateMatchResult.Unavailable)
        val unavailable = miss as BitrateMatchResult.Unavailable
        assertTrue(unavailable.message.contains("4.0"))
        assertTrue(unavailable.message.contains("6.0"))
        assertTrue(unavailable.message.contains("3.0"))
        assertEquals(3, unavailable.activeOptions.size)
        assertNotNull(unavailable.closestOption)
    }

    @Test
    fun `bitrate matcher finds exact match within tolerance and honors auto`() {
        val playlistWith4M = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=6000000,RESOLUTION=1920x1080,FRAME-RATE=60.000
            1080p60.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=4100000,RESOLUTION=1920x1080,FRAME-RATE=30.000
            1080p30.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720,FRAME-RATE=30.000
            720p30.m3u8
        """.trimIndent()
        val options = DownloadRules.parseHlsMasterVariants(
            masterUrl = "https://cdn.example.com/master.m3u8",
            playlistBody = playlistWith4M,
            durationSeconds = 100L
        )

        val hit = DownloadRules.matchBitrateVariant(
            variants = options,
            preferredQuality = VideoQuality.P1080,
            targetBitrateMbps = 4.0f
        )
        assertTrue(hit is BitrateMatchResult.ExactMatch)
        assertEquals(4_100_000L, (hit as BitrateMatchResult.ExactMatch).variant.bandwidthBps)

        val noFilter = DownloadRules.matchBitrateVariant(
            variants = options,
            preferredQuality = VideoQuality.P720,
            targetBitrateMbps = 0f
        )
        assertTrue(noFilter is BitrateMatchResult.NoBitrateFilter)
        assertEquals(720, (noFilter as BitrateMatchResult.NoBitrateFilter).variant.height)
    }

    @Test
    fun `size cut mode supports optional start and end range slicing`() {
        // Blank range -> null (full video)
        assertNull(
            DownloadRules.parseRangeSeconds(
                cutMode = CutMode.SIZE,
                timeStartText = "00:00:00",
                timeEndText = "00:05:00",
                sizeStartText = "",
                sizeEndText = ""
            )
        )

        // Explicit start/end in SIZE mode -> slices window then splits by maxPartSizeBytes
        val parsed = DownloadRules.parseRangeSeconds(
            cutMode = CutMode.SIZE,
            timeStartText = "00:00:00",
            timeEndText = "00:05:00",
            sizeStartText = "00:02:00",
            sizeEndText = "00:06:00"
        )
        assertEquals(120L to 360L, parsed)

        // 1000-second video, 1000 bytes total -> 1 byte/sec. Window 120..360 = bytes 120..360 (241 bytes).
        val ranges = DownloadRules.buildDirectByteRanges(
            totalLength = 1000L,
            supportsRange = true,
            cutMode = CutMode.SIZE,
            maxPartSizeBytes = 100L,
            startSec = parsed?.first,
            endSec = parsed?.second,
            segmentDurationSeconds = 60,
            durationSeconds = 1000L
        )
        assertEquals(3, ranges.size)
        assertEquals(120L to 219L, ranges[0])
        assertEquals(220L to 319L, ranges[1])
        assertEquals(320L to 360L, ranges[2])
    }

    @Test
    fun `canonical segment key matches same chunk across rotating cdn hosts and tokens`() {
        val urlBeforeReload = "https://edge1.live-video.net/vod123/chunked/00042.ts?token=OLD_TOKEN&sig=aaa"
        val urlAfterReload = "https://edge9.live-video.net/vod123/chunked/00042.ts?token=NEW_TOKEN&sig=bbb"
        val differentChunk = "https://edge9.live-video.net/vod123/chunked/00043.ts?token=NEW_TOKEN&sig=bbb"

        assertEquals(
            DownloadRules.canonicalSegmentKey(urlBeforeReload),
            DownloadRules.canonicalSegmentKey(urlAfterReload)
        )
        assertTrue(
            DownloadRules.canonicalSegmentKey(urlBeforeReload) !=
                DownloadRules.canonicalSegmentKey(differentChunk)
        )
    }

    @Test
    fun `stable estimated total prevents reload spike from 7_5 GB to 13 GB`() {
        val lockedEstimate = 7_500_000_000L
        // Even if a noisy resumed calculation briefly estimates 13 GB, estimate stays bounded near 7.5 GB
        val stabilized = DownloadRules.computeStableEstimatedTotalBytes(
            downloadedBytes = 6_500_000_000L,
            downloadedSegmentCount = 500,
            totalSegmentCount = 1000,
            previousLockedEstimate = lockedEstimate
        )
        assertTrue("Expected stabilized <= 15% above 7.5GB but got $stabilized", stabilized <= (lockedEstimate * 1.15).toLong())
        assertTrue("Expected stabilized >= 85% of 7.5GB but got $stabilized", stabilized >= (lockedEstimate * 0.85).toLong())
    }

    @Test
    fun `sliding window speed meter recovers rapidly after competing jobs pause`() {
        val meter = DownloadSpeedMeter(windowMs = 2_000L)
        // Slow period: 1 MB/s while competing downloads ran
        meter.record(nowMs = 1_000L, bytesDelta = 1_000_000L)
        meter.record(nowMs = 2_000L, bytesDelta = 1_000_000L)
        val slowSpeed = meter.record(nowMs = 3_000L, bytesDelta = 1_000_000L)
        assertTrue("Expected slow speed around 1 MB/s, got $slowSpeed", slowSpeed < 2_500_000L)

        // Competing jobs paused -> throughput jumps to 10 MB/s
        meter.record(nowMs = 4_500L, bytesDelta = 15_000_000L)
        val fastSpeed = meter.record(nowMs = 5_500L, bytesDelta = 10_000_000L)
        assertTrue("Expected fast speed recovery > 6 MB/s, got $fastSpeed", fastSpeed > 6_000_000L)

        // Idle beyond window -> decays smoothly instead of freezing forever
        val decayed = meter.record(nowMs = 9_500L, bytesDelta = 0L)
        assertTrue("Expected speed to decay during stall, got $decayed vs $fastSpeed", decayed < fastSpeed)
    }

    @Test
    fun `fast resume cursor skips completed segments even with rotating tokens`() {
        val segments = (1..10).map { i ->
            "https://edge1.kickcdn.com/vod99/chunked/${i.toString().padStart(5, '0')}.ts?token=OLD"
        }
        val resumedPlaylist = (1..10).map { i ->
            "https://edge9.kickcdn.com/vod99/chunked/${i.toString().padStart(5, '0')}.ts?token=NEW"
        }
        val lastKey = DownloadRules.canonicalSegmentKey(segments[5]) // segment 6 finished
        val remaining = DownloadRules.slicePendingSegmentsFast(
            segments = resumedPlaylist,
            lastSegmentKey = lastKey,
            seenKeys = emptySet(),
            urlOf = { it }
        )
        assertEquals(4, remaining.size)
        assertTrue(remaining.first().contains("00007.ts"))
        assertTrue(remaining.last().contains("00010.ts"))
    }

    @Test
    fun `checkpoint store persists playlist cache and raw resume metadata`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = com.example.engine.DownloadCheckpointStore(context)
        val testJobId = 999_888L
        try {
            val playlistText = "#EXTM3U\n#EXTINF:4.0,\nseg01.ts\n#EXT-X-ENDLIST\n"
            store.savePlaylistCache(testJobId, playlistText)
            store.save(
                com.example.engine.DownloadCheckpoint(
                    jobId = testJobId,
                    isHls = true,
                    mediaPlaylistUrl = "https://cdn.example.com/vod/index.m3u8",
                    partNumber = 3,
                    totalSaved = 1_200_000_000L,
                    rawDownloadedBytes = 1_290_000_000L,
                    downloadedSegmentCount = 240,
                    initialSegmentTotal = 600,
                    totalLength = 3_200_000_000L,
                    lastSegmentKey = "chunked/00240.ts",
                    playlistHasEndList = true
                )
            )
            val loaded = store.load(testJobId)
            assertNotNull(loaded)
            assertEquals(1_290_000_000L, loaded!!.rawDownloadedBytes)
            assertEquals("chunked/00240.ts", loaded.lastSegmentKey)
            assertTrue(loaded.playlistHasEndList)
            assertEquals(playlistText, store.loadPlaylistCache(testJobId))
        } finally {
            store.clearJob(testJobId)
        }
    }

    @Test
    fun `eta calculation uses raw remaining bytes and live speed accurately`() {
        assertEquals(100L, DownloadRules.computeEtaSeconds(estimatedTotalBytes = 1_000_000L, downloadedBytes = 500_000L, speedBytesPerSec = 5_000L))
        assertEquals(-1L, DownloadRules.computeEtaSeconds(estimatedTotalBytes = 1_000_000L, downloadedBytes = 500_000L, speedBytesPerSec = 0L))
        assertEquals(-1L, DownloadRules.computeEtaSeconds(estimatedTotalBytes = 500_000L, downloadedBytes = 600_000L, speedBytesPerSec = 5_000L))
    }

    @Test
    fun `nine hour 8 Mbps VOD estimates full 32_4 GB without overflow`() {
        val nineHoursSec = 9L * 3600L // 32,400s
        val eightMbpsBps = 8_000_000L
        val estBytes = DownloadRules.estimateSizeBytes(nineHoursSec, eightMbpsBps)
        assertEquals(32_400_000_000L, estBytes)
    }

    @Test
    fun `playlist completeness check rejects stale 2_5h cache for 9h VOD`() {
        assertTrue(
            DownloadRules.isPlaylistShortForDuration(
                playlistDurationSeconds = 2.5 * 3600.0,
                expectedDurationSeconds = 9L * 3600L
            )
        )
        assertTrue(
            !DownloadRules.isPlaylistShortForDuration(
                playlistDurationSeconds = 8.9 * 3600.0,
                expectedDurationSeconds = 9L * 3600L
            )
        )
    }

    @Test
    fun `canonical segment key preserves byte range and identity query params`() {
        val url = "https://edge1.ttvnw.net/vod123/chunked/stream.mp4?token=OLD&sig=aaa"
        val r1 = DownloadRules.canonicalSegmentKey(url, byteRange = "bytes=0-1023")
        val r2 = DownloadRules.canonicalSegmentKey(url.replace("OLD", "NEW"), byteRange = "bytes=1024-2047")
        val r1Reloaded = DownloadRules.canonicalSegmentKey(url.replace("edge1", "edge9").replace("OLD", "NEW"), byteRange = "bytes=0-1023")
        assertTrue(r1 != r2)
        assertEquals(r1, r1Reloaded)

        val q1 = DownloadRules.canonicalSegmentKey("https://cdn.example.com/a/seg.ts?offset=0&token=AAA")
        val q2 = DownloadRules.canonicalSegmentKey("https://cdn.example.com/a/seg.ts?offset=100&token=BBB")
        assertTrue(q1 != q2)
    }

    @Test
    fun `checkpoint store batches multiple seen segment keys in one write`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = com.example.engine.DownloadCheckpointStore(context)
        val testJobId = 999_777L
        try {
            store.appendSeenSegments(testJobId, listOf("chunked/0.ts", "chunked/1.ts", "chunked/2.ts"))
            val loaded = store.loadSeenSegments(testJobId)
            assertTrue(loaded.contains("chunked/0.ts"))
            assertTrue(loaded.contains("chunked/1.ts"))
            assertTrue(loaded.contains("chunked/2.ts"))
        } finally {
            store.clearJob(testJobId)
        }
    }

    @Test
    fun `twitch muted fallback swaps unmuted chunk url safely`() {
        val unmuted = "https://d2vjef5jvl6bfs.cloudfront.net/vod99/chunked/42-unmuted.ts?token=abc"
        assertEquals(
            "https://d2vjef5jvl6bfs.cloudfront.net/vod99/chunked/42-muted.ts?token=abc",
            DownloadRules.twitchMutedFallbackUrl(unmuted)
        )
        assertNull(DownloadRules.twitchMutedFallbackUrl("https://cdn.example.com/vod99/chunked/42.ts"))
    }

    @Test
    fun `nine hour VOD computes full part count far beyond 5 parts`() {
        val nineHoursSec = 9.0 * 3600.0 // 32,400s
        val totalBytesAt8Mbps = 32_400_000_000L

        // 30-minute Time Cut parts -> 18 parts (never stuck at 5!)
        val timeParts = DownloadRules.computeEstimatedParts(
            cutMode = CutMode.TIME,
            totalDurationSeconds = nineHoursSec,
            totalEstimatedBytes = totalBytesAt8Mbps,
            maxPartBytes = 1000L * 1024L * 1024L,
            splitSeconds = 1800.0
        )
        assertEquals(18, timeParts)

        // 1 GB Size Split parts -> 31 parts (never stuck at 5!)
        val sizeParts = DownloadRules.computeEstimatedParts(
            cutMode = CutMode.SIZE,
            totalDurationSeconds = nineHoursSec,
            totalEstimatedBytes = totalBytesAt8Mbps,
            maxPartBytes = 1000L * 1024L * 1024L,
            splitSeconds = 0.0
        )
        assertTrue("Expected > 25 parts for 32.4 GB / 1 GB, got $sizeParts", sizeParts >= 30)

        val summary = DownloadRules.formatSegmentSummary(
            doneSegments = 3240,
            totalSegments = 3240,
            playlistSeconds = nineHoursSec,
            skippedSegments = 2
        )
        assertEquals("3240/3240 segs • 9:00:00 • 2 muted/skipped", summary)
    }

    @Test
    fun `nine hour VOD playlist with 3240 segments slices cleanly past part 5`() {
        val segments = (0 until 3240).map { i ->
            "https://d2vjef5jvl6bfs.cloudfront.net/vod9h/chunked/$i.ts"
        }
        // Simulate stopping after 5 × 30m parts (900 segments = 2.5 hours)
        val lastFinishedKey = DownloadRules.canonicalSegmentKey(segments[899])
        val remaining = DownloadRules.slicePendingSegmentsFast(
            segments = segments,
            lastSegmentKey = lastFinishedKey,
            seenKeys = emptySet(),
            urlOf = { it }
        )
        // Must continue with all remaining 2,340 segments (6.5 hours left!)
        assertEquals(2340, remaining.size)
        assertEquals("https://d2vjef5jvl6bfs.cloudfront.net/vod9h/chunked/900.ts", remaining.first())
        assertEquals("https://d2vjef5jvl6bfs.cloudfront.net/vod9h/chunked/3239.ts", remaining.last())
    }

    @Test
    fun `orphaned queued job detector catches stuck waiting slot items`() {
        // Stuck: DB says QUEUED, no running coroutine, not in pending queue
        assertTrue(
            DownloadRules.isOrphanedQueuedJob(
                statusIsQueued = true,
                hasRunningJob = false,
                isInPendingQueue = false
            )
        )
        // Normal waiting item in queue
        assertTrue(
            !DownloadRules.isOrphanedQueuedJob(
                statusIsQueued = true,
                hasRunningJob = false,
                isInPendingQueue = true
            )
        )
        // Actively running item
        assertTrue(
            !DownloadRules.isOrphanedQueuedJob(
                statusIsQueued = true,
                hasRunningJob = true,
                isInPendingQueue = false
            )
        )
    }
}
