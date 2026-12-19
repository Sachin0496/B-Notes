package com.lenskart.bnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDropDown
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Usb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material.icons.rounded.Hearing
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lenskart.bnotes.model.OfflineVerification
import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.model.formatTimestamp
import com.lenskart.bnotes.speech.SpeechLanguage
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii
import com.lenskart.bnotes.ui.theme.speakerColor
import com.lenskart.bnotes.ui.theme.tabularStyle

/**
 * Calm persistent top bar shared across Record and Notes views:
 * wordmark, Offline verified badge, Inspector trigger, and Record | Notes tabs.
 */
@Composable
fun BNotesTopBar(
    activeTab: BNotesTab,
    offlineStatus: OfflineVerification,
    hasNotes: Boolean,
    busy: Boolean,
    onSelectTab: (BNotesTab) -> Unit,
    onOpenInspector: () -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(BNotesColors.Header)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "B-Notes",
                style = MaterialTheme.typography.headlineSmall.copy(
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = (-0.4).sp
                ),
                color = BNotesColors.TextPrimary
            )

            Spacer(modifier = Modifier.width(12.dp))

            val badgeBg = if (offlineStatus.isStrictlyOffline) {
                BNotesColors.GreenTint
            } else {
                BNotesColors.AmberTint
            }
            val badgeFg = if (offlineStatus.isStrictlyOffline) {
                BNotesColors.Green
            } else {
                BNotesColors.Amber
            }
            val badgeText = when {
                offlineStatus.isStrictlyOffline -> "Offline verified"
                !offlineStatus.hasInternetPermission -> "On device"
                else -> "Check connection"
            }

            Row(
                modifier = Modifier
                    .clip(BNotesRadii.Pill)
                    .background(badgeBg)
                    .border(1.dp, badgeFg.copy(alpha = 0.25f), BNotesRadii.Pill)
                    .clickable(onClick = onOpenInspector)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Rounded.Security,
                    contentDescription = null,
                    tint = badgeFg,
                    modifier = Modifier.size(12.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = badgeFg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.weight(1f))

            IconButton(
                onClick = onOpenInspector,
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Tune,
                    contentDescription = "Open inspector",
                    tint = BNotesColors.TextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        // Clean underlined tab switcher
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp)
        ) {
            TabItem(
                label = "Record",
                selected = activeTab == BNotesTab.RECORD,
                onClick = { onSelectTab(BNotesTab.RECORD) }
            )
            if (!busy || hasNotes) TabItem(
                label = "Notes",
                selected = activeTab == BNotesTab.NOTES,
                showIndicatorDot = hasNotes && activeTab != BNotesTab.NOTES,
                onClick = { onSelectTab(BNotesTab.NOTES) }
            )
            if (!busy) TabItem(
                label = "Library",
                selected = activeTab == BNotesTab.LIBRARY,
                onClick = { onSelectTab(BNotesTab.LIBRARY) }
            )
        }
        HorizontalDivider(color = BNotesColors.Hairline, thickness = 1.dp)
    }
}

@Composable
private fun TabItem(
    label: String,
    selected: Boolean,
    showIndicatorDot: Boolean = false,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(top = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = if (selected) BNotesColors.TextPrimary else BNotesColors.TextMuted
            )
            if (showIndicatorDot) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(BNotesColors.Amber)
                )
            }
        }
        Spacer(modifier = Modifier.height(10.dp))
        Box(
            modifier = Modifier
                .width(48.dp)
                .height(2.dp)
                .background(if (selected) BNotesColors.Amber else BNotesColors.Header)
        )
    }
}

