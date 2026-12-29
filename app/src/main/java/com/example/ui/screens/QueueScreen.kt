package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoDelete
import androidx.compose.material.icons.rounded.BedtimeOff
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.DownloadRecord
import com.example.data.DownloadStatus
import com.example.ui.components.PlatformBadge
import com.example.ui.theme.AmberWarn
import com.example.ui.theme.CoralError
import com.example.ui.theme.ElectricCyan
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurface
import com.example.ui.theme.ObsidianSurfaceVariant
import com.example.ui.theme.ReclaimedEmerald
import com.example.ui.theme.StreamViolet
import com.example.util.Formatters

@Composable
fun QueueScreen(
    downloads: List<DownloadRecord>,
    tempCacheBytes: Long,
    keepScreenAwake: Boolean,
    maxConcurrentDownloads: Int,
    onToggleKeepScreenAwake: (Boolean) -> Unit,
    onUpdateMaxConcurrent: (Int) -> Unit,
    onPurgeTemp: () -> Unit,
    onClearFinished: () -> Unit,
    onPreviewRecord: (DownloadRecord) -> Unit,
    onPauseResumeRecord: (DownloadRecord) -> Unit,
    onRetryRecord: (DownloadRecord) -> Unit,
    onCancelRecord: (DownloadRecord) -> Unit,
    onDeleteRecord: (DownloadRecord) -> Unit,
    modifier: Modifier = Modifier
) {
    val activeCount = downloads.count {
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
    val runningNowCount = downloads.count {
        it.status in listOf(
            DownloadStatus.RESOLVING,
            DownloadStatus.DOWNLOADING,
            DownloadStatus.SPLITTING,
            DownloadStatus.CONVERTING_MP4,
            DownloadStatus.CLEANING_TEMP
        )
    }
    val waitingCount = downloads.count { it.status == DownloadStatus.QUEUED }
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.queue_title),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                if (downloads.any { it.status in listOf(DownloadStatus.COMPLETED, DownloadStatus.FAILED, DownloadStatus.CANCELLED) }) {
                    TextButton(
                        onClick = onClearFinished,
                        modifier = Modifier.testTag("clear_finished_button")
                    ) {
                        Text("Clear Done", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        // Wake Up Screen Quick Toggle Card
        item {
            val containerColor by animateColorAsState(
                targetValue = if (keepScreenAwake) StreamViolet.copy(alpha = 0.16f) else ObsidianSurface,
                animationSpec = tween(220),
                label = "keep_awake_bg"
            )
            val borderColor by animateColorAsState(
                targetValue = if (keepScreenAwake) StreamViolet else ObsidianBorder,
                animationSpec = tween(220),
                label = "keep_awake_border"
            )
            val subtitleText = when {
                keepScreenAwake && activeCount > 0 ->
                    stringResource(R.string.queue_keep_awake_active_on, activeCount)
                keepScreenAwake ->
                    stringResource(R.string.queue_keep_awake_idle_on)
                else ->
                    stringResource(R.string.queue_keep_awake_off)
            }
            Surface(
                onClick = { onToggleKeepScreenAwake(!keepScreenAwake) },
                shape = RoundedCornerShape(18.dp),
                color = containerColor,
                border = androidx.compose.foundation.BorderStroke(1.dp, borderColor),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("queue_keep_screen_awake_card")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 10.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (keepScreenAwake) StreamViolet.copy(alpha = 0.28f)
                                    else ObsidianSurfaceVariant
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BedtimeOff,
                                contentDescription = stringResource(R.string.queue_keep_awake_title),
                                tint = if (keepScreenAwake) Color(0xFFE9D5FF) else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(R.string.queue_keep_awake_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (keepScreenAwake) Color.White else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (keepScreenAwake) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(StreamViolet.copy(alpha = 0.35f))
                                            .padding(horizontal = 6.dp, vertical = 2.dp)
                                    ) {
                                        Text(
                                            text = "ON",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFF3E8FF),
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = subtitleText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (keepScreenAwake) Color(0xFFDDD6FE) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Switch(
                        checked = keepScreenAwake,
                        onCheckedChange = onToggleKeepScreenAwake,
                        modifier = Modifier.testTag("queue_keep_screen_awake_switch"),
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color(0xFF1A0B2E),
                            checkedTrackColor = Color(0xFFC4B5FD)
                        )
                    )
                }
            }
        }

        // Concurrent Download Queue Limit Card (1..5)
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = ObsidianSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("queue_concurrency_card")
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.queue_limit_title),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.SemiBold
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(ElectricCyan.copy(alpha = 0.14f))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = "Active $runningNowCount/$maxConcurrentDownloads • Wait $waitingCount",
                                style = MaterialTheme.typography.labelSmall,
                                color = ElectricCyan,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        (1..5).forEach { count ->
                            val selected = maxConcurrentDownloads == count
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
                                    .testTag("queue_limit_chip_$count")
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = if (count == 1) "1" else "$count",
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

        // Live Temp Cache Card
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = ObsidianSurface,
                border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(ReclaimedEmerald.copy(alpha = 0.16f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(Icons.Rounded.AutoDelete, contentDescription = null, tint = ReclaimedEmerald)
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.temp_cache_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = Formatters.formatBytes(tempCacheBytes),
                                style = MaterialTheme.typography.titleLarge,
                                color = ReclaimedEmerald,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = onPurgeTemp,
                        shape = RoundedCornerShape(10.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, ReclaimedEmerald.copy(alpha = 0.5f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = ReclaimedEmerald),
                        modifier = Modifier.testTag("purge_temp_button")
                    ) {
                        Text("Purge", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        if (downloads.isEmpty()) {
            item {
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = ObsidianSurface,
                    border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.DownloadDone,
                            contentDescription = null,
                            tint = ElectricCyan.copy(alpha = 0.6f),
                            modifier = Modifier.size(44.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = stringResource(R.string.queue_empty_title),
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.queue_empty_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        items(downloads, key = { it.id }) { record ->
            DownloadRecordCard(
                record = record,
                onPreview = { onPreviewRecord(record) },
                onPauseResume = { onPauseResumeRecord(record) },
                onRetry = { onRetryRecord(record) },
                onCancel = { onCancelRecord(record) },
                onDelete = { onDeleteRecord(record) }
            )
        }
    }
}

@Composable
private fun DownloadRecordCard(
    record: DownloadRecord,
    onPreview: () -> Unit,
    onPauseResume: () -> Unit,
    onRetry: () -> Unit,
    onCancel: () -> Unit,
    onDelete: () -> Unit
) {
    val isActive = record.status in listOf(
        DownloadStatus.QUEUED,
        DownloadStatus.RESOLVING,
        DownloadStatus.DOWNLOADING,
        DownloadStatus.PAUSED,
        DownloadStatus.SPLITTING,
        DownloadStatus.CONVERTING_MP4,
        DownloadStatus.CLEANING_TEMP
    )
    val isPaused = record.status == DownloadStatus.PAUSED
    val statusColor = when (record.status) {
        DownloadStatus.COMPLETED -> ReclaimedEmerald
        DownloadStatus.FAILED -> CoralError
        DownloadStatus.CANCELLED -> AmberWarn
        DownloadStatus.PAUSED -> AmberWarn
        DownloadStatus.CONVERTING_MP4 -> Color(0xFFD8B4FE)
        DownloadStatus.CLEANING_TEMP -> ReclaimedEmerald
        else -> ElectricCyan
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = ObsidianSurface,
        border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    PlatformBadge(record.platform)
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(statusColor.copy(alpha = 0.16f))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = record.status.displayName.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = statusColor,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (isActive) {
                        IconButton(
                            onClick = onPauseResume,
                            modifier = Modifier
                                .size(36.dp)
                                .testTag("pause_resume_button_${record.id}")
                        ) {
                            val showPlayIcon = isPaused || record.status == DownloadStatus.QUEUED
                            Icon(
                                imageVector = if (showPlayIcon) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                                contentDescription = if (showPlayIcon) "Resume download" else "Pause download",
                                tint = if (showPlayIcon) ReclaimedEmerald else ElectricCyan
                            )
                        }
                        IconButton(onClick = onCancel, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Rounded.Cancel, contentDescription = "Cancel download", tint = AmberWarn)
                        }
                    } else {
                        IconButton(onClick = onDelete, modifier = Modifier.size(36.dp)) {
                            Icon(
                                Icons.Rounded.DeleteOutline,
                                contentDescription = "Remove from queue",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = record.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = "${record.channel} • ${record.cutSpecSummary}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(10.dp))

            if (isActive) {
                LinearProgressIndicator(
                    progress = { record.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(50)),
                    color = ElectricCyan,
                    trackColor = ObsidianSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                val pctInt = (record.progress.coerceIn(0f, 1f) * 100f).toInt()
                val downloadedText = Formatters.formatBytes(record.savedBytes)
                val estimateText = if (record.estimatedTotalBytes > 0L) {
                    " / ~${Formatters.formatBytes(record.estimatedTotalBytes)}"
                } else {
                    ""
                }
                val speedText = when {
                    isPaused -> "Paused"
                    record.status == DownloadStatus.QUEUED -> "Waiting slot"
                    record.speedBytesPerSec > 0L -> "${Formatters.formatBytes(record.speedBytesPerSec)}/s"
                    record.savedBytes > 0L && record.progress > 0f -> "Resuming…"
                    record.status == DownloadStatus.RESOLVING -> "Connecting…"
                    else -> "Measuring…"
                }
                val etaText = if (record.etaSeconds > 0L && !isPaused && record.speedBytesPerSec > 0L) {
                    "ETA ${Formatters.formatDuration(record.etaSeconds)}"
                } else {
                    ""
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (pctInt > 0) "$pctInt% • $downloadedText$estimateText" else "$downloadedText$estimateText",
                        style = MaterialTheme.typography.labelMedium,
                        color = ElectricCyan,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = if (etaText.isNotEmpty()) "$speedText • $etaText" else speedText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Parts ${record.partsCompleted}/${record.partsTotal} • Saved ${Formatters.formatBytes(record.savedBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (record.tempReclaimedBytes > 0L) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = null,
                            tint = ReclaimedEmerald,
                            modifier = Modifier.size(13.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = "${Formatters.formatBytes(record.tempReclaimedBytes)} freed",
                            style = MaterialTheme.typography.labelSmall,
                            color = ReclaimedEmerald
                        )
                    }
                }
            }

            if (!record.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(CoralError.copy(alpha = 0.12f))
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = CoralError,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = record.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFDA4AF)
                    )
                }
            }

            if (record.status == DownloadStatus.FAILED || record.status == DownloadStatus.CANCELLED) {
                val resumePct = (record.progress * 100f).toInt().coerceIn(0, 99)
                val canResume = record.savedBytes > 0L && record.progress > 0f
                Spacer(modifier = Modifier.height(10.dp))
                Button(
                    onClick = onRetry,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("reload_download_button_${record.id}"),
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = ElectricCyan,
                        contentColor = Color(0xFF041A21)
                    )
                ) {
                    Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (canResume) "Resume from $resumePct%" else "Reload Download",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            if (record.status == DownloadStatus.COMPLETED && !record.lastPartPath.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onPreview,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(40.dp),
                    shape = RoundedCornerShape(10.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, ElectricCyan.copy(alpha = 0.5f))
                ) {
                    Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Preview Saved Video", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
