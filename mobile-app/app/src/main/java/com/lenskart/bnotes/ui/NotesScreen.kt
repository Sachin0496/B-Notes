package com.lenskart.bnotes.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.DecisionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.Utterance
import com.lenskart.bnotes.model.formatTimestamp
import com.lenskart.bnotes.speech.UNCLEAR_MODEL
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii
import com.lenskart.bnotes.ui.theme.speakerColor
import com.lenskart.bnotes.ui.theme.tabularStyle
import java.util.Locale

@Composable
fun NotesScreen(
    state: BNotesUiState,
    onToggleActionDone: (actionId: String) -> Unit,
    onCorrectAction: (String, String, String) -> Unit,
    onUndo: () -> Unit,
    onReview: () -> Unit,
    onPlayUtterance: (Utterance) -> Unit,
    onPlayTimestamp: (Double) -> Unit,
    onRequestExport: () -> Unit,
    onGoToRecord: () -> Unit,
    onRunSampleMeeting: () -> Unit,
    modifier: Modifier = Modifier
) {
    val notes = state.meetingNotes
    if (notes == null) {
        EmptyNotesState(
            onGoToRecord = onGoToRecord,
            onRunSampleMeeting = onRunSampleMeeting,
            modifier = modifier
        )
        return
    }

    var editing by remember(notes.meetingId) { mutableStateOf<ActionItem?>(null) }
    editing?.let { task -> CorrectTaskDialog(task, state.commitments.nameHints(task.owner, notes.meetingId), { editing = null }) { owner, due ->
        editing = null
        onCorrectAction(task.id, owner, due)
    } }
    val related = remember(state.commitments, notes) {
        if (notes.meetingId.startsWith("demo-")) emptyList()
        else state.commitments.relatedTo(notes.utterances, notes.meetingId)
    }
    var droppedExpanded by remember(notes.meetingId) { mutableStateOf(true) }
    var searchQuery by remember(notes.meetingId) { mutableStateOf("") }
    var selectedSpeakerId by remember(notes.meetingId) { mutableStateOf<String?>(null) }

    val activeDecisions = remember(notes.decisions) {
        notes.decisions.filter { it.status == EdgeStatus.ACTIVE }
    }
    val activeActions = remember(notes.actionItems) {
        notes.actionItems.filter { it.status == EdgeStatus.ACTIVE }
    }
    val assigned = activeActions.filterNot { it.isOpen }
    val open = activeActions.filter { it.isOpen }
    val revisedDecisions = remember(notes.decisions, notes.droppedIdeas) {
        (notes.droppedIdeas + notes.decisions.filter { it.status != EdgeStatus.ACTIVE })
            .distinctBy { it.id }
    }
    val revisedActions = remember(notes.actionItems) {
        notes.actionItems.filter { it.status != EdgeStatus.ACTIVE }
    }
    val revisedCount = revisedDecisions.size + revisedActions.size

    val speakers = remember(notes.utterances) {
        val map = LinkedHashMap<String, String>()
        notes.utterances.forEach { utt ->
            if (!map.containsKey(utt.speakerId)) {
                map[utt.speakerId] = utt.speakerLabel
            }
        }
        map.entries.toList()
    }

    val filteredUtterances = remember(notes.utterances, searchQuery, selectedSpeakerId) {
        notes.utterances.filter { utt ->
            val matchesSpeaker = selectedSpeakerId == null || utt.speakerId == selectedSpeakerId
            val matchesQuery = searchQuery.isBlank() ||
                utt.text.contains(searchQuery.trim(), ignoreCase = true) ||
                utt.speakerLabel.contains(searchQuery.trim(), ignoreCase = true)
            matchesSpeaker && matchesQuery
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(BNotesColors.Canvas),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Executive Summary Card
        item(key = "summary") {
            SummaryCard(
                notes = notes,
                refining = state.isProcessing,
                onRequestExport = onRequestExport
            )
        }

        if (!state.isProcessing) item(key = "review") {
            ReviewTools(notes, state.canUndoEdit, onUndo, onReview, related)
        }

        // Decisions Section (ACTIVE only)
        item(key = "decisions-header") {
            SectionHeader(
                title = "Decisions",
                count = activeDecisions.size,
                accentColor = BNotesColors.Green
            )
        }
        if (activeDecisions.isEmpty()) {
            item(key = "decisions-empty") {
                QuietNoteRow("No finalized decisions detected in this meeting.")
            }
        } else {
            items(activeDecisions, key = { "dec-${it.id}" }) { decision ->
                DecisionCard(
                    decision = decision,
                    onPlayTimestamp = { onPlayTimestamp(decision.evidenceTimestampSec) }
                )
            }
        }

        // Action Items Section (ACTIVE)
        item(key = "actions-header") {
            SectionHeader(
                title = "Action items",
                count = assigned.size,
                accentColor = BNotesColors.Amber
            )
        }
        if (assigned.isEmpty()) {
            item(key = "actions-empty") {
                QuietNoteRow("No tasks were assigned.")
            }
        } else {
            items(assigned, key = { "act-${it.id}" }) { action ->
                ActionItemCard(
                    action = action,
                    editable = !state.isProcessing,
                    onToggleDone = { onToggleActionDone(action.id) },
                    onCorrect = { editing = action },
                    onPlayTimestamp = { onPlayTimestamp(action.evidenceTimestampSec) }
                )
            }
        }

        if (open.isNotEmpty()) {
            item(key = "open-header") {
                SectionHeader(title = "Open follow-ups", count = open.size, accentColor = BNotesColors.Amber)
            }
            items(open, key = { "open-${it.id}" }) { action ->
                ActionItemCard(action, editable = !state.isProcessing, onToggleDone = { onToggleActionDone(action.id) },
                    onCorrect = { editing = action },
                    onPlayTimestamp = { onPlayTimestamp(action.evidenceTimestampSec) })
            }
        }

        // Collapsible Dropped & Revised Section
        if (revisedCount > 0) {
            item(key = "dropped-section") {
                DroppedAndRevisedCard(
                    expanded = droppedExpanded,
                    onToggle = { droppedExpanded = !droppedExpanded },
                    revisedDecisions = revisedDecisions,
                    revisedActions = revisedActions,
                    onPlayTimestamp = onPlayTimestamp
                )
            }
        }

        // Searchable Speaker Transcript
        item(key = "transcript-header") {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                HorizontalDivider(color = BNotesColors.Hairline, thickness = 1.dp)
                Spacer(modifier = Modifier.height(2.dp))
                SectionHeader(
                    title = "Speaker transcript",
                    count = filteredUtterances.size,
                    accentColor = BNotesColors.TextSecondary
                )

                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = {
                        Text(
                            "Search transcript",
                            style = MaterialTheme.typography.bodyMedium,
                            color = BNotesColors.TextMuted
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.Search,
                            contentDescription = null,
                            tint = BNotesColors.TextMuted,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Rounded.Close,
                                    contentDescription = "Clear search",
                                    tint = BNotesColors.TextMuted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = BNotesRadii.Control,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = BNotesColors.Raised,
                        unfocusedContainerColor = BNotesColors.Raised,
                        focusedBorderColor = BNotesColors.Amber.copy(alpha = 0.6f),
                        unfocusedBorderColor = BNotesColors.Hairline,
                        focusedTextColor = BNotesColors.TextPrimary,
                        unfocusedTextColor = BNotesColors.TextPrimary,
                        cursorColor = BNotesColors.Amber
                    ),
                    modifier = Modifier.fillMaxWidth()
                )

                if (speakers.size > 1) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        SpeakerFilterChip(
                            label = "All",
                            dotColor = null,
                            selected = selectedSpeakerId == null,
                            onClick = { selectedSpeakerId = null }
                        )
                        speakers.forEach { (id, label) ->
                            SpeakerFilterChip(
                                label = label,
                                dotColor = speakerColor(id),
                                selected = selectedSpeakerId == id,
                                onClick = {
                                    selectedSpeakerId = if (selectedSpeakerId == id) null else id
                                }
                            )
                        }
                    }
                }
            }
        }

        if (filteredUtterances.isEmpty()) {
            item(key = "transcript-empty") {
                QuietNoteRow("No transcript segments match the current filter.")
            }
        } else {
            items(filteredUtterances, key = { "tr-${it.id}" }) { utt ->
                PlayableTranscriptRow(
                    utterance = utt,
                    isPlaying = state.playingUtteranceId == utt.id,
                    onPlay = { onPlayUtterance(utt) }
                )
            }
        }

        item(key = "bottom-spacer") {
            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun EmptyNotesState(
    onGoToRecord: () -> Unit,
    onRunSampleMeeting: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(BNotesColors.Canvas)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = BNotesRadii.Card,
            color = BNotesColors.Card,
            border = BorderStroke(1.dp, BNotesColors.Hairline)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = "No meeting notes yet",
                    style = MaterialTheme.typography.titleMedium,
                    color = BNotesColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "Record a conversation to see the main points, decisions and follow-ups here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = BNotesColors.TextMuted
                )
                Spacer(modifier = Modifier.height(20.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Button(
                        onClick = onGoToRecord,
                        shape = BNotesRadii.Control,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = BNotesColors.CtaFill,
                            contentColor = BNotesColors.CtaText
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Record", style = MaterialTheme.typography.labelLarge, color = BNotesColors.CtaText)
                    }
                    OutlinedButton(
                        onClick = onRunSampleMeeting,
                        shape = BNotesRadii.Control,
                        border = BorderStroke(1.dp, BNotesColors.HairlineStrong),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = BNotesColors.Raised,
                            contentColor = BNotesColors.TextPrimary
                        )
                    ) {
                        Text("Run sample meeting", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryCard(
    notes: MeetingNotes,
    refining: Boolean,
    onRequestExport: () -> Unit
) {
    val processingLabel = if (notes.processingTimeMs >= 1000L) {
        String.format(Locale.US, "%.1fs", notes.processingTimeMs / 1000.0)
    } else {
        "${notes.processingTimeMs} ms"
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Card,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Hairline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = notes.title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = BNotesColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Duration ${formatTimestamp(notes.durationSec)}",
                        style = tabularStyle(fontSize = 12.sp, color = BNotesColors.TextMuted)
                    )
                }

                Button(
                    onClick = onRequestExport,
                    enabled = !refining,
                    shape = BNotesRadii.Control,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = BNotesColors.CtaFill,
                        contentColor = BNotesColors.CtaText
                    )
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FileUpload,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Export", style = MaterialTheme.typography.labelMedium, color = BNotesColors.CtaText)
                }
            }

            Text("Summary", style = MaterialTheme.typography.titleMedium, color = BNotesColors.TextPrimary)
            Text(
                text = notes.summary,
                style = MaterialTheme.typography.bodyLarge,
                color = BNotesColors.TextPrimary
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (refining) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp), color = BNotesColors.Amber, strokeWidth = 2.dp
                    )
                    Text("Refining summary on this phone…", style = MaterialTheme.typography.bodySmall,
                        color = BNotesColors.TextSecondary)
                } else {
                    MetadataChip(text = when {
                        notes.modelUsed.startsWith("qwen") -> "Qwen · On device"
                        notes.modelUsed == UNCLEAR_MODEL -> "Insufficient speech"
                        else -> "Transcript highlights · On device"
                    })
                    MetadataChip(text = processingLabel, tabular = true)
                }
            }
        }
    }
}

