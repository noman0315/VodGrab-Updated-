package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoDelete
import androidx.compose.material.icons.rounded.BedtimeOff
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ContentCut
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.HighQuality
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.AppSettings
import com.example.data.CutMode
import com.example.data.VideoQuality
import com.example.ui.VodGrabUiState
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.ReclaimedEmerald
import com.example.ui.theme.StreamViolet
import com.example.util.Formatters

@Composable
fun GrabScreen(
    uiState: VodGrabUiState,
    settings: AppSettings,
    totalReclaimedBytes: Long,
    totalPartsSaved: Int,
    activeJobCount: Int,
    onUrlChange: (String) -> Unit,
    onPasteText: (String) -> Unit,
    onPreviewClick: () -> Unit,
    onDownloadClick: () -> Unit,
    onToggleAutoDownload: (Boolean) -> Unit,
    onToggleInstantCleanup: (Boolean) -> Unit,
    onToggleKeepScreenAwake: (Boolean) -> Unit,
    onOpenEngine: () -> Unit,
    onUpdateQualityBitrate: (VideoQuality, Float) -> Unit,
    onUpdateMaxConcurrent: (Int) -> Unit,
    onUpdateSizeCutRange: (String, String) -> Unit,
    onUpdateCut: (CutMode, Int, String, String, Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    val sizePresets = listOf(50, 100, 250, 500, 1000, 2000)
    val segmentPresets = listOf(30 to "30s", 60 to "1m", 300 to "5m", 900 to "15m", 1800 to "30m")
    val bitratePresets = listOf(0f to "Auto", 8f to "8M", 6f to "6M", 4f to "4M", 2.5f to "2.5M", 1.5f to "1.5M")
    var customBitrateText by remember(settings.targetBitrateMbps) {
        mutableStateOf(
            if (settings.targetBitrateMbps > 0f) {
                String.format(java.util.Locale.US, "%.1f", settings.targetBitrateMbps)
            } else ""
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Hero Banner with generated studio waveform background
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(24.dp))
                    .border(1.dp, ObsidianBorder, RoundedCornerShape(24.dp))
            ) {
                Image(
                    painter = painterResource(id = R.drawable.vodgrab_hero_bg_1797308450720),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize()
                )
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .background(
                            Brush.horizontalGradient(
                                listOf(
                                    Color(0xE80B0F19),
                                    Color(0xB80B0F19),
                                    Color(0x660B0F19)
                                )
                            )
                        )
                )
                Column(modifier = Modifier.padding(20.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(ElectricCyan.copy(alpha = 0.16f))
                                .border(1.dp, ElectricCyan.copy(alpha = 0.4f), RoundedCornerShape(50))
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.AutoDelete,
                                contentDescription = null,
                                tint = ElectricCyan,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = stringResource(R.string.hero_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = ElectricCyan,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(ReclaimedEmerald.copy(alpha = 0.2f))
                                    .padding(horizontal = 6.dp, vertical = 1.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.hero_version_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = ReclaimedEmerald,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                        Surface(
                            onClick = onOpenEngine,
                            shape = RoundedCornerShape(50),
                            color = ObsidianSurfaceVariant.copy(alpha = 0.85f),
                            border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                            modifier = Modifier.testTag("open_engine_button")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Terminal,
                                    contentDescription = stringResource(R.string.nav_engine),
                                    tint = ElectricCyan,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(5.dp))
                                Text(
                                    text = stringResource(R.string.nav_engine),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.hero_title),
                        style = MaterialTheme.typography.displaySmall,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.hero_subtitle),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFCBD5E1)
                    )
                }
            }
        }

        // Live Stats Strip
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricTile(
                    label = stringResource(R.string.stat_reclaimed),
                    value = Formatters.formatBytes(totalReclaimedBytes),
                    accent = ReclaimedEmerald,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = stringResource(R.string.stat_parts),
                    value = totalPartsSaved.toString(),
                    accent = ElectricCyan,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = stringResource(R.string.stat_active),
                    value = activeJobCount.toString(),
                    accent = StreamViolet,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // URL Input & Auto-Paste Card
        item {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = ObsidianSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = stringResource(R.string.url_input_label),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = uiState.urlInput,
                        onValueChange = onUrlChange,
                        placeholder = {
                            Text(
                                text = stringResource(R.string.url_input_placeholder),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Rounded.Link, contentDescription = null, tint = ElectricCyan)
                        },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("url_input_field"),
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = ElectricCyan,
                            unfocusedBorderColor = ObsidianBorder,
                            focusedContainerColor = ObsidianSurfaceVariant,
                            unfocusedContainerColor = ObsidianSurfaceVariant
                        )
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val text = clipboard.getText()?.text.orEmpty()
                                onPasteText(text)
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("paste_url_button"),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder)
                        ) {
                            Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_paste), style = MaterialTheme.typography.labelLarge)
                        }

                        OutlinedButton(
                            onClick = onPreviewClick,
                            enabled = !uiState.isResolvingPreview,
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("preview_url_button"),
                            shape = RoundedCornerShape(12.dp),
                            border = androidx.compose.foundation.BorderStroke(1.dp, StreamViolet.copy(alpha = 0.6f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD8B4FE))
                        ) {
                            Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.action_preview), style = MaterialTheme.typography.labelLarge)
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Button(
                        onClick = onDownloadClick,
                        enabled = !uiState.isResolvingPreview,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("download_now_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ElectricCyan,
                            contentColor = Color(0xFF041A21)
                        )
                    ) {
                        if (uiState.isResolvingPreview) {
                            CircularProgressIndicator(
                                color = Color(0xFF041A21),
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Resolving Stream...", style = MaterialTheme.typography.labelLarge)
                        } else {
                            Icon(Icons.Rounded.Download, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.action_download), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }

        // Resolution & Bitrate Picker Card
        item {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = ObsidianSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.HighQuality,
                            contentDescription = null,
                            tint = ElectricCyan,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.quality_section_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.quality_resolution_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(VideoQuality.entries) { quality ->
                            val selected = settings.preferredQuality == quality
                            Surface(
                                onClick = { onUpdateQualityBitrate(quality, settings.targetBitrateMbps) },
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) ElectricCyan.copy(alpha = 0.2f) else ObsidianSurfaceVariant,
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp,
                                    if (selected) ElectricCyan else ObsidianBorder
                                ),
                                modifier = Modifier.testTag("quality_chip_${quality.name.lowercase()}")
                            ) {
                                Text(
                                    text = quality.displayName,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) ElectricCyan else MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp)
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.quality_bitrate_label),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(bitratePresets) { (mbps, label) ->
                            val selected = kotlin.math.abs(settings.targetBitrateMbps - mbps) < 0.05f
                            Surface(
                                onClick = {
                                    customBitrateText = if (mbps > 0f) String.format(java.util.Locale.US, "%.1f", mbps) else ""
                                    onUpdateQualityBitrate(settings.preferredQuality, mbps)
                                },
                                shape = RoundedCornerShape(10.dp),
                                color = if (selected) StreamViolet.copy(alpha = 0.22f) else ObsidianSurfaceVariant,
                                border = androidx.compose.foundation.BorderStroke(
                                    1.dp,
                                    if (selected) StreamViolet else ObsidianBorder
                                ),
                                modifier = Modifier.testTag("bitrate_chip_${label.lowercase()}")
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
                        value = customBitrateText,
                        onValueChange = { raw ->
                            val cleaned = raw.filter { it.isDigit() || it == '.' }
                            customBitrateText = cleaned
                            val parsed = cleaned.toFloatOrNull()
                            if (parsed != null && parsed in 0.5f..30f) {
                                onUpdateQualityBitrate(settings.preferredQuality, parsed)
                            } else if (cleaned.isBlank()) {
                                onUpdateQualityBitrate(settings.preferredQuality, 0f)
                            }
                        },
                        label = { Text("Custom bitrate in Mbps (e.g. 4.0)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("custom_bitrate_input"),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    val targetText = if (settings.targetBitrateMbps > 0f) {
                        "${String.format(java.util.Locale.US, "%.1f", settings.targetBitrateMbps)} Mbps"
                    } else "Auto bitrate"
                    Text(
                        text = "Prefers ${settings.preferredQuality.displayName} • $targetText. Need exact 1080p @ 4 Mbps? Re-encode inside the Studio tab.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Smart Size & Time Cutting Card
        item {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = ObsidianSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.ContentCut,
                            contentDescription = null,
                            tint = StreamViolet,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.cut_section_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CutMode.entries.forEach { mode ->
                            val selected = settings.defaultCutMode == mode
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(if (selected) ElectricCyan.copy(alpha = 0.18f) else ObsidianSurfaceVariant)
                                    .border(
                                        1.dp,
                                        if (selected) ElectricCyan else ObsidianBorder,
                                        RoundedCornerShape(12.dp)
                                    )
                                    .clickable {
                                        onUpdateCut(
                                            mode,
                                            settings.maxPartSizeMb,
                                            settings.timeStartText,
                                            settings.timeEndText,
                                            settings.segmentDurationSeconds
                                        )
                                    }
                                    .padding(vertical = 10.dp)
                                    .testTag("cut_mode_${mode.name.lowercase()}"),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = mode.displayName,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (selected) ElectricCyan else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = settings.defaultCutMode == CutMode.SIZE) {
                        Column(modifier = Modifier.padding(top = 14.dp)) {
                            Text(
                                text = stringResource(R.string.cut_size_label),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(sizePresets) { mb ->
                                    val selected = settings.maxPartSizeMb == mb
                                    Surface(
                                        onClick = {
                                            onUpdateCut(
                                                CutMode.SIZE,
                                                mb,
                                                settings.timeStartText,
                                                settings.timeEndText,
                                                settings.segmentDurationSeconds
                                            )
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (selected) ReclaimedEmerald.copy(alpha = 0.2f) else ObsidianSurfaceVariant,
                                        border = androidx.compose.foundation.BorderStroke(
                                            1.dp,
                                            if (selected) ReclaimedEmerald else ObsidianBorder
                                        )
                                    ) {
                                        Text(
                                            text = if (mb >= 1000) "${mb / 1000} GB" else "$mb MB",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) ReclaimedEmerald else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = settings.maxPartSizeMb.toString(),
                                onValueChange = { raw ->
                                    val parsed = raw.filter { it.isDigit() }.toIntOrNull()
                                    if (parsed != null && parsed in 1..2000) {
                                        onUpdateCut(
                                            CutMode.SIZE,
                                            parsed,
                                            settings.timeStartText,
                                            settings.timeEndText,
                                            settings.segmentDurationSeconds
                                        )
                                    }
                                },
                                label = { Text("Custom max size (MB)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = stringResource(R.string.size_range_label),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (settings.sizeStartText.isNotBlank() || settings.sizeEndText.isNotBlank()) {
                                    Text(
                                        text = "Clear",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = ElectricCyan,
                                        modifier = Modifier
                                            .clickable { onUpdateSizeCutRange("", "") }
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                            .testTag("size_range_clear_button")
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedTextField(
                                    value = settings.sizeStartText,
                                    onValueChange = { onUpdateSizeCutRange(it, settings.sizeEndText) },
                                    label = { Text(stringResource(R.string.cut_time_start)) },
                                    placeholder = { Text("00:00:00") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("size_cut_start_input"),
                                    shape = RoundedCornerShape(12.dp)
                                )
                                OutlinedTextField(
                                    value = settings.sizeEndText,
                                    onValueChange = { onUpdateSizeCutRange(settings.sizeStartText, it) },
                                    label = { Text(stringResource(R.string.cut_time_end)) },
                                    placeholder = { Text("End") },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("size_cut_end_input"),
                                    shape = RoundedCornerShape(12.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = stringResource(R.string.size_range_hint),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    AnimatedVisibility(visible = settings.defaultCutMode == CutMode.TIME) {
                        Column(modifier = Modifier.padding(top = 14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedTextField(
                                    value = settings.timeStartText,
                                    onValueChange = {
                                        onUpdateCut(
                                            CutMode.TIME,
                                            settings.maxPartSizeMb,
                                            it,
                                            settings.timeEndText,
                                            settings.segmentDurationSeconds
                                        )
                                    },
                                    label = { Text(stringResource(R.string.cut_time_start)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp)
                                )
                                OutlinedTextField(
                                    value = settings.timeEndText,
                                    onValueChange = {
                                        onUpdateCut(
                                            CutMode.TIME,
                                            settings.maxPartSizeMb,
                                            settings.timeStartText,
                                            it,
                                            settings.segmentDurationSeconds
                                        )
                                    },
                                    label = { Text(stringResource(R.string.cut_time_end)) },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp)
                                )
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = stringResource(R.string.cut_segment_label),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                items(segmentPresets) { (secs, label) ->
                                    val selected = settings.segmentDurationSeconds == secs
                                    Surface(
                                        onClick = {
                                            onUpdateCut(
                                                CutMode.TIME,
                                                settings.maxPartSizeMb,
                                                settings.timeStartText,
                                                settings.timeEndText,
                                                secs
                                            )
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (selected) StreamViolet.copy(alpha = 0.22f) else ObsidianSurfaceVariant,
                                        border = androidx.compose.foundation.BorderStroke(
                                            1.dp,
                                            if (selected) StreamViolet else ObsidianBorder
                                        )
                                    ) {
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = if (selected) Color(0xFFE9D5FF) else MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedTextField(
                                value = (settings.segmentDurationSeconds / 60).coerceAtLeast(1).toString(),
                                onValueChange = { raw ->
                                    val mins = raw.filter { it.isDigit() }.toIntOrNull()
                                    if (mins != null && mins in 1..240) {
                                        onUpdateCut(
                                            CutMode.TIME,
                                            settings.maxPartSizeMb,
                                            settings.timeStartText,
                                            settings.timeEndText,
                                            mins * 60
                                        )
                                    }
                                },
                                label = { Text("Custom split interval (minutes)") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("custom_time_split_input"),
                                shape = RoundedCornerShape(12.dp)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "Time Cut stops at End Time (${settings.timeEndText}). For full 9h+ streams, use Size Split (leave Start/End blank) or Full Video.",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFFCD34D)
                            )
                        }
                    }
                }
            }
        }

        // Automation & Instant Cleanup Toggles
        item {
            Surface(
                shape = RoundedCornerShape(22.dp),
                color = ObsidianSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ToggleRow(
                        icon = Icons.Rounded.Bolt,
                        iconTint = ElectricCyan,
                        title = stringResource(R.string.auto_download_label),
                        subtitle = stringResource(R.string.auto_download_desc),
                        checked = settings.autoDownloadOnPaste,
                        onCheckedChange = onToggleAutoDownload,
                        testTag = "auto_download_switch"
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(ObsidianBorder)
                    )
                    ToggleRow(
                        icon = Icons.Rounded.AutoDelete,
                        iconTint = ReclaimedEmerald,
                        title = stringResource(R.string.auto_clean_label),
                        subtitle = stringResource(R.string.auto_clean_desc),
                        checked = settings.instantTempCleanup,
                        onCheckedChange = onToggleInstantCleanup,
                        testTag = "instant_cleanup_switch"
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(ObsidianBorder)
                    )
                    CheckboxOptionRow(
                        icon = Icons.Rounded.BedtimeOff,
                        iconTint = StreamViolet,
                        title = stringResource(R.string.keep_screen_awake_label),
                        subtitle = stringResource(R.string.keep_screen_awake_desc),
                        checked = settings.keepScreenAwake,
                        onCheckedChange = onToggleKeepScreenAwake,
                        testTag = "keep_screen_awake_checkbox"
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(ObsidianBorder)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "${stringResource(R.string.queue_limit_title)} (Max 5)",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.queue_limit_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            (1..5).forEach { count ->
                                val selected = settings.maxConcurrentDownloads == count
                                Surface(
                                    onClick = { onUpdateMaxConcurrent(count) },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) ElectricCyan.copy(alpha = 0.2f) else ObsidianSurfaceVariant,
                                    border = androidx.compose.foundation.BorderStroke(
                                        1.dp,
                                        if (selected) ElectricCyan else ObsidianBorder
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag("grab_queue_limit_$count")
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text(
                                            text = "$count",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = if (selected) ElectricCyan else MaterialTheme.colorScheme.onSurface,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    accent: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        color = ObsidianSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                color = accent,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun ToggleRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f).padding(end = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconTint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color(0xFF041A21),
                checkedTrackColor = iconTint
            )
        )
    }
}

@Composable
private fun CheckboxOptionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconTint: Color,
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(iconTint.copy(alpha = 0.14f)),
                contentAlignment = Alignment.Center
            ) {
                Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(20.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
            colors = CheckboxDefaults.colors(
                checkedColor = iconTint,
                checkmarkColor = Color.White,
                uncheckedColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
        )
    }
}

