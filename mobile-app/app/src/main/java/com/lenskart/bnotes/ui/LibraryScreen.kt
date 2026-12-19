package com.lenskart.bnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lenskart.bnotes.model.MeetingPreview
import com.lenskart.bnotes.model.formatTimestamp
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii

@Composable
fun LibraryScreen(meetings: List<MeetingPreview>, onOpen: (String) -> Unit,
    memory: com.lenskart.bnotes.graph.CommitmentMemory, onReview: (String, String?) -> Unit,
    onDelete: (String) -> Unit, retentionDays: Int, onRetention: (Int) -> Unit,
    onRecord: () -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Saved on this phone", style = MaterialTheme.typography.titleMedium,
                color = BNotesColors.TextPrimary)
        }
        if (memory.pending.isNotEmpty() || memory.revisions.isNotEmpty()) item {
            CommitmentMemorySection(memory, onOpen, onReview)
        }
        item { AudioRetention(retentionDays, onRetention) }
        if (meetings.isEmpty()) item {
            Text("Finished recordings will appear here with their notes and audio.",
                style = MaterialTheme.typography.bodyMedium, color = BNotesColors.TextSecondary)
            TextButton(onClick = onRecord) { Text("Record a meeting") }
        }
        items(meetings, key = { it.meetingId }) { meeting ->
            Surface(onClick = { onOpen(meeting.meetingId) }, modifier = Modifier.fillMaxWidth(),
                shape = BNotesRadii.Card, color = BNotesColors.Card,
                border = BorderStroke(1.dp, BNotesColors.Hairline)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(meeting.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = BNotesColors.TextSecondary)
                    }
                    Text(meeting.summary, style = MaterialTheme.typography.bodyMedium,
                        color = BNotesColors.TextSecondary, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${formatTimestamp(meeting.durationSec)}   ·   ${meeting.pending} pending",
                            modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = BNotesColors.Amber)
                        TextButton(onClick = { onDelete(meeting.meetingId) }) {
                            Text("Delete", color = BNotesColors.Red)
                        }
                    }
                }
            }
        }
    }
}
