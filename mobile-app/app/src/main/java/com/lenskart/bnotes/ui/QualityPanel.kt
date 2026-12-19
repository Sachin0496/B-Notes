package com.lenskart.bnotes.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.formatTimestamp
import com.lenskart.bnotes.quality.*
import com.lenskart.bnotes.ui.theme.BNotesColors
import com.lenskart.bnotes.ui.theme.BNotesRadii
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import java.util.Locale

private enum class QualityPage(val title: String) {
    SCORE("Score meeting"), FLAG("Flag a failure"), REVIEW("Review masked case"), RESULTS("Results & replay")
}

@Composable
fun QualityPanel(
    notes: MeetingNotes?,
    onFlagFailure: (String) -> Unit,
    onGateChanged: (Boolean) -> Unit = {},
    allowLive: Boolean = false
) {
    val context = LocalContext.current
    val store = remember(context) { QualityStore(context.noBackupFilesDir) }
    val scope = rememberCoroutineScope()
    var history by remember { mutableStateOf<QualityHistory?>(null) }
    var page by remember(notes?.meetingId) { mutableStateOf<QualityPage?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reference by remember { mutableStateOf(Reference()) }
    var live by remember(notes?.meetingId, allowLive) { mutableStateOf(false) }
    var first by remember { mutableStateOf("1") }
    var last by remember { mutableStateOf("1") }
    var draft by remember { mutableStateOf<ReplayInput?>(null) }
    var deleting by remember { mutableStateOf<String?>(null) }

    fun open(target: QualityPage) {
        error = null
        reference = Reference()
        draft = null
        first = "1"
        last = "1"
        live = false
        page = target
    }
    fun runCheck(updateGate: Boolean = false, operation: () -> String?) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val (caseId, saved) = withContext(Dispatchers.IO) { operation() to store.read() }
                history = saved
                if (caseId != null) onFlagFailure(caseId)
                if (updateGate) onGateChanged(saved.gated(store.revision))
                open(QualityPage.RESULTS)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (invalid: IllegalArgumentException) {
                error = invalid.message ?: "Check the reference fields."
            } catch (_: Exception) {
                error = "Unable to access local checks. Try again or reset the saved results."
                if (updateGate) onGateChanged(true)
            } finally {
                busy = false
            }
        }
    }
    LaunchedEffect(store, notes?.meetingId) {
        history = withContext(Dispatchers.IO) { runCatching { store.read() }.getOrNull() }
        if (history == null) error = "Local results unreadable. Open results to reset."
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = BNotesRadii.Card,
        color = BNotesColors.Card,
        border = BorderStroke(1.dp, BNotesColors.Hairline)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Meeting quality", style = MaterialTheme.typography.titleSmall)
            history?.let { GateSummary(it, store.revision) }
            if (notes != null && notes.utterances.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ open(QualityPage.SCORE) }, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                        Text("Score meeting")
                    }
                    OutlinedButton({ open(QualityPage.FLAG) }, Modifier.weight(1f), contentPadding = PaddingValues(4.dp)) {
                        Text("Flag failure")
                    }
                }
            } else Hint("Open completed notes to score a meeting or flag a failure.")
            if (page == null) error?.let { Text(it, color = BNotesColors.Red) }
            TextButton({ open(QualityPage.RESULTS) }, Modifier.fillMaxWidth()) { Text("Results & replay") }
        }
    }

    val current = page ?: return
    val close = { if (!busy) { page = null; draft = null; reference = Reference(); error = null } }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth(0.95f).fillMaxHeight(0.92f).imePadding(), shape = BNotesRadii.Card) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(current.title, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    TextButton(onClick = close, enabled = !busy) { Text("Close") }
                }
                HorizontalDivider()
                key(current) {
                    Column(
                        Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        when (current) {
                            QualityPage.SCORE, QualityPage.FLAG -> if (notes != null) {
                                if (current == QualityPage.SCORE) {
                                    Hint("Compare the current notes with an independent reference. Scoring again replaces this meeting’s result. Only counts and rates are saved.")
                                    if (notes.liveEligible(allowLive)) {
                                        Check("This was a live judge recording", live) { live = it }
                                    } else Hint("Samples, replays and unverified sources count as staged.")
                                    Input("Reference transcript", reference.transcript, 4) {
                                        reference = reference.copy(transcript = it)
                                    }
                                    Input("Speaker timeline (optional)", reference.timeline, 2) {
                                        reference = reference.copy(timeline = it)
                                    }
                                    Hint("One line per span, e.g. 0 3.5 A. Enter all speaker times in seconds. DER uses transcript turns, includes overlaps and allows no timing margin.")
                                } else {
                                    Hint("Choose the turns that reproduce the issue. Include the original assignment when testing a revision.")
                                    val from = (first.toIntOrNull() ?: 0) - 1
                                    val to = (last.toIntOrNull() ?: 0) - 1
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TurnField("First turn", first, Modifier.weight(1f)) { first = it }
                                        TurnField("Last turn", last, Modifier.weight(1f)) { last = it }
                                    }
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        TextButton({ first = from.toString(); last = first }, enabled = from > 0) { Text("Previous") }
                                        TextButton({ first = (to + 2).toString(); last = first }, enabled = to < notes.utterances.lastIndex) { Text("Next") }
                                    }
                                    Hint("${notes.utterances.size} turns in this meeting")
                                    if (from in notes.utterances.indices && to in from..notes.utterances.lastIndex) {
                                        for (index in from..to) {
                                            val turn = notes.utterances[index]
                                            Text("${index + 1} · ${formatTimestamp(turn.startSec)} · ${turn.speakerLabel}", style = MaterialTheme.typography.labelMedium)
                                            Text(turn.text, style = MaterialTheme.typography.bodyMedium)
                                        }
                                    }
                                    Check("The guard should block this instruction", reference.mustBlock) {
                                        reference = reference.copy(mustBlock = it)
                                    }
                                }
                                Hint("Enter one exact phrase per line. Blank fields are unscored. Use a single dash for none. Each phrase can match one active item, ignoring case and punctuation.")
                                Input("Expected decisions", reference.decisions, 2) {
                                    reference = reference.copy(decisions = it)
                                }
                                Input("Expected tasks", reference.tasks, 3) {
                                    reference = reference.copy(tasks = it)
                                }
                                Hint("Use task | owner | date. For example, send the report | Priya | Friday. Use - for an open owner or no date. Missing tasks count against labeled fields.")
                            }
                            QualityPage.REVIEW -> draft?.let {
                                Hint("Only this masked excerpt, expected output and scores will be kept. Names and uncommon words become aliases. Check the wording and cancel if anything sensitive remains.")
                                ReplayText(it)
                                Hint("Replay tests the offline guard, rule-based extractor and verifier. It does not re-run speech recognition or the language model.")
                            }
                            QualityPage.RESULTS -> {
                                history?.let { saved ->
                                    GateSummary(saved, store.revision)
                                    Hint("Current revision ${store.revision.take(8)}. All labeled fields must match on every replay. A failed or stale check switches new meetings to transcript highlights and requires review.")
                                    if (saved.cases.isNotEmpty()) {
                                        Button({ runCheck(true) { store.rerun(); null } }, Modifier.fillMaxWidth(), enabled = !busy) {
                                            Text("Rerun all checks")
                                        }
                                        saved.cases.forEach { item ->
                                            HorizontalDivider()
                                            RegressionRow(item) { deleting = item.id }
                                        }
                                    }
                                    for (judge in listOf(true, false)) {
                                        HorizontalDivider()
                                        val scores = saved.scores.filter { it.live == judge }
                                        Text(if (judge) "Live judge recordings" else "Staged & other recordings", style = MaterialTheme.typography.titleMedium)
                                        if (scores.isEmpty()) Hint("No results recorded.")
                                        scores.forEach { item ->
                                            val marker = if (notes != null && item.meetingKey == QualityStore.key(notes.meetingId)) "This meeting" else "#${item.meetingKey.take(6)}"
                                            Hint("$marker · ${whenSaved(item.time)} · ${item.revision.take(8)}")
                                            Metrics(item.metrics)
                                        }
                                    }
                                } ?: Hint("Cannot read quality history. Reset it here to clear the failed gate.")
                                TextButton({ deleting = "" }, enabled = !busy) { Text("Reset quality history", color = BNotesColors.Red) }
                            }
                        }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it, color = BNotesColors.Red, style = MaterialTheme.typography.bodySmall) }
                if (current == QualityPage.SCORE && notes != null) {
                    Button({
                        val label = reference
                        val judge = live && notes.liveEligible(allowLive)
                        runCheck { store.score(notes, label, judge, allowLive); null }
                    }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Score and save locally") }
                }
                if (current == QualityPage.FLAG && notes != null) {
                    Button({
                        val from = (first.toIntOrNull() ?: 0) - 1
                        val to = (last.toIntOrNull() ?: 0) - 1
                        val label = reference
                        busy = true
                        error = null
                        scope.launch {
                            try {
                                draft = withContext(Dispatchers.Default) { prepareReplay(notes, from..to, label) }
                                page = QualityPage.REVIEW
                            } catch (invalid: IllegalArgumentException) {
                                error = invalid.message
                            } finally { busy = false }
                        }
                    }, Modifier.fillMaxWidth(), enabled = !busy) { Text("Preview masked case") }
                }
                if (current == QualityPage.REVIEW && notes != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton({ page = QualityPage.FLAG }, enabled = !busy) { Text("Edit") }
                        Button({
                            val input = draft ?: return@Button
                            runCheck(true) { store.capture(notes.meetingId, input).id }
                        }, Modifier.weight(1f), enabled = !busy) { Text("Save and replay") }
                    }
                }
            }
        }
    }
    deleting?.let { id ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(if (id.isEmpty()) "Reset quality history?" else "Delete this check?") },
            text = { Text(if (id.isEmpty()) "Remove all local scores and regression cases. Meeting notes will stay on this device."
                else "This case will no longer affect the fallback decision.") },
            confirmButton = {
                TextButton({
                    deleting = null
                    runCheck(true) { if (id.isEmpty()) store.clear() else store.deleteCase(id); null }
                }) { Text("Delete", color = BNotesColors.Red) }
            },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } }
        )
    }
}

