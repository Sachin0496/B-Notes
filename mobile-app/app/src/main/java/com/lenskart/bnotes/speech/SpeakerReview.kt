package com.lenskart.bnotes.speech

import com.lenskart.bnotes.model.Utterance

/** Recheck bursts of label changes using the file graph's longer context.
 * Keep stable recordings on the one-pass path. No words, replay times or IDs can change. */
internal fun reviewSpeakerChanges(
    live: List<Utterance>,
    rescore: () -> List<Utterance>
): List<Utterance> {
    fun rapidChanges(turns: List<Utterance>): Int {
        var lastChange = Double.NEGATIVE_INFINITY
        var count = 0
        for (i in 1 until turns.size) {
            if (turns[i].speakerId == turns[i - 1].speakerId) continue
            val at = turns[i].startSec
            if (at - lastChange <= 4.0) count++
            lastChange = at
        }
        return count
    }

    val changes = rapidChanges(live)
    if (changes == 0) return live
    val reviewed = try {
        rescore()
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw e
    } catch (_: Exception) {
        return live
    } catch (_: LinkageError) {
        return live
    }
    if (reviewed.size != live.size || rapidChanges(reviewed) >= changes) return live
    if (reviewed.distinctBy { it.speakerId }.size > live.distinctBy { it.speakerId }.size) return live
    for (i in live.indices) {
        val before = live[i]
        val after = reviewed[i]
        if (before.id != after.id || before.text != after.text ||
            before.startSec != after.startSec || before.endSec != after.endSec) return live
    }
    return reviewed
}
