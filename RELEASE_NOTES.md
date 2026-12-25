# ClipForge v1.1

ClipForge v1.1 brings faster, smarter downloading, instant resume recovery, accurate real-time speed and size estimates, queue management, and improved Kick HLS compatibility.

## What's New in v1.1

### Instant Resume & Smarter Estimates
- **Instant Resume (No Slow Re-Calculation):** Finalized VOD HLS playlists are now cached locally per job. Resuming skips the old double network playlist fetch and jumps straight past already-completed parts and segments using a fast segment cursor.
- **Live Streaming Speed & ETA:** HLS chunks now stream bytes in real time to a ~280 ms live telemetry meter instead of waiting for whole multi-MB `.ts` segments to buffer. Speed, ETA, percentage, and downloaded bytes update smoothly from the very start.
- **Stable Total Size Estimates:** Raw downloaded TS/MP4 bytes are tracked separately from remuxed MP4 sizes and anchored to the locked playlist count, preventing estimate jumps (e.g., 7 GB jumping to 13 GB) on reload or after part conversion.
- **Faster Single-Download Recovery:** Pausing competing downloads immediately aborts their open HTTP sockets and scales a lone active download up to 4 parallel HLS connections with a sliding-window throughput meter for rapid speed recovery.
- **Clearer Queue Progress UI:** Progress rows now display live percentage alongside downloaded/estimated size (e.g., `42% • 3.2 GB / ~7.5 GB`) and crisp `Resuming…` / `Connecting…` states instead of stalling on `Calculating...`.

### Queue, Validation & Bitrate Controls
- **Download Queue Limit (1–5):** Configure how many downloads run concurrently (strictly capped at max 5) directly from Grab or Queue settings with FIFO auto-dispatching.
- **Link Validation & VOD Details:** Validate links before downloading to inspect available HLS quality options, exact Mbps bitrates, and estimated file sizes.
- **Start / End Range in Size Mode:** Trim specific sections (`HH:MM:SS`) even when splitting files by maximum MB size.
- **Strict Bitrate Matching:** Target specific bitrates (e.g., 1080p @ 4.0 Mbps). If an exact variant is unavailable, ClipForge lists active bitrates and offers a one-tap re-encode option.

### Platform & Usability Fixes
- **Kick HLS & Cloudflare Reliability:** Fixed Kick playlist errors, rotating Origin/Referer 403s, URL unescaping, and real error reporting with automatic retries.
- **Wake Up Screen in Downloads Tab:** Added a quick Wake Up Screen toggle card inside the Downloads (Queue) tab synced with Grab settings so long downloads stay active without screen sleep.
- **Ads Disabled:** Ads remain turned off in v1.1 for a clean utility experience.
