package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Splitscreen
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.VideoQuality
import com.example.engine.SavedPartInfo
import com.example.engine.SocialPlanResult
import com.example.engine.SocialPreset
import com.example.engine.VideoMediaInfo
import com.example.ui.VodGrabUiState
import com.example.ui.theme.CoralError
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.ReclaimedEmerald
import com.example.ui.theme.StreamViolet
import com.example.util.Formatters
import java.util.Locale

@Composable
fun StudioScreen(
    uiState: VodGrabUiState,
    onPickVideo: (Uri) -> Unit,
    onSelectPreset: (SocialPreset) -> Unit,
    onSeekPreviewFrame: (Long) -> Unit,
    onTrimVideo: (Long, Long) -> Unit,
    onExtractAudio: (Long, Long) -> Unit,
    onSaveCover: (Long) -> Unit,
    onSplitForSocial: () -> Unit,
    onExportWithBitrate: (VideoQuality, Float) -> Unit,
    calculatePlan: (VideoMediaInfo, SocialPreset) -> SocialPlanResult,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val videoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            onPickVideo(uri)
        }
    }

    val info = uiState.studioInfo
    val durationMs = info?.durationMs?.coerceAtLeast(1000L) ?: 1000L

    var trimRange by remember(info?.uri) { mutableStateOf(0f..durationMs.toFloat()) }
    var coverPositionMs by remember(info?.uri) { mutableFloatStateOf(0f) }
    var exportQuality by remember(info?.uri) { mutableStateOf(VideoQuality.P1080) }
    var exportBitrateMbps by remember(info?.uri) { mutableFloatStateOf(4.0f) }
    var customBitrateInput by remember(info?.uri) { mutableStateOf("4.0") }
    val encodePresets = listOf(8f to "8M", 6f to "6M", 4f to "4M", 2.5f to "2.5M", 1.5f to "1.5M", 1f to "1M")

    LaunchedEffect(info?.uri, info?.durationMs) {
        if (info != null) {
            val safeDur = info.durationMs.coerceAtLeast(1000L).toFloat()
            trimRange = 0f..safeDur
            coverPositionMs = (safeDur * 0.1f).coerceIn(0f, safeDur)
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Header
        item {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.studio_title),
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = stringResource(R.string.studio_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = {
                        videoPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                        )
                    },
                    enabled = !uiState.isStudioBusy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("studio_pick_video_button"),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ElectricCyan,
                        contentColor = Color(0xFF041A21)
                    )
                ) {
                    Icon(Icons.Rounded.VideoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (info == null) stringResource(R.string.studio_pick_video) else "Choose Another Video",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }

        // Loading indicator while inspecting metadata
        if (uiState.isStudioInspecting) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(20.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(
                            color = ElectricCyan,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "Inspecting video streams & codecs…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        // Error card
        if (!uiState.studioError.isNullOrBlank()) {
            item {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = CoralError.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, CoralError.copy(alpha = 0.4f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = uiState.studioError,
                        style = MaterialTheme.typography.bodySmall,
                        color = CoralError,
                        modifier = Modifier.padding(14.dp)
                    )
                }
            }
        }

        // Progress card while running trim / extract / split
        item {
            AnimatedVisibility(visible = uiState.isStudioBusy) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = uiState.studioStatusText.ifBlank { "Processing video locally…" },
                                style = MaterialTheme.typography.titleSmall,
                                color = ElectricCyan
                            )
                            Text(
                                text = "${(uiState.studioProgress * 100).toInt().coerceIn(0, 100)}%",
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { uiState.studioProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp)),
                            color = ElectricCyan,
                            trackColor = ObsidianSurfaceVariant
                        )
                    }
                }
            }
        }

        // Last exported result banner
        val lastSaved = uiState.studioLastSaved
        if (lastSaved != null) {
            item {
                LastExportBanner(
                    saved = lastSaved,
                    count = uiState.studioLastSavedCount,
                    onOpen = {
                        runCatching {
                            val mime = when (lastSaved.formatLabel.uppercase(Locale.US)) {
                                "M4A" -> "audio/mp4"
                                "JPG", "JPEG" -> "image/jpeg"
                                else -> "video/mp4"
                            }
                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                setDataAndType(Uri.parse(lastSaved.contentUri), mime)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, "Open ${lastSaved.fileName}"))
                        }
                    },
                    onShare = {
                        runCatching {
                            val mime = when (lastSaved.formatLabel.uppercase(Locale.US)) {
                                "M4A" -> "audio/mp4"
                                "JPG", "JPEG" -> "image/jpeg"
                                else -> "video/mp4"
                            }
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = mime
                                putExtra(Intent.EXTRA_STREAM, Uri.parse(lastSaved.contentUri))
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(intent, "Share ${lastSaved.fileName}"))
                        }
                    }
                )
            }
        }

        // Empty state
        if (info == null && !uiState.isStudioInspecting) {
            item {
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Box(
                            modifier = Modifier
                                .size(58.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .background(StreamViolet.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoAwesome,
                                contentDescription = null,
                                tint = StreamViolet,
                                modifier = Modifier.size(30.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = stringResource(R.string.studio_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = stringResource(R.string.studio_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FeatureMiniBadge("Inspect", ElectricCyan, Modifier.weight(1f))
                            FeatureMiniBadge("Trim MP4", ReclaimedEmerald, Modifier.weight(1f))
                            FeatureMiniBadge("M4A / JPG", StreamViolet, Modifier.weight(1f))
                        }
                    }
                }
            }
        }

        if (info != null) {
            // Video preview banner
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(16f / 9f)
                                .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                                .background(Color(0xFF0A0F1A)),
                            contentAlignment = Alignment.Center
                        ) {
                            val bmp = uiState.studioPreviewBitmap
                            if (bmp != null && !bmp.isRecycled) {
                                Image(
                                    bitmap = bmp.asImageBitmap(),
                                    contentDescription = "Video frame preview",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize()
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.VideoLibrary,
                                    contentDescription = null,
                                    tint = ElectricCyan.copy(alpha = 0.45f),
                                    modifier = Modifier.size(44.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .background(
                                        Brush.verticalGradient(
                                            listOf(Color.Transparent, Color(0xCC060911))
                                        )
                                    )
                            )
                            Row(
                                modifier = Modifier
                                    .align(Alignment.BottomStart)
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = info.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f).padding(end = 8.dp)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(Color(0xCC041A21))
                                        .border(1.dp, ElectricCyan.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        text = Formatters.formatDuration(info.durationSeconds),
                                        fontFamily = JetBrainsMonoFontFamily,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ElectricCyan,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Media Inspector Card
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Info, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(19.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.studio_inspector_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InspectorCell("Resolution", info.resolutionLabel, ElectricCyan, Modifier.weight(1f))
                            InspectorCell("Aspect", "${info.aspectLabel} ${if (info.isPortrait) "Vertical" else "Wide"}", StreamViolet, Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            InspectorCell("File Size", Formatters.formatBytes(info.sizeBytes), ReclaimedEmerald, Modifier.weight(1f))
                            val mbps = if (info.bitrateBps > 0L) String.format(Locale.US, "%.2f Mbps", info.bitrateBps / 1_000_000.0) else "—"
                            InspectorCell("Bitrate", mbps, Color(0xFFFBBF24), Modifier.weight(1f))
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val fpsLabel = if (info.fps > 1f) String.format(Locale.US, "%.0f fps", info.fps) else "—"
                            InspectorCell("Frame Rate", fpsLabel, MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
                            InspectorCell("Codecs", "${info.videoMime} / ${info.audioMime}", MaterialTheme.colorScheme.onSurface, Modifier.weight(1f))
                        }
                    }
                }
            }

            // Lossless MP4 Trimmer Card
            item {
                val startMs = trimRange.start.toLong().coerceIn(0L, durationMs)
                val endMs = trimRange.endInclusive.toLong().coerceIn(startMs, durationMs)
                val selectedSec = ((endMs - startMs) / 1000L).coerceAtLeast(0L)

                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Rounded.ContentCut, contentDescription = null, tint = ReclaimedEmerald, modifier = Modifier.size(19.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.studio_trim_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                            TextButton(
                                onClick = { trimRange = 0f..durationMs.toFloat() },
                                enabled = !uiState.isStudioBusy
                            ) {
                                Text("Reset", color = ElectricCyan)
                            }
                        }

                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            TimeChip("Start", Formatters.formatDuration(startMs / 1000L))
                            TimeChip("Clip", Formatters.formatDuration(selectedSec), highlight = true)
                            TimeChip("End", Formatters.formatDuration(endMs / 1000L))
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        RangeSlider(
                            value = trimRange,
                            onValueChange = { next ->
                                if (next.endInclusive - next.start >= 500f) {
                                    trimRange = next
                                }
                            },
                            valueRange = 0f..durationMs.toFloat(),
                            enabled = !uiState.isStudioBusy && info.durationMs > 1000L,
                            modifier = Modifier.testTag("studio_trim_slider"),
                            colors = SliderDefaults.colors(
                                thumbColor = ReclaimedEmerald,
                                activeTrackColor = ReclaimedEmerald,
                                inactiveTrackColor = ObsidianSurfaceVariant
                            )
                        )

                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { onTrimVideo(startMs, endMs) },
                            enabled = !uiState.isStudioBusy && (endMs - startMs) >= 500L,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("studio_trim_button"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ReclaimedEmerald,
                                contentColor = Color(0xFF042117)
                            )
                        ) {
                            Icon(Icons.Rounded.ContentCut, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.studio_trim_action), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }

            // Audio Extraction & Cover Frame Exporter Card
            item {
                val estSizeMb = ((exportBitrateMbps.coerceIn(0.4f, 30f) * info.durationSeconds.coerceAtLeast(1L)) / 8f)
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Tune, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(19.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.studio_bitrate_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.studio_bitrate_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(VideoQuality.entries) { quality ->
                                val selected = exportQuality == quality
                                Surface(
                                    onClick = { exportQuality = quality },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) ElectricCyan.copy(alpha = 0.2f) else ObsidianSurfaceVariant,
                                    border = BorderStroke(1.dp, if (selected) ElectricCyan else ObsidianBorder),
                                    modifier = Modifier.testTag("studio_enc_res_${quality.name.lowercase(Locale.US)}")
                                ) {
                                    Text(
                                        text = if (quality == VideoQuality.AUTO) "Original" else quality.displayName,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) ElectricCyan else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(encodePresets) { (mbps, label) ->
                                val selected = kotlin.math.abs(exportBitrateMbps - mbps) < 0.05f
                                Surface(
                                    onClick = {
                                        exportBitrateMbps = mbps
                                        customBitrateInput = String.format(Locale.US, "%.1f", mbps)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) StreamViolet.copy(alpha = 0.22f) else ObsidianSurfaceVariant,
                                    border = BorderStroke(1.dp, if (selected) StreamViolet else ObsidianBorder),
                                    modifier = Modifier.testTag("studio_enc_br_${label.lowercase(Locale.US)}")
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelLarge,
                                        color = if (selected) Color(0xFFE9D5FF) else MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp)
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        OutlinedTextField(
                            value = customBitrateInput,
                            onValueChange = { raw ->
                                val cleaned = raw.filter { it.isDigit() || it == '.' }
                                customBitrateInput = cleaned
                                cleaned.toFloatOrNull()?.let { parsed ->
                                    if (parsed in 0.4f..30f) exportBitrateMbps = parsed
                                }
                            },
                            label = { Text("Custom video bitrate (Mbps, e.g. 4.0)") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("studio_custom_bitrate_input"),
                            shape = RoundedCornerShape(12.dp)
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Estimated output: ~${String.format(Locale.US, "%.1f", estSizeMb)} MB (+ audio) • Hardware H.264",
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = { onExportWithBitrate(exportQuality, exportBitrateMbps) },
                            enabled = !uiState.isStudioBusy && info.durationMs > 1000L,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("studio_compress_button"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ElectricCyan,
                                contentColor = Color(0xFF041A21)
                            )
                        ) {
                            Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Export ${if (exportQuality == VideoQuality.AUTO) "Original" else exportQuality.displayName} @ ${String.format(Locale.US, "%.1f", exportBitrateMbps)} Mbps",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }

            // Audio Extraction & Cover Frame Exporter Card
            item {
                val startMs = trimRange.start.toLong().coerceIn(0L, durationMs)
                val endMs = trimRange.endInclusive.toLong().coerceIn(startMs, durationMs)
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Image, contentDescription = null, tint = StreamViolet, modifier = Modifier.size(19.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.studio_tools_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Cover Frame Position",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = Formatters.formatDuration((coverPositionMs / 1000f).toLong()),
                                fontFamily = JetBrainsMonoFontFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = StreamViolet,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        Slider(
                            value = coverPositionMs.coerceIn(0f, durationMs.toFloat()),
                            onValueChange = { coverPositionMs = it },
                            onValueChangeFinished = { onSeekPreviewFrame(coverPositionMs.toLong()) },
                            valueRange = 0f..durationMs.toFloat(),
                            enabled = !uiState.isStudioBusy,
                            modifier = Modifier.testTag("studio_cover_slider"),
                            colors = SliderDefaults.colors(
                                thumbColor = StreamViolet,
                                activeTrackColor = StreamViolet,
                                inactiveTrackColor = ObsidianSurfaceVariant
                            )
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { onExtractAudio(startMs, endMs) },
                                enabled = !uiState.isStudioBusy && info.hasAudio,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("studio_extract_audio_button"),
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.6f))
                            ) {
                                Icon(Icons.Rounded.AudioFile, contentDescription = null, modifier = Modifier.size(16.dp), tint = ElectricCyan)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Audio .m4a", style = MaterialTheme.typography.labelLarge, color = ElectricCyan)
                            }
                            Button(
                                onClick = { onSaveCover(coverPositionMs.toLong()) },
                                enabled = !uiState.isStudioBusy,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("studio_save_cover_button"),
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = StreamViolet,
                                    contentColor = Color.White
                                )
                            ) {
                                Icon(Icons.Rounded.Image, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Cover .jpg", style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        if (!info.hasAudio) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "No audio track detected in this video.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Social Size Planner & Auto-Splitter Card
            item {
                val preset = uiState.studioSelectedPreset
                val plan = remember(info, preset) { calculatePlan(info, preset) }

                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Splitscreen, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(19.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.studio_social_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.studio_social_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(SocialPreset.entries) { itemPreset ->
                                val selected = preset == itemPreset
                                Surface(
                                    onClick = { onSelectPreset(itemPreset) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) ElectricCyan.copy(alpha = 0.2f) else ObsidianSurfaceVariant,
                                    border = BorderStroke(1.dp, if (selected) ElectricCyan else ObsidianBorder),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("studio_preset_${itemPreset.name.lowercase(Locale.US)}")
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.Center
                                    ) {
                                        Text(
                                            text = itemPreset.label,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (selected) ElectricCyan else MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = itemPreset.subtitle,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (plan.fitsWithoutSplit) ReclaimedEmerald.copy(alpha = 0.12f) else ObsidianSurfaceVariant,
                            border = BorderStroke(
                                1.dp,
                                if (plan.fitsWithoutSplit) ReclaimedEmerald.copy(alpha = 0.45f) else ObsidianBorder
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = if (plan.fitsWithoutSplit) Icons.Rounded.CheckCircle else Icons.Rounded.Splitscreen,
                                        contentDescription = null,
                                        tint = if (plan.fitsWithoutSplit) ReclaimedEmerald else ElectricCyan,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (plan.fitsWithoutSplit) "READY TO POST" else "AUTO-SPLIT PLAN • ${plan.partCount} PARTS",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (plan.fitsWithoutSplit) ReclaimedEmerald else ElectricCyan,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = plan.summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = onSplitForSocial,
                            enabled = !uiState.isStudioBusy && info.durationMs > 1000L,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("studio_split_social_button"),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = ElectricCyan,
                                contentColor = Color(0xFF041A21)
                            )
                        ) {
                            Icon(Icons.Rounded.Splitscreen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (plan.fitsWithoutSplit) "Export Copy for ${preset.label}" else "Split & Save ${plan.partCount} Parts",
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InspectorCell(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(ObsidianSurfaceVariant)
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelLarge,
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TimeChip(label: String, value: String, highlight: Boolean = false) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (highlight) ReclaimedEmerald.copy(alpha = 0.16f) else ObsidianSurfaceVariant)
            .border(
                1.dp,
                if (highlight) ReclaimedEmerald.copy(alpha = 0.45f) else ObsidianBorder,
                RoundedCornerShape(10.dp)
            )
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            value,
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelLarge,
            color = if (highlight) ReclaimedEmerald else MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun FeatureMiniBadge(label: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .padding(vertical = 8.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun LastExportBanner(
    saved: SavedPartInfo,
    count: Int,
    onOpen: () -> Unit,
    onShare: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = ReclaimedEmerald.copy(alpha = 0.12f),
        border = BorderStroke(1.dp, ReclaimedEmerald.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = ReclaimedEmerald, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (count > 1) "Saved $count files to ClipForge" else "Saved ${saved.formatLabel} to ClipForge",
                    style = MaterialTheme.typography.titleSmall,
                    color = ReclaimedEmerald
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = saved.locationPath,
                fontFamily = JetBrainsMonoFontFamily,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onOpen,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ReclaimedEmerald,
                        contentColor = Color(0xFF042117)
                    )
                ) {
                    Icon(Icons.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Open", style = MaterialTheme.typography.labelLarge)
                }
                OutlinedButton(
                    onClick = onShare,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, ReclaimedEmerald.copy(alpha = 0.6f))
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(16.dp), tint = ReclaimedEmerald)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Share", style = MaterialTheme.typography.labelLarge, color = ReclaimedEmerald)
                }
            }
        }
    }
}
