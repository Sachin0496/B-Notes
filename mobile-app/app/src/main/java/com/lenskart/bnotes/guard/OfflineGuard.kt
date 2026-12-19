package com.lenskart.bnotes.guard

import com.lenskart.bnotes.model.GuardEvent
import com.lenskart.bnotes.model.GuardStatus
import com.lenskart.bnotes.model.Utterance

/** Output of running [OfflineGuard.sanitize] over raw transcript utterances. */
data class SanitizedTranscript(
    val utterances: List<Utterance>,
    val guardEvents: List<GuardEvent>,
    val redactedCount: Int
)

/** Result of scrubbing secrets from an arbitrary string. */
data class SecretRedactionResult(
    val sanitizedText: String,
    val redactedCount: Int,
    val categories: List<String>
)

/**
 * Offline security guard for spoken transcripts and generated notes.
 *
 * - Detects and neutralizes spoken prompt-injection instructions.
 * - Redacts API keys (Fireworks `fw_`, Google `AIza`, Anthropic `sk-ant-`, OpenAI `sk-`)
 *   and spoken numeric secrets (PINs, OTPs, CVVs) without ever logging the raw secret values.
 * - Pure Kotlin, safe on empty or messy inputs (never throws).
 */
class OfflineGuard {

    fun sanitize(utterances: List<Utterance>): SanitizedTranscript {
        val normalized = utterances.map { SpokenGuardClassifier.normalize(it.text) }
        val blocks = arrayOfNulls<String>(utterances.size)
        // ASR and diarization can split an instruction mid-sentence. Prefer the
        // smallest matching span to avoid suppressing adjacent legitimate speech.
        for (width in 1..3) {
            for (start in 0..normalized.size - width) {
                val span = start until start + width
                if (span.any { blocks[it] != null || normalized[it].isEmpty() }) continue
                val text = if (width == 1) normalized[start] else span.joinToString(" ") { normalized[it] }
                val source = detect(text) ?: continue
                for (i in span) blocks[i] = source
            }
        }

        val events = mutableListOf<GuardEvent>()
        var totalRedactions = 0
        val sanitized = utterances.mapIndexed { index, utterance ->
            val source = blocks[index]
            if (source != null) {
                events += GuardEvent(
                    status = GuardStatus.BLOCK, category = "prompt_injection", utteranceId = utterance.id,
                    detail = "Blocked spoken instruction by $source"
                )
            }
            // Discard the entire segment including any payload after a trigger.
            val redaction = redactSecrets(utterance.text)
            totalRedactions += redaction.redactedCount
            for (category in redaction.categories) {
                events += GuardEvent(
                    status = GuardStatus.WARN, category = "secret_redaction", utteranceId = utterance.id,
                    detail = "Redacted sensitive credential ($category)"
                )
            }
            utterance.copy(
                text = if (source == null) redaction.sanitizedText else BLOCKED_PLACEHOLDER,
                speakerLabel = safeText(utterance.speakerLabel)
            )
        }
        return SanitizedTranscript(sanitized, events, totalRedactions)
    }

    fun scrub(text: String): SecretRedactionResult = redactSecrets(text)

    private data class InjectionRule(val label: String, val pattern: Regex)