@Composable
fun RecordScreen(
    state: BNotesUiState,
    onSelectSource: (RecordingInput) -> Unit,
    onSelectLanguage: (SpeechLanguage) -> Unit,
    onSelectTransport: (GlassesTransport) -> Unit,
    onStartRecording: () -> Unit,
    onStopAndSummarize: () -> Unit,
    onRunSampleMeeting: () -> Unit,
    onRenameSpeaker: (speakerId: String, newName: String) -> Unit,
    modifier: Modifier = Modifier
) {
    var editingSpeaker by remember { mutableStateOf<Pair<String, String>?>(null) }
    val listState = rememberLazyListState()

    val itemCount = state.utterances.size + when {
        state.partialTurns.isNotEmpty() -> state.partialTurns.size
        state.partialText.isNotBlank() -> 1
        else -> 0
    }
    LaunchedEffect(itemCount, state.partialText) {
        if (itemCount > 0) {
            listState.animateScrollToItem(itemCount - 1)
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(BNotesColors.Canvas)
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(modifier = Modifier.height(4.dp))

            if (!state.isRecording && !state.isProcessing) {
                SourcePicker(state.input, onSelectSource)
                if (state.input == RecordingInput.GLASSES && usbGlassesAvailable) {
                    TransportPicker(state.glassesTransport, onSelectTransport)
                }
            }
            val readiness = state.modelReadiness
            val warning = state.captureWarning ?: when {
                readiness.modelsDirPath.isEmpty() -> null
                !readiness.allSpeechReady -> "Install the speech models from your Mac to transcribe."
                !readiness.llmReady -> "Summary model missing. Notes will show transcript highlights."
                !readiness.allDiarizationReady -> "Speaker separation is limited. Install both voice models."
                else -> null
            }
            if (warning != null) {
                Text(warning, style = MaterialTheme.typography.bodySmall, color = BNotesColors.Amber)
            }

            SessionTimerCard(
                stage = state.stage,
                isRecording = state.isRecording && state.elapsedSec > 0.0,
                isProcessing = state.isProcessing,
                elapsedSec = state.elapsedSec,
                meterBars = state.meterBars
            )

            val speakers = remember(state.speakerNames, state.utterances, state.partialTurns) {
                val map = LinkedHashMap<String, String>()
                for (utt in state.utterances.asSequence() + state.partialTurns.asSequence()) {
                    map[utt.speakerId] = state.speakerNames[utt.speakerId] ?: utt.speakerLabel
                }
                map.entries.toList()
            }

            if (speakers.isNotEmpty() && !state.isProcessing) {
                SpeakerRenameStrip(
                    speakers = speakers.map { it.key to it.value },
                    onTapSpeaker = { id, label -> editingSpeaker = id to label }
                )
            }

            // Live Transcript Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val turns = state.utterances.size
                val count = if (turns == 1) "1 turn" else "$turns turns"
                val idle = !state.isRecording && !state.isProcessing
                Text(
                    text = if (idle && turns > 0) "Transcript · $count" else "Live transcript",
                    modifier = Modifier.weight(1f).padding(end = 8.dp),
                    style = MaterialTheme.typography.titleSmall,
                    color = BNotesColors.TextSecondary
                )
                if (idle) {
                    LanguagePicker(state.speechLanguage, onSelectLanguage)
                } else {
                    Text(
                        text = if (turns == 0) state.speechLanguage.recordingLabel else count,
                        style = tabularStyle(fontSize = 12.sp, color = BNotesColors.TextMuted)
                    )
                }
            }

            // Transcript feed
            if (state.utterances.isEmpty() && state.partialText.isBlank()) {
                EmptyTranscriptPanel(
                    state = state,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 12.dp)
                ) {
                    items(state.utterances, key = { it.id }) { utt ->
                        TranscriptUtteranceCard(utterance = utt)
                    }
                    if (state.partialTurns.isNotEmpty()) {
                        items(state.partialTurns, key = { it.id }) { turn ->
                            val name = state.speakerNames[turn.speakerId] ?: turn.speakerLabel
                            TranscriptUtteranceCard(turn.copy(speakerLabel = name))
                        }
                    } else if (state.partialText.isNotBlank()) {
                        item(key = "live-partial") {
                            PartialUtteranceCard(text = state.partialText)
                        }
                    }
                }
            }
        }

        BottomRecordBar(
            state = state,
            onStartRecording = onStartRecording,
            onStopAndSummarize = onStopAndSummarize,
            onRunSampleMeeting = onRunSampleMeeting
        )
    }

    editingSpeaker?.let { (speakerId, currentName) ->
        RenameSpeakerDialog(
            currentName = currentName,
            onDismiss = { editingSpeaker = null },
            onConfirm = { newName ->
                onRenameSpeaker(speakerId, newName)
                editingSpeaker = null
            }
        )
    }
}

