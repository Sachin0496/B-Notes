package com.lenskart.bnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.GraphEdge
import com.lenskart.bnotes.model.GuardEvent
import com.lenskart.bnotes.model.GuardStatus
import com.lenskart.bnotes.model.formatTimestamp
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii
import com.lenskart.bnotes.ui.theme.tabularStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InspectorSheet(
    state: BNotesUiState,
    onDismiss: () -> Unit,
    onFlagFailure: (reason: String) -> Unit,
    onGateChanged: (Boolean) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = BNotesColors.Header,
        contentColor = BNotesColors.TextPrimary,
        dragHandle = {
            Box(
                modifier = Modifier
                    .padding(top = 12.dp, bottom = 4.dp)
                    .width(36.dp)
                    .height(4.dp)
                    .clip(BNotesRadii.Pill)
                    .background(BNotesColors.HairlineStrong)
            )
        }
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Sheet Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Inspector",
                        style = MaterialTheme.typography.headlineSmall,
                        color = BNotesColors.TextPrimary
                    )
                    Text(
                        text = "Offline proof, context graph, safety audit, and telemetry",
                        style = MaterialTheme.typography.bodySmall,
                        color = BNotesColors.TextMuted
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Rounded.Close,
                        contentDescription = "Close inspector",
                        tint = BNotesColors.TextSecondary
                    )
                }
            }
            HorizontalDivider(color = BNotesColors.Hairline, thickness = 1.dp)

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 620.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 1. Offline Proof
                item(key = "offline-proof") {
                    InspectorSectionCard(title = "Offline proof") {
                        KeyValueRow(
                            label = "Airplane mode",
                            value = if (state.offlineStatus.airplaneModeOn) "ON" else "OFF",
                            valueColor = if (state.offlineStatus.airplaneModeOn) BNotesColors.Green else BNotesColors.TextSecondary
                        )
                        KeyValueRow(
                            label = "Active network",
                            value = if (state.offlineStatus.hasNetworkConnection) "Connected" else "None",
                            valueColor = if (!state.offlineStatus.hasNetworkConnection) BNotesColors.Green else BNotesColors.Amber
                        )
                        KeyValueRow(
                            label = "android.permission.INTERNET",
                            value = if (state.offlineStatus.hasInternetPermission) "GRANTED" else "DENIED (not declared)",
                            valueColor = if (!state.offlineStatus.hasInternetPermission) BNotesColors.Green else BNotesColors.Red
                        )
                        KeyValueRow(
                            label = "Glasses link",
                            value = when {
                                state.input != RecordingInput.GLASSES -> "Not used (phone mic)"
                                state.glassesTransport == GlassesTransport.USB && usbGlassesAvailable -> "USB cable (no network)"
                                else -> "Bluetooth LE (no network)"
                            },
                            valueColor = BNotesColors.Green
                        )
                    }
                }

                item(key = "quality") {
                    val completed = state.meetingNotes?.takeUnless { state.isProcessing || state.isRecording }
                    QualityPanel(completed, onFlagFailure, onGateChanged, allowLive = state.eligibleForLiveScore)
                }
                item(key = "runtime") { PerformanceCard(state.runMetrics) }

                // 2. Context Graph
                item(key = "context-graph") {
                    val graph = state.graphSnapshot
                    InspectorSectionCard(title = "Context graph") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CountPill(
                                label = "Active",
                                count = graph?.activeCount ?: 0,
                                color = BNotesColors.Green,
                                modifier = Modifier.weight(1f)
                            )
                            CountPill(
                                label = "Dropped",
                                count = graph?.droppedCount ?: 0,
                                color = BNotesColors.Amber,
                                modifier = Modifier.weight(1f)
                            )
                            CountPill(
                                label = "Superseded",
                                count = graph?.supersededCount ?: 0,
                                color = BNotesColors.TextSecondary,
                                modifier = Modifier.weight(1f)
                            )
                        }

                        if (graph == null || graph.edges.isEmpty()) {
                            Text(
                                text = "Run a recording or sample meeting to populate SQLite graph edges.",
                                style = MaterialTheme.typography.bodySmall,
                                color = BNotesColors.TextMuted
                            )
                        } else {
                            Spacer(modifier = Modifier.height(4.dp))
                            graph.edges.take(12).forEach { edge ->
                                GraphEdgeRow(edge = edge)
                            }
                            if (graph.edges.size > 12) {
                                Text(
                                    text = "+ ${graph.edges.size - 12} more edges stored in bnotes.db",
                                    style = tabularStyle(fontSize = 11.sp, color = BNotesColors.TextMuted)
                                )
                            }
                        }
                    }
                }

                // 3. Guard & Verifier Audit
                item(key = "guard-audit") {
                    val guardEvents = state.meetingNotes?.guardEvents.orEmpty()
                    val verifierNotes = state.meetingNotes?.verifierNotes.orEmpty()

                    InspectorSectionCard(title = "Guard & verifier audit") {
                        if (guardEvents.isEmpty() && verifierNotes.isEmpty()) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Security,
                                    contentDescription = null,
                                    tint = BNotesColors.Green,
                                    modifier = Modifier.size(16.dp)
                                )
                                Text(
                                    text = "No blocked injections or verifier corrections recorded yet.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = BNotesColors.TextMuted
                                )
                            }
                        } else {
                            guardEvents.forEach { event ->
                                GuardEventRow(event = event)
                            }
                            verifierNotes.forEach { note ->
                                VerifierNoteRow(note = note)
                            }
                        }
                    }
                }

                // 4. Telemetry & Closed Loop
                item(key = "telemetry") {
                    val t = state.telemetry
                    InspectorSectionCard(title = "Telemetry & closed loop") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MetricTile(
                                label = "Turn p50",
                                value = "${t.asrP50Ms} ms",
                                modifier = Modifier.weight(1f)
                            )
                            MetricTile(
                                label = "Turn p95",
                                value = "${t.asrP95Ms} ms",
                                modifier = Modifier.weight(1f)
                            )
                            MetricTile(
                                label = "Summarize",
                                value = "${t.summarizeMs} ms",
                                modifier = Modifier.weight(1f)
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MetricTile(
                                label = "RTF",
                                value = String.format(Locale.US, "%.2fx", t.realtimeFactor),
                                modifier = Modifier.weight(1f)
                            )
                            MetricTile(
                                label = "Heap",
                                value = "${t.heapUsedMb} MB",
                                modifier = Modifier.weight(1f)
                            )
                            MetricTile(
                                label = "Regressions",
                                value = "${t.regressionCount}",
                                modifier = Modifier.weight(1f)
                            )
                        }

                        Text(com.lenskart.bnotes.guard.OfflineGuard.MODEL_NAME,
                            style = MaterialTheme.typography.bodySmall, color = BNotesColors.TextSecondary)
                        Text("All inference runs on this phone. No cloud API charges.",
                            style = MaterialTheme.typography.bodySmall, color = BNotesColors.TextSecondary)
                        KeyValueRow(
                            label = "Cautious mode",
                            value = if (t.cautiousMode) "ON" else "OFF",
                            valueColor = if (t.cautiousMode) BNotesColors.Amber else BNotesColors.TextSecondary
                        )

                    }
                }
                item(key = "impact") { ImpactCard() }
            }
        }
    }
}

