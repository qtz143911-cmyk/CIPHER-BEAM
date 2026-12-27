package com.example

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.core.model.TransferTelemetryFormatter
import com.example.core.network.WifiDirectManager
import com.example.core.service.TransferForegroundService
import com.example.ui.MainDestination
import com.example.ui.MainViewModel
import com.example.ui.components.IncomingTransferDialog
import com.example.ui.components.QrPairingCodec
import com.example.ui.components.WifiDirectCard
import com.example.ui.screens.EngineScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.TransferScreen
import com.example.ui.theme.CipherBeamTheme

class MainActivity : ComponentActivity() {
    private val pendingDeepLinkState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingDeepLinkState.value = intent?.dataString

        val app = application as CipherBeamApp
        setContent {
            val viewModel: MainViewModel = viewModel(factory = MainViewModel.factory(app))
            val preferences by viewModel.preferences.collectAsStateWithLifecycle()
            val pendingDeepLink by pendingDeepLinkState

            CipherBeamTheme(darkTheme = preferences.darkThemeEnabled) {
                CipherBeamRoot(
                    viewModel = viewModel,
                    pendingDeepLink = pendingDeepLink,
                    onDeepLinkConsumed = { pendingDeepLinkState.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        pendingDeepLinkState.value = intent.dataString
    }
}

@Composable
private fun CipherBeamRoot(
    viewModel: MainViewModel,
    pendingDeepLink: String?,
    onDeepLinkConsumed: () -> Unit
) {
    val context = LocalContext.current
    val selectedDestination by viewModel.selectedDestination.collectAsStateWithLifecycle()
    val preferences by viewModel.preferences.collectAsStateWithLifecycle()
    val activeTransfer by viewModel.activeTransfer.collectAsStateWithLifecycle()
    val discoveredPeers by viewModel.discoveredPeers.collectAsStateWithLifecycle()
    val incomingRequest by viewModel.incomingRequest.collectAsStateWithLifecycle()
    val isListening by viewModel.isListening.collectAsStateWithLifecycle()
    val localIpAddress by viewModel.localIpAddress.collectAsStateWithLifecycle()
    val activePort by viewModel.activePort.collectAsStateWithLifecycle()
    val queuedFiles by viewModel.queuedFiles.collectAsStateWithLifecycle()
    val history by viewModel.history.collectAsStateWithLifecycle()
    val historyFilter by viewModel.historyFilter.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    val nativeBridgeStatus by viewModel.nativeBridgeStatus.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    val wifiDirectManager = remember {
        WifiDirectManager(context.applicationContext) { groupOwnerIp, isGo ->
            viewModel.refreshDiscovery()
            if (isGo) {
                viewModel.postMessage("Wi-Fi Direct host ready at $groupOwnerIp")
            } else {
                viewModel.postMessage("Wi-Fi Direct linked to host $groupOwnerIp")
            }
        }
    }

    val p2pStatusText by wifiDirectManager.statusText.collectAsStateWithLifecycle()
    val p2pIsGroupFormed by wifiDirectManager.isGroupFormed.collectAsStateWithLifecycle()
    val p2pConnectedHostIp by wifiDirectManager.connectedPeerIp.collectAsStateWithLifecycle()
    val p2pIsGroupOwner by wifiDirectManager.isGroupOwner.collectAsStateWithLifecycle()
    val p2pPeers by wifiDirectManager.p2pPeers.collectAsStateWithLifecycle()

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            wifiDirectManager.discoverPeers()
        } else {
            viewModel.postMessage("Grant Nearby Wi-Fi Devices permission for router-less Wi-Fi Direct.")
        }
    }

    val requiredP2pPermission = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
    }

    DisposableEffect(Unit) {
        wifiDirectManager.start()
        onDispose {
            wifiDirectManager.shutdown()
        }
    }

    // Handle cipherbeam://pair?... camera QR deep links
    LaunchedEffect(pendingDeepLink) {
        val raw = pendingDeepLink ?: return@LaunchedEffect
        val peer = QrPairingCodec.decode(raw)
        if (peer != null) {
            viewModel.selectDestination(MainDestination.TRANSFER)
            viewModel.connectManualIpAndSend(peer.host, peer.port.toString())
            viewModel.postMessage("Paired via QR: ${peer.name} (${peer.endpoint})")
        }
        onDeepLinkConsumed()
    }

    LaunchedEffect(
        activeTransfer.isActive,
        activeTransfer.currentFileName,
        (activeTransfer.overallProgress * 100).toInt()
    ) {
        if (activeTransfer.isActive) {
            val pct = (activeTransfer.overallProgress * 100).toInt().coerceIn(0, 100)
            val speedText = TransferTelemetryFormatter.formatSpeedCompact(
                activeTransfer.bytesPerSecond,
                preferences.speedUnit
            )
            val title = if (activeTransfer.currentFileName.isNotBlank()) {
                "${activeTransfer.currentFileName} ($pct%)"
            } else {
                "CipherBeam Transfer Active"
            }
            val content = "$speedText · ${activeTransfer.peerName}"
            TransferForegroundService.startOrUpdate(context, title, content, pct)
        } else {
            TransferForegroundService.stop(context)
        }
    }

    LaunchedEffect(snackbarMessage) {
        val message = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearMessage()
    }