private val SpeechLanguage.recordingLabel: String
    get() = if (this == SpeechLanguage.HINGLISH) "Auto · Hinglish" else label

@Composable
private fun LanguagePicker(selected: SpeechLanguage, choose: (SpeechLanguage) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(
            Modifier.clip(BNotesRadii.Pill)
                .background(BNotesColors.AmberTint)
                .clickable(role = Role.Button, onClickLabel = "Choose transcription language") { expanded = true }
                .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(selected.recordingLabel, color = BNotesColors.Amber, style = MaterialTheme.typography.labelMedium)
            Icon(Icons.Rounded.ArrowDropDown, null, tint = BNotesColors.Amber, modifier = Modifier.size(18.dp))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            for (mode in listOf(SpeechLanguage.HINGLISH, SpeechLanguage.ENGLISH, SpeechLanguage.HINDI)) {
                DropdownMenuItem(
                    text = {
                        Text(when (mode) {
                            SpeechLanguage.HINGLISH -> "Auto · Hindi + English (Hinglish)"
                            SpeechLanguage.ENGLISH -> "English"
                            SpeechLanguage.HINDI -> "Hindi · हिन्दी"
                        })
                    },
                    trailingIcon = {
                        if (selected == mode) Icon(Icons.Rounded.Check, "Selected", tint = BNotesColors.Amber)
                    },
                    onClick = {
                        expanded = false
                        choose(mode)
                    }
                )
            }
        }
    }
}

