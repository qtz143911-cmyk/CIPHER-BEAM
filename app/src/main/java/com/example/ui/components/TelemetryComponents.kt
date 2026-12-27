package com.example.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.core.model.ActiveTransferState
import com.example.core.model.SpeedUnit
import com.example.core.model.TransferDirection
import com.example.core.model.TransferStatus
import com.example.core.model.TransferTelemetryFormatter
import com.example.ui.theme.LocalCipherBeamColors
import com.example.ui.theme.TabularMonoStyle

@Composable
fun SecurityPill(
    text: String,
    verified: Boolean = true,
    modifier: Modifier = Modifier
) {
    val extended = LocalCipherBeamColors.current
    val bgColor = if (verified) extended.verifiedContainer else MaterialTheme.colorScheme.primaryContainer
    val fgColor = if (verified) extended.verified else MaterialTheme.colorScheme.primary

    Surface(
        modifier = modifier,
        color = bgColor,
        shape = RoundedCornerShape(999.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(
                imageVector = if (verified) Icons.Rounded.VerifiedUser else Icons.Rounded.Lock,
                contentDescription = stringResource(R.string.cd_security_verified),
                tint = fgColor,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                color = fgColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun ThroughputSparkline(
    samples: List<Float>,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (samples.size < 2) {
            val midY = size.height * 0.72f
            drawLine(
                color = accentColor.copy(alpha = 0.28f),
                start = Offset(0f, midY),
                end = Offset(size.width, midY),
                strokeWidth = 2.dp.toPx(),
                cap = StrokeCap.Round
            )
            return@Canvas
        }

        val maxVal = (samples.maxOrNull() ?: 1f).coerceAtLeast(1f)
        val stepX = size.width / (samples.size - 1).coerceAtLeast(1)
        val topPad = 4.dp.toPx()
        val bottomPad = 4.dp.toPx()
        val usableHeight = (size.height - topPad - bottomPad).coerceAtLeast(1f)

        val linePath = Path()
        val fillPath = Path()

        samples.forEachIndexed { index, raw ->
            val x = index * stepX
            val normalized = (raw / maxVal).coerceIn(0f, 1f)
            val y = size.height - bottomPad - (normalized * usableHeight)
            if (index == 0) {
                linePath.moveTo(x, y)
                fillPath.moveTo(x, size.height)
                fillPath.lineTo(x, y)
            } else {
                linePath.lineTo(x, y)
                fillPath.lineTo(x, y)
            }
        }
        fillPath.lineTo((samples.size - 1) * stepX, size.height)
        fillPath.close()

        drawPath(
            path = fillPath,
            brush = Brush.verticalGradient(
                colors = listOf(
                    accentColor.copy(alpha = 0.34f),
                    accentColor.copy(alpha = 0.02f)
                )
            )
        )
        drawPath(
            path = linePath,
            color = accentColor,
            style = Stroke(
                width = 2.2.dp.toPx(),
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )

        val lastX = (samples.size - 1) * stepX
        val lastNorm = (samples.last() / maxVal).coerceIn(0f, 1f)
        val lastY = size.height - bottomPad - (lastNorm * usableHeight)
        drawCircle(
            color = accentColor,
            radius = 3.5.dp.toPx(),
            center = Offset(lastX, lastY)
        )
    }
}

@Composable
fun ActiveTransferCard(
    state: ActiveTransferState,
    speedUnit: SpeedUnit,
    onCycleSpeedUnit: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit,
    onOpenFile: (String, String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val extended = LocalCipherBeamColors.current
    val animatedProgress by animateFloatAsState(
        targetValue = state.overallProgress,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "transfer_progress"
    )
    val accentColor by animateColorAsState(
        targetValue = when (state.status) {
            TransferStatus.COMPLETED -> extended.verified
            TransferStatus.FAILED -> MaterialTheme.colorScheme.error
            TransferStatus.CANCELLED -> extended.warning
            else -> MaterialTheme.colorScheme.primary
        },
        label = "transfer_accent"
    )

    val (speedValue, speedLabel) = TransferTelemetryFormatter.formatSpeed(state.bytesPerSecond, speedUnit)
    val peakFormatted = TransferTelemetryFormatter.formatSpeedCompact(state.peakBytesPerSecond, speedUnit)
    val pctText = "${(animatedProgress * 100f).toInt().coerceIn(0, 100)}%"

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("active_transfer_card"),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(
            width = 1.dp,
            color = accentColor.copy(alpha = 0.45f)
        ),
        tonalElevation = 4.dp
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header row: status icon, direction/peer, percentage badge
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(accentColor.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = when (state.status) {
                                TransferStatus.COMPLETED -> Icons.Rounded.CheckCircle
                                TransferStatus.FAILED -> Icons.Rounded.ErrorOutline
                                else -> Icons.Rounded.SwapHoriz
                            },
                            contentDescription = state.status.name,
                            tint = accentColor,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Column {
                        Text(
                            text = when (state.direction) {
                                TransferDirection.LOOPBACK -> "Loopback E2EE Test"
                                TransferDirection.SENT -> "Sending to ${state.peerName.ifBlank { state.peerEndpoint }}"
                                TransferDirection.RECEIVED -> "Receiving from ${state.peerName.ifBlank { state.peerEndpoint }}"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = state.currentFileName.ifBlank { state.statusMessage },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = pctText,
                    style = TabularMonoStyle.copy(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    color = accentColor
                )
            }

            // Live Speed Hero Readout + Tappable Unit Switcher + Sparkline
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = if (state.status == TransferStatus.COMPLETED) "AVG SPEED" else "AVERAGE SPEED",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = speedValue,
                            style = TabularMonoStyle.copy(
                                fontSize = 30.sp,
                                fontWeight = FontWeight.Bold,
                                lineHeight = 32.sp
                            ),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Surface(
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(onClick = onCycleSpeedUnit)
                                .testTag("speed_unit_toggle"),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text(
                                text = speedLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }

                ThroughputSparkline(
                    samples = state.speedSamples,
                    accentColor = accentColor,
                    modifier = Modifier
                        .width(120.dp)
                        .height(44.dp)
                )
            }

            // Progress Bar
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.status == TransferStatus.CONNECTING || state.status == TransferStatus.HANDSHAKING || state.status == TransferStatus.AWAITING_APPROVAL) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .testTag("transfer_progress_bar"),
                        color = accentColor,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant
                    )
                } else {
                    LinearProgressIndicator(
                        progress = { animatedProgress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(10.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .testTag("transfer_progress_bar"),
                        color = accentColor,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        drawStopIndicator = {}
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${TransferTelemetryFormatter.formatBytes(state.totalBytesTransferred)} / ${TransferTelemetryFormatter.formatBytes(state.grandTotalBytes)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (state.totalFiles > 1) {
                        Text(
                            text = "File ${state.currentFileIndex} of ${state.totalFiles}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Telemetry Strip: ETA, Peak Speed, SAS Verification Code
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TelemetryMetricTile(
                    icon = Icons.Rounded.Schedule,
                    label = if (state.status == TransferStatus.COMPLETED) "DURATION" else "REMAINING",
                    value = if (state.status == TransferStatus.COMPLETED) {
                        TransferTelemetryFormatter.formatDuration(state.elapsedMillis)
                    } else {
                        TransferTelemetryFormatter.formatEta(state.etaSeconds)
                    },
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    icon = Icons.Rounded.Speed,
                    label = "PEAK",
                    value = peakFormatted,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    icon = Icons.Rounded.Lock,
                    label = "E2EE SAS",
                    value = state.verificationCode.ifBlank { "······" },
                    highlight = state.verificationCode.isNotBlank(),
                    modifier = Modifier.weight(1f)
                )
            }

            // Status / Verification Line
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = if (state.sha256Verified && state.lastSha256Prefix.isNotBlank()) {
                        "SHA-256 ✓ ${state.lastSha256Prefix}"
                    } else {
                        state.statusMessage
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.sha256Verified) extended.verified else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }

            // Action Buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (state.isActive) {
                    OutlinedButton(
                        onClick = onCancel,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("cancel_transfer_button"),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                    ) {
                        Icon(Icons.Rounded.Close, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.action_cancel))
                    }
                } else {
                    if (!state.savedFilePath.isNullOrBlank() && state.status == TransferStatus.COMPLETED) {
                        Button(
                            onClick = { onOpenFile(state.savedFilePath, state.savedFileMimeType) },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("open_received_file_button")
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Open File")
                        }
                    }
                    OutlinedButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("dismiss_transfer_button")
                    ) {
                        Text(stringResource(R.string.action_dismiss))
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryMetricTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    highlight: Boolean = false,
    modifier: Modifier = Modifier
) {
    val extended = LocalCipherBeamColors.current
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (highlight) extended.verified else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(12.dp)
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            Text(
                text = value,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                color = if (highlight) extended.verified else MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
