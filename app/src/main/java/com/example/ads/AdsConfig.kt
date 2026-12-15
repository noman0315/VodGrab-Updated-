package com.example.ads

/**
 * Standalone Ads Configuration File (Code-only — no Ads UI inside the app).
 *
 * Edit the values below directly in code before building your APK:
 *  - Choose your ad network: AdNetwork.NONE, AdNetwork.ADMOB, or AdNetwork.UNITY_ADS
 *  - Paste your AdMob Unit IDs, Unity Ads Game ID / Placement IDs, or a custom ad link.
 */
object AdsConfig {

    enum class AdNetwork {
        NONE,
        ADMOB,
        UNITY_ADS,
        CUSTOM_LINK
    }

    // Master switch: set to true when you add your real IDs/link
    const val ENABLE_ADS: Boolean = false

    // Select which ad network to use
    val ACTIVE_NETWORK: AdNetwork = AdNetwork.UNITY_ADS

    // --- AdMob Settings (paste your IDs here) ---
    const val ADMOB_TEST_MODE: Boolean = true
    const val ADMOB_APP_ID: String = "ca-app-pub-3940256099942544~3347511713"
    const val ADMOB_BANNER_ID: String = "ca-app-pub-3940256099942544/6300978111"
    const val ADMOB_INTERSTITIAL_ID: String = "ca-app-pub-3940256099942544/1033173712"
    const val ADMOB_REWARDED_ID: String = "ca-app-pub-3940256099942544/5224354917"

    // --- Unity Ads Settings (paste your Game ID & Placement IDs here) ---
    const val UNITY_TEST_MODE: Boolean = true
    const val UNITY_GAME_ID: String = ""
    const val UNITY_BANNER_PLACEMENT: String = "Banner_Android"
    const val UNITY_INTERSTITIAL_PLACEMENT: String = "Interstitial_Android"
    const val UNITY_REWARDED_PLACEMENT: String = "Rewarded_Android"

    // --- Custom Ad Link / Script URL (optional) ---
    const val CUSTOM_AD_LINK: String = ""
    const val CUSTOM_AD_CODE: String = ""
}