@Composable
private fun MetadataChip(
    text: String,
    tabular: Boolean = false
) {
    Box(
        modifier = Modifier
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .border(1.dp, BNotesColors.Hairline, BNotesRadii.Control)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            text = text,
            style = if (tabular) {
                tabularStyle(fontSize = 11.sp, color = BNotesColors.TextSecondary)
            } else {
                MaterialTheme.typography.labelSmall.copy(color = BNotesColors.TextSecondary)
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    accentColor: androidx.compose.ui.graphics.Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(accentColor)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = BNotesColors.TextPrimary
            )
        }
        Text(
            text = "$count",
            style = tabularStyle(fontSize = 12.sp, color = BNotesColors.TextMuted)
        )
    }
}

@Composable
private fun DecisionCard(
    decision: DecisionItem,
    onPlayTimestamp: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Panel,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Hairline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(28.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(BNotesColors.Green)
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = decision.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = BNotesColors.TextPrimary
                )
                Spacer(modifier = Modifier.height(8.dp))
                ReplayTimestampChip(
                    seconds = decision.evidenceTimestampSec,
                    onClick = onPlayTimestamp
                )
            }
        }
    }
}

@Composable
private fun ActionItemCard(
    action: ActionItem,
    editable: Boolean,
    onToggleDone: () -> Unit,
    onCorrect: () -> Unit,
    onPlayTimestamp: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Panel,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Hairline)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.Top
        ) {
            // Crisp custom checkbox
            Box(
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(20.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (action.isDone) BNotesColors.Green else BNotesColors.Raised)
                    .border(
                        1.dp,
                        if (action.isDone) BNotesColors.Green else BNotesColors.HairlineStrong,
                        RoundedCornerShape(6.dp)
                    )
                    .clickable(enabled = editable, onClick = onToggleDone),
                contentAlignment = Alignment.Center
            ) {
                if (action.isDone) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = "Completed",
                        tint = BNotesColors.Header,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = action.task,
                    style = MaterialTheme.typography.bodyMedium.copy(
                        textDecoration = if (action.isDone) TextDecoration.LineThrough else TextDecoration.None
                    ),
                    color = if (action.isDone) BNotesColors.TextMuted else BNotesColors.TextPrimary
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val isOwnerless = action.isOpen || action.owner == ActionItem.OPEN_OWNER
                    Box(
                        modifier = Modifier
                            .clip(BNotesRadii.Control)
                            .background(if (isOwnerless) BNotesColors.AmberTint else BNotesColors.Raised)
                            .border(
                                1.dp,
                                if (isOwnerless) BNotesColors.Amber.copy(alpha = 0.35f) else BNotesColors.Hairline,
                                BNotesRadii.Control
                            )
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (isOwnerless) "Unassigned" else action.owner,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (isOwnerless) BNotesColors.Amber else BNotesColors.TextPrimary
                        )
                    }

                    Row(
                        modifier = Modifier
                            .clip(BNotesRadii.Control)
                            .background(BNotesColors.Raised)
                            .border(1.dp, BNotesColors.Hairline, BNotesRadii.Control)
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.CalendarToday,
                            contentDescription = null,
                            tint = BNotesColors.TextMuted,
                            modifier = Modifier.size(11.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = action.dueDate,
                            style = MaterialTheme.typography.labelSmall,
                            color = BNotesColors.TextSecondary
                        )
                    }

                    ReplayTimestampChip(
                        seconds = action.evidenceTimestampSec,
                        onClick = onPlayTimestamp
                    )
                }
                if (editable) androidx.compose.material3.TextButton(onClick = onCorrect) {
                    Text(if (action.isOpen) "Assign owner" else "Review owner & date", color = BNotesColors.Amber)
                }
            }
        }
    }
}

