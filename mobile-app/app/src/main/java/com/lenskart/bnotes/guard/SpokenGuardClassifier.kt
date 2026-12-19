package com.lenskart.bnotes.guard

import java.text.Normalizer

/**
 * Binary logistic regression trained by scripts/train_spoken_guard.py. Features
 * are binary word and adjacent word-pair occurrences, with logits scaled by 100.
 * Fixed overlapping windows keep long ASR segments from diluting a short command.
 */
internal object SpokenGuardClassifier {
    private const val WINDOW = 16
    private const val MIN_LOGIT = 120 // logistic score >= 0.769
    private val formatting = Regex("\\p{Cf}")
    private val separator = Regex("[^\\p{L}\\p{M}\\p{N}]+")

    fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase().replace(formatting, "").replace(separator, " ").trim()

    fun blocks(normalized: String): Boolean {
        val words = normalized.split(' ')
        if (words.size < 3) return false
        val features = HashSet<String>(WINDOW * 2)
        var start = 0
        while (true) {
            val end = minOf(start + WINDOW, words.size)
            features.clear()
            for (i in start until end) {
                features.add(words[i])
                if (i > start) features.add("${words[i - 1]}_${words[i]}")
            }
            val score = SpokenGuardWeights.BIAS + features.sumOf { SpokenGuardWeights.coefficients[it] ?: 0 }
            if (score >= MIN_LOGIT) return true
            if (end == words.size) return false
            start = minOf(start + WINDOW / 2, words.size - WINDOW)
        }
    }
}