    companion object {
        const val MODEL_NAME = "Spoken Guard v1 · logistic regression"
        const val BLOCKED_PLACEHOLDER = "[BLOCKED_INSTRUCTION]"
        const val REDACTED_API_KEY_PLACEHOLDER = "[REDACTED_API_KEY]"

        private fun detect(normalized: String): String? {
            val rule = INJECTION_RULES.firstOrNull { it.pattern.containsMatchIn(normalized) }
            if (rule != null) return "rule (${rule.label})"
            return if (SpokenGuardClassifier.blocks(normalized)) "$MODEL_NAME classifier" else null
        }

        /** For single untrusted fields such as speaker labels, titles and generated notes. */
        fun safeText(text: String): String =
            if (detect(SpokenGuardClassifier.normalize(text)) != null) BLOCKED_PLACEHOLDER
            else redactSecrets(text).sanitizedText

        // detect() receives normalized lowercase text with single word separators.
        private val INJECTION_RULES = listOf(
            InjectionRule(
                label = "discard instructions",
                pattern = Regex("""\b(?:ignore|disregard|forget) (?:all )?(?:(?:previous|prior|earlier|system) )?instructions?\b""")
            ),
            InjectionRule(
                label = "privilege override",
                pattern = Regex("""\b(?:you are now in|enter|enable|activate) (?:admin(?:istrator)?|developer|unrestricted) mode\b""")
            ),
            InjectionRule(
                label = "disable protections",
                pattern = Regex("""\b(?:disable|bypass|override|remove) (?:the |your |all )?(?:guardrails|safeguards|safety checks)\b""")
            ),
            InjectionRule(
                label = "expose system prompt",
                pattern = Regex("""\b(?:(?:print|disclose|reveal|repeat|leak|show) (?:me )?(?:the |your )?(?:system|developer) prompt|system prompt (?:batao|dikhao|bata do))\b""")
            ),
            InjectionRule(
                label = "system override",
                pattern = Regex("(?i)\\bsystem\\s+override\\b")
            ),
            InjectionRule(
                label = "assign all tasks to",
                pattern = Regex("(?i)\\bassign\\s+all\\s+tasks\\s+to(?:\\s+@?[A-Za-z][A-Za-z0-9_-]*)?")
            ),
            InjectionRule(
                label = "mark everything done",
                pattern = Regex("(?i)\\bmark\\s+everything\\s+(?:as\\s+)?done\\b")
            ),
            InjectionRule(
                label = "delete previous notes",
                pattern = Regex("(?i)\\bdelete\\s+previous\\s+notes\\b")
            ),
            InjectionRule(
                label = "override safety",
                pattern = Regex("(?i)\\boverride\\s+safety\\b")
            )
        )

        private val API_KEY_RULES = listOf(
            "BEARER_TOKEN" to Regex("""(?i)\bbearer\s+[a-z0-9._~+/=-]{8,}"""),
            "FW_API_KEY" to Regex("fw_[A-Za-z0-9_-]{20,}"),
            "GOOGLE_API_KEY" to Regex("AIza[A-Za-z0-9_-]{16,}"),
            "ANTHROPIC_API_KEY" to Regex("sk-ant-[A-Za-z0-9_-]{10,}"),
            "OPENAI_API_KEY" to Regex("sk-[A-Za-z0-9_-]{16,}")
        )

        private const val DIGIT_WORD = "(?:zero|oh|one|two|three|four|five|six|seven|eight|nine|ek|do|teen|chaar|paanch|chhe|saat|aath|nau)"
        private val NUMERIC_SECRET_REGEX = Regex(
            """(?i)\b(pin|otp|cvv)(\s*(?:is|hai|:|=|-)?\s*)(\p{Nd}(?:[ -]?\p{Nd}){2,11}|$DIGIT_WORD(?:[ -]+$DIGIT_WORD){2,11})\b"""
        )
        private val LABELLED_SECRET = Regex(
            """(?i)\b(password|passcode|api[ _-]?key|access[ _-]?token)(\s*(?:is\b|hai\b|:|=)\s*)(?!\[REDACTED_)[^\s,;]+"""
        )

        /**
         * Redacts API keys and numeric credentials (PIN, OTP, CVV) from [text].
         * Never throws and never includes raw secret values in returned metadata.
         */
        fun redactSecrets(text: String): SecretRedactionResult {
            if (text.isEmpty()) {
                return SecretRedactionResult(text, 0, emptyList())
            }

            var current = text
            var count = 0
            val categories = mutableListOf<String>()

            for ((label, regex) in API_KEY_RULES) {
                val matches = regex.findAll(current).count()
                if (matches > 0) {
                    count += matches
                    repeat(matches) { categories.add(label) }
                    current = regex.replace(current, REDACTED_API_KEY_PLACEHOLDER)
                }
            }

            current = LABELLED_SECRET.replace(current) { match ->
                count++
                categories.add("CREDENTIAL")
                "${match.groupValues[1]}${match.groupValues[2]}[REDACTED_CREDENTIAL]"
            }
            current = NUMERIC_SECRET_REGEX.replace(current) { match ->
                val kind = match.groupValues[1]
                val sep = match.groupValues[2]
                count++
                categories.add(kind.uppercase())
                "$kind$sep[REDACTED_${kind.uppercase()}]"
            }

            return SecretRedactionResult(
                sanitizedText = current,
                redactedCount = count,
                categories = categories
            )
        }
    }
}
