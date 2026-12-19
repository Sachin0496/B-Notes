package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance

/** Live and final cluster numbers are independent. Match edited labels by shared
 * speaking time, with at most one final cluster for each provisional speaker. */
fun reconcileSpeakerNames(live: List<Utterance>, refined: List<Utterance>): List<Utterance> {
    val originals = live.associateBy { it.id }
    val durations = mutableMapOf<Pair<String, String>, Double>()
    val names = mutableMapOf<String, String>()
    for (turn in refined) {
        val old = originals[turn.id] ?: continue
        val index = old.speakerId.removePrefix("speaker_").toIntOrNull()
        if (index != null && old.speakerLabel == "Speaker ${index + 1}") continue
        names[old.speakerId] = old.speakerLabel
        val pair = old.speakerId to turn.speakerId
        durations[pair] = durations.getOrDefault(pair, 0.0) + (old.endSec - old.startSec).coerceAtLeast(0.0)
    }
    val used = mutableSetOf<String>()
    val labels = mutableMapOf<String, String>()
    for ((pair, _) in durations.entries.sortedByDescending { it.value }) {
        val (before, after) = pair
        if (after !in labels && used.add(before)) labels[after] = names.getValue(before)
    }
    return refined.map { turn ->
        labels[turn.speakerId]?.let { turn.copy(speakerLabel = it) } ?: turn
    }
}