@Composable
private fun DroppedAndRevisedCard(
    expanded: Boolean,
    onToggle: () -> Unit,
    revisedDecisions: List<DecisionItem>,
    revisedActions: List<ActionItem>,
    onPlayTimestamp: (Double) -> Unit
) {
    val total = revisedDecisions.size + revisedActions.size

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Card,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Amber.copy(alpha = 0.25f))
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(BNotesColors.Amber)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Dropped & revised",
                        style = MaterialTheme.typography.titleSmall,
                        color = BNotesColors.TextPrimary
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .clip(BNotesRadii.Control)
                            .background(BNotesColors.AmberTint)
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "$total",
                            style = tabularStyle(fontSize = 11.sp, color = BNotesColors.Amber)
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = BNotesColors.TextSecondary,
                    modifier = Modifier.size(20.dp)
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    HorizontalDivider(color = BNotesColors.Hairline, thickness = 1.dp)

                    revisedDecisions.forEach { item ->
                        RevisedItemRow(
                            text = item.text,
                            statusLabel = if (item.status == EdgeStatus.SUPERSEDED) "Superseded" else "Dropped",
                            reason = item.reason,
                            timestampSec = item.evidenceTimestampSec,
                            onPlay = { onPlayTimestamp(item.evidenceTimestampSec) }
                        )
                    }

                    revisedActions.forEach { action ->
                        RevisedItemRow(
                            text = "${action.task} (${action.dueDate})",
                            statusLabel = if (action.status == EdgeStatus.SUPERSEDED) "Superseded" else "Dropped",
                            reason = action.supersededBy?.let { "Replaced by $it" }.orEmpty(),
                            timestampSec = action.evidenceTimestampSec,
                            onPlay = { onPlayTimestamp(action.evidenceTimestampSec) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RevisedItemRow(
    text: String,
    statusLabel: String,
    reason: String,
    timestampSec: Double,
    onPlay: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .clip(BNotesRadii.Control)
                    .background(BNotesColors.AmberTint)
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = BNotesColors.Amber
                )
            }
            ReplayTimestampChip(seconds = timestampSec, onClick = onPlay)
        }
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium.copy(
                textDecoration = TextDecoration.LineThrough
            ),
            color = BNotesColors.TextMuted
        )
        if (reason.isNotBlank()) {
            Text(
                text = reason,
                style = MaterialTheme.typography.bodySmall,
                color = BNotesColors.TextSecondary
            )
        }
    }
}

