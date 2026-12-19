package com.lenskart.bnotes

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView
import com.lenskart.bnotes.ui.RecordingInput
import com.lenskart.bnotes.ui.GlassesTransport
import com.lenskart.bnotes.ui.usbGlassesAvailable
import com.lenskart.bnotes.audio.BluetoothAccess
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import com.lenskart.bnotes.model.HitlApprovalPacket
import com.lenskart.bnotes.ui.BNotesTab
import com.lenskart.bnotes.ui.BNotesTopBar
import com.lenskart.bnotes.ui.InspectorSheet
import com.lenskart.bnotes.ui.LibraryScreen
import com.lenskart.bnotes.ui.MainViewModel
import com.lenskart.bnotes.ui.NotesScreen
import com.lenskart.bnotes.ui.RecordScreen
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii
import com.lenskart.bnotes.ui.theme.BNotesTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(BNotesColors.Header.toArgb()),
            navigationBarStyle = SystemBarStyle.dark(BNotesColors.Header.toArgb())
        )

        setContent {
            BNotesTheme {
                BNotesApp()
            }
        }
    }
}

@Composable
private fun BNotesApp(vm: MainViewModel = viewModel()) {
    val context = LocalContext.current
    val state by vm.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val view = LocalView.current
    DisposableEffect(state.isRecording, state.isProcessing, view) {
        view.keepScreenOn = state.isRecording || state.isProcessing
        onDispose { view.keepScreenOn = false }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        vm.setMicPermissionGranted(granted)
        if (vm.uiState.value.input == RecordingInput.PHONE) {
            if (granted) vm.startRecording()
            else vm.showStatus("Microphone permission is off. Allow it in Settings → Apps → B-Notes → Permissions.")
        }
    }

    // Bluetooth LE link to B Lens: Nearby devices permission, then Bluetooth on, then connect.
    // Turning Bluetooth on from airplane mode is allowed and does not enable any network.
    val enableBluetoothLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (BluetoothAccess.isAdapterOn(context)) vm.startRecording()
        else vm.reportBluetoothProblem("Bluetooth is off. Turn it on to connect to B Lens. Airplane mode is fine.")
    }

    fun connectBluetoothWhenReady() {
        if (BluetoothAccess.isAdapterOn(context)) {
            if (BluetoothAccess.locationServicesNeeded(context)) {
                vm.reportBluetoothProblem("Turn on Location so this phone can scan for B Lens over Bluetooth (needed on Android 11 and older).")
                return
            }
            vm.startRecording()
            return
        }
        vm.showStatus("Bluetooth is off. Turning it on to reach B Lens. Airplane mode stays on.")
        try {
            enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        } catch (e: Exception) {
            vm.reportBluetoothProblem("Turn on Bluetooth in Quick Settings, then tap Connect glasses again.")
        }
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it } && BluetoothAccess.missingPermissions(context).isEmpty()) {
            connectBluetoothWhenReady()
        } else {
            vm.reportBluetoothProblem(
                "B-Notes needs the Nearby devices permission to reach B Lens over Bluetooth. " +
                    "Allow it in Settings › Apps › B-Notes › Permissions."
            )
        }
    }

    fun startBluetoothGlasses() {
        if (!BluetoothAccess.hasBluetoothLe(context)) {
            vm.reportBluetoothProblem("This phone has no Bluetooth LE. Use the phone mic instead.")
            return
        }
        val missing = BluetoothAccess.missingPermissions(context)
        if (missing.isEmpty()) {
            connectBluetoothWhenReady()
        } else {
            vm.showStatus("Allow Nearby devices so B-Notes can find B Lens over Bluetooth. No network is used.")
            bluetoothPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        vm.setMicPermissionGranted(granted)
        vm.refreshEnvironmentState()
    }

    LaunchedEffect(state.statusMessage) {
        val msg = state.statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(
            message = msg,
            duration = SnackbarDuration.Short
        )
        vm.dismissStatusMessage()
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .background(BNotesColors.Header)
            .statusBarsPadding()
            .navigationBarsPadding(),
        containerColor = BNotesColors.Canvas,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            BNotesTopBar(
                activeTab = state.activeTab,
                offlineStatus = state.offlineStatus,
                hasNotes = state.meetingNotes != null,
                busy = state.isRecording || state.isProcessing,
                onSelectTab = vm::selectTab,
                onOpenInspector = { vm.setInspectorOpen(true) }
            )
        },
        snackbarHost = {
            SnackbarHost(hostState = snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = BNotesColors.Raised,
                    contentColor = BNotesColors.TextPrimary,
                    shape = BNotesRadii.Control
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            when (state.activeTab) {
                BNotesTab.RECORD -> {
                    RecordScreen(
                        state = state,
                        onSelectSource = vm::selectSource,
                        onSelectLanguage = vm::selectLanguage,
                        onSelectTransport = vm::selectGlassesTransport,
                        onStartRecording = start@{
                            if (state.input == RecordingInput.GLASSES) {
                                if (state.glassesTransport == GlassesTransport.BLUETOOTH || !usbGlassesAvailable) {
                                    startBluetoothGlasses()
                                } else {
                                    vm.startRecording()
                                }
                                return@start
                            }
                            val granted = ContextCompat.checkSelfPermission(
                                context,
                                Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                            if (granted) {
                                vm.setMicPermissionGranted(true)
                                vm.startRecording()
                            } else {
                                vm.setMicPermissionGranted(false)
                                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }
                        },
                        onStopAndSummarize = vm::stopAndSummarize,
                        onRunSampleMeeting = vm::runSimulatedDemoMeeting,
                        onRenameSpeaker = vm::renameSpeaker
                    )
                }

                BNotesTab.LIBRARY -> LibraryScreen(state.meetings, vm::openMeeting, state.commitments,
                    vm::reviewRevision, vm::requestDelete, state.retentionDays, vm::setRetention) {
                    vm.selectTab(BNotesTab.RECORD)
                }

                BNotesTab.NOTES -> {
                    NotesScreen(
                        state = state,
                        onToggleActionDone = vm::toggleActionDone,
                        onCorrectAction = vm::correctAction,
                        onUndo = vm::undoEdit,
                        onReview = { vm.setInspectorOpen(true) },
                        onPlayUtterance = vm::playUtterance,
                        onPlayTimestamp = { ts -> vm.playAtTimestamp(ts) },
                        onRequestExport = vm::requestExportMarkdown,
                        onGoToRecord = { vm.selectTab(BNotesTab.RECORD) },
                        onRunSampleMeeting = vm::runSimulatedDemoMeeting
                    )
                }
            }
        }
    }

    if (state.inspectorOpen) {
        InspectorSheet(
            state = state,
            onDismiss = { vm.setInspectorOpen(false) },
            onFlagFailure = vm::flagFailure, onGateChanged = vm::setQualityHold
        )
    }

    state.pendingApproval?.let { packet ->
        ReviewActionDialog(
            packet = packet,
            markdownPreview = state.exportedMarkdownPreview.orEmpty(),
            onApprove = { vm.resolveApproval(packet, approve = true) },
            onReject = { vm.resolveApproval(packet, approve = false) }
        )
    }
}

@Composable
private fun ReviewActionDialog(
    packet: HitlApprovalPacket,
    markdownPreview: String,
    onApprove: () -> Unit,
    onReject: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (packet.actionType != "save_meeting_note") onReject() },
        containerColor = BNotesColors.Card,
        titleContentColor = BNotesColors.TextPrimary,
        textContentColor = BNotesColors.TextSecondary,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = packet.targetLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = BNotesColors.TextPrimary
                )
                Text(
                    text = "${packet.riskTier.name} risk · On this device",
                    style = MaterialTheme.typography.labelSmall,
                    color = BNotesColors.Amber
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = packet.reasonFlagged,
                    style = MaterialTheme.typography.bodySmall,
                    color = BNotesColors.TextSecondary
                )

                Text(
                    text = "Proposed change",
                    style = MaterialTheme.typography.labelMedium,
                    color = BNotesColors.TextPrimary
                )
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = BNotesRadii.Control,
                    color = BNotesColors.Header,
                    border = BorderStroke(1.dp, BNotesColors.Hairline)
                ) {
                    Text(
                        text = packet.dryRunDiff,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            color = BNotesColors.Green
                        ),
                        modifier = Modifier.padding(10.dp)
                    )
                }

                if (markdownPreview.isNotBlank()) {
                    Text(
                        text = if (packet.actionType == "export_markdown") "Obsidian Markdown preview" else "Review details",
                        style = MaterialTheme.typography.labelMedium,
                        color = BNotesColors.TextPrimary
                    )
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = BNotesRadii.Control,
                        color = BNotesColors.Header,
                        border = BorderStroke(1.dp, BNotesColors.Hairline)
                    ) {
                        Text(
                            text = markdownPreview,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                color = BNotesColors.TextSecondary
                            ),
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = onReject,
                    shape = BNotesRadii.Control,
                    border = BorderStroke(1.dp, BNotesColors.HairlineStrong),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = BNotesColors.Raised,
                        contentColor = BNotesColors.TextPrimary
                    )
                ) {
                    Text(if (packet.actionType == "save_meeting_note" && packet.targetLabel == "Save meeting")
                        "Discard recording" else "Reject", style = MaterialTheme.typography.labelMedium)
                }
                Spacer(modifier = Modifier.width(2.dp))
                Button(
                    onClick = onApprove,
                    shape = BNotesRadii.Control,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BNotesColors.CtaFill,
                        contentColor = BNotesColors.CtaText
                    )
                ) {
                    Text(if (packet.actionType == "delete_meeting") "Delete" else "Approve", style = MaterialTheme.typography.labelMedium)
                }
            }
        },
        dismissButton = {}
    )
}
