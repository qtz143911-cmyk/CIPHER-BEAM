package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.PermMedia
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.core.model.ActiveTransferState
import com.example.core.model.EnginePreferences
import com.example.core.model.OutgoingFile
import com.example.core.model.PeerDevice
import com.example.core.model.TransferStatus
import com.example.core.model.TransferTelemetryFormatter
import com.example.ui.components.ActiveTransferCard
import com.example.ui.components.ManualConnectDialog
import com.example.ui.components.QrPairingDialog
import com.example.ui.components.SecurityPill
import com.example.ui.theme.LocalCipherBeamColors
import com.example.ui.theme.TabularMonoStyle

@Composable
fun TransferScreen(
    preferences: EnginePreferences,
    activeTransfer: ActiveTransferState,
    discoveredPeers: List<PeerDevice>,
    queuedFiles: List<OutgoingFile>,
    isListening: Boolean,
    localIpAddress: String,
    activePort: Int,
    onFilesPicked: (List<android.net.Uri>) -> Unit,
    onRemoveQueuedFile: (String) -> Unit,
    onClearQueuedFiles: () -> Unit,
    onSendToPeer: (PeerDevice) -> Unit,
    onManualConnect: (String, String) -> Unit,
    onRunLoopbackTest: () -> Unit,
    onToggleReceiver: () -> Unit,
    onRescan: () -> Unit,
    onCycleSpeedUnit: () -> Unit,
    onCancelTransfer: () -> Unit,
    onDismissTransfer: () -> Unit,
    onOpenFile: (String, String?) -> Unit,
    onShowMessage: (String) -> Unit,
    wifiDirectSlot: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val clipboardManager = LocalClipboardManager.current
    var showManualDialog by remember { mutableStateOf(false) }
    var showQrDialog by remember { mutableStateOf(false) }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onFilesPicked(uris)
        }
    }

    val mediaPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 25)
    ) { uris ->
        if (uris.isNotEmpty()) {
            onFilesPicked(uris)
        }
    }

    if (showManualDialog) {
        ManualConnectDialog(
            defaultPort = activePort,
            onDismiss = { showManualDialog = false },
            onConnect = onManualConnect
        )
    }

    if (showQrDialog) {
        QrPairingDialog(
            deviceName = preferences.deviceName,
            localIp = localIpAddress,
            port = activePort,
            onDismiss = { showQrDialog = false },
            onPairPeer = { peer -> onManualConnect(peer.host, peer.port.toString()) }
        )
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Hero Device & LAN Status Banner
        item(key = "hero_banner") {
            DeviceHeroCard(
                deviceName = preferences.deviceName,
                localEndpoint = "$localIpAddress:$activePort",
                isListening = isListening,
                onToggleReceiver = onToggleReceiver,
                onCopyEndpoint = {
                    val endpoint = "$localIpAddress:$activePort"
                    clipboardManager.setText(AnnotatedString(endpoint))
                    onShowMessage("Copied $endpoint")
                }
            )
        }

        // Quick Actions Strip
        item(key = "quick_actions") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = { documentPickerLauncher.launch(arrayOf("*/*")) },
                    modifier = Modifier
                        .weight(1.25f)
                        .height(52.dp)
                        .testTag("pick_files_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_send_files),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                FilledTonalButton(
                    onClick = {
                        mediaPickerLauncher.launch(
                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
                        )
                    },
                    modifier = Modifier
                        .weight(1f)
                        .height(52.dp)
                        .testTag("pick_media_button"),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Icon(Icons.Rounded.PermMedia, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.action_send_media),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Live Loopback Self-Test Pill Button (Real 127.0.0.1 encrypted socket benchmark)
        item(key = "loopback_row") {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(enabled = !activeTransfer.isActive, onClick = onRunLoopbackTest)
                    .testTag("loopback_test_button"),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, LocalCipherBeamColors.current.cardBorder)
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
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Speed,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column {
                            Text(
                                text = "Run Loopback Speed Test (16 MB)",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Real ECDH P-256 + AES-256-GCM socket over 127.0.0.1",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Text(
                        text = if (activeTransfer.isActive) "Busy" else "Test",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (activeTransfer.isActive) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 8.dp)
                    )
                }
            }
        }

        // Active / Terminal Transfer Monitor Card
        item(key = "active_transfer_monitor") {
            AnimatedVisibility(
                visible = activeTransfer.status != TransferStatus.IDLE,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                ActiveTransferCard(
                    state = activeTransfer,
                    speedUnit = preferences.speedUnit,
                    onCycleSpeedUnit = onCycleSpeedUnit,
                    onCancel = onCancelTransfer,
                    onDismiss = onDismissTransfer,
                    onOpenFile = onOpenFile
                )
            }
        }

        // Staged Outgoing Queue
        item(key = "queued_files") {
            AnimatedVisibility(
                visible = queuedFiles.isNotEmpty(),
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                QueuedFilesCard(
                    files = queuedFiles,
                    onRemoveFile = onRemoveQueuedFile,
                    onClearAll = onClearQueuedFiles,
                    onConnectManual = { showManualDialog = true }
                )
            }
        }

        if (wifiDirectSlot != null) {
            item(key = "wifi_direct_card") {
                wifiDirectSlot()
            }
        }

        // Nearby Wi-Fi Devices Header
        item(key = "peers_header") {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Wifi,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Nearby Wi-Fi Devices",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { showQrDialog = true },
                        modifier = Modifier.testTag("qr_pair_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.QrCode2,
                            contentDescription = "QR Pairing",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    TextButton(
                        onClick = { showManualDialog = true },
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("connect_ip_button")
                    ) {
                        Icon(Icons.Rounded.Lan, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.action_connect_ip))
                    }
                    IconButton(
                        onClick = onRescan,
                        modifier = Modifier.testTag("rescan_peers_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = stringResource(R.string.action_rescan),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        // Nearby Peers List or Radar Empty State
        if (discoveredPeers.isEmpty()) {
            item(key = "empty_peers") {
                EmptyRadarCard(
                    hasQueuedFiles = queuedFiles.isNotEmpty(),
                    onManualConnect = { showManualDialog = true }
                )
            }
        } else {
            items(discoveredPeers, key = { it.id }) { peer ->
                PeerDeviceCard(
                    peer = peer,
                    hasQueuedFiles = queuedFiles.isNotEmpty(),
                    onSendClick = { onSendToPeer(peer) }
                )
            }
        }

        item(key = "bottom_spacer") {
            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun DeviceHeroCard(
    deviceName: String,
    localEndpoint: String,
    isListening: Boolean,
    onToggleReceiver: () -> Unit,
    onCopyEndpoint: () -> Unit
) {
    val extended = LocalCipherBeamColors.current
    val previewPainter = if (LocalInspectionMode.current) {
        painterResource(R.drawable.img_transfer_hero)
    } else {
        null
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = Color(0xFF0A1421),
        border = BorderStroke(
            width = 1.dp,
            color = if (isListening) MaterialTheme.colorScheme.primary.copy(alpha = 0.42f) else extended.cardBorder
        )
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            AsyncImage(
                model = R.drawable.img_transfer_hero,
                contentDescription = stringResource(R.string.cd_hero_banner),
                placeholder = previewPainter,
                error = previewPainter,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .matchParentSize()
            )
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                extended.heroScrimStart,
                                extended.heroScrimEnd
                            )
                        )
                    )
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SecurityPill(
                        text = if (isListening) "E2EE · AES-256-GCM" else "Receiver Paused",
                        verified = isListening
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = isListening,
                            onCheckedChange = { onToggleReceiver() },
                            modifier = Modifier.testTag("receiver_toggle_switch")
                        )
                    }
                }

                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = deviceName,
                        style = MaterialTheme.typography.headlineMedium,
                        color = Color(0xFFF1F5F9),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = localEndpoint,
                            style = TabularMonoStyle.copy(
                                fontWeight = FontWeight.Medium
                            ),
                            color = Color(0xFF93E7F7)
                        )
                        IconButton(
                            onClick = onCopyEndpoint,
                            modifier = Modifier.testTag("copy_ip_button")
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = stringResource(R.string.cd_copy_ip),
                                tint = Color(0xFF93E7F7),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun QueuedFilesCard(
    files: List<OutgoingFile>,
    onRemoveFile: (String) -> Unit,
    onClearAll: () -> Unit,
    onConnectManual: () -> Unit
) {
    val totalSize = files.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("queued_files_card"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${files.size} file(s) staged · ${TransferTelemetryFormatter.formatBytes(totalSize)}",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                TextButton(
                    onClick = onClearAll,
                    modifier = Modifier.height(48.dp)
                ) {
                    Text("Clear")
                }
            }
            files.take(4).forEach { file ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = file.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = TransferTelemetryFormatter.formatBytes(file.sizeBytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = { onRemoveFile(file.id) }) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "Remove ${file.name}",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
            if (files.size > 4) {
                Text(
                    text = "+${files.size - 4} more file(s) ready",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(
                onClick = onConnectManual,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
            ) {
                Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Send to Manual IP")
            }
        }
    }
}

@Composable
private fun PeerDeviceCard(
    peer: PeerDevice,
    hasQueuedFiles: Boolean,
    onSendClick: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onSendClick)
            .testTag("peer_card_${peer.host}"),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LocalCipherBeamColors.current.cardBorder)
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
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Smartphone,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(22.dp)
                    )
                }
                Column {
                    Text(
                        text = peer.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "${peer.endpoint} · ${peer.protocolVersion}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Button(
                onClick = onSendClick,
                modifier = Modifier.height(48.dp),
                colors = if (hasQueuedFiles) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
            ) {
                Icon(
                    imageVector = if (hasQueuedFiles) Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Add,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(if (hasQueuedFiles) "Send" else "Pick")
            }
        }
    }
}

@Composable
private fun EmptyRadarCard(
    hasQueuedFiles: Boolean,
    onManualConnect: () -> Unit
) {
    val previewPainter = if (LocalInspectionMode.current) {
        painterResource(R.drawable.img_empty_radar)
    } else {
        null
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, LocalCipherBeamColors.current.cardBorder)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AsyncImage(
                model = R.drawable.img_empty_radar,
                contentDescription = stringResource(R.string.cd_empty_radar),
                placeholder = previewPainter,
                error = previewPainter,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxWidth(0.72f)
                    .aspectRatio(4f / 3f)
                    .clip(MaterialTheme.shapes.medium)
            )
            Text(
                text = if (hasQueuedFiles) "Files ready — waiting for a peer" else "Listening on local Wi-Fi",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Open CipherBeam on a second Android device on the same Wi-Fi, or tap Connect IP if your router isolates multicast.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center
            )
            OutlinedButton(
                onClick = onManualConnect,
                modifier = Modifier
                    .height(48.dp)
                    .testTag("empty_state_connect_ip_button")
            ) {
                Icon(Icons.Rounded.Devices, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Enter Peer IP Manually")
            }
        }
    }
}