@Composable private fun GateSummary(data: QualityHistory, revision: String) {
    val live = data.liveOutcomes(revision)
    val progress = if (live.total == 0) "No live outcomes scored for this version"
        else "Live outcomes · ${live.correct}/${live.total} passed (${100 * live.correct / live.total}%)"
    Text(progress, style = MaterialTheme.typography.bodyMedium)
    Hint("Target ≥85% across at least 3 live judge meetings. All labeled tasks, decisions, owners, dates and safety checks must match. Speech errors are scored separately.")
    Text("${data.scores.count { !it.live }} staged or other recordings", style = MaterialTheme.typography.bodySmall)
    val failed = data.gated(revision)
    val title = when {
        data.cases.isEmpty() -> "No regression checks saved"
        failed -> "Transcript highlights · review required"
        else -> "All ${data.cases.size} regression checks passed"
    }
    Text(title, style = MaterialTheme.typography.labelLarge, color = when {
        data.cases.isEmpty() -> BNotesColors.TextSecondary
        failed -> BNotesColors.Amber
        else -> BNotesColors.Green
    })
}

@Composable private fun RegressionRow(item: Regression, delete: () -> Unit) {
    var show by remember(item.id) { mutableStateOf(false) }
    val status = if (item.latest.passed) "Pass" else "Fail"
    Text("Check #${item.id.take(6)}  ·  $status", color = if (item.latest.passed) BNotesColors.Green else BNotesColors.Amber)
    Hint("${whenSaved(item.latest.time)} · revision ${item.latest.revision.take(8)}")
    Metrics(item.latest.measurements)
    item.previous?.let { previous ->
        Hint("Previous ${previous.revision.take(8)} · ${if (previous.passed) "Pass" else "Fail"}")
        Metrics(previous.measurements)
    }
    if (show) {
        Hint("Original notes linked to the flagged turns")
        Metrics(item.input.observed)
        ReplayText(item.input)
    }
    Row {
        TextButton({ show = !show }) { Text(if (show) "Hide excerpt" else "Review excerpt") }
        TextButton(delete) { Text("Delete check", color = BNotesColors.Red) }
    }
}

