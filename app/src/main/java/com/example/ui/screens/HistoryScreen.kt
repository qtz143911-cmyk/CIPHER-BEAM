package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.model.SpeedUnit
import com.example.core.model.TransferDirection
import com.example.core.model.TransferStatus
import com.example.core.model.TransferTelemetryFormatter
import com.example.data.local.TransferHistoryEntity
import com.example.ui.HistoryFilter
import com.example.ui.theme.LocalCipherBeamColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(
    records: List<TransferHistoryEntity>,
    selectedFilter: HistoryFilter,
    speedUnit: SpeedUnit,
    onFilterChange: (HistoryFilter) -> Unit,
    onOpenFile: (String, String?) -> Unit,
    onDeleteRecord: (Long) -> Unit,
    onClearAll: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extended = LocalCipherBeamColors.current
    val filteredRecords = remember(records, selectedFilter) {
        when (selectedFilter) {
            HistoryFilter.ALL -> records
            HistoryFilter.SENT -> records.filter {
                it.direction == TransferDirection.SENT.name || it.direction == TransferDirection.LOOPBACK.name
            }
            HistoryFilter.RECEIVED -> records.filter { it.direction == TransferDirection.RECEIVED.name }
            HistoryFilter.FAILED -> records.filter {
                it.status == TransferStatus.FAILED.name || it.status == TransferStatus.CANCELLED.name
            }
        }
    }

    val totalBytesMoved = remember(records) {
        records.filter { it.status == TransferStatus.COMPLETED.name }.sumOf { it.totalBytes }
    }
    val verifiedCount = remember(records) {
        records.count { it.sha256Verified }
    }
    val averageSpeed = remember(records) {
        val completed = records.filter { it.status == TransferStatus.COMPLETED.name && it.averageBytesPerSecond > 0.0 }
        if (completed.isEmpty()) 0.0 else completed.map { it.averageBytesPerSecond }.average()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Header
        item(key = "history_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Transfer History",
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Stored locally on this device via Room",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (records.isNotEmpty()) {
                    TextButton(
                        onClick = onClearAll,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("clear_history_button")
                    ) {
                        Text(stringResource(R.string.action_clear_history))
                    }
                }
            }
        }

        // Summary KPI Row
        item(key = "history_stats") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SummaryStatCard(
                    label = "MOVED",
                    value = TransferTelemetryFormatter.formatBytes(totalBytesMoved),
                    modifier = Modifier.weight(1f)
                )
                SummaryStatCard(
                    label = "AVG SPEED",
                    value = TransferTelemetryFormatter.formatSpeedCompact(averageSpeed, speedUnit),
                    modifier = Modifier.weight(1f)
                )
                SummaryStatCard(
                    label = "VERIFIED",
                    value = "$verifiedCount",
                    highlight = verifiedCount > 0,
                    modifier = Modifier.weight(0.75f)
                )
            }
        }

        // Filter Chips
        item(key = "filter_chips") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HistoryFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = { onFilterChange(filter) },
                        label = { Text(filter.label) },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("history_filter_${filter.name.lowercase()}")
                    )
                }
            }
        }

        if (filteredRecords.isEmpty()) {
            item(key = "empty_history") {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, extended.cardBorder)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.History,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.7f),
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = "No transfers logged yet",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Run a Loopback Speed Test or send files on Wi-Fi to inspect verified throughput logs here.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                }
            }
        } else {
            items(filteredRecords, key = { it.id }) { item ->
                HistoryRecordCard(
                    record = item,
                    speedUnit = speedUnit,
                    onOpenFile = onOpenFile,
                    onDelete = { onDeleteRecord(item.id) }
                )
            }
        }

        item { Spacer(modifier = Modifier.height(12.dp)) }
    }
}

@Composable
private fun SummaryStatCard(
    label: String,
    value: String,
    highlight: Boolean = false,
    modifier: Modifier = Modifier
) {
    val extended = LocalCipherBeamColors.current
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, extended.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                color = if (highlight) extended.verified else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HistoryRecordCard(
    record: TransferHistoryEntity,
    speedUnit: SpeedUnit,
    onOpenFile: (String, String?) -> Unit,
    onDelete: () -> Unit
) {
    val extended = LocalCipherBeamColors.current
    val isSuccess = record.status == TransferStatus.COMPLETED.name
    val isReceived = record.direction == TransferDirection.RECEIVED.name
    val isLoopback = record.direction == TransferDirection.LOOPBACK.name
    val accent = when {
        !isSuccess -> MaterialTheme.colorScheme.error
        record.sha256Verified -> extended.verified
        else -> MaterialTheme.colorScheme.primary
    }
    val dateFormat = remember { SimpleDateFormat("MMM d, HH:mm", Locale.US) }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("history_item_${record.id}"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, extended.cardBorder)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(accent.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when {
                            !isSuccess -> Icons.Rounded.ErrorOutline
                            isLoopback -> Icons.Rounded.Speed
                            isReceived -> Icons.Rounded.ArrowDownward
                            else -> Icons.Rounded.ArrowUpward
                        },
                        contentDescription = record.direction,
                        tint = accent,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = record.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${record.peerName} · ${dateFormat.format(Date(record.timestampMillis))}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                if (!record.savedFilePath.isNullOrBlank()) {
                    IconButton(onClick = { onOpenFile(record.savedFilePath, record.mimeType) }) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                            contentDescription = stringResource(R.string.cd_open_file),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = stringResource(R.string.cd_delete_record),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${TransferTelemetryFormatter.formatBytes(record.totalBytes)} · ${TransferTelemetryFormatter.formatSpeedCompact(record.averageBytesPerSecond, speedUnit)} · ${TransferTelemetryFormatter.formatDuration(record.elapsedMillis)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (record.sha256Verified) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.VerifiedUser,
                            contentDescription = stringResource(R.string.cd_security_verified),
                            tint = extended.verified,
                            modifier = Modifier.size(13.dp)
                        )
                        Text(
                            text = record.sha256Prefix.take(8).ifBlank { "OK" },
                            style = MaterialTheme.typography.labelSmall,
                            color = extended.verified
                        )
                    }
                }
            }
        }
    }
}
