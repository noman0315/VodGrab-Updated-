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
    }
}
