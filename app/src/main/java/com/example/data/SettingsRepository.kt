package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.vodGrabDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "vodgrab_settings"
)

data class AppSettings(
    val autoDownloadOnPaste: Boolean = true,
    val instantTempCleanup: Boolean = true,
    val defaultCutMode: CutMode = CutMode.SIZE,
    val maxPartSizeMb: Int = 50,
    val timeStartText: String = "00:00:00",
    val timeEndText: String = "00:05:00",
    val segmentDurationSeconds: Int = 60,
    val ytDlpChannel: YtDlpChannel = YtDlpChannel.STABLE,
    val ytDlpAutoCheck: Boolean = true,
    val installedYtDlpVersion: String = "2025.03.31",
    val lastYtDlpCheckMillis: Long = 0L,
    val disclaimerAccepted: Boolean = false,
    val keepScreenAwake: Boolean = false,
    val preferredQuality: VideoQuality = VideoQuality.AUTO,
    val targetBitrateMbps: Float = 0f,
    val maxConcurrentDownloads: Int = 1,
    val sizeStartText: String = "",
    val sizeEndText: String = "",
    val adMobConfig: AdMobConfig = AdMobConfig()
)

class SettingsRepository(private val context: Context) {

    private object Keys {
        val AUTO_DOWNLOAD = booleanPreferencesKey("auto_download_on_paste")
        val INSTANT_CLEANUP = booleanPreferencesKey("instant_temp_cleanup")
        val DEFAULT_CUT_MODE = stringPreferencesKey("default_cut_mode")
        val MAX_PART_SIZE_MB = intPreferencesKey("max_part_size_mb")
        val TIME_START = stringPreferencesKey("time_start")
        val TIME_END = stringPreferencesKey("time_end")
        val SEGMENT_SECONDS = intPreferencesKey("segment_seconds")
        val YTDLP_CHANNEL = stringPreferencesKey("ytdlp_channel")
        val YTDLP_AUTO_CHECK = booleanPreferencesKey("ytdlp_auto_check")
        val YTDLP_VERSION = stringPreferencesKey("ytdlp_version")
        val YTDLP_LAST_CHECK = longPreferencesKey("ytdlp_last_check")
        val DISCLAIMER_ACCEPTED = booleanPreferencesKey("disclaimer_accepted")
        val KEEP_SCREEN_AWAKE = booleanPreferencesKey("keep_screen_awake")
        val PREFERRED_QUALITY = stringPreferencesKey("preferred_quality")
        val TARGET_BITRATE_MBPS = floatPreferencesKey("target_bitrate_mbps")
        val MAX_CONCURRENT_DOWNLOADS = intPreferencesKey("max_concurrent_downloads")
        val SIZE_START = stringPreferencesKey("size_start")
        val SIZE_END = stringPreferencesKey("size_end")

        val ADS_ENABLED = booleanPreferencesKey("ads_enabled")
        val ADS_TEST_MODE = booleanPreferencesKey("ads_test_mode")
        val ADS_APP_ID = stringPreferencesKey("ads_app_id")
        val ADS_BANNER_ID = stringPreferencesKey("ads_banner_id")
        val ADS_INTERSTITIAL_ID = stringPreferencesKey("ads_interstitial_id")
        val ADS_REWARDED_ID = stringPreferencesKey("ads_rewarded_id")
    }

    val settingsFlow: Flow<AppSettings> = context.vodGrabDataStore.data.map { prefs ->
        AppSettings(
            autoDownloadOnPaste = prefs[Keys.AUTO_DOWNLOAD] ?: true,
            instantTempCleanup = prefs[Keys.INSTANT_CLEANUP] ?: true,
            defaultCutMode = CutMode.entries.find { it.name == prefs[Keys.DEFAULT_CUT_MODE] } ?: CutMode.SIZE,
            maxPartSizeMb = prefs[Keys.MAX_PART_SIZE_MB] ?: 50,
            timeStartText = prefs[Keys.TIME_START] ?: "00:00:00",
            timeEndText = prefs[Keys.TIME_END] ?: "00:05:00",
            segmentDurationSeconds = prefs[Keys.SEGMENT_SECONDS] ?: 60,
            ytDlpChannel = YtDlpChannel.entries.find { it.name == prefs[Keys.YTDLP_CHANNEL] } ?: YtDlpChannel.STABLE,
            ytDlpAutoCheck = prefs[Keys.YTDLP_AUTO_CHECK] ?: true,
            installedYtDlpVersion = prefs[Keys.YTDLP_VERSION] ?: "2025.03.31",
            lastYtDlpCheckMillis = prefs[Keys.YTDLP_LAST_CHECK] ?: 0L,
            disclaimerAccepted = prefs[Keys.DISCLAIMER_ACCEPTED] ?: false,
            keepScreenAwake = prefs[Keys.KEEP_SCREEN_AWAKE] ?: false,
            preferredQuality = VideoQuality.entries.find { it.name == prefs[Keys.PREFERRED_QUALITY] } ?: VideoQuality.AUTO,
            targetBitrateMbps = prefs[Keys.TARGET_BITRATE_MBPS] ?: 0f,
            maxConcurrentDownloads = (prefs[Keys.MAX_CONCURRENT_DOWNLOADS] ?: 1).coerceIn(1, 5),
            sizeStartText = prefs[Keys.SIZE_START] ?: "",
            sizeEndText = prefs[Keys.SIZE_END] ?: "",
            adMobConfig = AdMobConfig(
                enabled = prefs[Keys.ADS_ENABLED] ?: true,
                testMode = prefs[Keys.ADS_TEST_MODE] ?: true,
                appId = prefs[Keys.ADS_APP_ID] ?: AdMobConfig.DEFAULT_TEST_APP_ID,
                bannerUnitId = prefs[Keys.ADS_BANNER_ID] ?: AdMobConfig.DEFAULT_TEST_BANNER_ID,
                interstitialUnitId = prefs[Keys.ADS_INTERSTITIAL_ID] ?: AdMobConfig.DEFAULT_TEST_INTERSTITIAL_ID,
                rewardedUnitId = prefs[Keys.ADS_REWARDED_ID] ?: AdMobConfig.DEFAULT_TEST_REWARDED_ID
            )
        )
    }

