package com.lenskart.bnotes.speech

/**
 * Confirm raw model channels before they can reserve a display label. Feed one complete file or
 * consecutive batches of finalized frames, with every simultaneous voice in the same batch.
 * A new instance starts a new recording. An unconfirmed tail never creates a speaker on flush.
 */
internal class SpeakerEvidence {
    private val confirmed = mutableSetOf<Int>()
    private val pending = mutableMapOf<Int, Candidate>()
    private var processedUntil = 0.0

    private data class Edge(val time: Double, val id: Int, val change: Int)

    fun accept(spans: List<DiarizationSpan>): List<DiarizationSpan> {
        if (spans.isEmpty()) return emptyList()
        val edges = ArrayList<Edge>(spans.size * 2)
        for ((start, end, id) in spans) {
            if (id < 0 || !start.isFinite() || !end.isFinite()) continue
            val from = maxOf(processedUntil, start)
            if (end <= from) continue
            edges.add(Edge(from, id, 1))
            edges.add(Edge(end, id, -1))
        }
        edges.sortBy { it.time }

        // Between successive edges the set of active voices is constant. Reference counts
        // make duplicated or nested detections of the same voice count as one.
        val active = mutableMapOf<Int, Int>()
        val result = mutableListOf<DiarizationSpan>()
        for (edge in edges) {
            if (edge.time > processedUntil) {
                for (id in active.keys) {
                    val span = DiarizationSpan(processedUntil, edge.time, id)
                    if (id in confirmed) result.add(span)
                    else consider(span, active.size == 1, result)
                }
                processedUntil = edge.time
            }
            val count = active.getOrDefault(edge.id, 0) + edge.change
            if (count == 0) active.remove(edge.id) else active[edge.id] = count
        }
        return result
    }

    private fun consider(span: DiarizationSpan, alone: Boolean, result: MutableList<DiarizationSpan>) {
        val id = span.rawSpeakerId
        val old = pending[id]
        // Missing frames and simultaneous speech both spend the interruption allowance.
        // Never accumulate isolated spikes throughout a meeting or backfill a stale onset.
        if (old != null && span.startSec - old.start - old.exclusive > MAX_BREAK_SEC + EPSILON) {
            pending.remove(id)
        }
        if (!alone && id !in pending) return
        val candidate = pending.getOrPut(id) { Candidate(span.startSec) }
        candidate.spans.add(span)
        if (alone) candidate.exclusive += span.endSec - span.startSec
        if (candidate.exclusive + EPSILON >= MIN_EXCLUSIVE_SEC) {
            confirmed.add(id)
            pending.remove(id)
            // Backfill the qualifying turn without inventing any speech in silent gaps.
            result.addAll(candidate.spans)
        }
    }

    private class Candidate(val start: Double) {
        val spans = mutableListOf<DiarizationSpan>()
        var exclusive = 0.0
    }

    private companion object {
        const val MIN_EXCLUSIVE_SEC = 0.6
        const val MAX_BREAK_SEC = 0.2
        const val EPSILON = 1e-6
    }
}