@Composable
private fun SourcePicker(selected: RecordingInput, choose: (RecordingInput) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(BNotesRadii.Panel).background(BNotesColors.Card).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        for (input in listOf(RecordingInput.GLASSES, RecordingInput.PHONE)) {
            val active = input == selected
            val glasses = input == RecordingInput.GLASSES
            val tint = if (active) BNotesColors.Amber else BNotesColors.TextSecondary
            Row(
                Modifier.weight(1f).height(48.dp).clip(BNotesRadii.Control)
                    .background(if (active) BNotesColors.AmberTint else BNotesColors.Card)
                    .selectable(selected = active, role = Role.RadioButton) { choose(input) },
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(if (glasses) Icons.Rounded.Bluetooth else Icons.Rounded.Mic, null, tint = tint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (glasses) "Glasses" else "Phone mic", color = tint, style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Compact `Bluetooth · USB cable` choice under the Glasses segment (USB only in debug builds). */
@Composable
private fun TransportPicker(selected: GlassesTransport, choose: (GlassesTransport) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Link", style = MaterialTheme.typography.labelMedium, color = BNotesColors.TextMuted)
        for (transport in listOf(GlassesTransport.BLUETOOTH, GlassesTransport.USB)) {
            val active = transport == selected
            val tint = if (active) BNotesColors.Amber else BNotesColors.TextSecondary
            Row(
                Modifier.clip(BNotesRadii.Pill)
                    .background(if (active) BNotesColors.AmberTint else BNotesColors.Card)
                    .border(1.dp, if (active) BNotesColors.Amber.copy(alpha = 0.35f) else BNotesColors.Hairline, BNotesRadii.Pill)
                    .selectable(selected = active, role = Role.RadioButton) { choose(transport) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(transportIcon(transport), null, tint = tint, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (transport == GlassesTransport.BLUETOOTH) "Bluetooth" else "USB cable",
                    color = tint, style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

private fun transportIcon(transport: GlassesTransport): ImageVector =
    if (transport == GlassesTransport.BLUETOOTH) Icons.Rounded.Bluetooth else Icons.Rounded.Usb

private fun BNotesUiState.glassesIcon(): ImageVector =
    transportIcon(if (usbGlassesAvailable) glassesTransport else GlassesTransport.BLUETOOTH)

private fun BNotesUiState.usesBluetooth(): Boolean =
    input == RecordingInput.GLASSES && (glassesTransport == GlassesTransport.BLUETOOTH || !usbGlassesAvailable)

@Composable
private fun SessionTimerCard(
    stage: String,
    isRecording: Boolean,
    isProcessing: Boolean,
    elapsedSec: Double,
    meterBars: List<Float>
) {
    val statusColor = when {
        isRecording -> BNotesColors.Amber
        isProcessing -> BNotesColors.Green
        else -> BNotesColors.TextMuted
    }
    val statusLabel = stage.ifBlank { if (elapsedSec > 0) "Meeting finished" else "Ready to record" }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Card,
        color = BNotesColors.Card,
        border = BorderStroke(
            1.dp,
            if (isRecording) BNotesColors.Amber.copy(alpha = 0.35f) else BNotesColors.Hairline
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (isRecording) Icons.Rounded.FiberManualRecord else Icons.Rounded.GraphicEq,
                        contentDescription = null,
                        tint = statusColor,
                        modifier = Modifier.size(10.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isRecording) BNotesColors.TextPrimary else BNotesColors.TextSecondary
                    )
                }

                Text(
                    text = if (isRecording) "LIVE" else if (isProcessing) "" else "On device",
                    style = tabularStyle(fontSize = 11.sp, color = BNotesColors.TextMuted)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formatTimestamp(elapsedSec),
                    style = tabularStyle(
                        fontSize = 36.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = BNotesColors.TextPrimary
                    )
                )

                // Calm 24-bar audio level meter
                Row(
                    modifier = Modifier.height(36.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val bars = if (meterBars.size == 24) meterBars else List(24) { 0.08f }
                    bars.forEach { level ->
                        val heightDp = (4f + level.coerceIn(0f, 1f) * 28f).dp
                        val color = when {
                            isRecording && level > 0.14f -> BNotesColors.Amber
                            isRecording -> BNotesColors.Amber.copy(alpha = 0.35f)
                            else -> BNotesColors.Raised
                        }
                        Box(
                            modifier = Modifier
                                .width(3.dp)
                                .height(heightDp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(color)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeakerRenameStrip(
    speakers: List<Pair<String, String>>,
    onTapSpeaker: (speakerId: String, label: String) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        speakers.forEach { (id, label) ->
            val dotColor = speakerColor(id)
            Surface(
                modifier = Modifier.clickable { onTapSpeaker(id, label) },
                shape = BNotesRadii.Control,
                color = BNotesColors.Raised,
                border = BorderStroke(1.dp, BNotesColors.Hairline)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = BNotesColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Icon(
                        imageVector = Icons.Rounded.Edit,
                        contentDescription = "Rename $label",
                        tint = BNotesColors.TextMuted,
                        modifier = Modifier.size(12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun EmptyTranscriptPanel(state: BNotesUiState, modifier: Modifier = Modifier) {
    val glasses = state.input == RecordingInput.GLASSES
    val bluetooth = state.usesBluetooth()
    val waiting = state.isRecording && state.elapsedSec == 0.0
    val title = when {
        state.isProcessing -> state.stage
        waiting -> state.stage
        state.isRecording -> "Listening…"
        glasses -> "Use your Mac as the glasses"
        else -> "Capture a conversation"
    }
    val hint = when {
        state.isProcessing -> "Your audio stays on this phone."
        waiting && bluetooth -> "Over Bluetooth only. No Wi-Fi or mobile data is used."
        state.isRecording && !waiting -> "Words appear here as you speak. Tap a speaker to name them."
        bluetooth -> "Open B-Notes Glasses on your Mac — it shows up as B Lens over Bluetooth. Airplane mode is fine; just keep Bluetooth on."
        glasses -> "Open B-Notes Glasses on your Mac, connect the USB cable and choose USB there."
        state.speechLanguage == SpeechLanguage.HINGLISH -> "Speak in Hindi, English, or a mix of both."
        else -> "Transcribing in ${state.speechLanguage.label}. Choose Auto for mixed Hindi and English."
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (waiting || state.isProcessing) {
                CircularProgressIndicator(Modifier.size(26.dp), color = BNotesColors.Amber, strokeWidth = 2.dp)
            } else {
                Icon(
                    if (state.isRecording) Icons.Rounded.Hearing else if (glasses) state.glassesIcon() else Icons.Rounded.Mic,
                    null, tint = BNotesColors.Amber, modifier = Modifier.size(32.dp)
                )
            }
            Text(title, style = MaterialTheme.typography.titleMedium, color = BNotesColors.TextPrimary, textAlign = TextAlign.Center)
            Text(hint, style = MaterialTheme.typography.bodyMedium, color = BNotesColors.TextSecondary, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun TranscriptUtteranceCard(utterance: Utterance) {
    val dotColor = speakerColor(utterance.speakerId)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Panel,
        color = if (utterance.isFinal) BNotesColors.Card else BNotesColors.Raised,
        border = BorderStroke(1.dp, if (utterance.isFinal) BNotesColors.Hairline else BNotesColors.Amber.copy(alpha = 0.4f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = utterance.speakerLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = BNotesColors.TextPrimary
                    )
                }
                Text(
                    text = formatTimestamp(utterance.startSec),
                    style = tabularStyle(fontSize = 11.sp, color = BNotesColors.TextMuted)
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = utterance.text,
                style = MaterialTheme.typography.bodyMedium,
                color = BNotesColors.TextPrimary
            )
        }
    }
}

@Composable
private fun PartialUtteranceCard(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Panel,
        color = BNotesColors.Raised,
        border = BorderStroke(1.dp, BNotesColors.Amber.copy(alpha = 0.4f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(18.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(BNotesColors.Amber)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = BNotesColors.TextSecondary
            )
        }
    }
}

@Composable
private fun BottomRecordBar(
    state: BNotesUiState,
    onStartRecording: () -> Unit,
    onStopAndSummarize: () -> Unit,
    onRunSampleMeeting: () -> Unit
) {
    val active = state.isRecording
    val busy = state.isProcessing
    val live = active && state.elapsedSec > 0
    val glasses = state.input == RecordingInput.GLASSES
    Column(Modifier.fillMaxWidth().background(BNotesColors.Header)) {
        HorizontalDivider(color = BNotesColors.Hairline)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = if (active) onStopAndSummarize else onStartRecording,
                enabled = !busy, modifier = Modifier.weight(1f).height(52.dp),
                shape = BNotesRadii.Panel, contentPadding = PaddingValues(horizontal = 8.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (live) BNotesColors.Red else BNotesColors.CtaFill,
                    contentColor = BNotesColors.CtaText,
                    disabledContainerColor = BNotesColors.Raised, disabledContentColor = BNotesColors.TextSecondary
                )
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = BNotesColors.Amber, strokeWidth = 2.dp)
                else Icon(when {
                    active -> Icons.Rounded.Stop
                    glasses -> state.glassesIcon()
                    else -> Icons.Rounded.Mic
                }, null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text(when {
                    busy -> "Processing on device"
                    live -> "Stop & summarize"
                    active -> "Cancel"
                    glasses -> "Connect glasses"
                    else -> "Start recording"
                }, style = MaterialTheme.typography.labelLarge, color = if (busy) BNotesColors.TextSecondary else BNotesColors.CtaText)
            }
            if (!active && !busy) OutlinedButton(
                onClick = onRunSampleMeeting, modifier = Modifier.height(52.dp),
                shape = BNotesRadii.Panel, border = BorderStroke(1.dp, BNotesColors.HairlineStrong),
                contentPadding = PaddingValues(horizontal = 14.dp)
            ) {
                Icon(Icons.Rounded.PlayArrow, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Sample", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
private fun RenameSpeakerDialog(
    currentName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var draft by remember(currentName) { mutableStateOf(currentName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = BNotesColors.Card,
        titleContentColor = BNotesColors.TextPrimary,
        textContentColor = BNotesColors.TextSecondary,
        title = {
            Text(
                text = "Rename speaker",
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                singleLine = true,
                label = { Text("Speaker name") },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = BNotesColors.Amber,
                    unfocusedBorderColor = BNotesColors.HairlineStrong,
                    focusedTextColor = BNotesColors.TextPrimary,
                    unfocusedTextColor = BNotesColors.TextPrimary,
                    focusedLabelColor = BNotesColors.Amber,
                    unfocusedLabelColor = BNotesColors.TextMuted,
                    cursorColor = BNotesColors.Amber
                ),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(draft) },
                enabled = draft.isNotBlank()
            ) {
                Text("Save", color = BNotesColors.Amber)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = BNotesColors.TextSecondary)
            }
        }
    )
}
