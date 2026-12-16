package com.example.ads

/**
 * Standalone Ads Configuration File (Code-only — no Ads UI inside the app).
 *
 * Edit the values below directly in code before building your APK:
 *  - Set UNITY_TEST_MODE = true while testing on your own phone.
 *  - Set UNITY_TEST_MODE = false right before publishing to APKPure.
 */
object AdsConfig {

    enum class AdNetwork {
        NONE,
        ADMOB,
        UNITY_ADS,
        CUSTOM_LINK
    }

    // Master switch
    const val ENABLE_ADS: Boolean = true

    // Active ad network
    val ACTIVE_NETWORK: AdNetwork = AdNetwork.UNITY_ADS

    // --- Unity Ads Settings (your live credentials) ---
    // IMPORTANT: Keep true while testing on your own device; flip to false before APKPure release!
    const val UNITY_TEST_MODE: Boolean = true
    const val UNITY_GAME_ID: String = "800537283"
    const val UNITY_BANNER_PLACEMENT: String = "BP_Banner_Android"
    const val UNITY_INTERSTITIAL_PLACEMENT: String = "BP_Interstitial_Android"
    const val UNITY_REWARDED_PLACEMENT: String = "Rewarded_Android"

    // Minimum gap between interstitial ads (prevents spamming users)
    const val INTERSTITIAL_COOLDOWN_MS: Long = 120_000L // 2 minutes

    // --- AdMob Settings (for future Play Store release) ---
    const val ADMOB_TEST_MODE: Boolean = true
    const val ADMOB_APP_ID: String = "ca-app-pub-3940256099942544~3347511713"
    const val ADMOB_BANNER_ID: String = "ca-app-pub-3940256099942544/6300978111"
    const val ADMOB_INTERSTITIAL_ID: String = "ca-app-pub-3940256099942544/1033173712"
    const val ADMOB_REWARDED_ID: String = "ca-app-pub-3940256099942544/5224354917"

    // --- Custom Ad Link / Script URL (optional) ---
    const val CUSTOM_AD_LINK: String = ""
    const val CUSTOM_AD_CODE: String = ""
}
