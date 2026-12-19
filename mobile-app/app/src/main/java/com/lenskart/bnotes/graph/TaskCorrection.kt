package com.lenskart.bnotes.graph

import com.lenskart.bnotes.guard.OfflineGuard
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.MeetingNotes

/** Apply a reviewed correction to a single active assignment. The transcript remains the
 * verbatim evidence. Never replace all mentions of a person or date in the meeting. */
fun MeetingNotes.correctedAction(id: String, owner: String, date: String): MeetingNotes {
    val old = actionItems.singleOrNull { it.id == id && it.status == EdgeStatus.ACTIVE } ?: return this
    val who = owner.trim().ifBlank { ActionItem.OPEN_OWNER }
    val whenDue = date.trim().ifBlank { ActionItem.NO_DATE }
    require(listOf(who, whenDue).all {
        it.length <= 64 && it.none(Char::isISOControl) && OfflineGuard.safeText(it) == it
    })
    val unassigned = who == ActionItem.OPEN_OWNER
    if (old.owner == who && old.dueDate == whenDue && old.isOpen == unassigned) return this
    val label = taskLabel(old)
    val changed = old.copy(
        task = label, owner = who, dueDate = whenDue, isOpen = unassigned,
        ownerReviewed = !unassigned && (old.ownerReviewed || old.owner != who)
    )
    // Replace a whole matching highlight only. Dates or names in unrelated decisions can
    // coincide, and generated summaries are not guaranteed to quote the original task.
    val previousLine = old.highlight()
    val revised = summary.split(Regex("""(?<=[.!?।;])\s+|\n+""")).map { sentence ->
        val plain = sentence.trim().trimEnd('.', '!', '।', ';')
        when {
            plain == previousLine || plain.equals(old.task.trim().trimEnd('.', '!', '।', ';'), true) ||
                taskLabel(old.copy(task = plain)).equals(label, true) -> changed.highlight() + "."
            else -> sentence
        }
    }
    val note = "User reviewed owner and date for $id. Original recording preserved."
    return copy(
        actionItems = actionItems.map { if (it === old) changed else it },
        summary = if (revised.any { it == changed.highlight() + "." }) revised.joinToString(" ") else summary,
        verifierNotes = (verifierNotes + note).distinct()
    )
}

private fun ActionItem.highlight(): String {
    val person = if (isOpen) "Unassigned" else owner
    val deadline = if (dueDate == ActionItem.NO_DATE) "" else ", $dueDate"
    return "${taskLabel(this).replaceFirstChar { it.uppercase() }} ($person$deadline)"
}

/** Inputs are capped at 64 characters and only the most recent reviewed names are compared. */
internal fun spellingDistance(a: String, b: String): Int {
    val row = IntArray(b.length + 1) { it }
    for (i in a.indices) {
        var diagonal = row[0]
        row[0] = i + 1
        for (j in b.indices) {
            val above = row[j + 1]
            row[j + 1] = minOf(above + 1, row[j] + 1, diagonal + if (a[i] == b[j]) 0 else 1)
            diagonal = above
        }
    }
    return row.last()
}
