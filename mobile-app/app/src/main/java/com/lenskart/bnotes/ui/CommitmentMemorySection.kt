package com.lenskart.bnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lenskart.bnotes.graph.CommitmentEvidence
import com.lenskart.bnotes.graph.CommitmentMemory
import com.lenskart.bnotes.graph.DeadlineRevision
import com.lenskart.bnotes.model.formatTimestamp
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii

/** A single Library row opens a lazy list, keeping large archives out of the parent layout. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CommitmentMemorySection(
    memory: CommitmentMemory,
    onOpen: (String) -> Unit,
    onReview: (String, String?) -> Unit
) {
    if (memory.pending.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val waiting = memory.revisions.count { !it.reviewed && it.targetId == null }
    val changed = memory.revisions.count { it.targetId != null }
    Surface(onClick = { expanded = true }, color = BNotesColors.Raised, shape = BNotesRadii.Card,
        border = BorderStroke(1.dp, BNotesColors.HairlineStrong)) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Pending across meetings", style = MaterialTheme.typography.titleMedium)
                val label = when {
                    waiting > 0 -> "$waiting to review"
                    changed == 1 -> "1 deadline update"
                    changed > 1 -> "$changed deadline updates"
                    else -> "View sources"
                }
                Text("${memory.pending.size} pending  ·  $label", style = MaterialTheme.typography.labelMedium,
                    color = BNotesColors.Amber)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = BNotesColors.TextSecondary)
        }
    }
    if (!expanded) return
    val openSource: (String) -> Unit = { expanded = false; onOpen(it) }
    ModalBottomSheet(onDismissRequest = { expanded = false }, containerColor = BNotesColors.Canvas,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (memory.revisions.isNotEmpty()) {
                item {
                    Text("Deadline changes", style = MaterialTheme.typography.titleMedium)
                    Text("Changes here leave the original notes intact.", style = MaterialTheme.typography.bodySmall)
                }
                items(memory.revisions.sortedBy { it.reviewed || it.targetId != null },
                    key = { "revision-${it.id}" }) { revision ->
                    DeadlineChange(revision, openSource, onReview)
                }
            }
            item { Text("Pending across meetings", style = MaterialTheme.typography.titleMedium) }
            items(memory.pending, key = { "task-${it.id}" }) { item ->
                Surface(shape = BNotesRadii.Panel, color = BNotesColors.Card) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("${item.owner}  ·  ${item.dueDate}", style = MaterialTheme.typography.labelMedium,
                            color = BNotesColors.Amber)
                        Text(item.task, style = MaterialTheme.typography.bodyLarge)
                        item.evidence.forEach { SourceLink(it, openSource) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeadlineChange(
    revision: DeadlineRevision,
    onOpen: (String) -> Unit,
    onReview: (String, String?) -> Unit
) {
    val selected = revision.candidates.find { it.id == revision.targetId }
    Surface(shape = BNotesRadii.Panel, color = BNotesColors.Raised) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val label = when {
                selected != null -> "${selected.dueDate} → ${revision.dueDate}"
                revision.reviewed -> "Kept original date"
                else -> "Proposed date · ${revision.dueDate}"
            }
            Text("${revision.owner}  ·  $label", style = MaterialTheme.typography.labelLarge,
                color = if (selected == null) BNotesColors.Amber else BNotesColors.Green)
            if (selected != null) Text(selected.task, style = MaterialTheme.typography.bodyMedium)
            SourceLink(revision.source, onOpen)
            if (!revision.reviewed && selected == null) {
                Text(if (revision.candidates.size > 1) "Which task should change?" else "Review the conflicting deadline.",
                    style = MaterialTheme.typography.bodyMedium)
                revision.candidates.forEach { candidate ->
                    OutlinedButton(onClick = { onReview(revision.id, candidate.id) },
                        modifier = Modifier.fillMaxWidth(), shape = BNotesRadii.Control) {
                        Text("${candidate.task} · ${candidate.evidence.first().title}\n${candidate.dueDate} → ${revision.dueDate}")
                    }
                }
            }
            TextButton(onClick = { onReview(revision.id, if (revision.reviewed) null else "") }) {
                Text(when {
                    revision.reviewed -> "Undo choice"
                    selected != null -> "Undo change"
                    else -> "Keep current dates"
                })
            }
        }
    }
}

@Composable
private fun SourceLink(source: CommitmentEvidence, onOpen: (String) -> Unit) {
    Surface(onClick = { onOpen(source.meetingId) }, color = BNotesColors.Canvas, shape = BNotesRadii.Control) {
        Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (source.quote.isNotBlank()) {
                Text("“${source.quote}”", maxLines = 3, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = BNotesColors.TextSecondary)
            }
            val time = if (source.quote.isNotBlank()) "  ·  ${formatTimestamp(source.timestampSec)}" else ""
            Text("Open ${source.title}$time", style = MaterialTheme.typography.labelMedium,
                color = BNotesColors.TextPrimary)
        }
    }
}
