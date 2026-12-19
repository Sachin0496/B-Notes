package com.lenskart.bnotes.graph

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.lenskart.bnotes.model.ActionItem
import com.lenskart.bnotes.model.EdgeStatus
import com.lenskart.bnotes.model.GraphEdge
import com.lenskart.bnotes.model.GraphNode
import com.lenskart.bnotes.model.GraphSnapshot
import com.lenskart.bnotes.model.MeetingNotes
import com.lenskart.bnotes.model.NodeType
import com.lenskart.bnotes.model.Provenance
import com.lenskart.bnotes.model.Utterance
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.util.UUID

/** Immutable audit event stored in `graph_events`. */
data class GraphEventRecord(
    val eventId: Long,
    val meetingId: String,
    val eventType: String,
    val payloadJson: String,
    val timestampMs: Long
)

/** Persistence abstraction so [MeetingContextGraph] runs on SQLite (Android) and in-memory (JVM tests). */
interface GraphStore : Closeable {
    fun <T> transaction(block: () -> T): T
    fun clearMeeting(meetingId: String, includeEvents: Boolean)

    fun upsertMeeting(
        meetingId: String,
        title: String,
        durationSec: Double,
        modelUsed: String,
        createdAtMs: Long
    )

    fun upsertUtterance(meetingId: String, utterance: Utterance)
    fun upsertNode(meetingId: String, node: GraphNode)
    fun upsertEdge(meetingId: String, edge: GraphEdge)
    fun getNodes(meetingId: String): List<GraphNode>
    fun getEdges(meetingId: String): List<GraphEdge>
    fun updateEdgeStatus(
        meetingId: String,
        edgeId: String,
        status: EdgeStatus,
        supersededBy: String?
    )

    fun recordEvent(meetingId: String, eventType: String, payloadJson: String, timestampMs: Long)
    fun getEvents(meetingId: String): List<GraphEventRecord>
    override fun close() {}
}

/** Pure-Kotlin thread-safe in-memory [GraphStore] for JVM unit tests and fallback. */
class InMemoryGraphStore : GraphStore {
    private data class MeetingRow(
        val meetingId: String,
        val title: String,
        val durationSec: Double,
        val modelUsed: String,
        val createdAtMs: Long
    )

    private val meetings = linkedMapOf<String, MeetingRow>()
    private val utterances = linkedMapOf<String, LinkedHashMap<String, Utterance>>()
    private val nodes = linkedMapOf<String, LinkedHashMap<String, GraphNode>>()
    private val edges = linkedMapOf<String, LinkedHashMap<String, GraphEdge>>()
    private val events = linkedMapOf<String, MutableList<GraphEventRecord>>()
    private var nextEventId = 1L

    @Synchronized
    override fun <T> transaction(block: () -> T): T = block()

    @Synchronized
    override fun clearMeeting(meetingId: String, includeEvents: Boolean) {
        meetings.remove(meetingId)
        utterances.remove(meetingId)
        nodes.remove(meetingId)
        edges.remove(meetingId)
        if (includeEvents) events.remove(meetingId)
    }

    @Synchronized
    override fun upsertMeeting(
        meetingId: String,
        title: String,
        durationSec: Double,
        modelUsed: String,
        createdAtMs: Long
    ) {
        meetings[meetingId] = MeetingRow(meetingId, title, durationSec, modelUsed, createdAtMs)
    }

    @Synchronized
    override fun upsertUtterance(meetingId: String, utterance: Utterance) {
        utterances.getOrPut(meetingId) { linkedMapOf() }[utterance.id] = utterance
    }

    @Synchronized
    override fun upsertNode(meetingId: String, node: GraphNode) {
        nodes.getOrPut(meetingId) { linkedMapOf() }[node.nodeId] = node
    }

    @Synchronized
    override fun upsertEdge(meetingId: String, edge: GraphEdge) {
        edges.getOrPut(meetingId) { linkedMapOf() }[edge.edgeId] = edge
    }

    @Synchronized
    override fun getNodes(meetingId: String): List<GraphNode> =
        nodes[meetingId]?.values?.toList() ?: emptyList()

    @Synchronized
    override fun getEdges(meetingId: String): List<GraphEdge> =
        edges[meetingId]?.values?.toList() ?: emptyList()

