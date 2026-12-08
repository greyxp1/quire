package dev.grey.quire.ui

import android.icu.text.BreakIterator
import androidx.compose.ui.text.TextRange

/** A word picked from reader text, with its sentence for dictionary context. */
data class WordSelection(val word: String, val sentence: String, val chapter: Int, val block: Int, val range: TextRange)

fun wordAt(text: String, offset: Int, chapter: Int, block: Int): WordSelection? {
    if (text.isEmpty()) return null
    val at = offset.coerceIn(0, text.length - 1)
    val words = BreakIterator.getWordInstance().apply { setText(text) }
    val end = words.following(at).takeIf { it != BreakIterator.DONE } ?: text.length
    val start = words.previous().takeIf { it != BreakIterator.DONE } ?: 0
    val word = text.substring(start, end)
    if (word.none { it.isLetterOrDigit() }) return null
    val sentences = BreakIterator.getSentenceInstance().apply { setText(text) }
    val sentenceEnd = sentences.following(at).takeIf { it != BreakIterator.DONE } ?: text.length
    val sentenceStart = sentences.previous().takeIf { it != BreakIterator.DONE } ?: 0
    return WordSelection(word, text.substring(sentenceStart, sentenceEnd).trim(), chapter, block, TextRange(start, end))
}
