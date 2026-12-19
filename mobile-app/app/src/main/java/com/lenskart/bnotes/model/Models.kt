package com.lenskart.bnotes.model

import java.util.UUID

/** Shared typed domain contracts across audio, speech, LLM, graph, verifier, guard, and UI. */

enum class Provenance {
    AUDIO_LIVE,
    AUDIO_DIARIZED,
    LLM_EXTRACTED,
    USER_RENAME,
    USER_OVERRIDE,
    VERIFIER_ADJUSTED
}

enum class EdgeStatus {
    ACTIVE,
    DROPPED,
    SUPERSEDED
}

enum class NodeType {
    SPEAKER,
    TOPIC,
    DECISION,
    ACTION_ITEM,
    CONSTRAINT
}

enum class RiskTier {
    LOW,
    HIGH
}

enum class GuardStatus {
    ALLOW,
    WARN,
    BLOCK
}

enum class ApprovalStatus {
    PENDING,
    APPROVED,
    REJECTED
}

data class Utterance(
    val id: String = "utt-${UUID.randomUUID().toString().take(8)}",
    val speakerId: String,
    val speakerLabel: String,
    val text: String,
    val startSec: Double,
    val endSec: Double,
    val rmsBeforeGain: Float = 0f,
    val languageHint: String = "auto",
    val isFinal: Boolean = true,
    val confidence: Float = 0.85f
)

data class DecisionItem(
    val id: String = "dec-${UUID.randomUUID().toString().take(8)}",
    val text: String,
    val evidenceUtteranceId: String = "",
    val evidenceTimestampSec: Double = 0.0,
    val status: EdgeStatus = EdgeStatus.ACTIVE,
    val supersededBy: String? = null,
    val reason: String = "",
    val confidence: Float = 0.85f
)

data class ActionItem(
    val id: String = "act-${UUID.randomUUID().toString().take(8)}",
    val task: String,
    val owner: String = OPEN_OWNER,
    val dueDate: String = NO_DATE,
    val isOpen: Boolean = owner == OPEN_OWNER,
    val isDone: Boolean = false,
    val evidenceUtteranceId: String = "",
    val evidenceTimestampSec: Double = 0.0,
    val status: EdgeStatus = EdgeStatus.ACTIVE,
    val supersededBy: String? = null,
    val confidence: Float = 0.85f,
    val ownerReviewed: Boolean = false
) {
    companion object {
        const val OPEN_OWNER = "Open (Unassigned)"
        const val NO_DATE = "No date set"
    }
}

data class MeetingNotes(
    val meetingId: String,
    val title: String,
    val durationSec: Double,
    val summary: String,
    val decisions: List<DecisionItem>,
    val droppedIdeas: List<DecisionItem>,
    val actionItems: List<ActionItem>,
    val utterances: List<Utterance>,
    val modelUsed: String,
    val processingTimeMs: Long,
    val verifierNotes: List<String> = emptyList(),
    val guardEvents: List<GuardEvent> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val sourceAudioId: String? = null
)

data class GuardEvent(
    val id: String = "grd-${UUID.randomUUID().toString().take(8)}",
    val status: GuardStatus,
    val category: String,
    val utteranceId: String,
    val detail: String,
    val timestampMs: Long = System.currentTimeMillis()
)

data class GraphNode(
    val nodeId: String,
    val nodeType: NodeType,
    val label: String,
    val propertiesJson: String = "{}",
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class GraphEdge(
    val edgeId: String,
    val sourceNode: String,
    val targetNode: String,
    val relation: String,
    val slotKey: String? = null,
    val status: EdgeStatus = EdgeStatus.ACTIVE,
    val supersededBy: String? = null,
    val provenance: Provenance = Provenance.LLM_EXTRACTED,
    val confidence: Float = 0.85f,
    val evidenceTimestampSec: Double = 0.0,
    val timestampMs: Long = System.currentTimeMillis()
)

data class GraphSnapshot(
    val meetingId: String,
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>
) {
    val activeCount: Int get() = edges.count { it.status == EdgeStatus.ACTIVE }
    val droppedCount: Int get() = edges.count { it.status == EdgeStatus.DROPPED }
    val supersededCount: Int get() = edges.count { it.status == EdgeStatus.SUPERSEDED }
}

data class HitlApprovalPacket(
    val approvalId: String = "apr-${UUID.randomUUID().toString().take(8)}",
    val meetingId: String,
    val actionType: String,
    val riskTier: RiskTier,
    val targetLabel: String,
    val dryRunDiff: String,
    val reasonFlagged: String,
    val status: ApprovalStatus = ApprovalStatus.PENDING,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class ModelReadiness(
    val vadReady: Boolean,
    val asrReady: Boolean,
    val diarizationSegReady: Boolean,
    val diarizationEmbReady: Boolean,
    val llmReady: Boolean,
    val modelsDirPath: String
) {
    val allSpeechReady: Boolean get() = vadReady && asrReady
    val allDiarizationReady: Boolean get() = diarizationSegReady && diarizationEmbReady
}

data class TelemetrySnapshot(
    val totalEvents: Int,
    val asrP50Ms: Long,
    val asrP95Ms: Long,
    val summarizeMs: Long,
    val diarizeMs: Long,
    val realtimeFactor: Float,
    val heapUsedMb: Long,
    val cautiousMode: Boolean,
    val regressionCount: Int,
    val estimatedCloudSavedInrPerHour: Float = 42.0f
)

data class OfflineVerification(
    val airplaneModeOn: Boolean,
    val hasNetworkConnection: Boolean,
    val hasInternetPermission: Boolean = false
) {
    // Android can keep Wi-Fi connected in airplane mode.
    val isStrictlyOffline: Boolean get() = !hasInternetPermission && !hasNetworkConnection
}

fun formatTimestamp(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).toInt()
    val m = total / 60
    val s = total % 60
    return "%02d:%02d".format(m, s)
}