@Composable
private fun InspectorSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Card,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Hairline)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = BNotesColors.TextPrimary
            )
            content()
        }
    }
}

@Composable
private fun KeyValueRow(
    label: String,
    value: String,
    valueColor: androidx.compose.ui.graphics.Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = BNotesColors.TextMuted,
            modifier = Modifier.padding(end = 8.dp)
        )
        Text(
            text = value,
            style = tabularStyle(fontSize = 12.sp, color = valueColor),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun CountPill(
    label: String,
    count: Int,
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .border(1.dp, BNotesColors.Hairline, BNotesRadii.Control)
            .padding(vertical = 8.dp, horizontal = 10.dp),
        horizontalAlignment = Alignment.Start
    ) {
        Text(
            text = "$count",
            style = tabularStyle(fontSize = 18.sp, color = color)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = BNotesColors.TextMuted
        )
    }
}

@Composable
private fun GraphEdgeRow(edge: GraphEdge) {
    val statusColor = when (edge.status) {
        EdgeStatus.ACTIVE -> BNotesColors.Green
        EdgeStatus.DROPPED -> BNotesColors.Amber
        EdgeStatus.SUPERSEDED -> BNotesColors.TextSecondary
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Text(
            text = "${edge.sourceNode} → ${edge.relation} → ${edge.targetNode}",
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = FontFamily.Monospace,
                color = BNotesColors.TextPrimary
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${edge.provenance.name} · ${formatTimestamp(edge.evidenceTimestampSec)}",
                style = tabularStyle(fontSize = 10.sp, color = BNotesColors.TextMuted)
            )
            Text(
                text = edge.status.name,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    color = statusColor
                )
            )
        }
    }
}

@Composable
private fun GuardEventRow(event: GuardEvent) {
    val badgeColor = when (event.status) {
        GuardStatus.BLOCK -> BNotesColors.Red
        GuardStatus.WARN -> BNotesColors.Amber
        GuardStatus.ALLOW -> BNotesColors.Green
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .border(1.dp, badgeColor.copy(alpha = 0.25f), BNotesRadii.Control)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${event.status.name} · ${event.category}",
                style = MaterialTheme.typography.labelSmall,
                color = badgeColor
            )
            Text(
                text = event.utteranceId,
                style = tabularStyle(fontSize = 10.sp, color = BNotesColors.TextMuted)
            )
        }
        Text(
            text = event.detail,
            style = MaterialTheme.typography.bodySmall,
            color = BNotesColors.TextPrimary
        )
    }
}

@Composable
private fun VerifierNoteRow(note: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(16.dp)
                .clip(BNotesRadii.Pill)
                .background(BNotesColors.Amber)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = note,
            style = MaterialTheme.typography.bodySmall,
            color = BNotesColors.TextSecondary
        )
    }
}

@Composable
private fun MetricTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(BNotesRadii.Control)
            .background(BNotesColors.Raised)
            .border(1.dp, BNotesColors.Hairline, BNotesRadii.Control)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = BNotesColors.TextMuted
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            style = tabularStyle(fontSize = 13.sp, color = BNotesColors.TextPrimary),
            maxLines = 1
        )
    }
}

