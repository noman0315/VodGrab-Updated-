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
import com.example.data.StreamQualityOption
import com.example.data.VideoQuality
import com.example.data.VodGrabDatabase
import com.example.data.YtDlpChannel
import com.example.data.YtDlpReleaseInfo
import com.example.engine.BitrateMatchResult
import com.example.engine.BitrateUnavailableException
import com.example.engine.ChunkedDownloadEngine
import com.example.engine.DownloadRules
import com.example.engine.SavedPartInfo
import com.example.engine.SocialPlanResult
import com.example.engine.SocialPreset
import com.example.engine.StreamResolver
import com.example.engine.VideoMediaInfo
import com.example.engine.VideoStudioEngine
import com.example.engine.VideoTranscoder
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
    val previewBitrateNotice: String? = null,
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
    private val resolver = StreamResolver(application)
    private val downloadEngine = ChunkedDownloadEngine(application)
    private val studioEngine = VideoStudioEngine(application)
    private val transcoder = VideoTranscoder(application)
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

    private data class JobLaunchConfig(
        val record: DownloadRecord,
        val cutMode: CutMode,
        val maxPartSizeMb: Int,
        val timeStartText: String,
        val timeEndText: String,
        val sizeStartText: String,
        val sizeEndText: String,
        val segmentDurationSeconds: Int,
        val instantTempCleanup: Boolean,
        val preferredQuality: VideoQuality,
        val targetBitrateMbps: Float,
        val exactVariantUrl: String?,
        val exactQualityLabel: String?,
        val strictTargetBitrate: Boolean,
        val autoTranscodeTargetMbps: Float,
        val resumeExisting: Boolean,
        val cutSummaryBase: String
    )

    private val activeJobs = mutableMapOf<Long, Job>()
    private val jobGenerations = mutableMapOf<Long, Long>()
    private val pausedJobIds = mutableMapOf<Long, Boolean>()
    private val queuedOrder = ArrayDeque<Long>()
    private val jobConfigs = mutableMapOf<Long, JobLaunchConfig>()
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
            _uiState.update { it.copy(isResolvingPreview = true, previewBitrateNotice = null) }
            resolver.resolvePreview(url)
                .onSuccess { info ->
                    val notice = computeBitrateNotice(info, settings.value)
                    _uiState.update {
                        it.copy(
                            isResolvingPreview = false,
                            activePreview = info,
                            previewBitrateNotice = notice,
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

    private fun computeBitrateNotice(info: MediaPreviewInfo, currentSettings: AppSettings): String? {
        if (currentSettings.targetBitrateMbps <= 0f || info.qualityOptions.size <= 1) return null
        val match = DownloadRules.matchBitrateVariant(
            variants = info.qualityOptions,
            preferredQuality = currentSettings.preferredQuality,
            targetBitrateMbps = currentSettings.targetBitrateMbps
        )
        return (match as? BitrateMatchResult.Unavailable)?.message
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
        _uiState.update { it.copy(showPreviewDialog = false, previewBitrateNotice = null) }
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

    fun startDownloadFromPreview(
        info: MediaPreviewInfo,
        selectedOption: StreamQualityOption? = null,
        transcodeToTargetMbps: Float = 0f
    ) {
        _uiState.update { it.copy(showPreviewDialog = false, previewBitrateNotice = null) }
        enqueueAndRun(
            info = info,
            selectedOption = selectedOption,
            autoTranscodeTargetMbps = transcodeToTargetMbps
        )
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
            _uiState.update { it.copy(isResolvingPreview = true, previewBitrateNotice = null) }
            val result = resolver.resolvePreview(url)
            _uiState.update { it.copy(isResolvingPreview = false) }
            result.onSuccess { info ->
                val currentSettings = settings.value
                // Direct optimized download — NO blocking pre-select popup!
                // Reuse the already-resolved HLS variant so we don't fetch the master playlist twice.
                if (info.qualityOptions.isNotEmpty()) {
                    val match = DownloadRules.matchBitrateVariant(
                        variants = info.qualityOptions,
                        preferredQuality = currentSettings.preferredQuality,
                        targetBitrateMbps = currentSettings.targetBitrateMbps
                    )
                    val chosen = when (match) {
                        is BitrateMatchResult.ExactMatch -> match.variant
                        is BitrateMatchResult.NoBitrateFilter -> match.variant
                        is BitrateMatchResult.Unavailable -> {
                            emitMessage(
                                "Target ${DownloadRules.formatMbps(match.requestedMbps)} Mbps unavailable — downloading closest: ${match.closestOption.label} (${DownloadRules.formatMbps(match.closestOption.mbps)} Mbps)"
                            )
                            match.closestOption
                        }
                    }
                    enqueueAndRun(info, selectedOption = chosen)
                } else {
                    enqueueAndRun(info)
                }
            }.onFailure { err ->
                val isDirectFile = url.contains(".mp4", ignoreCase = true) ||
                    url.contains(".webm", ignoreCase = true) ||
                    url.contains(".m3u8", ignoreCase = true)
                if (isDirectFile) {
                    enqueueAndRun(
                        MediaPreviewInfo(
                            sourceUrl = url,
                            title = "Stream Download",
                            channel = resolver.detectPlatform(url).displayName,
                            platform = resolver.detectPlatform(url),
                            durationSeconds = 0L,
                            estimatedSizeBytes = 0L,
                            resolution = "Auto",
                            thumbnailUrl = null,
                            streamUrl = url
                        )
                    )
                } else {
                    emitMessage(err.message ?: "Could not resolve stream link. Please try again.")
                }
            }
        }
    }

    private fun buildCutSummaryBase(s: AppSettings): String = when (s.defaultCutMode) {
        CutMode.NONE -> "Full video"
        CutMode.SIZE -> {
            val range = if (s.sizeStartText.isNotBlank() || s.sizeEndText.isNotBlank()) {
                "${s.sizeStartText.ifBlank { "00:00:00" }} → ${s.sizeEndText.ifBlank { "End" }} • "
            } else ""
            "${range}Split every ${s.maxPartSizeMb} MB"
        }
        CutMode.TIME -> {
            val mins = (s.segmentDurationSeconds / 60).coerceAtLeast(1)
            "${s.timeStartText} → ${s.timeEndText} • Split ${mins}m"
        }
    }

    private fun enqueueAndRun(
        info: MediaPreviewInfo,
        selectedOption: StreamQualityOption? = null,
        autoTranscodeTargetMbps: Float = 0f
    ) {
        val currentSettings = settings.value
        val cutSummaryBase = buildCutSummaryBase(currentSettings)
        val qualityHint = buildString {
            when {
                selectedOption != null -> {
                    append(selectedOption.label)
                    if (selectedOption.bandwidthBps > 0L) {
                        append(" ${DownloadRules.formatMbps(selectedOption.mbps)} Mbps")
                    }
                    if (autoTranscodeTargetMbps > 0f) {
                        append(" → ${DownloadRules.formatMbps(autoTranscodeTargetMbps)} Mbps")
                    }
                }
                else -> {
                    if (currentSettings.preferredQuality != VideoQuality.AUTO) {
                        append(currentSettings.preferredQuality.displayName)
                    }
                    if (currentSettings.targetBitrateMbps > 0f) {
                        if (isNotEmpty()) append(" ")
                        append("${DownloadRules.formatMbps(currentSettings.targetBitrateMbps)} Mbps")
                    }
                }
            }
        }
        val cutSummary = if (qualityHint.isNotBlank()) "$qualityHint • $cutSummaryBase" else cutSummaryBase
        val estBytes = selectedOption?.estimatedSizeBytes?.takeIf { it > 0L } ?: info.estimatedSizeBytes

        val initialRecord = DownloadRecord(
            sourceUrl = info.sourceUrl,
            streamUrl = selectedOption?.playlistUrl ?: info.streamUrl,
            title = info.title,
            channel = info.channel,
            platformName = info.platform.name,
            cutModeName = currentSettings.defaultCutMode.name,
            statusName = DownloadStatus.QUEUED.name,
            progress = 0f,
            partsCompleted = 0,
            partsTotal = 1,
            savedBytes = 0L,
            estimatedTotalBytes = estBytes,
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

            val directStream = selectedOption?.playlistUrl ?: info.streamUrl
            if (directStream.isNullOrBlank()) {
                val reason = when {
                    info.resolution.equals("Offline", ignoreCase = true) ->
                        "This channel is currently offline with no recent public VOD available."
                    else ->
                        "Could not extract a playable stream URL. Check the link and your connection, then try again."
                }
                dao.update(
                    savedRecord.copy(
                        statusName = DownloadStatus.FAILED.name,
                        errorMessage = reason,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                emitMessage(reason)
                return@launch
            }

            jobConfigs[id] = JobLaunchConfig(
                record = savedRecord,
                cutMode = currentSettings.defaultCutMode,
                maxPartSizeMb = currentSettings.maxPartSizeMb,
                timeStartText = currentSettings.timeStartText,
                timeEndText = currentSettings.timeEndText,
                sizeStartText = currentSettings.sizeStartText,
                sizeEndText = currentSettings.sizeEndText,
                segmentDurationSeconds = currentSettings.segmentDurationSeconds,
                instantTempCleanup = currentSettings.instantTempCleanup,
                preferredQuality = currentSettings.preferredQuality,
                targetBitrateMbps = if (selectedOption != null) 0f else currentSettings.targetBitrateMbps,
                exactVariantUrl = selectedOption?.playlistUrl,
                exactQualityLabel = selectedOption?.let { opt ->
                    if (opt.bandwidthBps > 0L) "${opt.label} • ${DownloadRules.formatMbps(opt.mbps)} Mbps" else opt.label
                },
                strictTargetBitrate = selectedOption == null && currentSettings.targetBitrateMbps > 0f,
                autoTranscodeTargetMbps = autoTranscodeTargetMbps,
                resumeExisting = false,
                cutSummaryBase = cutSummaryBase
            )
            queuedOrder.addLast(id)

            val limit = DownloadRules.clampConcurrentLimit(currentSettings.maxConcurrentDownloads)
            if (activeJobs.size >= limit) {
                emitMessage("Added to queue (#${queuedOrder.size}) • Running max $limit at a time.")
            }
            dispatchQueuedJobs()
        }
    }

    private fun dispatchQueuedJobs(overrideLimit: Int? = null) {
        val limit = DownloadRules.clampConcurrentLimit(overrideLimit ?: settings.value.maxConcurrentDownloads)
        val toStart = DownloadRules.pickJobsToStart(
            runningJobIds = activeJobs.keys,
            queuedJobIdsInOrder = queuedOrder.toList(),
            maxConcurrent = limit
        )
        for (jobId in toStart) {
            queuedOrder.remove(jobId)
            val config = jobConfigs[jobId] ?: continue
            launchDownloadJob(config)
        }
    }

    private fun bumpGeneration(id: Long): Long {
        val next = (jobGenerations[id] ?: 0L) + 1L
        jobGenerations[id] = next
        return next
    }

    private fun isCurrentGeneration(id: Long, gen: Long): Boolean = jobGenerations[id] == gen

    private fun launchDownloadJob(config: JobLaunchConfig) {
        val id = config.record.id
        val generation = bumpGeneration(id)
        activeJobs.remove(id)?.cancel()
        val job = viewModelScope.launch {
            var latest = config.record.copy(
                statusName = DownloadStatus.RESOLVING.name,
                errorMessage = null,
                updatedAt = System.currentTimeMillis()
            )
            dao.update(latest)
            pausedJobIds[id] = false

            val savedPartsForTranscode = mutableListOf<SavedPartInfo>()
            val initialStream = config.exactVariantUrl ?: config.record.streamUrl.orEmpty()

            suspend fun runAttempt(
                streamUrl: String,
                overrideVariantUrl: String? = config.exactVariantUrl,
                resumeFlag: Boolean = config.resumeExisting
            ): Result<com.example.engine.DownloadProgressUpdate> {
                return downloadEngine.downloadWithSplitting(
                    jobId = id,
                    downloadUrl = streamUrl,
                    title = config.record.title,
                    cutMode = config.cutMode,
                    maxPartSizeMb = config.maxPartSizeMb,
                    timeStartText = config.timeStartText,
                    timeEndText = config.timeEndText,
                    sizeStartText = config.sizeStartText,
                    sizeEndText = config.sizeEndText,
                    segmentDurationSeconds = config.segmentDurationSeconds,
                    durationSeconds = config.record.durationSeconds,
                    instantTempCleanup = config.instantTempCleanup,
                    preferredQuality = config.preferredQuality,
                    targetBitrateMbps = config.targetBitrateMbps,
                    exactVariantUrl = overrideVariantUrl,
                    exactQualityLabel = config.exactQualityLabel,
                    strictTargetBitrate = config.strictTargetBitrate,
                    initialEstimatedTotalBytes = config.record.estimatedTotalBytes,
                    resumeExisting = resumeFlag,
                    activeJobCountProvider = { activeJobs.size.coerceAtLeast(1) },
                    isPaused = { pausedJobIds[id] == true },
                    onPartSaved = { savedPart ->
                        savedPartsForTranscode.add(savedPart)
                        convertedDao.insert(
                            ConvertedVideo(
                                fileName = savedPart.fileName,
                                locationPath = savedPart.locationPath,
                                contentUri = savedPart.contentUri,
                                formatLabel = savedPart.formatLabel,
                                sizeBytes = savedPart.sizeBytes,
                                platformName = config.record.platform.name,
                                sourceTitle = config.record.title,
                                partNumber = savedPart.partNumber
                            )
                        )
                    }
                ) { update ->
                    val updatedSummary = if (!update.resolvedQualityLabel.isNullOrBlank() &&
                        !latest.cutSpecSummary.contains(update.resolvedQualityLabel)
                    ) {
                        "${update.resolvedQualityLabel} • ${config.cutSummaryBase}"
                    } else {
                        latest.cutSpecSummary
                    }
                    latest = latest.copy(
                        statusName = update.status.name,
                        progress = update.progress,
                        partsCompleted = update.partsCompleted,
                        partsTotal = update.partsTotal,
                        savedBytes = update.savedBytes,
                        estimatedTotalBytes = if (update.estimatedTotalBytes > 0L) update.estimatedTotalBytes else latest.estimatedTotalBytes,
                        speedBytesPerSec = update.speedBytesPerSec,
                        etaSeconds = update.etaSeconds,
                        tempReclaimedBytes = update.tempReclaimedBytes,
                        lastPartPath = update.lastPartPath,
                        cutSpecSummary = updatedSummary,
                        errorMessage = if (update.status == DownloadStatus.COMPLETED && !update.message.isNullOrBlank()) {
                            null
                        } else {
                            latest.errorMessage
                        },
                        updatedAt = System.currentTimeMillis()
                    )
                    if (!isCurrentGeneration(id, generation)) return@downloadWithSplitting
                    dao.update(latest)
                }
            }

            var result = runAttempt(initialStream)
            // Automatically refresh expired signed stream tokens (HTTP 401/403/410) for BOTH fresh and
            // resumed long downloads — clearing exactVariantUrl so the fresh playlist is actually used!
            var refreshCount = 0
            while (refreshCount < 2 && isCurrentGeneration(id, generation)) {
                val ex = result.exceptionOrNull()
                if (ex is ChunkedDownloadEngine.NonRetryableHttpException &&
                    (ex.code == 401 || ex.code == 403 || ex.code == 410)
                ) {
                    refreshCount++
                    val freshInfo = resolver.resolvePreview(config.record.sourceUrl).getOrNull()
                    val freshUrl = freshInfo?.streamUrl?.takeIf { it.isNotBlank() }
                    if (freshUrl != null && isCurrentGeneration(id, generation)) {
                        latest = latest.copy(streamUrl = freshUrl, updatedAt = System.currentTimeMillis())
                        dao.update(latest)
                        // Resume from saved checkpoint with cleared exactVariantUrl so engine resolves freshUrl!
                        result = runAttempt(
                            streamUrl = freshUrl,
                            overrideVariantUrl = null,
                            resumeFlag = true
                        )
                        continue
                    }
                }
                break
            }

            if (!isCurrentGeneration(id, generation)) {
                return@launch
            }

            result.onSuccess { done ->
                var finalNote = ""
                if (config.autoTranscodeTargetMbps > 0f && savedPartsForTranscode.isNotEmpty()) {
                    latest = latest.copy(
                        statusName = DownloadStatus.CONVERTING_MP4.name,
                        errorMessage = null,
                        updatedAt = System.currentTimeMillis()
                    )
                    dao.update(latest)
                    var transcodedCount = 0
                    for (part in savedPartsForTranscode) {
                        val srcUri = runCatching { Uri.parse(part.contentUri) }.getOrNull() ?: continue
                        val txResult = transcoder.transcodeVideo(
                            sourceUri = srcUri,
                            title = "${config.record.title}_p${part.partNumber}",
                            targetQuality = config.preferredQuality,
                            targetBitrateMbps = config.autoTranscodeTargetMbps,
                            onProgress = {}
                        )
                        txResult.onSuccess { txSaved ->
                            transcodedCount++
                            convertedDao.insert(
                                ConvertedVideo(
                                    fileName = txSaved.fileName,
                                    locationPath = txSaved.locationPath,
                                    contentUri = txSaved.contentUri,
                                    formatLabel = "${txSaved.formatLabel} ${DownloadRules.formatMbps(config.autoTranscodeTargetMbps)}M",
                                    sizeBytes = txSaved.sizeBytes,
                                    platformName = config.record.platform.name,
                                    sourceTitle = config.record.title,
                                    partNumber = part.partNumber
                                )
                            )
                            latest = latest.copy(lastPartPath = txSaved.contentUri)
                        }
                    }
                    if (transcodedCount > 0) {
                        finalNote = " • Re-encoded $transcodedCount part(s) @ ${DownloadRules.formatMbps(config.autoTranscodeTargetMbps)} Mbps"
                    }
                    latest = latest.copy(statusName = DownloadStatus.COMPLETED.name, progress = 1f, updatedAt = System.currentTimeMillis())
                    dao.update(latest)
                }
                refreshTempCacheSize()
                jobConfigs.remove(id)
                val segDetail = done.message?.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
                emitMessage(
                    (if (config.resumeExisting) "Resumed & converted " else "Converted ") +
                        "${done.partsCompleted} MP4 part(s)$segDetail • Freed ${Formatters.formatBytes(done.tempReclaimedBytes)} temp.$finalNote"
                )
            }.onFailure { err ->
                if (!isCurrentGeneration(id, generation)) return@onFailure
                when (err) {
                    is kotlinx.coroutines.CancellationException -> {
                        if (pausedJobIds[id] == true) {
                            dao.update(
                                latest.copy(
                                    statusName = DownloadStatus.PAUSED.name,
                                    speedBytesPerSec = 0L,
                                    etaSeconds = -1L,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        } else {
                            dao.update(
                                latest.copy(
                                    statusName = DownloadStatus.CANCELLED.name,
                                    speedBytesPerSec = 0L,
                                    etaSeconds = -1L,
                                    errorMessage = if (latest.savedBytes > 0L) "Stopped — checkpoint saved. Tap Resume to continue." else "Cancelled by user.",
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                    is BitrateUnavailableException -> {
                        dao.update(
                            latest.copy(
                                statusName = DownloadStatus.FAILED.name,
                                errorMessage = err.message,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                        emitMessage(err.message)
                    }
                    else -> {
                        dao.update(
                            latest.copy(
                                statusName = DownloadStatus.FAILED.name,
                                errorMessage = err.message ?: "Download failed.",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                        emitMessage(err.message ?: "Download failed.")
                    }
                }
                refreshTempCacheSize()
            }

            if (isCurrentGeneration(id, generation)) {
                activeJobs.remove(id)
                if (pausedJobIds[id] != true) {
                    pausedJobIds.remove(id)
                }
                dispatchQueuedJobs()
            }
        }
        activeJobs[id] = job
    }

    fun retryDownload(record: DownloadRecord) {
        val retryGen = bumpGeneration(record.id)
        pausedJobIds.remove(record.id)
        downloadEngine.cancelJobCalls(record.id)
        activeJobs.remove(record.id)?.cancel()
        queuedOrder.remove(record.id)
        viewModelScope.launch {
            val pct = (record.progress * 100f).toInt().coerceIn(0, 99)
            val hasCheckpoint = record.savedBytes > 0L && record.progress > 0f
            dao.update(
                record.copy(
                    statusName = DownloadStatus.QUEUED.name,
                    errorMessage = null,
                    updatedAt = System.currentTimeMillis()
                )
            )
            emitMessage(
                if (hasCheckpoint) "Resuming from $pct%…" else "Reconnecting…"
            )

            val currentSettings = settings.value
            val cachedStream = record.streamUrl?.takeIf { it.isNotBlank() }
            val initialStream = cachedStream ?: resolver.resolvePreview(record.sourceUrl).getOrNull()?.streamUrl
            if (!isCurrentGeneration(record.id, retryGen)) return@launch
            if (initialStream.isNullOrBlank()) {
                dao.update(
                    record.copy(
                        statusName = DownloadStatus.FAILED.name,
                        errorMessage = "Connection failed or stream unavailable. Tap Resume to try again.",
                        updatedAt = System.currentTimeMillis()
                    )
                )
                return@launch
            }

            val updatedRec = record.copy(
                streamUrl = initialStream,
                statusName = DownloadStatus.QUEUED.name,
                errorMessage = null,
                updatedAt = System.currentTimeMillis()
            )
            dao.update(updatedRec)

            val prevCfg = jobConfigs[record.id]
            jobConfigs[record.id] = prevCfg?.copy(
                record = updatedRec,
                resumeExisting = true
            ) ?: JobLaunchConfig(
                record = updatedRec,
                cutMode = currentSettings.defaultCutMode,
                maxPartSizeMb = currentSettings.maxPartSizeMb,
                timeStartText = currentSettings.timeStartText,
                timeEndText = currentSettings.timeEndText,
                sizeStartText = currentSettings.sizeStartText,
                sizeEndText = currentSettings.sizeEndText,
                segmentDurationSeconds = currentSettings.segmentDurationSeconds,
                instantTempCleanup = currentSettings.instantTempCleanup,
                preferredQuality = currentSettings.preferredQuality,
                targetBitrateMbps = currentSettings.targetBitrateMbps,
                exactVariantUrl = null,
                exactQualityLabel = null,
                strictTargetBitrate = false,
                autoTranscodeTargetMbps = 0f,
                resumeExisting = true,
                cutSummaryBase = buildCutSummaryBase(currentSettings)
            )
            queuedOrder.addFirst(record.id)
            dispatchQueuedJobs()
        }
    }

    fun togglePauseResume(record: DownloadRecord) {
        val isOrphanedQueued = DownloadRules.isOrphanedQueuedJob(
            statusIsQueued = record.status == DownloadStatus.QUEUED,
            hasRunningJob = activeJobs.containsKey(record.id),
            isInPendingQueue = queuedOrder.contains(record.id)
        )
        val currentlyPaused = pausedJobIds[record.id] == true ||
            record.status == DownloadStatus.PAUSED ||
            isOrphanedQueued

        if (currentlyPaused) {
            // Always relaunch cleanly via retryDownload so a cancelling coroutine can never
            // leave this job stuck in "Waiting slot" (QUEUED).
            retryDownload(
                record.copy(
                    statusName = DownloadStatus.QUEUED.name,
                    updatedAt = System.currentTimeMillis()
                )
            )
        } else {
            bumpGeneration(record.id)
            pausedJobIds[record.id] = true
            // Immediately release the concurrency slot BEFORE calling dispatchQueuedJobs()!
            queuedOrder.remove(record.id)
            activeJobs.remove(record.id)?.cancel()
            downloadEngine.cancelJobCalls(record.id)
            viewModelScope.launch {
                dao.update(
                    record.copy(
                        statusName = DownloadStatus.PAUSED.name,
                        speedBytesPerSec = 0L,
                        etaSeconds = -1L,
                        updatedAt = System.currentTimeMillis()
                    )
                )
                emitMessage("Download paused — slot freed.")
                dispatchQueuedJobs()
            }
        }
    }

    fun cancelDownload(record: DownloadRecord) {
        bumpGeneration(record.id)
        pausedJobIds.remove(record.id)
        queuedOrder.remove(record.id)
        activeJobs.remove(record.id)?.cancel()
        downloadEngine.cancelJobCalls(record.id)
        viewModelScope.launch {
            dao.update(
                record.copy(
                    statusName = DownloadStatus.CANCELLED.name,
                    speedBytesPerSec = 0L,
                    etaSeconds = -1L,
                    errorMessage = if (record.savedBytes > 0L) "Stopped — checkpoint saved. Tap Resume to continue." else "Cancelled by user.",
                    updatedAt = System.currentTimeMillis()
                )
            )
            refreshTempCacheSize()
            emitMessage("Download stopped. Checkpoint saved for resume.")
            dispatchQueuedJobs()
        }
    }

    fun deleteRecord(record: DownloadRecord) {
        bumpGeneration(record.id)
        pausedJobIds.remove(record.id)
        queuedOrder.remove(record.id)
        jobConfigs.remove(record.id)
        activeJobs.remove(record.id)?.cancel()
        downloadEngine.cancelJobCalls(record.id)
        downloadEngine.clearJobCheckpoint(record.id)
        viewModelScope.launch {
            dao.deleteById(record.id)
            refreshTempCacheSize()
            dispatchQueuedJobs()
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

    fun updateQualityAndBitrate(quality: VideoQuality, bitrateMbps: Float) {
        viewModelScope.launch { settingsRepo.setQualityAndBitrate(quality, bitrateMbps) }
    }

    fun updateMaxConcurrentDownloads(limit: Int) {
        val clamped = DownloadRules.clampConcurrentLimit(limit)
        viewModelScope.launch {
            settingsRepo.setMaxConcurrentDownloads(clamped)
            emitMessage("Queue limit set to $clamped simultaneous download(s).")
            dispatchQueuedJobs(overrideLimit = clamped)
        }
    }

    fun updateSizeCutRange(startText: String, endText: String) {
        viewModelScope.launch { settingsRepo.setSizeCutRange(startText, endText) }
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
        queuedOrder.clear()
        val ids = activeJobs.keys.toList()
        ids.forEach { id ->
            bumpGeneration(id)
            pausedJobIds.remove(id)
            activeJobs.remove(id)?.cancel()
            downloadEngine.cancelJobCalls(id)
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

    fun exportStudioWithBitrate(targetQuality: VideoQuality, targetBitrateMbps: Float) {
        val info = _uiState.value.studioInfo ?: return
        if (_uiState.value.isStudioBusy) return
        val qLabel = if (targetQuality == VideoQuality.AUTO) info.resolutionLabel else targetQuality.displayName
        val bLabel = String.format(java.util.Locale.US, "%.1f Mbps", targetBitrateMbps)
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isStudioBusy = true,
                    studioProgress = 0f,
                    studioStatusText = "Re-encoding to $qLabel @ $bLabel…",
                    studioError = null
                )
            }
            transcoder.transcodeVideo(
                sourceUri = info.uri,
                title = info.displayName,
                targetQuality = targetQuality,
                targetBitrateMbps = targetBitrateMbps,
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
                emitMessage("Exported $qLabel @ $bLabel to ${saved.locationPath}")
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isStudioBusy = false,
                        studioError = err.message ?: "Failed to re-encode video on this device."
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
