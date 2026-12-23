package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.MovieCreation
import androidx.compose.material.icons.outlined.Queue
import androidx.compose.material.icons.outlined.VideoLibrary
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.Queue
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ads.UnityAdsManager
import com.example.ads.UnityBannerAdView
import com.example.data.DownloadStatus
import com.example.ui.MainTab
import com.example.ui.VodGrabViewModel
import com.example.ui.components.DisclaimerDialog
import com.example.ui.components.MediaPreviewDialog
import com.example.ui.screens.ClipsScreen
import com.example.ui.screens.EngineScreen
import com.example.ui.screens.FilesScreen
import com.example.ui.screens.GrabScreen
import com.example.ui.screens.QueueScreen
import com.example.ui.screens.StudioScreen
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ReclaimedEmerald
import com.example.ui.theme.VodGrabTheme

class MainActivity : ComponentActivity() {
    private val viewModel: VodGrabViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        handleIncomingIntent(intent)
        UnityAdsManager.initialize(this)

        setContent {
            VodGrabTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val settings by viewModel.settings.collectAsStateWithLifecycle()
                val downloads by viewModel.downloads.collectAsStateWithLifecycle()
                val convertedVideos by viewModel.convertedVideos.collectAsStateWithLifecycle()
                val totalReclaimed by viewModel.totalReclaimedBytes.collectAsStateWithLifecycle()
                val totalParts by viewModel.totalPartsSaved.collectAsStateWithLifecycle()
                val snackbarHostState = remember { SnackbarHostState() }

                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { _ -> }

                LaunchedEffect(settings.disclaimerAccepted) {
                    if (settings.disclaimerAccepted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }

                LaunchedEffect(Unit) {
                    viewModel.messages.collect { msg ->
                        val shouldShowInterstitial =
                            msg.contains("Converted ", ignoreCase = true) ||
                                msg.contains("Reloaded & converted", ignoreCase = true) ||
                                msg.contains("Download paused", ignoreCase = true) ||
                                msg.contains("Download cancelled", ignoreCase = true) ||
                                msg.contains("Trimmed MP4 saved", ignoreCase = true) ||
                                msg.contains("Audio saved to", ignoreCase = true) ||
                                msg.contains("Cover saved to", ignoreCase = true) ||
                                (msg.contains("Saved ", ignoreCase = true) && msg.contains("clip(s)", ignoreCase = true))
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) && shouldShowInterstitial) {
                            UnityAdsManager.showInterstitialIfReady(this@MainActivity)
                        }
                        snackbarHostState.showSnackbar(msg)
                    }
                }

                BackHandler(enabled = uiState.selectedTab != MainTab.GRAB) {
                    viewModel.selectTab(MainTab.GRAB)
                }