    // Back button returns to Transfer home tab from secondary tabs
    BackHandler(enabled = selectedDestination != MainDestination.TRANSFER) {
        viewModel.selectDestination(MainDestination.TRANSFER)
    }

    incomingRequest?.let { request ->
        IncomingTransferDialog(
            request = request,
            onAccept = viewModel::acceptIncomingTransfer,
            onDecline = viewModel::declineIncomingTransfer
        )
    }

    val navItems = listOf(
        Triple(
            MainDestination.TRANSFER,
            stringResource(R.string.nav_transfer),
            Pair(Icons.Rounded.SwapHoriz, Icons.Outlined.SwapHoriz)
        ),
        Triple(
            MainDestination.HISTORY,
            stringResource(R.string.nav_history),
            Pair(Icons.Rounded.History, Icons.Outlined.History)
        ),
        Triple(
            MainDestination.ENGINE,
            stringResource(R.string.nav_engine),
            Pair(Icons.Rounded.Settings, Icons.Outlined.Settings)
        )
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = MaterialTheme.colorScheme.background,
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface,
                        tonalElevation = 2.dp
                    ) {
                        navItems.forEach { (destination, label, icons) ->
                            val selected = selectedDestination == destination
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectDestination(destination) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) icons.first else icons.second,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_${destination.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        Spacer(modifier = Modifier.weight(0.2f))
                        navItems.forEach { (destination, label, icons) ->
                            val selected = selectedDestination == destination
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectDestination(destination) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) icons.first else icons.second,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("rail_${destination.name.lowercase()}")
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Crossfade(
                        targetState = selectedDestination,
                        label = "destination_crossfade",
                        modifier = Modifier.widthIn(max = 680.dp)
                    ) { destination ->
                        when (destination) {
                            MainDestination.TRANSFER -> TransferScreen(
                                preferences = preferences,
                                activeTransfer = activeTransfer,
                                discoveredPeers = discoveredPeers,
                                queuedFiles = queuedFiles,
                                isListening = isListening,
                                localIpAddress = localIpAddress,
                                activePort = activePort,
                                onFilesPicked = viewModel::enqueueSelectedUris,
                                onRemoveQueuedFile = viewModel::removeQueuedFile,
                                onClearQueuedFiles = viewModel::clearQueuedFiles,
                                onSendToPeer = viewModel::sendQueuedToPeer,
                                onManualConnect = viewModel::connectManualIpAndSend,
                                onRunLoopbackTest = { viewModel.runLoopbackSelfTest(16) },
                                onToggleReceiver = viewModel::toggleReceiver,
                                onRescan = viewModel::refreshDiscovery,
                                onCycleSpeedUnit = viewModel::cycleSpeedUnit,
                                onCancelTransfer = viewModel::cancelTransfer,
                                onDismissTransfer = viewModel::dismissTransferBanner,
                                onOpenFile = viewModel::openFile,
                                onShowMessage = viewModel::postMessage,
                                wifiDirectSlot = {
                                    WifiDirectCard(
                                        statusText = p2pStatusText,
                                        isGroupFormed = p2pIsGroupFormed,
                                        connectedHostIp = p2pConnectedHostIp,
                                        isGroupOwner = p2pIsGroupOwner,
                                        p2pPeers = p2pPeers,
                                        hasQueuedFiles = queuedFiles.isNotEmpty(),
                                        onHostGroup = {
                                            if (wifiDirectManager.hasRequiredPermission()) {
                                                wifiDirectManager.createGroup()
                                            } else {
                                                permissionLauncher.launch(requiredP2pPermission)
                                            }
                                        },
                                        onScanP2p = {
                                            if (wifiDirectManager.hasRequiredPermission()) {
                                                wifiDirectManager.discoverPeers()
                                            } else {
                                                permissionLauncher.launch(requiredP2pPermission)
                                            }
                                        },
                                        onConnectDevice = { device ->
                                            wifiDirectManager.connectToDevice(
                                                device.deviceAddress,
                                                device.deviceName.ifBlank { device.deviceAddress }
                                            )
                                        },
                                        onSendToConnectedHost = {
                                            p2pConnectedHostIp?.let { ip ->
                                                viewModel.connectManualIpAndSend(ip, activePort.toString())
                                            }
                                        },
                                        onDisconnectGroup = {
                                            wifiDirectManager.disconnectGroup()
                                        }
                                    )
                                }
                            )

                            MainDestination.HISTORY -> HistoryScreen(
                                records = history,
                                selectedFilter = historyFilter,
                                speedUnit = preferences.speedUnit,
                                onFilterChange = viewModel::setHistoryFilter,
                                onOpenFile = viewModel::openFile,
                                onDeleteRecord = viewModel::deleteHistoryItem,
                                onClearAll = viewModel::clearHistory
                            )

                            MainDestination.ENGINE -> EngineScreen(
                                preferences = preferences,
                                nativeStatus = nativeBridgeStatus,
                                onSaveDeviceName = viewModel::updateDeviceName,
                                onSavePort = viewModel::updateListenPort,
                                onSelectSpeedUnit = viewModel::setSpeedUnit,
                                onSelectChunkSizeKb = viewModel::setChunkSizeKb,
                                onSelectSocketBufferKb = viewModel::setSocketBufferKb,
                                onToggleAutoAccept = viewModel::setAutoAccept,
                                onToggleDarkTheme = viewModel::setDarkTheme
                            )
                        }
                    }
                }
            }
        }
    }
}