    suspend fun setAutoDownload(enabled: Boolean) {
        context.vodGrabDataStore.edit { it[Keys.AUTO_DOWNLOAD] = enabled }
    }

    suspend fun setInstantTempCleanup(enabled: Boolean) {
        context.vodGrabDataStore.edit { it[Keys.INSTANT_CLEANUP] = enabled }
    }

    suspend fun setCutConfig(
        mode: CutMode,
        maxPartSizeMb: Int,
        timeStart: String,
        timeEnd: String,
        segmentSeconds: Int
    ) {
        context.vodGrabDataStore.edit {
            it[Keys.DEFAULT_CUT_MODE] = mode.name
            it[Keys.MAX_PART_SIZE_MB] = maxPartSizeMb.coerceIn(5, 2000)
            it[Keys.TIME_START] = timeStart
            it[Keys.TIME_END] = timeEnd
            it[Keys.SEGMENT_SECONDS] = segmentSeconds.coerceIn(10, 3600)
        }
    }

    suspend fun setYtDlpPreferences(channel: YtDlpChannel, autoCheck: Boolean) {
        context.vodGrabDataStore.edit {
            it[Keys.YTDLP_CHANNEL] = channel.name
            it[Keys.YTDLP_AUTO_CHECK] = autoCheck
        }
    }

    suspend fun recordYtDlpCheck(version: String, timestamp: Long = System.currentTimeMillis()) {
        context.vodGrabDataStore.edit {
            it[Keys.YTDLP_VERSION] = version
            it[Keys.YTDLP_LAST_CHECK] = timestamp
        }
    }

    suspend fun setDisclaimerAccepted(accepted: Boolean) {
        context.vodGrabDataStore.edit { it[Keys.DISCLAIMER_ACCEPTED] = accepted }
    }

    suspend fun setKeepScreenAwake(enabled: Boolean) {
        context.vodGrabDataStore.edit { it[Keys.KEEP_SCREEN_AWAKE] = enabled }
    }

    suspend fun setQualityAndBitrate(quality: VideoQuality, bitrateMbps: Float) {
        context.vodGrabDataStore.edit {
            it[Keys.PREFERRED_QUALITY] = quality.name
            it[Keys.TARGET_BITRATE_MBPS] = bitrateMbps.coerceIn(0f, 30f)
        }
    }

    suspend fun setMaxConcurrentDownloads(limit: Int) {
        context.vodGrabDataStore.edit {
            it[Keys.MAX_CONCURRENT_DOWNLOADS] = limit.coerceIn(1, 5)
        }
    }

    suspend fun setSizeCutRange(startText: String, endText: String) {
        context.vodGrabDataStore.edit {
            it[Keys.SIZE_START] = startText.trim()
            it[Keys.SIZE_END] = endText.trim()
        }
    }

    suspend fun saveAdMobConfig(config: AdMobConfig) {
        context.vodGrabDataStore.edit {
            it[Keys.ADS_ENABLED] = config.enabled
            it[Keys.ADS_TEST_MODE] = config.testMode
            it[Keys.ADS_APP_ID] = config.appId.trim()
            it[Keys.ADS_BANNER_ID] = config.bannerUnitId.trim()
            it[Keys.ADS_INTERSTITIAL_ID] = config.interstitialUnitId.trim()
            it[Keys.ADS_REWARDED_ID] = config.rewardedUnitId.trim()
        }
    }
}
