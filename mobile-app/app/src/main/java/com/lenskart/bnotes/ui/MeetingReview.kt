package com.lenskart.bnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.lenskart.bnotes.model.*
import com.lenskart.bnotes.telemetry.*
import com.lenskart.bnotes.ui.theme.BNotesColors as C
import com.lenskart.bnotes.ui.theme.BNotesRadii
import java.util.Locale

@Composable
private fun DetailPanel(label: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = BNotesRadii.Card, color = C.Card,
        border = BorderStroke(1.dp, C.Hairline)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(label, style = MaterialTheme.typography.titleSmall, color = C.TextPrimary)
            content()
        }
    }
}

@Composable
private fun HintLine(text: String) =
    Text(text, color = C.TextSecondary, style = MaterialTheme.typography.bodySmall)

@Composable
internal fun ReviewTools(notes: MeetingNotes, canUndo: Boolean, undo: () -> Unit,
    review: () -> Unit, related: List<String>) {
    val blocked = notes.guardEvents.count { it.status == GuardStatus.BLOCK }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (blocked > 0) Text("Blocked $blocked spoken instruction(s). Review the safety log in Inspector.",
            style = MaterialTheme.typography.bodySmall, color = C.Amber)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            OutlinedButton(onClick = review) { Text("Review & score") }
            if (canUndo) TextButton(onClick = undo) { Text("Undo edit") }
        }
        if (related.isNotEmpty()) DetailPanel("Related pending commitments") {
            related.forEach { HintLine(it) }
            HintLine("Open Library to review changes and listen to the source meeting.")
        }
    }
}

@Composable
internal fun CorrectTaskDialog(task: ActionItem, hints: List<String>, dismiss: () -> Unit, submit: (String, String) -> Unit) {
    var owner by remember(task.id) { mutableStateOf(if (task.isOpen) "" else task.owner) }
    var due by remember(task.id) { mutableStateOf(task.dueDate.takeUnless { it == ActionItem.NO_DATE }.orEmpty()) }
    AlertDialog(onDismissRequest = dismiss, containerColor = C.Card,
        title = { Text("Review follow-up") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HintLine(task.task)
                OutlinedTextField(owner, { owner = it.take(64) }, label = { Text("Owner") }, singleLine = true)
                if (hints.isNotEmpty()) {
                    HintLine("Similar spellings you previously confirmed")
                    hints.forEach { name -> TextButton(onClick = { owner = name }) { Text(name) } }
                }
                OutlinedTextField(due, { due = it.take(64) }, label = { Text("Due date") }, singleLine = true)
                HintLine("Leave unknown details blank. Your correction keeps the original audio and transcript.")
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } },
        confirmButton = { Button(onClick = { submit(owner, due) }) { Text("Review change") } })
}

@Composable
internal fun AudioRetention(days: Int, onChange: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val options = mapOf(0 to "Until deleted", 1 to "24 hours", 7 to "7 days", 30 to "30 days")
    DetailPanel("Recording privacy") {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                HintLine("Keep audio")
                Text(options[days].orEmpty(), color = C.TextPrimary)
            }
            Box {
                TextButton(onClick = { expanded = true }) { Text("Change") }
                DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                    options.forEach { (value, label) ->
                        DropdownMenuItem(text = { Text(label) },
                            onClick = { expanded = false; onChange(value) })
                    }
                }
            }
        }
        HintLine("Audio can contain sensitive details. Expiry runs when the app opens. Written notes stay until you delete the meeting.")
    }
}

@Composable
internal fun PerformanceCard(run: RunMetrics?) {
    DetailPanel("Recording performance") {
        if (run == null) {
            HintLine("Record a meeting to measure latency and battery use on this phone.")
            return@DetailPanel
        }
        fun ms(value: Long?) = value?.let { "$it ms" } ?: "—"
        for ((name, value) in listOf(
            "First live words" to ms(run.firstPartialMs),
            "Final turn lag, p95" to ms(run.p95FinalLagMs),
            "Stop to preview" to ms(run.stopToPreviewMs),
            "Stop to verified notes" to ms(run.stopToNotesMs),
            "Audio on capture" to "%.1f MB".format(Locale.US, run.savedBytes / 1e6),
            "Device drain" to (run.batteryDropPerHour?.let { "%.0f mAh/h".format(Locale.US, it) } ?: "Unavailable")
        )) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = C.TextSecondary)
            Text(value, color = C.TextPrimary, style = MaterialTheme.typography.labelLarge)
        }
        HintLine("${run.inference} · ${run.route}")
        HintLine("Lag starts at the end of each utterance. Drain needs an unplugged run of at least two minutes and a charge counter.")
    }
}

@Composable
internal fun ImpactCard() {
    var editing by rememberSaveable { mutableStateOf(false) }
    var population by rememberSaveable { mutableStateOf("100000000") }
    var adoption by rememberSaveable { mutableStateOf("5") }
    var hours by rememberSaveable { mutableStateOf("2") }
    var rate by rememberSaveable { mutableStateOf("42") }
    var costs by rememberSaveable { mutableStateOf("0") }
    val users = population.toLongOrNull()?.takeIf { it in 0..10_000_000_000L }
    fun valid(field: String, max: Double) = field.toDoubleOrNull()?.takeIf { it in 0.0..max }
    val share = valid(adoption, 100.0)
    val monthly = valid(hours, 744.0)
    val baseline = valid(rate, 100000.0)
    val local = valid(costs, 100000.0)
    DetailPanel("Cloud cost scenario") {
        HintLine("Illustrative assumptions only. Replace them with your usage and contract rates.")
        if (users != null && share != null && monthly != null && baseline != null && local != null) {
            val scenario = ImpactScenario(users, share, monthly, baseline, local)
            Text("₹%,.0f / month".format(Locale.US, scenario.netMonthly),
                style = MaterialTheme.typography.titleLarge, color = C.Amber)
            HintLine("%,.0f users × %.1f%% adoption × %.1f h/month × ₹%.2f per hour after variable costs"
                .format(Locale.US, users.toDouble(), share, monthly, baseline - local))
            HintLine("Gross API spend avoided ₹%,.0f/month. Excludes fixed development and deployment costs."
                .format(Locale.US, scenario.grossMonthly))
        } else HintLine("Check the inputs. Adoption must be 0–100% and hours 0–744.")
        TextButton(onClick = { editing = !editing }) { Text(if (editing) "Close assumptions" else "Edit assumptions") }
        if (editing) {
            ScenarioField("Addressable users", population) { population = it }
            ScenarioField("Adoption (%)", adoption) { adoption = it }
            ScenarioField("Hours per active user / month", hours) { hours = it }
            ScenarioField("Cloud baseline (₹/hour)", rate) { rate = it }
            ScenarioField("Local variable costs (₹/hour)", costs) { costs = it }
        }
    }
}

@Composable
private fun ScenarioField(label: String, value: String, change: (String) -> Unit) {
    OutlinedTextField(value, { input ->
        if (input.length <= 14 && input.all { it.isDigit() || it == '.' }) change(input)
    }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
}