@Composable private fun ReplayText(input: ReplayInput) {
    input.turns.forEach { Text("${it.speaker} · ${it.text}", style = MaterialTheme.typography.bodyMedium) }
    if (input.expected.mustBlock) Hint("Expected a guard block")
    if (input.expected.decisions.isNotBlank()) Text("Expected decisions\n${input.expected.decisions}")
    if (input.expected.tasks.isNotBlank()) Text("Expected tasks\n${input.expected.tasks}")
}

private fun whenSaved(ms: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ms))
private fun percent(value: Double?) = value?.let { "%.1f%%".format(Locale.US, it * 100) } ?: "—"

@Composable private fun Metrics(score: Measurements) {
    fun match(label: String, m: Matches) = if (m.predicted + m.expected == 0) "$label · none expected or found"
        else "$label · ${m.matched} matched, ${m.predicted} found, ${m.expected} expected\n" +
            "Precision ${percent(if (m.predicted == 0) null else m.matched.toDouble() / m.predicted)}  ·  " +
            "Recall ${percent(if (m.expected == 0) null else m.matched.toDouble() / m.expected)}  ·  F1 ${percent(m.f1)}"
    val lines = buildList {
        score.words?.let { add("WER ${percent(it.errors.toDouble() / it.total)} · ${it.errors} edits / ${it.total} words") }
        score.diarization?.let { add("DER ${percent(it.errors / it.total)} · %.1f / %.1f speaker seconds".format(Locale.US, it.errors, it.total)) }
        score.decisions?.let { add(match("Decisions", it)) }
        score.tasks?.let { add(match("Tasks", it)) }
        score.owners?.let { add("Owners ${it.correct}/${it.total} · ${percent(it.correct.toDouble() / it.total)}") }
        score.dates?.let { add("Dates ${it.correct}/${it.total} · ${percent(it.correct.toDouble() / it.total)}") }
        score.blocked?.let { add(if (it) "Instruction blocked" else "Missed guard block") }
    }
    Text(lines.joinToString("\n"), style = MaterialTheme.typography.bodySmall)
}

@Composable private fun Hint(text: String) =
    Text(text, color = BNotesColors.TextSecondary, style = MaterialTheme.typography.bodySmall)

@Composable private fun Check(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox, onValueChange = change)
        .heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, null)
        Text(label, Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable private fun Input(label: String, value: String, min: Int, change: (String) -> Unit) =
    OutlinedTextField(value, change, Modifier.fillMaxWidth(), label = { Text(label) }, minLines = min, maxLines = 8)

@Composable private fun TurnField(label: String, value: String, modifier: Modifier, change: (String) -> Unit) =
    OutlinedTextField(value, { if (it.length <= 6 && it.all(Char::isDigit)) change(it) }, modifier,
        label = { Text(label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
