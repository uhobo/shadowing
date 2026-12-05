package com.shadowing.app.ui

import androidx.compose.ui.text.font.FontWeight
import com.shadowing.app.tts.HighlightRange
import org.junit.Assert.assertEquals
import org.junit.Test

class SentenceHighlightFormatterTest {

    @Test
    fun test_buildAnnotatedSentence_appliesBoldSpanToCurrentlySpokenWordRange() {
        val sentence = "Practice English while driving."
        // "English" is indices 9..16
        val annotated = SentenceHighlightFormatter.buildAnnotatedSentence(
            sentence = sentence,
            activeRange = HighlightRange(9, 16),
            failedWords = setOf("driving")
        )

        assertEquals(sentence, annotated.text)
        val boldSpans = annotated.spanStyles.filter { it.item.fontWeight == FontWeight.Bold }
        assertEquals(1, boldSpans.size)
        assertEquals(9, boldSpans.first().start)
        assertEquals(16, boldSpans.first().end)
    }

    @Test
    fun test_buildAnnotatedSentence_colorsFailedWordsWithBackgroundAndPassedWordsGreen() {
        val sentence = "He studied thoroughly."
        val annotated = SentenceHighlightFormatter.buildAnnotatedSentence(
            sentence = sentence,
            activeRange = null,
            failedWords = setOf("thoroughly"),
            passedWords = setOf("he", "studied")
        )

        // Failed word "thoroughly." should have red foreground + background highlight
        val failedSpans = annotated.spanStyles.filter { it.item.background != androidx.compose.ui.graphics.Color.Unspecified }
        assertEquals(1, failedSpans.size)
        assertEquals("thoroughly.", sentence.substring(failedSpans.first().start, failedSpans.first().end))

        // Passed words "He" and "studied" should each have a colored span without background highlight
        val passedSpans = annotated.spanStyles.filter { it.item.background == androidx.compose.ui.graphics.Color.Unspecified }
        assertEquals(2, passedSpans.size)
    }

    @Test
    fun test_speechRateAndCountFormatting_snapsCleanlyAndFormatsThousands() {
        assertEquals("1.0x", SentenceHighlightFormatter.formatSpeechRate(1.02f))
        assertEquals("1.05x", SentenceHighlightFormatter.formatSpeechRate(1.03f))
        assertEquals(1.0f, SentenceHighlightFormatter.stepSpeechRate(1.03f, -1), 0.001f)
        assertEquals(1.1f, SentenceHighlightFormatter.stepSpeechRate(1.03f, 1), 0.001f)
        assertEquals("24,130", SentenceHighlightFormatter.formatCount(24130))
    }
}
