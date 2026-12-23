package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

enum class PlatformType(val displayName: String) {
    TWITCH("Twitch"),
    KICK("Kick"),
    DIRECT("Direct"),
    HLS("HLS Stream")
}

enum class CutMode(val displayName: String) {
    NONE("Full Video"),
    SIZE("Size Split"),
    TIME("Time Cut")
}

enum class DownloadStatus(val displayName: String) {
    QUEUED("Queued"),
    RESOLVING("Resolving"),
    DOWNLOADING("Downloading"),
    PAUSED("Paused"),
    SPLITTING("Cutting Part"),
    CONVERTING_MP4("Converting MP4"),
    CLEANING_TEMP("Cleaning Temp"),
    COMPLETED("Completed"),
    FAILED("Failed"),
    CANCELLED("Cancelled")
}

enum class YtDlpChannel(val displayName: String, val repoPath: String) {
    STABLE("Stable", "yt-dlp/yt-dlp"),
    NIGHTLY("Nightly", "yt-dlp/yt-dlp-nightly-builds")
}

enum class VideoQuality(val displayName: String, val maxHeight: Int) {
    AUTO("Auto", 0),
    P1080("1080p", 1080),
    P720("720p", 720),
    P480("480p", 480),
    P360("360p", 360)
}

data class StreamQualityOption(
    val id: String,
    val label: String,
    val height: Int,
    val bandwidthBps: Long,
    val estimatedSizeBytes: Long,
    val playlistUrl: String,
    val fps: Int = 0
) {
    val mbps: Float
        get() = if (bandwidthBps > 0L) (bandwidthBps / 1_000_000.0).toFloat() else 0f
}

data class MediaPreviewInfo(
    val sourceUrl: String,
    val title: String,
    val channel: String,
    val platform: PlatformType,
    val durationSeconds: Long,
    val estimatedSizeBytes: Long,
    val resolution: String,
    val thumbnailUrl: String?,
    val streamUrl: String?,
    val isClip: Boolean = false,
    val qualityOptions: List<StreamQualityOption> = emptyList(),
    val isValidated: Boolean = false
)

data class ClipItem(
    val id: String,
    val title: String,
    val creator: String,
    val channel: String,
    val platform: PlatformType,
    val durationSeconds: Long,
    val viewCount: Long,
    val thumbnailUrl: String?,
    val clipUrl: String,
    val playbackUrl: String?,
    val createdAt: String
)

data class YtDlpReleaseInfo(
    val version: String,
    val channel: YtDlpChannel,
    val publishedAt: String,
    val notes: String,
    val assetSizeBytes: Long,
    val htmlUrl: String,
    val checkedAtMillis: Long = System.currentTimeMillis()
)

data class AdMobConfig(
    val enabled: Boolean = true,
    val testMode: Boolean = true,
    val appId: String = DEFAULT_TEST_APP_ID,
    val bannerUnitId: String = DEFAULT_TEST_BANNER_ID,
    val interstitialUnitId: String = DEFAULT_TEST_INTERSTITIAL_ID,
    val rewardedUnitId: String = DEFAULT_TEST_REWARDED_ID
) {
    companion object {
        // Official Google AdMob test IDs — safe to use without a Play Console account
        const val DEFAULT_TEST_APP_ID = "ca-app-pub-3940256099942544~3347511713"
        const val DEFAULT_TEST_BANNER_ID = "ca-app-pub-3940256099942544/6300978111"
        const val DEFAULT_TEST_INTERSTITIAL_ID = "ca-app-pub-3940256099942544/1033173712"
        const val DEFAULT_TEST_REWARDED_ID = "ca-app-pub-3940256099942544/5224354917"
    }
}

@Entity(tableName = "download_records")
data class DownloadRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceUrl: String,
    val streamUrl: String?,
    val title: String,
    val channel: String,
    val platformName: String,
    val cutModeName: String,
    val statusName: String,
    val progress: Float,
    val partsCompleted: Int,
    val partsTotal: Int,
    val savedBytes: Long,
    val estimatedTotalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val etaSeconds: Long = -1L,
    val tempReclaimedBytes: Long,
    val lastPartPath: String?,
    val thumbnailUrl: String?,
    val durationSeconds: Long,
    val errorMessage: String? = null,
    val cutSpecSummary: String = "Full video",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val platform: PlatformType
        get() = PlatformType.entries.find { it.name == platformName } ?: PlatformType.DIRECT

    val cutMode: CutMode
        get() = CutMode.entries.find { it.name == cutModeName } ?: CutMode.NONE

    val status: DownloadStatus
        get() = DownloadStatus.entries.find { it.name == statusName } ?: DownloadStatus.QUEUED
}

@Entity(tableName = "converted_videos")
data class ConvertedVideo(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fileName: String,
    val locationPath: String,
    val contentUri: String,
    val formatLabel: String = "MP4",
    val sizeBytes: Long = 0L,
    val platformName: String = PlatformType.TWITCH.name,
    val sourceTitle: String = "",
    val partNumber: Int = 1,
    val createdAt: Long = System.currentTimeMillis()
) {
    val platform: PlatformType
        get() = PlatformType.entries.find { it.name == platformName } ?: PlatformType.DIRECT
}