                val activeCount = remember(downloads) {
                    downloads.count {
                        it.status in listOf(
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

                val shouldKeepAwake = settings.keepScreenAwake && activeCount > 0
                LaunchedEffect(shouldKeepAwake) {
                    if (shouldKeepAwake) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = ObsidianBg,
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        Column {
                            UnityBannerAdView()
                            NavigationBar(
                                containerColor = ObsidianSurface,
                                contentColor = MaterialTheme.colorScheme.onSurface
                            ) {
                            val navItems = listOf(
                                Triple(MainTab.GRAB, stringResource(R.string.nav_grab), Icons.Rounded.Download to Icons.Outlined.Download),
                                Triple(MainTab.STUDIO, stringResource(R.string.nav_studio), Icons.Rounded.AutoAwesome to Icons.Outlined.AutoAwesome),
                                Triple(MainTab.QUEUE, stringResource(R.string.nav_queue), Icons.Rounded.Queue to Icons.Outlined.Queue),
                                Triple(MainTab.FILES, stringResource(R.string.nav_files), Icons.Rounded.VideoLibrary to Icons.Outlined.VideoLibrary),
                                Triple(MainTab.CLIPS, stringResource(R.string.nav_clips), Icons.Rounded.MovieCreation to Icons.Outlined.MovieCreation)
                            )
                            navItems.forEach { (tab, label, icons) ->
                                val selected = uiState.selectedTab == tab
                                NavigationBarItem(
                                    selected = selected,
                                    onClick = { viewModel.selectTab(tab) },
                                    modifier = Modifier.testTag("nav_${tab.name.lowercase()}"),
                                    icon = {
                                        when {
                                            tab == MainTab.QUEUE && activeCount > 0 -> {
                                                BadgedBox(
                                                    badge = {
                                                        Badge(containerColor = ElectricCyan, contentColor = Color(0xFF041A21)) {
                                                            Text(activeCount.toString())
                                                        }
                                                    }
                                                ) {
                                                    Icon(
                                                        imageVector = if (selected) icons.first else icons.second,
                                                        contentDescription = label
                                                    )
                                                }
                                            }
                                            tab == MainTab.FILES && convertedVideos.isNotEmpty() -> {
                                                BadgedBox(
                                                    badge = {
                                                        Badge(containerColor = ReclaimedEmerald, contentColor = Color(0xFF042117)) {
                                                            Text(convertedVideos.size.toString())
                                                        }
                                                    }
                                                ) {
                                                    Icon(
                                                        imageVector = if (selected) icons.first else icons.second,
                                                        contentDescription = label
                                                    )
                                                }
                                            }
                                            else -> {
                                                Icon(
                                                    imageVector = if (selected) icons.first else icons.second,
                                                    contentDescription = label
                                                )
                                            }
                                        }
                                    },
                                    label = { Text(label, style = MaterialTheme.typography.labelSmall) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = ElectricCyan,
                                        selectedTextColor = ElectricCyan,
                                        indicatorColor = ElectricCyan.copy(alpha = 0.16f),
                                        unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                        unselectedTextColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                )
                            }
                        }
                        }
                    }
                ) { innerPadding ->
                    when (uiState.selectedTab) {
                        MainTab.GRAB -> GrabScreen(
                            uiState = uiState,
                            settings = settings,
                            totalReclaimedBytes = totalReclaimed,
                            totalPartsSaved = totalParts,
                            activeJobCount = activeCount,
                            onUrlChange = viewModel::onUrlInputChange,
                            onPasteText = { viewModel.handlePastedOrSharedText(it, fromShareIntent = false) },
                            onPreviewClick = viewModel::previewCurrentUrl,
                            onDownloadClick = viewModel::startDownloadFromCurrentUrl,
                            onToggleAutoDownload = viewModel::toggleAutoDownload,
                            onToggleInstantCleanup = viewModel::toggleInstantCleanup,
                            onToggleKeepScreenAwake = viewModel::toggleKeepScreenAwake,
                            onOpenEngine = { viewModel.selectTab(MainTab.ENGINE) },
                            onUpdateQualityBitrate = viewModel::updateQualityAndBitrate,
                            onUpdateMaxConcurrent = viewModel::updateMaxConcurrentDownloads,
                            onUpdateSizeCutRange = viewModel::updateSizeCutRange,
                            onUpdateCut = viewModel::updateCutSettings,
                            modifier = Modifier.padding(innerPadding)
                        )
                        MainTab.STUDIO -> StudioScreen(
                            uiState = uiState,
                            onPickVideo = { uri -> viewModel.openInStudio(uri, switchTab = false) },
                            onSelectPreset = viewModel::selectStudioPreset,
                            onSeekPreviewFrame = viewModel::updateStudioFramePreview,
                            onTrimVideo = viewModel::trimStudioVideo,
                            onExtractAudio = viewModel::extractStudioAudio,
                            onSaveCover = viewModel::exportStudioCover,
                            onSplitForSocial = viewModel::splitStudioForSocialPreset,
                            onExportWithBitrate = viewModel::exportStudioWithBitrate,
                            calculatePlan = viewModel::calculateStudioSocialPlan,
                            modifier = Modifier.padding(innerPadding)
                        )
                        MainTab.CLIPS -> ClipsScreen(
                            uiState = uiState,
                            onSelectPlatform = viewModel::selectClipPlatform,
                            onQueryChange = viewModel::onClipQueryChange,
                            onFetchClips = viewModel::fetchClips,
                            onPreviewClip = viewModel::previewClip,
                            onDownloadClip = viewModel::startDownloadFromClip,
                            modifier = Modifier.padding(innerPadding)
                        )
                        MainTab.QUEUE -> QueueScreen(
                            downloads = downloads,
                            tempCacheBytes = uiState.tempCacheBytes,
                            keepScreenAwake = settings.keepScreenAwake,
                            maxConcurrentDownloads = settings.maxConcurrentDownloads,
                            onToggleKeepScreenAwake = viewModel::toggleKeepScreenAwake,
                            onUpdateMaxConcurrent = viewModel::updateMaxConcurrentDownloads,
                            onPurgeTemp = viewModel::purgeTempCache,
                            onClearFinished = viewModel::clearFinishedRecords,
                            onPreviewRecord = viewModel::previewSavedRecord,
                            onPauseResumeRecord = viewModel::togglePauseResume,
                            onRetryRecord = viewModel::retryDownload,
                            onCancelRecord = viewModel::cancelDownload,
                            onDeleteRecord = viewModel::deleteRecord,
                            modifier = Modifier.padding(innerPadding)
                        )
                        MainTab.FILES -> FilesScreen(
                            files = convertedVideos,
                            onPreviewFile = viewModel::previewConvertedVideo,
                            onOpenInStudio = viewModel::openConvertedInStudio,
                            onDeleteFile = viewModel::deleteConvertedVideo,
                            onClearAll = viewModel::clearAllConvertedVideos,
                            onPathCopied = viewModel::notifyPathCopied,
                            modifier = Modifier.padding(innerPadding)
                        )
                        MainTab.ENGINE -> EngineScreen(
                            uiState = uiState,
                            settings = settings,
                            optimizedCommand = viewModel.getOptimizedCommand(),
                            onUpdateChannel = viewModel::updateYtDlpPreferences,
                            onCheckUpdates = viewModel::checkYtDlpUpdates,
                            onCommandCopied = viewModel::notifyCommandCopied,
                            modifier = Modifier.padding(innerPadding)
                        )
                    }
                }

                val preview = uiState.activePreview
                if (uiState.showPreviewDialog && preview != null) {
                    MediaPreviewDialog(
                        info = preview,
                        targetBitrateMbps = settings.targetBitrateMbps,
                        bitrateNotice = uiState.previewBitrateNotice,
                        onDismiss = viewModel::dismissPreview,
                        onDownloadClick = { selectedOption, transcodeMbps ->
                            viewModel.startDownloadFromPreview(preview, selectedOption, transcodeMbps)
                        }
                    )
                }

                if (!settings.disclaimerAccepted) {
                    DisclaimerDialog(
                        onAccept = viewModel::acceptDisclaimer,
                        onDecline = { finish() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!shared.isNullOrBlank()) {
                viewModel.handlePastedOrSharedText(shared, fromShareIntent = true)
            }
        }
    }
}
