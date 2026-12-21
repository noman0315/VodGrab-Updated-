package com.example.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.AdMobConfig
import com.example.data.AppSettings
import com.example.data.ClipItem
import com.example.data.ConvertedVideo
import com.example.data.CutMode
import com.example.data.DownloadRecord
import com.example.data.DownloadStatus
import com.example.data.MediaPreviewInfo
import com.example.data.PlatformType
import com.example.data.SettingsRepository
import com.example.data.VodGrabDatabase
import com.example.data.YtDlpChannel
import com.example.data.YtDlpReleaseInfo
import com.example.engine.ChunkedDownloadEngine
import com.example.engine.SavedPartInfo
import com.example.engine.SocialPlanResult
import com.example.engine.SocialPreset
import com.example.engine.StreamResolver
import com.example.engine.VideoMediaInfo
import com.example.engine.VideoStudioEngine
import com.example.engine.YtDlpUpdateService
import com.example.service.DownloadForegroundService
import com.example.util.Formatters
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class MainTab {
    GRAB, STUDIO, QUEUE, FILES, CLIPS, ENGINE
}

data class VodGrabUiState(
    val selectedTab: MainTab = MainTab.GRAB,
    val urlInput: String = "",
    val isResolvingPreview: Boolean = false,
    val activePreview: MediaPreviewInfo? = null,
    val showPreviewDialog: Boolean = false,
    val showDisclaimerDialog: Boolean = false,
    val tempCacheBytes: Long = 0L,

    // Clips Explorer
    val clipPlatform: PlatformType = PlatformType.TWITCH,
    val clipQuery: String = "",
    val isLoadingClips: Boolean = false,
    val clips: List<ClipItem> = emptyList(),
    val clipsError: String? = null,

    // yt-dlp Engine Optimizer
    val isCheckingYtDlp: Boolean = false,
    val latestRelease: YtDlpReleaseInfo? = null,
    val ytDlpError: String? = null,

    // Creator Video Studio
    val studioUri: Uri? = null,
    val studioInfo: VideoMediaInfo? = null,
    val studioPreviewBitmap: Bitmap? = null,
    val isStudioInspecting: Boolean = false,
    val isStudioBusy: Boolean = false,
    val studioProgress: Float = 0f,
    val studioStatusText: String = "",
    val studioError: String? = null,
    val studioLastSaved: SavedPartInfo? = null,
    val studioLastSavedCount: Int = 0,
    val studioSelectedPreset: SocialPreset = SocialPreset.DISCORD_8
)

class VodGrabViewModel(application: Application) : AndroidViewModel(application) {
    private val settingsRepo = SettingsRepository(application)
    private val db = VodGrabDatabase.getInstance(application)
    private val dao = db.downloadDao()
    private val convertedDao = db.convertedVideoDao()
    private val resolver = StreamResolver()
    private val downloadEngine = ChunkedDownloadEngine(application)
    private val studioEngine = VideoStudioEngine(application)
    private val ytDlpService = YtDlpUpdateService()

    private val _uiState = MutableStateFlow(VodGrabUiState())
    val uiState: StateFlow<VodGrabUiState> = _uiState.asStateFlow()

