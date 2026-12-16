# ClipForge

English Android stream and clip downloader built with Kotlin, Jetpack Compose, and Material 3.

## Download APK from GitHub

Every push to `main` (or manual run from the **Actions** tab) automatically builds the Android APK using GitHub Actions:

1. Open the **Releases** section on the right side of this GitHub repository and download **`ClipForge-debug.apk`** from **ClipForge Latest Build**, **OR**
2. Open the **Actions** tab → select the latest **Build Android APK** run → download **`ClipForge-APK`** under **Artifacts**.

## Key Features

- **Auto-Download on Paste & Share**: Paste a Twitch VOD/clip, Kick stream/clip, or direct MP4/HLS link (or share directly from another app) to automatically queue and download.
- **Smart Size & Time Cutting**: Split downloads by max MB size or exact `HH:MM:SS` time ranges.
- **Instant Temp-File Cleanup**: Each temporary `.part.tmp` file is deleted immediately after the part is safely committed to `Movies/ClipForge` via MediaStore.
- **Twitch & Kick Clips Explorer**: Browse recent public clips by channel name or URL, preview them, and grab clips with one tap.
- **Built-in Media Preview**: Preview video thumbnails, metadata, and direct/saved playback before or after downloading.
- **yt-dlp Engine Optimizer**: ETag-cached release checker (Stable & Nightly) and auto-generated optimized cutting commands.
- **AdMob Ready (No Play Console Needed)**: Pre-loaded with Google's official test AdMob IDs and an in-app configuration screen for custom unit IDs.

## Local Build

```bash
cp .env.example .env
base64 -d debug.keystore.base64 > debug.keystore
./gradlew :app:assembleDebug
```