@Composable
private fun SpeakerFilterChip(
    label: String,
    dotColor: androidx.compose.ui.graphics.Color?,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(BNotesRadii.Control)
            .background(if (selected) BNotesColors.CtaFill else BNotesColors.Raised)
            .border(
                1.dp,
                if (selected) BNotesColors.CtaFill else BNotesColors.Hairline,
                BNotesRadii.Control
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            ),
            color = if (selected) BNotesColors.CtaText else BNotesColors.TextSecondary
        )
    }
}

@Composable
private fun PlayableTranscriptRow(
    utterance: Utterance,
    isPlaying: Boolean,
    onPlay: () -> Unit
) {
    val dotColor = speakerColor(utterance.speakerId)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Panel,
        color = BNotesColors.Card,
        border = BorderStroke(
            1.dp,
            if (isPlaying) BNotesColors.Amber.copy(alpha = 0.5f) else BNotesColors.Hairline
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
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

                ReplayTimestampChip(
                    seconds = utterance.startSec,
                    isPlaying = isPlaying,
                    onClick = onPlay
                )
            }
            Text(
                text = utterance.text,
                style = MaterialTheme.typography.bodyMedium,
                color = BNotesColors.TextPrimary
            )
        }
    }
}

@Composable
private fun ReplayTimestampChip(
    seconds: Double,
    isPlaying: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(BNotesRadii.Control)
            .background(if (isPlaying) BNotesColors.AmberTint else BNotesColors.Raised)
            .border(
                1.dp,
                if (isPlaying) BNotesColors.Amber.copy(alpha = 0.4f) else BNotesColors.Hairline,
                BNotesRadii.Control
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (isPlaying) Icons.AutoMirrored.Rounded.VolumeUp else Icons.Rounded.PlayArrow,
            contentDescription = "Play segment at ${formatTimestamp(seconds)}",
            tint = if (isPlaying) BNotesColors.Amber else BNotesColors.TextSecondary,
            modifier = Modifier.size(12.dp)
        )
        Spacer(modifier = Modifier.width(3.dp))
        Text(
            text = formatTimestamp(seconds),
            style = tabularStyle(
                fontSize = 11.sp,
                color = if (isPlaying) BNotesColors.Amber else BNotesColors.TextSecondary
            )
        )
    }
}

@Composable
private fun QuietNoteRow(text: String) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Panel,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Hairline)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = BNotesColors.TextMuted,
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp)
        )
    }
}
