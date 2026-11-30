package io.github.soichi11208.zinna.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCandidateWindow.CandidateAttribute
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCandidateWindow.CandidateWord

class CandidateReadingTest {
    private fun reading(key: String, content: String = key) =
        CandidateWord.ReadingSegment.newBuilder().setKey(key).setContentKey(content).build()

    @Test
    fun functionalSuffixDoesNotDemoteACompleteContentWord() {
        assertTrue(contentReadingsMatch("むずかしいのだ", listOf(reading("むずかしいのだ", "むずかしい"))))
        // Functional predictions still follow the completed content word's tier. This is not
        // full-candidate equality: neither of these full readings equals the input.
        assertTrue(contentReadingsMatch("でんわ", listOf(reading("でんわを", "でんわ"))))
        assertTrue(contentReadingsMatch("でんわで", listOf(reading("でんわです", "でんわ"))))
        assertFalse(contentReadingsMatch("でんわ", listOf(reading("でんわばんごう"))))
    }

    @Test
    fun everyContentWordIsCheckedAtItsOwnOffset() {
        val phrase = listOf(reading("きょうは", "きょう"), reading("てんきが", "てんき"), reading("いい"))
        assertTrue(contentReadingsMatch("きょうはてんきがいい", phrase))
        assertFalse(contentReadingsMatch("きょうはでんきがいい", phrase))
        assertFalse(contentReadingsMatch("きょうはてんきがわるい", phrase))
        assertFalse(contentReadingsMatch("きょうはてんき", phrase))
        assertFalse(contentReadingsMatch("きょうはてんきがいいから", phrase))
    }

    @Test
    fun typedFunctionalReadingsCannotBeChangedOrSkipped() {
        assertFalse(contentReadingsMatch("きょうもてんき", listOf(reading("きょうは", "きょう"), reading("てんき"))))
        assertFalse(contentReadingsMatch("でんわを", listOf(reading("でんわ"))))
    }

    @Test
    fun contentBeyondTheInputIsStillPredictionEvenWhenFunctionalSuffixFits() {
        assertFalse(contentReadingsMatch("きょうは", listOf(reading("きょうは", "きょう"), reading("はれ"))))
    }

    @Test
    fun classificationUsesNativeSegmentReadingsAndPreservesAllBands() {
        val exact = CandidateWord.newBuilder().setKey("むずかしい")
            .addReadingSegments(reading("むずかしいのだ", "むずかしい"))
        val corrected = CandidateWord.newBuilder().setKey("むずかしいこ")
            .addReadingSegments(reading("むずかしい"))
            .addReadingSegments(reading("こだ", "こ"))
            .addAttributes(CandidateAttribute.TYPING_CORRECTION)
        val input = "むずかしいのだ"
        assertEquals(CandidateTier.MOZC_EXACT, candidateTier(exact.build(), input))
        assertEquals(CandidateTier.TYPING_CORRECTION, candidateTier(corrected.build(), input))
        assertEquals(CandidateTier.DICTIONARY_EXACT,
            candidateTier(exact.addAttributes(CandidateAttribute.USER_DICTIONARY).build(), input))
        assertEquals(CandidateTier.MOZC_PREDICTED,
            candidateTier(corrected.clearAttributes().build(), input))
        assertEquals(CandidateTier.DICTIONARY_PREDICTED,
            candidateTier(corrected.addAttributes(CandidateAttribute.USER_DICTIONARY).build(), input))
        // Matching a focused conversion segment does not depend on the other preedit segments
        // being displayed as kanji or on where that segment appears in the whole composition.
        assertEquals(CandidateTier.MOZC_EXACT,
            candidateTier(CandidateWord.newBuilder().addReadingSegments(reading("てんきが", "てんき")).build(), "てんきが"))
    }

    @Test
    fun missingOrMalformedReadingsCannotProduceAnExactMatch() {
        assertFalse(contentReadingsMatch("", emptyList()))
        assertFalse(contentReadingsMatch("", listOf(reading(""))))
        assertFalse(contentReadingsMatch("あ", listOf(reading("あ", "い"))))
        assertTrue(contentReadingsMatch("かな", listOf(reading("かな", ""))))
    }

    @Test
    fun actualMozcCandidatesKeepMatchingPhrasesAboveChangedReadings() {
        val rows = requireNotNull(javaClass.getResourceAsStream("/candidate-readings.tsv"))
            .bufferedReader().useLines { lines ->
                lines.filter { it.isNotEmpty() && !it.startsWith("#") }
                    .map { it.split('\t') }.toList()
            }
        for ((name, candidates) in rows.groupBy { it[0] }) {
            val input = candidates.first()[1]
            val raw = candidates.map { MozcSession.Candidate(it[2].toInt(), it[3]) }
            val tiers = candidates.associate { row ->
                val word = CandidateWord.newBuilder().setId(row[2].toInt())
                row[4].split(',').filter { it.isNotEmpty() }.forEach {
                    word.addAttributes(CandidateAttribute.forNumber(it.toInt()))
                }
                row.drop(5).chunked(2).forEach { word.addReadingSegments(reading(it[0], it[1])) }
                word.id to candidateTier(word.build(), input)
            }
            val (ordered, _) = byTier(raw, focusedId = null) { tiers.getValue(it) }
            assertEquals(name, CandidateTier.MOZC_EXACT, tiers[0])
            assertEquals(name, 0, ordered.first().id)
            if (name != "conversion") {
                assertEquals(name, CandidateTier.TYPING_CORRECTION, tiers[2])
                assertTrue(name, ordered.indexOfFirst { it.id == 0 } < ordered.indexOfFirst { it.id == 2 })
            } else {
                // The full preedit is 今日は天気がいい; the candidates belong to きょうは alone.
                assertEquals("きょうは", input)
            }
        }
    }
}
