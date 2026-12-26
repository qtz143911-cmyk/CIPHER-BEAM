package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.MainDestination
import com.example.ui.MainViewModel
import com.example.ui.components.IncomingTransferDialog
import com.example.ui.screens.EngineScreen
import com.example.ui.screens.HistoryScreen
import com.example.ui.screens.TransferScreen
import com.example.ui.theme.CipherBeamTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val app = application as CipherBeamApp
        setContent {
            val viewModel: MainViewModel = viewModel(factory = MainViewModel.factory(app))
            val preferences by viewModel.preferences.collectAsStateWithLifecycle()

            CipherBeamTheme(darkTheme = preferences.darkThemeEnabled) {
                CipherBeamRoot(viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun CipherBeamRoot(viewModel: MainViewModel) {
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
                                onShowMessage = viewModel::postMessage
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
