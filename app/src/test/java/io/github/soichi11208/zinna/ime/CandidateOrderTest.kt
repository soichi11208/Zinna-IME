package io.github.soichi11208.zinna.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wanted order is: exact conversions from mozc, then exact ones from the user's dictionaries,
 * then corrections of a mistyped reading, then mozc's predictions, then the dictionaries'
 * predictions.
 */
class CandidateOrderTest {

    @Test
    fun predictionAndOtherCandidateCapsAreIndependent() {
        val raw = (0 until 47).map { MozcSession.Candidate(it, "candidate$it") }
        fun tier(id: Int) = when {
            id < 5 -> CandidateTier.MOZC_PREDICTED
            id < 7 -> CandidateTier.DICTIONARY_PREDICTED
            id == 46 -> CandidateTier.TYPING_CORRECTION
            else -> CandidateTier.MOZC_EXACT
        }
        for (shortInput in listOf(false, true)) {
            val (ordered, focused) = byTier(
                raw, focusedId = 7, preferPredictions = shortInput,
                maxPredictions = 3, maxOtherCandidates = 36, tierOf = ::tier,
            )
            assertEquals(39, ordered.size)
            assertEquals(3, ordered.count { it.id < 7 })
            assertEquals((7 until 43).toList(), ordered.filter { it.id >= 7 }.map { it.id })
            assertEquals(listOf(0, 1, 2), ordered.filter { it.id < 7 }.map { it.id })
            assertEquals(7, ordered[focused].id)
            val (_, removedFocus) = byTier(
                raw, focusedId = 5, preferPredictions = shortInput,
                maxPredictions = 3, maxOtherCandidates = 36, tierOf = ::tier,
            )
            assertEquals(-1, removedFocus)
        }
    }

    @Test
    fun predictionsArePromotedOnlyForOneThroughThreeInputCharacters() {
        assertFalse(prefersPredictions(""))
        for (reading in listOf("で", "でん", "でんわ")) {
            assertTrue(reading, prefersPredictions(reading))
        }
        assertFalse(prefersPredictions("でんわを"))
        assertFalse(prefersPredictions("きょうはてんきがいい"))
        assertTrue(prefersPredictions("𠮷あい"))
        val raw = candidates("一致", "補正", "予測1", "辞書予測", "辞書一致", "予測2")
        val tiers = listOf(
            CandidateTier.MOZC_EXACT, CandidateTier.TYPING_CORRECTION,
            CandidateTier.MOZC_PREDICTED, CandidateTier.DICTIONARY_PREDICTED,
            CandidateTier.DICTIONARY_EXACT, CandidateTier.MOZC_PREDICTED,
        )
        val (ordered, focused) = byTier(raw, focusedId = 0, preferPredictions = true) { tiers[it] }
        assertEquals(listOf("予測1", "予測2", "辞書予測", "一致", "辞書一致", "補正"), ordered.map { it.text })
        assertEquals(3, focused)
    }

    private fun candidates(vararg text: String) =
        text.mapIndexed { i, t -> MozcSession.Candidate(i, t) }

    private fun order(
        raw: List<MozcSession.Candidate>,
        tiers: Map<Int, CandidateTier>,
        focusedId: Int? = null,
    ) = byTier(raw, focusedId) { tiers[it] ?: CandidateTier.MOZC_EXACT }

    @Test
    fun tierIsDecidedByExactnessThenSource() {
        assertEquals(CandidateTier.MOZC_EXACT, CandidateTier.of(exact = true, fromDictionary = false))
        assertEquals(CandidateTier.DICTIONARY_EXACT, CandidateTier.of(exact = true, fromDictionary = true))
        assertEquals(CandidateTier.MOZC_PREDICTED, CandidateTier.of(exact = false, fromDictionary = false))
        assertEquals(
            CandidateTier.DICTIONARY_PREDICTED,
            CandidateTier.of(exact = false, fromDictionary = true),
        )
    }

    @Test
    fun correctionsSitBetweenExactMatchesAndPredictions() {
        assertEquals(
            CandidateTier.TYPING_CORRECTION,
            CandidateTier.of(exact = false, fromDictionary = false, corrected = true),
        )
        assertEquals(
            CandidateTier.TYPING_CORRECTION,
            CandidateTier.of(exact = false, fromDictionary = true, corrected = true),
        )
        // An exact match is never demoted to make room for a correction of the same reading.
        assertEquals(
            CandidateTier.MOZC_EXACT,
            CandidateTier.of(exact = true, fromDictionary = false, corrected = true),
        )
        assertTrue(
            CandidateTier.DICTIONARY_EXACT < CandidateTier.TYPING_CORRECTION &&
                CandidateTier.TYPING_CORRECTION < CandidateTier.MOZC_PREDICTED
        )
    }

    /** All four bands present and arriving in the worst possible order. */
    @Test
    fun bandsComeOutInOrder() {
        val raw = candidates("辞書予測", "mozc予測", "辞書一致", "mozc一致")
        val tiers = mapOf(
            0 to CandidateTier.DICTIONARY_PREDICTED,
            1 to CandidateTier.MOZC_PREDICTED,
            2 to CandidateTier.DICTIONARY_EXACT,
            3 to CandidateTier.MOZC_EXACT,
        )
        val (ordered, _) = order(raw, tiers)
        assertEquals(listOf("mozc一致", "辞書一致", "mozc予測", "辞書予測"), ordered.map { it.text })
    }

    /** The complaint that prompted this: a prediction sitting at the top. */
    @Test
    fun predictionsNeverOutrankAnExactConversion() {
        val raw = candidates("電話番号", "電話", "でんわ")
        val tiers = mapOf(0 to CandidateTier.MOZC_PREDICTED)
        val (ordered, _) = order(raw, tiers)
        assertEquals(listOf("電話", "でんわ", "電話番号"), ordered.map { it.text })
    }

    /** A dictionary word that converts exactly still beats anything merely predicted. */
    @Test
    fun exactDictionaryWordBeatsMozcPrediction() {
        val raw = candidates("予測", "ユーザー語")
        val tiers = mapOf(
            0 to CandidateTier.MOZC_PREDICTED,
            1 to CandidateTier.DICTIONARY_EXACT,
        )
        val (ordered, _) = order(raw, tiers)
        assertEquals(listOf("ユーザー語", "予測"), ordered.map { it.text })
    }

    @Test
    fun orderInsideEachBandIsPreserved() {
        val raw = candidates("アリ", "あり", "有り", "蟻")
        val (ordered, _) = order(raw, emptyMap())
        assertEquals(raw.map { it.text }, ordered.map { it.text })
    }

    @Test
    fun focusFollowsItsCandidateToTheNewIndex() {
        val raw = candidates("電話番号", "電話", "でんわ")
        val (ordered, focused) = order(raw, mapOf(0 to CandidateTier.MOZC_PREDICTED), focusedId = 0)
        assertEquals(2, focused)
        assertEquals("電話番号", ordered[focused].text)
    }

    @Test
    fun noFocusStaysNoFocus() {
        val (_, focused) = order(candidates("あ", "い"), emptyMap())
        assertEquals(-1, focused)
    }

    @Test
    fun emptyAndSingleListsAreHandled() {
        assertEquals(emptyList<MozcSession.Candidate>(), order(emptyList(), emptyMap()).first)
        assertEquals(1, order(candidates("あ"), emptyMap()).first.size)
    }
}