    @Synchronized
    override fun updateEdgeStatus(
        meetingId: String,
        edgeId: String,
        status: EdgeStatus,
        supersededBy: String?
    ) {
        val meetingEdges = edges[meetingId] ?: return
        val existing = meetingEdges[edgeId] ?: return
        meetingEdges[edgeId] = existing.copy(
            status = status,
            supersededBy = supersededBy
        )
    }

    @Synchronized
    override fun recordEvent(
        meetingId: String,
        eventType: String,
        payloadJson: String,
        timestampMs: Long
    ) {
        events.getOrPut(meetingId) { mutableListOf() }.add(
            GraphEventRecord(
                eventId = nextEventId++,
                meetingId = meetingId,
                eventType = eventType,
                payloadJson = payloadJson,
                timestampMs = timestampMs
            )
        )
    }

    @Synchronized
    override fun getEvents(meetingId: String): List<GraphEventRecord> =
        events[meetingId]?.toList() ?: emptyList()
}

/**
 * Android SQLite WAL-mode [GraphStore].
 *
 * Uses strictly parameterized `?` queries and [ContentValues] — zero string interpolation in SQL.
 */
class SqliteGraphStore(private val dbFile: File) : GraphStore {

    private val db: SQLiteDatabase by lazy {
        dbFile.parentFile?.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).also { database ->
            database.enableWriteAheadLogging()
            createSchema(database)
        }
    }

    override fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    override fun clearMeeting(meetingId: String, includeEvents: Boolean) {
        val args = arrayOf(meetingId)
        for (table in listOf("graph_edges", "graph_nodes", "utterances", "meetings")) {
            db.delete(table, "meeting_id = ?", args)
        }
        if (includeEvents) db.delete("graph_events", "meeting_id = ?", args)
    }

    private fun createSchema(database: SQLiteDatabase) {
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS meetings (
                meeting_id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                duration_sec REAL NOT NULL,
                model_used TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS utterances (
                utterance_id TEXT PRIMARY KEY,
                meeting_id TEXT NOT NULL,
                speaker_id TEXT NOT NULL,
                speaker_label TEXT NOT NULL,
                text TEXT NOT NULL,
                start_sec REAL NOT NULL,
                end_sec REAL NOT NULL,
                language_hint TEXT NOT NULL,
                confidence REAL NOT NULL
            )
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS graph_nodes (
                meeting_id TEXT NOT NULL,
                node_id TEXT NOT NULL,
                node_type TEXT NOT NULL,
                label TEXT NOT NULL,
                properties_json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY (meeting_id, node_id)
            )
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS graph_edges (
                meeting_id TEXT NOT NULL,
                edge_id TEXT NOT NULL,
                source_node TEXT NOT NULL,
                target_node TEXT NOT NULL,
                relation TEXT NOT NULL,
                slot_key TEXT,
                status TEXT NOT NULL,
                superseded_by TEXT,
                provenance TEXT NOT NULL,
                confidence REAL NOT NULL,
                evidence_timestamp_sec REAL NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                PRIMARY KEY (meeting_id, edge_id)
            )
            """.trimIndent()
        )
        database.execSQL(
            """
            CREATE TABLE IF NOT EXISTS graph_events (
                event_id INTEGER PRIMARY KEY AUTOINCREMENT,
                meeting_id TEXT NOT NULL,
                event_type TEXT NOT NULL,
                payload_json TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun upsertMeeting(
        meetingId: String,
        title: String,
        durationSec: Double,
        modelUsed: String,
        createdAtMs: Long
    ) {
        val values = ContentValues().apply {
            put("meeting_id", meetingId)
            put("title", title)
            put("duration_sec", durationSec)
            put("model_used", modelUsed)
            put("created_at_ms", createdAtMs)
        }
        db.insertWithOnConflict("meetings", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun upsertUtterance(meetingId: String, utterance: Utterance) {
        val values = ContentValues().apply {
            // Older installs use a global primary key. Local turn IDs can repeat between meetings.
            put("utterance_id", "$meetingId:${utterance.id}")
            put("meeting_id", meetingId)
            put("speaker_id", utterance.speakerId)
            put("speaker_label", utterance.speakerLabel)
            put("text", utterance.text)
            put("start_sec", utterance.startSec)
            put("end_sec", utterance.endSec)
            put("language_hint", utterance.languageHint)
            put("confidence", utterance.confidence)
        }
        db.insertWithOnConflict("utterances", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun upsertNode(meetingId: String, node: GraphNode) {
        val values = ContentValues().apply {
            put("meeting_id", meetingId)
            put("node_id", node.nodeId)
            put("node_type", node.nodeType.name)
            put("label", node.label)
            put("properties_json", node.propertiesJson)
            put("updated_at_ms", node.updatedAtMs)
        }
        db.insertWithOnConflict("graph_nodes", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun upsertEdge(meetingId: String, edge: GraphEdge) {
        val values = ContentValues().apply {
            put("meeting_id", meetingId)
            put("edge_id", edge.edgeId)
            put("source_node", edge.sourceNode)
            put("target_node", edge.targetNode)
            put("relation", edge.relation)
            put("slot_key", edge.slotKey)
            put("status", edge.status.name)
            put("superseded_by", edge.supersededBy)
            put("provenance", edge.provenance.name)
            put("confidence", edge.confidence)
            put("evidence_timestamp_sec", edge.evidenceTimestampSec)
            put("timestamp_ms", edge.timestampMs)
        }
        db.insertWithOnConflict("graph_edges", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun getNodes(meetingId: String): List<GraphNode> {
        val result = mutableListOf<GraphNode>()
        db.rawQuery(
            "SELECT node_id, node_type, label, properties_json, updated_at_ms FROM graph_nodes WHERE meeting_id = ?",
            arrayOf(meetingId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    GraphNode(
                        nodeId = cursor.getString(0),
                        nodeType = NodeType.valueOf(cursor.getString(1)),
                        label = cursor.getString(2),
                        propertiesJson = cursor.getString(3),
                        updatedAtMs = cursor.getLong(4)
                    )
                )
            }
        }
        return result
    }

    override fun getEdges(meetingId: String): List<GraphEdge> {
        val result = mutableListOf<GraphEdge>()
        db.rawQuery(
            """
            SELECT edge_id, source_node, target_node, relation, slot_key, status,
                   superseded_by, provenance, confidence, evidence_timestamp_sec, timestamp_ms
            FROM graph_edges
            WHERE meeting_id = ?
            """.trimIndent(),
            arrayOf(meetingId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    GraphEdge(
                        edgeId = cursor.getString(0),
                        sourceNode = cursor.getString(1),
                        targetNode = cursor.getString(2),
                        relation = cursor.getString(3),
                        slotKey = if (cursor.isNull(4)) null else cursor.getString(4),
                        status = EdgeStatus.valueOf(cursor.getString(5)),
                        supersededBy = if (cursor.isNull(6)) null else cursor.getString(6),
                        provenance = Provenance.valueOf(cursor.getString(7)),
                        confidence = cursor.getFloat(8),
                        evidenceTimestampSec = cursor.getDouble(9),
                        timestampMs = cursor.getLong(10)
                    )
                )
            }
        }
        return result
    }

    override fun updateEdgeStatus(
        meetingId: String,
        edgeId: String,
        status: EdgeStatus,
        supersededBy: String?
    ) {
        val values = ContentValues().apply {
            put("status", status.name)
            put("superseded_by", supersededBy)
        }
        db.update(
            "graph_edges",
            values,
            "meeting_id = ? AND edge_id = ?",
            arrayOf(meetingId, edgeId)
        )
    }

    override fun recordEvent(
        meetingId: String,
        eventType: String,
        payloadJson: String,
        timestampMs: Long
    ) {
        val values = ContentValues().apply {
            put("meeting_id", meetingId)
            put("event_type", eventType)
            put("payload_json", payloadJson)
            put("timestamp_ms", timestampMs)
        }
        db.insert("graph_events", null, values)
    }

    override fun getEvents(meetingId: String): List<GraphEventRecord> {
        val result = mutableListOf<GraphEventRecord>()
        db.rawQuery(
            "SELECT event_id, meeting_id, event_type, payload_json, timestamp_ms FROM graph_events WHERE meeting_id = ? ORDER BY event_id ASC",
            arrayOf(meetingId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(
                    GraphEventRecord(
                        eventId = cursor.getLong(0),
                        meetingId = cursor.getString(1),
                        eventType = cursor.getString(2),
                        payloadJson = cursor.getString(3),
                        timestampMs = cursor.getLong(4)
                    )
                )
            }
        }
        return result
    }

    override fun close() {
        db.close()
    }
}

/**
 * Current meeting graph with an append-only audit log, active/dropped/superseded edge tracking,
 * and non-destructive mid-meeting / judge revisions.
 */
class MeetingContextGraph(
    private val store: GraphStore = InMemoryGraphStore()
) : Closeable {

    fun deleteMeeting(meetingId: String) = store.transaction {
        store.clearMeeting(meetingId, includeEvents = true)
    }

    /** Replace the current projection as one write. Removed actions, constraints and old speaker
     * names must disappear together. Keep the historical audit events until explicit deletion. */
    fun recordMeeting(notes: MeetingNotes): GraphSnapshot = store.transaction {
        store.clearMeeting(notes.meetingId, includeEvents = false)
        writeMeeting(notes)
    }

    private fun writeMeeting(notes: MeetingNotes): GraphSnapshot {
        val meetingId = notes.meetingId
        store.upsertMeeting(
            meetingId = meetingId,
            title = notes.title,
            durationSec = notes.durationSec,
            modelUsed = notes.modelUsed,
            createdAtMs = notes.createdAtMs
        )

        val topicNodeId = "topic:$meetingId"
        store.upsertNode(
            meetingId,
            GraphNode(
                nodeId = topicNodeId,
                nodeType = NodeType.TOPIC,
                label = notes.title,
                propertiesJson = JSONObject()
                    .put("meeting_id", meetingId)
                    .put("model_used", notes.modelUsed)
                    .toString()
            )
        )

        val seenSpeakers = linkedSetOf<String>()
        for (utterance in notes.utterances) {
            store.upsertUtterance(meetingId, utterance)
            val label = utterance.speakerLabel.ifBlank { utterance.speakerId }.ifBlank { ActionItem.OPEN_OWNER }
            val spkNodeId = speakerNodeId(label)
            if (seenSpeakers.add(spkNodeId)) {
                store.upsertNode(
                    meetingId,
                    GraphNode(
                        nodeId = spkNodeId,
                        nodeType = NodeType.SPEAKER,
                        label = label,
                        propertiesJson = JSONObject().put("speaker_id", utterance.speakerId).toString()
                    )
                )
            }
        }

        // Persist decisions (ACTIVE or SUPERSEDED)
        for (decision in notes.decisions) {
            val decNodeId = "dec:${decision.id}"
            store.upsertNode(
                meetingId,
                GraphNode(
                    nodeId = decNodeId,
                    nodeType = NodeType.DECISION,
                    label = decision.text,
                    propertiesJson = JSONObject()
                        .put("evidence_utterance_id", decision.evidenceUtteranceId)
                        .put("reason", decision.reason)
                        .toString()
                )
            )
            store.upsertEdge(
                meetingId,
                GraphEdge(
                    edgeId = "edge:dec:${decision.id}",
                    sourceNode = topicNodeId,
                    targetNode = decNodeId,
                    relation = if (decision.status == EdgeStatus.SUPERSEDED) "REVISED_DECISION" else "DECIDED",
                    slotKey = "decision:${decision.id}",
                    status = decision.status,
                    supersededBy = decision.supersededBy?.let { "edge:dec:$it" },
                    provenance = if (decision.reason.contains("verifier", ignoreCase = true)) {
                        Provenance.VERIFIER_ADJUSTED
                    } else {
                        Provenance.LLM_EXTRACTED
                    },
                    confidence = decision.confidence,
                    evidenceTimestampSec = decision.evidenceTimestampSec
                )
            )
        }

        // Persist dropped ideas (always DROPPED edges)
        for (dropped in notes.droppedIdeas) {
            val dropNodeId = "drop:${dropped.id}"
            store.upsertNode(
                meetingId,
                GraphNode(
                    nodeId = dropNodeId,
                    nodeType = NodeType.DECISION,
                    label = dropped.text,
                    propertiesJson = JSONObject()
                        .put("evidence_utterance_id", dropped.evidenceUtteranceId)
                        .put("reason", dropped.reason)
                        .toString()
                )
            )
            store.upsertEdge(
                meetingId,
                GraphEdge(
                    edgeId = "edge:drop:${dropped.id}",
                    sourceNode = topicNodeId,
                    targetNode = dropNodeId,
                    relation = "DROPPED_IDEA",
                    slotKey = "dropped:${dropped.id}",
                    status = EdgeStatus.DROPPED,
                    supersededBy = dropped.supersededBy,
                    provenance = Provenance.LLM_EXTRACTED,
                    confidence = dropped.confidence,
                    evidenceTimestampSec = dropped.evidenceTimestampSec
                )
            )
        }

        // Persist action items & owner / due-date constraints
        for (action in notes.actionItems) {
            val effectiveOwner = if (action.isOpen || action.owner.isBlank()) {
                ActionItem.OPEN_OWNER
            } else {
                action.owner
            }
            val ownerNodeId = speakerNodeId(effectiveOwner)
            if (seenSpeakers.add(ownerNodeId)) {
                store.upsertNode(
                    meetingId,
                    GraphNode(
                        nodeId = ownerNodeId,
                        nodeType = NodeType.SPEAKER,
                        label = effectiveOwner,
                        propertiesJson = JSONObject().put("is_open", effectiveOwner == ActionItem.OPEN_OWNER).toString()
                    )
                )
            }

            val actNodeId = "act:${action.id}"
            store.upsertNode(
                meetingId,
                GraphNode(
                    nodeId = actNodeId,
                    nodeType = NodeType.ACTION_ITEM,
                    label = action.task,
                    propertiesJson = JSONObject()
                        .put("owner", effectiveOwner)
                        .put("due_date", action.dueDate)
                        .put("is_open", action.isOpen || effectiveOwner == ActionItem.OPEN_OWNER)
                        .put("is_done", action.isDone)
                        .put("evidence_utterance_id", action.evidenceUtteranceId)
                        .toString()
                )
            )

            store.upsertEdge(
                meetingId,
                GraphEdge(
                    edgeId = "edge:act:${action.id}",
                    sourceNode = ownerNodeId,
                    targetNode = actNodeId,
                    relation = "ASSIGNED_TO",
                    slotKey = "action:${action.id}",
                    status = action.status,
                    supersededBy = action.supersededBy?.let { "edge:act:$it" },
                    provenance = Provenance.LLM_EXTRACTED,
                    confidence = action.confidence,
                    evidenceTimestampSec = action.evidenceTimestampSec
                )
            )

            if (action.dueDate.isNotBlank() && action.dueDate != ActionItem.NO_DATE) {
                val dueNodeId = "due:${action.id}"
                store.upsertNode(
                    meetingId,
                    GraphNode(
                        nodeId = dueNodeId,
                        nodeType = NodeType.CONSTRAINT,
                        label = action.dueDate,
                        propertiesJson = JSONObject().put("constraint_type", "due_date").toString()
                    )
                )
                store.upsertEdge(
                    meetingId,
                    GraphEdge(
                        edgeId = "edge:due:${action.id}",
                        sourceNode = actNodeId,
                        targetNode = dueNodeId,
                        relation = "DUE_ON",
                        slotKey = "due:${action.id}",
                        status = action.status,
                        supersededBy = action.supersededBy?.let { "edge:due:$it" },
                        provenance = Provenance.LLM_EXTRACTED,
                        confidence = action.confidence,
                        evidenceTimestampSec = action.evidenceTimestampSec
                    )
                )
            }
        }

        store.recordEvent(
            meetingId = meetingId,
            eventType = "MEETING_RECORDED",
            payloadJson = JSONObject()
                .put("title", notes.title)
                .put("decisions", notes.decisions.size)
                .put("dropped_ideas", notes.droppedIdeas.size)
                .put("action_items", notes.actionItems.size)
                .toString(),
            timestampMs = System.currentTimeMillis()
        )

        return snapshot(meetingId)
    }

    /**
     * Applies a mid-meeting / judge revision without deleting history.
     * Conflicting ACTIVE edges matching [oldTarget] are marked [EdgeStatus.SUPERSEDED]
     * with `supersededBy` pointing to the new revision edge.
     */
    fun applyJudgeRevision(
        meetingId: String,
        oldTarget: String,
        newTarget: String,
        relation: String = "DECIDED",
        timestampSec: Double = 0.0
    ): GraphSnapshot {
        val nowMs = System.currentTimeMillis()
        val nodesById = store.getNodes(meetingId).associateBy { it.nodeId }
        val normalizedOld = oldTarget.trim().lowercase()

        val topicNodeId = nodesById.values.firstOrNull { it.nodeType == NodeType.TOPIC }?.nodeId
            ?: "topic:$meetingId"
        if (!nodesById.containsKey(topicNodeId)) {
            store.upsertNode(
                meetingId,
                GraphNode(
                    nodeId = topicNodeId,
                    nodeType = NodeType.TOPIC,
                    label = meetingId
                )
            )
        }

        val newNodeId = "rev:${slug(newTarget)}-${UUID.randomUUID().toString().take(6)}"
        val newEdgeId = "edge:rev:${UUID.randomUUID().toString().take(8)}"

        val conflictingEdges = store.getEdges(meetingId).filter { edge ->
            if (edge.status != EdgeStatus.ACTIVE) return@filter false
            val targetLabel = nodesById[edge.targetNode]?.label?.lowercase().orEmpty()
            val slot = edge.slotKey?.lowercase().orEmpty()
            edge.targetNode.equals(oldTarget, ignoreCase = true) ||
                (normalizedOld.isNotEmpty() && targetLabel.contains(normalizedOld)) ||
                (normalizedOld.isNotEmpty() && slot.contains(normalizedOld))
        }

        store.upsertNode(
            meetingId,
            GraphNode(
                nodeId = newNodeId,
                nodeType = NodeType.DECISION,
                label = newTarget.trim(),
                propertiesJson = JSONObject()
                    .put("replaces", oldTarget.trim())
                    .put("provenance", Provenance.USER_OVERRIDE.name)
                    .toString(),
                updatedAtMs = nowMs
            )
        )

        val inheritedSlot = conflictingEdges.firstOrNull()?.slotKey ?: "rev:${slug(relation)}"
        store.upsertEdge(
            meetingId,
            GraphEdge(
                edgeId = newEdgeId,
                sourceNode = conflictingEdges.firstOrNull()?.sourceNode ?: topicNodeId,
                targetNode = newNodeId,
                relation = relation,
                slotKey = inheritedSlot,
                status = EdgeStatus.ACTIVE,
                supersededBy = null,
                provenance = Provenance.USER_OVERRIDE,
                confidence = 1.0f,
                evidenceTimestampSec = timestampSec,
                timestampMs = nowMs
            )
        )

        val supersededIds = JSONArray()
        for (oldEdge in conflictingEdges) {
            store.updateEdgeStatus(
                meetingId = meetingId,
                edgeId = oldEdge.edgeId,
                status = EdgeStatus.SUPERSEDED,
                supersededBy = newEdgeId
            )
            supersededIds.put(oldEdge.edgeId)
        }

        store.recordEvent(
            meetingId = meetingId,
            eventType = "JUDGE_REVISION",
            payloadJson = JSONObject()
                .put("old_target", oldTarget.trim())
                .put("new_target", newTarget.trim())
                .put("relation", relation)
                .put("new_edge_id", newEdgeId)
                .put("superseded_edge_ids", supersededIds)
                .put("timestamp_sec", timestampSec)
                .toString(),
            timestampMs = nowMs
        )

        return snapshot(meetingId)
    }

    fun snapshot(meetingId: String): GraphSnapshot = GraphSnapshot(
        meetingId = meetingId,
        nodes = store.getNodes(meetingId),
        edges = store.getEdges(meetingId)
    )

    fun events(meetingId: String): List<GraphEventRecord> = store.getEvents(meetingId)

    override fun close() {
        store.close()
    }

    private fun speakerNodeId(label: String): String =
        if (label == ActionItem.OPEN_OWNER) "spk:open_unassigned" else "spk:${slug(label)}"

    private fun slug(value: String): String {
        val cleaned = value.lowercase().trim()
            .replace(Regex("[^a-z0-9\\p{L}]+"), "_")
            .trim('_')
        return cleaned.ifEmpty { "item" }.take(40)
    }
}