    val settings: StateFlow<AppSettings> = settingsRepo.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = AppSettings()
    )

    val downloads: StateFlow<List<DownloadRecord>> = dao.observeAll().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val convertedVideos: StateFlow<List<ConvertedVideo>> = convertedDao.observeAll().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    val totalReclaimedBytes: StateFlow<Long> = dao.observeTotalReclaimedBytes().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 0L
    )

    val totalPartsSaved: StateFlow<Int> = dao.observeTotalPartsSaved().stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 0
    )

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages = _messages.asSharedFlow()

    private val activeJobs = mutableMapOf<Long, Job>()
    private val pausedJobIds = mutableMapOf<Long, Boolean>()
    private var lastAutoProcessedUrl: String? = null
    private var lastNotifUpdateMs: Long = 0L

    init {
        refreshTempCacheSize()
        DownloadForegroundService.stopAllCallback = {
            cancelAllActiveDownloads()
        }
        viewModelScope.launch {
            downloads.collect { list ->
                syncForegroundService(list)
            }
        }
    }

    fun selectTab(tab: MainTab) {
        _uiState.update { it.copy(selectedTab = tab) }
        if (tab == MainTab.QUEUE) refreshTempCacheSize()
    }

    fun onUrlInputChange(value: String) {
        _uiState.update { it.copy(urlInput = value) }
    }

    fun handlePastedOrSharedText(rawText: String, fromShareIntent: Boolean = false) {
        val extracted = Formatters.extractFirstUrl(rawText) ?: rawText.trim()
        if (extracted.isBlank()) {
            emitMessage("No valid URL found in clipboard.")
            return
        }
        _uiState.update {
            it.copy(
                urlInput = extracted,
                selectedTab = if (fromShareIntent) MainTab.GRAB else it.selectedTab
            )
        }
        if (settings.value.autoDownloadOnPaste && Formatters.isValidVideoUrl(extracted)) {
            if (extracted != lastAutoProcessedUrl || !fromShareIntent) {
                lastAutoProcessedUrl = extracted
                emitMessage("Link detected — auto-starting download with temp cleanup.")
                startDownloadFromUrl(extracted)
            }
        } else {
            emitMessage("Link pasted. Tap Preview or Download Now.")
        }
    }

    fun previewCurrentUrl() {
        val url = _uiState.value.urlInput.trim()
        if (url.isBlank()) {
            emitMessage("Paste a Twitch, Kick, or direct video link first.")
            return
        }
        previewUrl(url)
    }

    fun previewUrl(url: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isResolvingPreview = true) }
            resolver.resolvePreview(url)
                .onSuccess { info ->
                    _uiState.update {
                        it.copy(
                            isResolvingPreview = false,
                            activePreview = info,
                            showPreviewDialog = true
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update { it.copy(isResolvingPreview = false) }
                    emitMessage(err.message ?: "Unable to resolve media preview.")
                }
        }
    }

    fun previewClip(clip: ClipItem) {
        val info = MediaPreviewInfo(
            sourceUrl = clip.clipUrl,
            title = clip.title,
            channel = clip.channel,
            platform = clip.platform,
            durationSeconds = clip.durationSeconds,
            estimatedSizeBytes = clip.durationSeconds * 700_000L,
            resolution = "1080p",
            thumbnailUrl = clip.thumbnailUrl,
            streamUrl = clip.playbackUrl ?: clip.clipUrl,
            isClip = true
        )
        _uiState.update { it.copy(activePreview = info, showPreviewDialog = true) }
    }

    fun previewSavedRecord(record: DownloadRecord) {
        val info = MediaPreviewInfo(
            sourceUrl = record.sourceUrl,
            title = record.title,
            channel = record.channel,
            platform = record.platform,
            durationSeconds = record.durationSeconds,
            estimatedSizeBytes = record.savedBytes,
            resolution = "Saved Part",
            thumbnailUrl = record.thumbnailUrl,
            streamUrl = record.lastPartPath ?: record.streamUrl,
            isClip = false
        )
        _uiState.update { it.copy(activePreview = info, showPreviewDialog = true) }
    }

    fun previewConvertedVideo(video: ConvertedVideo) {
        val info = MediaPreviewInfo(
            sourceUrl = video.contentUri,
            title = video.fileName,
            channel = video.locationPath,
            platform = video.platform,
            durationSeconds = 0L,
            estimatedSizeBytes = video.sizeBytes,
            resolution = video.formatLabel,
            thumbnailUrl = null,
            streamUrl = video.contentUri,
            isClip = false
        )
        _uiState.update { it.copy(activePreview = info, showPreviewDialog = true) }
    }

    fun dismissPreview() {
        _uiState.update { it.copy(showPreviewDialog = false) }
    }

    fun acceptDisclaimer() {
        _uiState.update { it.copy(showDisclaimerDialog = false) }
        viewModelScope.launch {
            settingsRepo.setDisclaimerAccepted(true)
        }
    }

    fun startDownloadFromCurrentUrl() {
        val url = _uiState.value.urlInput.trim()
        if (url.isBlank()) {
            emitMessage("Please enter or paste a valid video URL.")
            return
        }
        startDownloadFromUrl(url)
    }

    fun startDownloadFromPreview(info: MediaPreviewInfo) {
        _uiState.update { it.copy(showPreviewDialog = false) }
        enqueueAndRun(info)
    }

    fun startDownloadFromClip(clip: ClipItem) {
        val info = MediaPreviewInfo(
            sourceUrl = clip.clipUrl,
            title = clip.title,
            channel = clip.channel,
            platform = clip.platform,
            durationSeconds = clip.durationSeconds,
            estimatedSizeBytes = clip.durationSeconds * 700_000L,
            resolution = "1080p",
            thumbnailUrl = clip.thumbnailUrl,
            streamUrl = clip.playbackUrl,
            isClip = true
        )
        enqueueAndRun(info)
    }

    private fun startDownloadFromUrl(url: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isResolvingPreview = true) }
            val resolved = resolver.resolvePreview(url).getOrElse {
                MediaPreviewInfo(
                    sourceUrl = url,
                    title = "Stream Download",
                    channel = resolver.detectPlatform(url).displayName,
                    platform = resolver.detectPlatform(url),
                    durationSeconds = 0L,
                    estimatedSizeBytes = 0L,
                    resolution = "Auto",
                    thumbnailUrl = null,
                    streamUrl = if (url.contains(".mp4") || url.contains(".webm")) url else null
                )
            }
            _uiState.update { it.copy(isResolvingPreview = false) }
            enqueueAndRun(resolved)
        }
    }

    private fun enqueueAndRun(info: MediaPreviewInfo) {
        val currentSettings = settings.value
        val cutSummary = when (currentSettings.defaultCutMode) {
            CutMode.NONE -> "Full video"
            CutMode.SIZE -> "Split every ${currentSettings.maxPartSizeMb} MB"
            CutMode.TIME -> {
                val mins = (currentSettings.segmentDurationSeconds / 60).coerceAtLeast(1)
                "${currentSettings.timeStartText} → ${currentSettings.timeEndText} • Split ${mins}m"
            }
        }

        val initialRecord = DownloadRecord(
            sourceUrl = info.sourceUrl,
            streamUrl = info.streamUrl,
            title = info.title,
            channel = info.channel,
            platformName = info.platform.name,
            cutModeName = currentSettings.defaultCutMode.name,
            statusName = DownloadStatus.RESOLVING.name,
            progress = 0f,
            partsCompleted = 0,
            partsTotal = 1,
            savedBytes = 0L,
            tempReclaimedBytes = 0L,
            lastPartPath = null,
            thumbnailUrl = info.thumbnailUrl,
            durationSeconds = info.durationSeconds,
            cutSpecSummary = cutSummary
        )

        viewModelScope.launch {
            val id = dao.insert(initialRecord)
            val savedRecord = initialRecord.copy(id = id)
            _uiState.update { it.copy(selectedTab = MainTab.QUEUE) }

            val directStream = info.streamUrl
            if (directStream.isNullOrBlank()) {
                dao.update(
                    savedRecord.copy(
                        statusName = DownloadStatus.FAILED.name,
                        errorMessage = "Could not extract a playable stream URL. Check that this video/VOD is public (not subscriber-only) and try again.",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                emitMessage("Stream link could not be extracted — verify the VOD or clip is public.")
                return@launch
            }

            val job = launch {
                var latest = savedRecord
                pausedJobIds[id] = false
                val result = downloadEngine.downloadWithSplitting(
                    downloadUrl = directStream,
                    title = info.title,
                    cutMode = currentSettings.defaultCutMode,
                    maxPartSizeMb = currentSettings.maxPartSizeMb,
                    timeStartText = currentSettings.timeStartText,
                    timeEndText = currentSettings.timeEndText,
                    segmentDurationSeconds = currentSettings.segmentDurationSeconds,
                    durationSeconds = info.durationSeconds,
                    instantTempCleanup = currentSettings.instantTempCleanup,
                    isPaused = { pausedJobIds[id] == true },
                    onPartSaved = { savedPart ->
                        convertedDao.insert(
                            ConvertedVideo(
                                fileName = savedPart.fileName,
                                locationPath = savedPart.locationPath,
                                contentUri = savedPart.contentUri,
                                formatLabel = savedPart.formatLabel,
                                sizeBytes = savedPart.sizeBytes,
                                platformName = info.platform.name,
                                sourceTitle = info.title,
                                partNumber = savedPart.partNumber
                            )
                        )
                    }
                ) { update ->
                    latest = latest.copy(
                        statusName = update.status.name,
                        progress = update.progress,
                        partsCompleted = update.partsCompleted,
                        partsTotal = update.partsTotal,
                        savedBytes = update.savedBytes,
                        estimatedTotalBytes = update.estimatedTotalBytes,
                        speedBytesPerSec = update.speedBytesPerSec,
                        etaSeconds = update.etaSeconds,
                        tempReclaimedBytes = update.tempReclaimedBytes,
                        lastPartPath = update.lastPartPath,
                        updatedAt = System.currentTimeMillis()
                    )
                    dao.update(latest)
                }

                result.onSuccess { done ->
                    refreshTempCacheSize()
                    emitMessage(
                        "Converted ${done.partsCompleted} MP4 part(s) • Freed ${Formatters.formatBytes(done.tempReclaimedBytes)} temp storage."
                    )
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) {
                        dao.update(
                            latest.copy(
                                statusName = DownloadStatus.CANCELLED.name,
                                errorMessage = "Cancelled by user.",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    } else {
                        dao.update(
                            latest.copy(
                                statusName = DownloadStatus.FAILED.name,
                                errorMessage = err.message ?: "Download failed.",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                        emitMessage(err.message ?: "Download failed.")
                    }
                    refreshTempCacheSize()
                }
                activeJobs.remove(id)
                pausedJobIds.remove(id)
            }
            activeJobs[id] = job
        }
    }

    fun retryDownload(record: DownloadRecord) {
        pausedJobIds.remove(record.id)
        activeJobs[record.id]?.cancel()
        activeJobs.remove(record.id)
        viewModelScope.launch {
            dao.update(
                record.copy(
                    statusName = DownloadStatus.RESOLVING.name,
                    progress = 0f,
                    errorMessage = null,
                    updatedAt = System.currentTimeMillis()
                )
            )
            emitMessage("Reloading download — reconnecting to stream...")
            val resolved = resolver.resolvePreview(record.sourceUrl).getOrElse {
                MediaPreviewInfo(
                    sourceUrl = record.sourceUrl,
                    title = record.title,
                    channel = record.channel,
                    platform = record.platform,
                    durationSeconds = record.durationSeconds,
                    estimatedSizeBytes = 0L,
                    resolution = "Auto",
                    thumbnailUrl = record.thumbnailUrl,
                    streamUrl = record.streamUrl
                )
            }
            val directStream = resolved.streamUrl
            if (directStream.isNullOrBlank()) {
                dao.update(
                    record.copy(
                        statusName = DownloadStatus.FAILED.name,
                        errorMessage = "Connection failed or stream unavailable. Tap Reload to try again.",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                return@launch
            }
            val currentSettings = settings.value
            val updatedRecord = record.copy(
                streamUrl = directStream,
                statusName = DownloadStatus.DOWNLOADING.name,
                progress = 0f,
                errorMessage = null,
                updatedAt = System.currentTimeMillis()
            )
            dao.update(updatedRecord)
            val job = launch {
                var latest = updatedRecord
                pausedJobIds[record.id] = false
                val result = downloadEngine.downloadWithSplitting(
                    downloadUrl = directStream,
                    title = resolved.title.ifBlank { record.title },
                    cutMode = currentSettings.defaultCutMode,
                    maxPartSizeMb = currentSettings.maxPartSizeMb,
                    timeStartText = currentSettings.timeStartText,
                    timeEndText = currentSettings.timeEndText,
                    segmentDurationSeconds = currentSettings.segmentDurationSeconds,
                    durationSeconds = resolved.durationSeconds.takeIf { it > 0 } ?: record.durationSeconds,
                    instantTempCleanup = currentSettings.instantTempCleanup,
                    isPaused = { pausedJobIds[record.id] == true },
                    onPartSaved = { savedPart ->
                        convertedDao.insert(
                            ConvertedVideo(
                                fileName = savedPart.fileName,
                                locationPath = savedPart.locationPath,
                                contentUri = savedPart.contentUri,
                                formatLabel = savedPart.formatLabel,
                                sizeBytes = savedPart.sizeBytes,
                                platformName = record.platform.name,
                                sourceTitle = resolved.title.ifBlank { record.title },
                                partNumber = savedPart.partNumber
                            )
                        )
                    }
                ) { update ->
                    latest = latest.copy(
                        statusName = update.status.name,
                        progress = update.progress,
                        partsCompleted = update.partsCompleted,
                        partsTotal = update.partsTotal,
                        savedBytes = update.savedBytes,
                        estimatedTotalBytes = update.estimatedTotalBytes,
                        speedBytesPerSec = update.speedBytesPerSec,
                        etaSeconds = update.etaSeconds,
                        tempReclaimedBytes = update.tempReclaimedBytes,
                        lastPartPath = update.lastPartPath,
                        updatedAt = System.currentTimeMillis()
                    )
                    dao.update(latest)
                }
                result.onSuccess { done ->
                    refreshTempCacheSize()
                    emitMessage(
                        "Reloaded & converted ${done.partsCompleted} MP4 part(s) • Freed ${Formatters.formatBytes(done.tempReclaimedBytes)} temp."
                    )
                }.onFailure { err ->
                    if (err is kotlinx.coroutines.CancellationException) {
                        dao.update(latest.copy(statusName = DownloadStatus.CANCELLED.name, errorMessage = "Cancelled by user.", updatedAt = System.currentTimeMillis()))
                    } else {
                        dao.update(latest.copy(statusName = DownloadStatus.FAILED.name, errorMessage = err.message ?: "Connection lost. Tap Reload to retry.", updatedAt = System.currentTimeMillis()))
                        emitMessage(err.message ?: "Download failed. Tap Reload to retry.")
                    }
                    refreshTempCacheSize()
                }
                activeJobs.remove(record.id)
                pausedJobIds.remove(record.id)
            }
            activeJobs[record.id] = job
        }
    }

    fun togglePauseResume(record: DownloadRecord) {
        val currentlyPaused = pausedJobIds[record.id] == true || record.status == DownloadStatus.PAUSED
        val nextPaused = !currentlyPaused
        pausedJobIds[record.id] = nextPaused
        viewModelScope.launch {
            dao.update(
                record.copy(
                    statusName = if (nextPaused) DownloadStatus.PAUSED.name else DownloadStatus.DOWNLOADING.name,
                    updatedAt = System.currentTimeMillis()
                )
            )
            emitMessage(if (nextPaused) "Download paused." else "Download resumed.")
        }
    }

    fun cancelDownload(record: DownloadRecord) {
        pausedJobIds.remove(record.id)
        activeJobs[record.id]?.cancel()
        activeJobs.remove(record.id)
        viewModelScope.launch {
            dao.update(
                record.copy(
                    statusName = DownloadStatus.CANCELLED.name,
                    updatedAt = System.currentTimeMillis()
                )
            )
            downloadEngine.purgeTempCache()
            refreshTempCacheSize()
            emitMessage("Download cancelled.")
        }
    }

    fun deleteRecord(record: DownloadRecord) {
        pausedJobIds.remove(record.id)
        activeJobs[record.id]?.cancel()
        activeJobs.remove(record.id)
        viewModelScope.launch {
            dao.deleteById(record.id)
        }
    }

    fun deleteConvertedVideo(video: ConvertedVideo) {
        viewModelScope.launch {
            convertedDao.deleteById(video.id)
        }
    }

    fun clearAllConvertedVideos() {
        viewModelScope.launch {
            convertedDao.clearAll()
            emitMessage("Cleared converted files list.")
        }
    }

    fun notifyPathCopied(path: String) {
        emitMessage("Copied path: $path")
    }

    fun clearFinishedRecords() {
        viewModelScope.launch {
            dao.clearFinished()
            emitMessage("Cleared finished downloads from history.")
        }
    }

    fun purgeTempCache() {
        val cleared = downloadEngine.purgeTempCache()
        refreshTempCacheSize()
        emitMessage("Purged ${Formatters.formatBytes(cleared)} of temporary cache.")
    }

    fun refreshTempCacheSize() {
        _uiState.update { it.copy(tempCacheBytes = downloadEngine.getTempCacheSizeBytes()) }
    }

    // Settings updates
    fun toggleAutoDownload(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setAutoDownload(enabled) }
    }

    fun toggleInstantCleanup(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setInstantTempCleanup(enabled) }
    }

    fun toggleKeepScreenAwake(enabled: Boolean) {
        viewModelScope.launch { settingsRepo.setKeepScreenAwake(enabled) }
    }

    fun updateCutSettings(
        mode: CutMode,
        maxPartSizeMb: Int,
        timeStart: String,
        timeEnd: String,
        segmentSeconds: Int
    ) {
        viewModelScope.launch {
            settingsRepo.setCutConfig(mode, maxPartSizeMb, timeStart, timeEnd, segmentSeconds)
        }
    }

    // Clips Explorer
    fun selectClipPlatform(platform: PlatformType) {
        _uiState.update { it.copy(clipPlatform = platform, clipsError = null) }
    }

    fun onClipQueryChange(query: String) {
        _uiState.update { it.copy(clipQuery = query) }
    }

    fun fetchClips() {
        val state = _uiState.value
        if (state.clipQuery.isBlank()) {
            emitMessage("Enter a ${state.clipPlatform.displayName} channel name or URL.")
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingClips = true, clipsError = null) }
            resolver.fetchChannelClips(state.clipPlatform, state.clipQuery)
                .onSuccess { list ->
                    _uiState.update {
                        it.copy(
                            isLoadingClips = false,
                            clips = list,
                            clipsError = if (list.isEmpty()) "No public clips found for that channel this week." else null
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isLoadingClips = false,
                            clipsError = err.message ?: "Failed to load clips."
                        )
                    }
                }
        }
    }

    // yt-dlp Engine Optimizer
    fun updateYtDlpPreferences(channel: YtDlpChannel, autoCheck: Boolean) {
        viewModelScope.launch { settingsRepo.setYtDlpPreferences(channel, autoCheck) }
    }

    fun checkYtDlpUpdates() {
        val channel = settings.value.ytDlpChannel
        viewModelScope.launch {
            _uiState.update { it.copy(isCheckingYtDlp = true, ytDlpError = null) }
            ytDlpService.checkLatestRelease(channel)
                .onSuccess { info ->
                    settingsRepo.recordYtDlpCheck(info.version, info.checkedAtMillis)
                    _uiState.update { it.copy(isCheckingYtDlp = false, latestRelease = info) }
                    emitMessage("Latest ${channel.displayName} release: ${info.version}")
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isCheckingYtDlp = false,
                            ytDlpError = err.message ?: "Update check failed."
                        )
                    }
                }
        }
    }

    fun getOptimizedCommand(): String {
        val s = settings.value
        return ytDlpService.buildOptimizedCommand(
            sourceUrl = _uiState.value.urlInput,
            cutMode = s.defaultCutMode,
            maxPartSizeMb = s.maxPartSizeMb,
            timeStart = s.timeStartText,
            timeEnd = s.timeEndText,
            segmentSeconds = s.segmentDurationSeconds,
            instantCleanup = s.instantTempCleanup
        )
    }

    fun notifyCommandCopied() {
        emitMessage("Optimized yt-dlp command copied to clipboard.")
    }

    fun cancelAllActiveDownloads() {
        val ids = activeJobs.keys.toList()
        ids.forEach { id ->
            pausedJobIds.remove(id)
            activeJobs[id]?.cancel()
            activeJobs.remove(id)
        }
        DownloadForegroundService.stop(getApplication())
        viewModelScope.launch {
            downloads.value
                .filter { it.status in ACTIVE_STATUSES }
                .forEach { rec ->
                    dao.update(
                        rec.copy(
                            statusName = DownloadStatus.CANCELLED.name,
                            errorMessage = "Stopped from notification.",
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            downloadEngine.purgeTempCache()
            refreshTempCacheSize()
            emitMessage("Background downloads stopped.")
        }
    }

    private fun syncForegroundService(list: List<DownloadRecord>) {
        val active = list.filter { it.status in ACTIVE_STATUSES }
        if (active.isEmpty()) {
            DownloadForegroundService.stop(getApplication())
            return
        }

        val now = System.currentTimeMillis()
        val hasStatusChange = active.any {
            it.status == DownloadStatus.RESOLVING ||
                it.status == DownloadStatus.PAUSED ||
                it.status == DownloadStatus.CONVERTING_MP4 ||
                it.status == DownloadStatus.CLEANING_TEMP
        }
        if (DownloadForegroundService.isRunning && !hasStatusChange && (now - lastNotifUpdateMs) < 850L) {
            return
        }
        lastNotifUpdateMs = now

        val primary = active.first()
        val title = if (active.size == 1) {
            primary.title.ifBlank { "ClipForge downloading…" }
        } else {
            "Downloading ${active.size} streams"
        }

        val indeterminate = primary.status in setOf(
            DownloadStatus.QUEUED,
            DownloadStatus.RESOLVING,
            DownloadStatus.CONVERTING_MP4,
            DownloadStatus.CLEANING_TEMP
        ) || (primary.progress <= 0f && primary.estimatedTotalBytes <= 0L)

        val percent = (primary.progress * 100f).toInt().coerceIn(0, 100)
        val statusText = when (primary.status) {
            DownloadStatus.RESOLVING -> "Connecting to stream…"
            DownloadStatus.PAUSED -> "Paused • Open ClipForge to resume"
            DownloadStatus.CONVERTING_MP4 -> "Converting part ${primary.partsCompleted + 1} to MP4…"
            DownloadStatus.CLEANING_TEMP -> "Cleaning temporary files…"
            DownloadStatus.SPLITTING -> "Splitting part ${primary.partsCompleted + 1}…"
            else -> buildString {
                append(Formatters.formatBytes(primary.savedBytes))
                if (primary.estimatedTotalBytes > 0L) {
                    append(" / ~")
                    append(Formatters.formatBytes(primary.estimatedTotalBytes))
                }
                if (primary.speedBytesPerSec > 0L) {
                    append(" • ")
                    append(Formatters.formatBytes(primary.speedBytesPerSec))
                    append("/s")
                }
                if (primary.etaSeconds > 0L) {
                    append(" • ETA ")
                    append(Formatters.formatDuration(primary.etaSeconds))
                }
            }.ifBlank { "Downloading in background…" }
        }

        DownloadForegroundService.startOrUpdate(
            context = getApplication(),
            title = title,
            text = statusText,
            progressPercent = percent,
            indeterminate = indeterminate
        )
    }

    override fun onCleared() {
        DownloadForegroundService.stopAllCallback = null
        if (activeJobs.isEmpty()) {
            DownloadForegroundService.stop(getApplication())
        }
        super.onCleared()
    }

    // Creator Video Studio
    fun openInStudio(uri: Uri, switchTab: Boolean = true) {
        if (switchTab) {
            _uiState.update { it.copy(selectedTab = MainTab.STUDIO) }
        }
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    studioUri = uri,
                    isStudioInspecting = true,
                    studioError = null,
                    studioLastSaved = null,
                    studioLastSavedCount = 0
                )
            }
            studioEngine.inspectVideo(uri)
                .onSuccess { info ->
                    val initialTimeUs = (info.durationMs * 100L).coerceAtLeast(0L)
                    val frame = studioEngine.extractFrame(uri, initialTimeUs)
                    _uiState.update {
                        it.copy(
                            isStudioInspecting = false,
                            studioInfo = info,
                            studioPreviewBitmap = frame
                        )
                    }
                }
                .onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isStudioInspecting = false,
                            studioInfo = null,
                            studioPreviewBitmap = null,
                            studioError = err.message ?: "Could not inspect this video file."
                        )
                    }
                }
        }
    }

    fun openConvertedInStudio(video: ConvertedVideo) {
        runCatching { Uri.parse(video.contentUri) }
            .onSuccess { uri -> openInStudio(uri, switchTab = true) }
            .onFailure { emitMessage("Could not open this file in Studio.") }
    }

    fun selectStudioPreset(preset: SocialPreset) {
        _uiState.update { it.copy(studioSelectedPreset = preset) }
    }

    fun calculateStudioSocialPlan(info: VideoMediaInfo, preset: SocialPreset): SocialPlanResult {
        return studioEngine.calculateSocialPlan(info, preset)
    }

    fun updateStudioFramePreview(timeMs: Long) {
        val uri = _uiState.value.studioUri ?: return
        viewModelScope.launch {
            val frame = studioEngine.extractFrame(uri, timeMs * 1000L)
            if (frame != null) {
                _uiState.update { it.copy(studioPreviewBitmap = frame) }
            }
        }
    }

    fun trimStudioVideo(startMs: Long, endMs: Long) {
        val info = _uiState.value.studioInfo ?: return
        if (_uiState.value.isStudioBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isStudioBusy = true,
                    studioProgress = 0f,
                    studioStatusText = "Trimming MP4 losslessly…",
                    studioError = null
                )
            }
            studioEngine.trimVideoLossless(
                uri = info.uri,
                title = info.displayName,
                startMs = startMs,
                endMs = endMs,
                onProgress = { p -> _uiState.update { it.copy(studioProgress = p) } }
            ).onSuccess { saved ->
                recordStudioExport(saved, info.displayName)
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioProgress = 1f,
                        studioLastSaved = saved,
                        studioLastSavedCount = 1
                    )
                }
                emitMessage("Trimmed MP4 saved to ${saved.locationPath}")
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioError = err.message ?: "Failed to trim video."
                    )
                }
            }
        }
    }

    fun extractStudioAudio(startMs: Long, endMs: Long) {
        val info = _uiState.value.studioInfo ?: return
        if (_uiState.value.isStudioBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isStudioBusy = true,
                    studioProgress = 0f,
                    studioStatusText = "Extracting audio track (.m4a)…",
                    studioError = null
                )
            }
            studioEngine.extractAudioLossless(
                uri = info.uri,
                title = info.displayName,
                startMs = startMs,
                endMs = endMs,
                onProgress = { p -> _uiState.update { it.copy(studioProgress = p) } }
            ).onSuccess { saved ->
                recordStudioExport(saved, info.displayName)
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioProgress = 1f,
                        studioLastSaved = saved,
                        studioLastSavedCount = 1
                    )
                }
                emitMessage("Audio saved to ${saved.locationPath}")
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioError = err.message ?: "Failed to extract audio."
                    )
                }
            }
        }
    }

    fun exportStudioCover(timeMs: Long) {
        val info = _uiState.value.studioInfo ?: return
        if (_uiState.value.isStudioBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isStudioBusy = true,
                    studioProgress = 0.4f,
                    studioStatusText = "Exporting cover frame (.jpg)…",
                    studioError = null
                )
            }
            studioEngine.exportCoverFrame(
                uri = info.uri,
                title = info.displayName,
                timeMs = timeMs
            ).onSuccess { saved ->
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioProgress = 1f,
                        studioLastSaved = saved,
                        studioLastSavedCount = 1
                    )
                }
                emitMessage("Cover saved to ${saved.locationPath}")
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioError = err.message ?: "Failed to save cover frame."
                    )
                }
            }
        }
    }

    fun splitStudioForSocialPreset() {
        val info = _uiState.value.studioInfo ?: return
        val preset = _uiState.value.studioSelectedPreset
        if (_uiState.value.isStudioBusy) return
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isStudioBusy = true,
                    studioProgress = 0f,
                    studioStatusText = "Preparing ${preset.label} split…",
                    studioError = null
                )
            }
            studioEngine.splitForSocialPreset(
                info = info,
                preset = preset,
                onProgress = { partIdx, totalParts, frac ->
                    _uiState.update {
                        it.copy(
                            studioProgress = frac,
                            studioStatusText = "Exporting part $partIdx / $totalParts for ${preset.label}…"
                        )
                    }
                }
            ).onSuccess { parts ->
                parts.forEach { recordStudioExport(it, info.displayName) }
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioProgress = 1f,
                        studioLastSaved = parts.lastOrNull(),
                        studioLastSavedCount = parts.size
                    )
                }
                emitMessage("Saved ${parts.size} clip(s) for ${preset.label} in Movies/ClipForge.")
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioError = err.message ?: "Failed to split video."
                    )
                }
            }
        }
    }

    private suspend fun recordStudioExport(saved: SavedPartInfo, sourceTitle: String) {
        convertedDao.insert(
            ConvertedVideo(
                fileName = saved.fileName,
                locationPath = saved.locationPath,
                contentUri = saved.contentUri,
                formatLabel = saved.formatLabel,
                sizeBytes = saved.sizeBytes,
                platformName = PlatformType.DIRECT.name,
                sourceTitle = sourceTitle,
                partNumber = saved.partNumber
            )
        )
    }

    private fun emitMessage(text: String) {
        _messages.tryEmit(text)
    }

    companion object {
        private val ACTIVE_STATUSES = setOf(
            DownloadStatus.QUEUED,
            DownloadStatus.RESOLVING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.PAUSED,
            DownloadStatus.SPLITTING,
            DownloadStatus.CONVERTING_MP4,
            DownloadStatus.CLEANING_TEMP
        )
    }
}
