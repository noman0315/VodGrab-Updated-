package com.example.ads

import android.app.Activity
import android.content.Context
import android.util.Log
import com.example.BuildConfig
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.unity3d.ads.IUnityAdsInitializationListener
import com.unity3d.ads.IUnityAdsLoadListener
import com.unity3d.ads.IUnityAdsShowListener
import com.unity3d.ads.UnityAds
import com.unity3d.services.banners.BannerErrorInfo
import com.unity3d.services.banners.BannerView
import com.unity3d.services.banners.UnityBannerSize

object UnityAdsManager {
    private const val TAG = "ClipForgeAds"

    @Volatile
    private var isInitialized = false

    @Volatile
    private var isInterstitialLoaded = false

    @Volatile
    private var lastInterstitialShownAt = 0L

    private val isActive: Boolean
        get() = AdsConfig.ENABLE_ADS &&
            AdsConfig.ACTIVE_NETWORK == AdsConfig.AdNetwork.UNITY_ADS &&
            AdsConfig.UNITY_GAME_ID.isNotBlank()

    private val effectiveTestMode: Boolean
        get() = AdsConfig.UNITY_TEST_MODE || BuildConfig.DEBUG

    fun initialize(context: Context) {
        if (!isActive || isInitialized) return
        val testMode = effectiveTestMode
        runCatching {
            UnityAds.initialize(
                context.applicationContext,
                AdsConfig.UNITY_GAME_ID,
                testMode,
                object : IUnityAdsInitializationListener {
                    override fun onInitializationComplete() {
                        isInitialized = true
                        Log.d(TAG, "Unity Ads initialized (testMode=$testMode)")
                        loadInterstitial()
                    }

                    override fun onInitializationFailed(
                        error: UnityAds.UnityAdsInitializationError?,
                        message: String?
                    ) {
                        Log.w(TAG, "Unity Ads init failed: $error — $message")
                    }
                }
            )
        }.onFailure {
            Log.w(TAG, "Unity Ads initialize error: ${it.message}")
        }
    }

    fun loadInterstitial() {
        if (!isActive || AdsConfig.UNITY_INTERSTITIAL_PLACEMENT.isBlank()) return
        runCatching {
            UnityAds.load(
                AdsConfig.UNITY_INTERSTITIAL_PLACEMENT,
                object : IUnityAdsLoadListener {
                    override fun onUnityAdsAdLoaded(placementId: String?) {
                        isInterstitialLoaded = true
                        Log.d(TAG, "Interstitial loaded: $placementId")
                    }

                    override fun onUnityAdsFailedToLoad(
                        placementId: String?,
                        error: UnityAds.UnityAdsLoadError?,
                        message: String?
                    ) {
                        isInterstitialLoaded = false
                        Log.w(TAG, "Interstitial failed to load ($placementId): $error — $message")
                    }
                }
            )
        }
    }

    fun showInterstitialIfReady(activity: Activity) {
        if (!isActive) return
        if (activity.isFinishing || activity.isDestroyed) return
        if (!isInitialized) {
            Log.d(TAG, "Unity Ads not initialized yet; initializing now.")
            initialize(activity)
            return
        }
        if (!isInterstitialLoaded) {
            Log.d(TAG, "Interstitial not loaded yet; requesting reload.")
            loadInterstitial()
            return
        }
        val now = System.currentTimeMillis()
        if (lastInterstitialShownAt > 0L && now - lastInterstitialShownAt < AdsConfig.INTERSTITIAL_COOLDOWN_MS) {
            Log.d(TAG, "Interstitial skipped due to cooldown.")
            return
        }

        isInterstitialLoaded = false
        lastInterstitialShownAt = now

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
            runCatching {
                UnityAds.show(
                    activity,
                    AdsConfig.UNITY_INTERSTITIAL_PLACEMENT,
                    object : IUnityAdsShowListener {
                        override fun onUnityAdsShowFailure(
                            placementId: String?,
                            error: UnityAds.UnityAdsShowError?,
                            message: String?
                        ) {
                            Log.w(TAG, "Interstitial show failed: $error — $message")
                            loadInterstitial()
                        }

                        override fun onUnityAdsShowStart(placementId: String?) {
                            Log.d(TAG, "Interstitial started: $placementId")
                        }

                        override fun onUnityAdsShowClick(placementId: String?) {}
                        override fun onUnityAdsShowComplete(
                            placementId: String?,
                            state: UnityAds.UnityAdsShowCompletionState?
                        ) {
                            loadInterstitial()
                        }
                    }
                )
            }.onFailure {
                Log.w(TAG, "UnityAds.show exception: ${it.message}")
                loadInterstitial()
            }
        }
    }
}

@Composable
fun UnityBannerAdView(modifier: Modifier = Modifier) {
    if (!AdsConfig.ENABLE_ADS ||
        AdsConfig.ACTIVE_NETWORK != AdsConfig.AdNetwork.UNITY_ADS ||
        AdsConfig.UNITY_BANNER_PLACEMENT.isBlank()
    ) {
        return
    }

    val context = LocalContext.current
    val activity = context as? Activity ?: return
    var bannerLoaded by remember { mutableStateOf(false) }

    val bannerView = remember(activity) {
        BannerView(
            activity,
            AdsConfig.UNITY_BANNER_PLACEMENT,
            UnityBannerSize(320, 50)
        ).apply {
            listener = object : BannerView.Listener() {
                override fun onBannerLoaded(bannerAdView: BannerView?) {
                    bannerLoaded = true
                }

                override fun onBannerFailedToLoad(
                    bannerAdView: BannerView?,
                    errorInfo: BannerErrorInfo?
                ) {
                    bannerLoaded = false
                }
            }
            load()
        }
    }

    DisposableEffect(bannerView) {
        onDispose {
            runCatching { bannerView.destroy() }
        }
    }

    if (bannerLoaded) {
        Box(
            modifier = modifier
                .fillMaxWidth()
                .wrapContentHeight(),
            contentAlignment = Alignment.Center
        ) {
            AndroidView(factory = { bannerView })
        }
    }
}
