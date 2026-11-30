package io.github.soichi11208.zinna.ime

import android.content.Context
import io.github.soichi11208.zinna.keyboard.InputStyle
import io.github.soichi11208.zinna.mozc.MozcEngine
import org.mozc.android.inputmethod.japanese.protobuf.ProtoConfig.Config
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCandidateWindow.CandidateAttribute
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCandidateWindow.CandidateWord
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.CompositionMode
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.Context as MozcContext
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.Input
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.KeyEvent
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.Output
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.Request
import org.mozc.android.inputmethod.japanese.protobuf.ProtoCommands.SessionCommand

/**
 * Task-level view of a mozc session: sends key events and session commands, and flattens the
 * [Output] proto into the three things the IME actually renders.
 *
 * The [Request] configured here is what tells mozc it is driving a mobile 12-key surface. Getting
 * it wrong is the classic reason a from-scratch mozc client produces desktop-style behaviour on a
 * phone (no mobile prediction, wrong segment sizing), so it is set once at session creation and
 * refreshed whenever the layout's [InputStyle] changes.
 */
class MozcSession(context: Context) {

    private val engine: MozcEngine? = MozcEngine.get(context)

    val isAvailable: Boolean get() = engine != null

    data class State(
        /** Text mozc has finalised; append it to the editor. */
        val committedText: String = "",
        /** Current composition, to be shown underlined. */
        val preedit: String = "",
        /** Caret position within [preedit], in Java chars. */
        val preeditCursor: Int = 0,
        val candidates: List<Candidate> = emptyList(),
        val focusedCandidateIndex: Int = -1,
        /**
         * Whether mozc handled the key at all.
         *
         * False means it declined and expects the client to act — which it does for any key it has
         * no use for in the current state, notably space on an empty composition. Treating that as
         * "nothing to do" silently swallows the keystroke.
         */
        val consumed: Boolean = false,
    ) {
        val hasComposition: Boolean get() = preedit.isNotEmpty()
    }

    data class Candidate(val id: Int, val text: String)

    private companion object {
        const val MAX_PREDICTIONS = 3
        const val MAX_OTHER_CANDIDATES = 36
        /** Fetch room for both groups; their separate caps are applied after classification. */
        const val CANDIDATE_PAGE_SIZE = MAX_PREDICTIONS + MAX_OTHER_CANDIDATES
    }

    private var currentStyle: InputStyle? = null

    /**
     * What the editor looks like around the cursor, handed to mozc with every key.
     *
     * mozc reconstructs history segments from `preceding_text` when a composition starts, and ranks
     * with them — which is how it knows that に after "main" is the particle rather than 二. Without
     * this it converts every phrase from a standing start; see ZinnaImeService.refreshClientContext.
     *
     * It also carries the field type, so mozc can behave itself in a password box.
     */
    var clientContext: MozcContext? = null

    fun applyInputStyle(style: InputStyle) {
        if (style == currentStyle) return
        val engine = engine ?: return
        val request = Request.newBuilder()
            .setSpecialRomanjiTable(
                Request.SpecialRomanjiTable.forNumber(style.mozcTableNumber)
                    ?: Request.SpecialRomanjiTable.DEFAULT_TABLE
            )
            .setZeroQuerySuggestion(true)
            .setMixedConversion(true)
            .setUpdateInputModeFromSurroundingText(false)
            .setAutoPartialSuggestion(true)
            // Fetch a combined page, then keep at most three predictions and 36 other candidates.
            // This does not limit how many candidates the predictor generates internally.
            .setCandidatePageSize(CANDIDATE_PAGE_SIZE)
            .setSpaceOnAlphanumeric(Request.SpaceOnAlphanumeric.SPACE_OR_CONVERT_COMMITTING_COMPOSITION)
            .setCrossingEdgeBehavior(Request.CrossingEdgeBehavior.COMMIT_WITHOUT_CONSUMING)
            // Forgives a missing or stray dakuten/small kana: "かつこう" still finds 学校. Costs
            // nothing extra — it widens an existing dictionary lookup rather than adding one.
            .setKanaModifierInsensitiveConversion(true)
            .build()
        engine.eval(
            Input.newBuilder()
                .setType(Input.CommandType.SET_REQUEST)
                .setRequest(request)
        )
        applyConfig(engine, style)

        // The table alone is not enough. It controls transliteration; the composition mode controls
        // whether mozc runs conversion over the result, so the latin and numeric planes have to be
        // put into HALF_ASCII or they come back with kanji candidates for "abc".
        engine.sendCommand(
            SessionCommand.newBuilder()
                .setType(SessionCommand.CommandType.SWITCH_COMPOSITION_MODE)
                .setCompositionMode(
                    CompositionMode.forNumber(style.mozcCompositionMode) ?: CompositionMode.HIRAGANA
                )
                .build()
        )
        currentStyle = style
    }

    /**
     * Sends one key.
     *
     * [text] is a *romanji-table key*, not the character the user sees. mozc's FLICK_TO_HIRAGANA
     * table is keyed on ASCII — `1` produces あ, `_` produces い, `*` cycles dakuten/small forms —
     * and the table is what implements dakuten cycling and small-kana rules. Sending the kana
     * directly would bypass all of it, so a single ASCII char goes out as `key_code` and lets mozc
     * do the composing.
     *
     * Anything outside ASCII is text we resolved ourselves and mozc has no table entry for (emoji,
     * a symbol run), so it goes out as `key_string` for direct insertion.
     */
    fun sendText(text: String): State? {
        val key = KeyEvent.newBuilder()
        val singleChar = text.length == 1 && text[0].code in 0x20..0x7E
        if (singleChar) {
            key.keyCode = text[0].code
        } else {
            key.keyString = text
        }
        return engine?.sendKey(key.build(), clientContext)?.toState()
    }

    fun sendSpecialKey(specialKey: KeyEvent.SpecialKey): State? =
        engine?.sendKey(KeyEvent.newBuilder().setSpecialKey(specialKey).build(), clientContext)
            ?.toState()

    /**
     * Sets the space width for the layout and turns on the two correction features.
     * Both correction features are AND-ed with the Request flags above and default to off.
     *
     * `use_typing_correction` is what reaches our TypingCorrectionModel: upstream leaves the
     * predictor's typing-correction path in place but ships a stub supplemental model, so on a
     * stock OSS build this flag changes nothing. See
     * patches/0001-rule-based-typing-correction.patch.
     */
    private fun applyConfig(engine: MozcEngine, style: InputStyle) {
        val output = engine.eval(Input.newBuilder().setType(Input.CommandType.GET_CONFIG))
        val builder =
            if (output != null && output.hasConfig()) output.config.toBuilder()
            else Config.newBuilder()
        engine.eval(
            Input.newBuilder()
                .setType(Input.CommandType.SET_CONFIG)
                .setConfig(
                    builder
                        // The number layout uses HIRAGANA for conversion, but its spaces must
                        // stay half-width even when Mozc consumes the key itself.
                        .setSpaceCharacterForm(
                            if (style.fullWidthSpace) Config.FundamentalCharacterForm.FUNDAMENTAL_FULL_WIDTH
                            else Config.FundamentalCharacterForm.FUNDAMENTAL_HALF_WIDTH
                        )
                        .setUseTypingCorrection(true)
                        .setUseKanaModifierInsensitiveConversion(true)
                )
        )
    }

    fun submit(): State? = sendSessionCommand(SessionCommand.CommandType.SUBMIT)

    fun revert(): State? = sendSessionCommand(SessionCommand.CommandType.REVERT)

    fun resetContext(): State? = sendSessionCommand(SessionCommand.CommandType.RESET_CONTEXT)

    /** Pulls the last commit back into a composition so it can be re-converted. */
    fun undo(): State? = sendSessionCommand(SessionCommand.CommandType.UNDO)

    /** Backspace on an empty composition is the editor's problem, not mozc's. */
    fun undoOrRewind(): State? = sendSessionCommand(SessionCommand.CommandType.UNDO_OR_REWIND)

    fun selectCandidate(candidateId: Int): State? = engine?.sendCommand(
        SessionCommand.newBuilder()
            .setType(SessionCommand.CommandType.SUBMIT_CANDIDATE)
            .setId(candidateId)
            .build()
    )?.toState()

    fun highlightCandidate(candidateId: Int): State? = engine?.sendCommand(
        SessionCommand.newBuilder()
            .setType(SessionCommand.CommandType.HIGHLIGHT_CANDIDATE)
            .setId(candidateId)
            .build()
    )?.toState()

    /**
     * Ends any toggle-in-progress. Flick input still needs this: a same-key tap sequence is what
     * mozc uses to cycle characters, and moving the caret must not be absorbed by that cycle.
     */
    fun stopKeyToggling(): State? = sendSessionCommand(SessionCommand.CommandType.STOP_KEY_TOGGLING)

    fun close() {
        engine?.deleteSession()
        currentStyle = null
    }

    private fun sendSessionCommand(type: SessionCommand.CommandType): State? =
        engine?.sendCommand(SessionCommand.newBuilder().setType(type).build())?.toState()

    /**
     * Sorts every displayed candidate into one of [CandidateTier]'s buckets.
     *
     * Three facts come out of `all_candidate_words`, which lists every candidate the engine built:
     * `reading_segments` and `input_key` identify the content readings within the active segment;
     * the legacy `key` is a content reading, not a full input reading. The
     * USER_DICTIONARY attribute marks the ones that came from words the user supplied rather than
     * from the system dictionary, and TYPING_CORRECTION marks a reading the engine believes was
     * mistyped. None of the three is available from the displayed list on its own.
     *
     * A correction carries a different reading too, but it is not a prediction about text still to
     * come — it is a reading of what was already typed, under the belief that a key was missed. It
     * gets a band of its own between the two. Sorting it with the predictions put 漢字 for かゆじ
     * below every literal reading of the typo, 粥じ and 痒じ included, far enough down to be
     * invisible; exempting it from the bands altogether went too far the other way, and 死後の rose
     * to second place for a correctly typed しごと.
     */
    private fun Output.tiersById(): Map<Int, CandidateTier> {
        if (!hasAllCandidateWords()) return emptyMap()
        val tiers = HashMap<Int, CandidateTier>()
        for (word in allCandidateWords.candidatesList) {
            tiers[word.id] = candidateTier(
                word,
                if (allCandidateWords.hasInputKey()) allCandidateWords.inputKey else null,
            )
        }
        return tiers
    }

    private fun Output.toState(): State {
        val preeditText = StringBuilder()
        val inputReading = StringBuilder()
        var cursor = 0
        if (hasPreedit()) {
            preedit.segmentList.forEach {
                preeditText.append(it.value)
                inputReading.append(if (it.hasKey()) it.key else it.value)
            }
            cursor = preedit.cursor
        }

        val raw = if (hasCandidateWindow()) {
            candidateWindow.candidateList.map { Candidate(it.id, it.value) }
        } else {
            emptyList()
        }
        val focusedId = if (hasCandidateWindow() && candidateWindow.hasFocusedIndex()) {
            raw.getOrNull(candidateWindow.focusedIndex)?.id
        } else {
            null
        }

        val tiers = tiersById()
        val (candidates, focused) = byTier(
            raw, focusedId, preferPredictions = prefersPredictions(inputReading.toString()),
            maxPredictions = MAX_PREDICTIONS, maxOtherCandidates = MAX_OTHER_CANDIDATES,
        ) { id ->
            tiers[id] ?: CandidateTier.MOZC_EXACT
        }

        return State(
            committedText = if (hasResult()) result.value else "",
            preedit = preeditText.toString(),
            preeditCursor = cursor.coerceIn(0, preeditText.length),
            candidates = candidates,
            focusedCandidateIndex = focused,
            consumed = consumed,
        )
    }
}

/** Classifies against the active Mozc segment, independently of the displayed preedit. */
internal fun candidateTier(word: CandidateWord, inputKey: String?): CandidateTier {
    val exact = if (inputKey != null && word.readingSegmentsCount > 0) {
        contentReadingsMatch(inputKey, word.readingSegmentsList)
    } else {
        // Legacy/missing metadata cannot establish a match for a differing content reading.
        !word.hasKey()
    }
    return CandidateTier.of(
        exact = exact,
        fromDictionary = word.attributesList.contains(CandidateAttribute.USER_DICTIONARY),
        corrected = word.attributesList.contains(CandidateAttribute.TYPING_CORRECTION),
    )
}

/**
 * Checks each content word at its own input offset, advancing over Mozc's functional-word span.
 * A candidate may predict a particle/auxiliary after an already complete content word, but any
 * additional or changed content reading belongs to the prediction/correction bands. Functional
 * readings already typed must also agree; they cannot be silently replaced or skipped.
 */
internal fun contentReadingsMatch(
    input: String,
    segments: List<CandidateWord.ReadingSegment>,
): Boolean {
    if (segments.isEmpty()) return false
    var offset = 0
    for (segment in segments) {
        val key = segment.key
        val content = segment.contentKey.ifEmpty { key }
        if (key.isEmpty() || !key.startsWith(content)) return false
        val available = input.length - offset
        if (available < content.length ||
            !input.regionMatches(offset, content, 0, content.length)) return false
        val typedLength = minOf(available, key.length)
        if (!input.regionMatches(
                offset + content.length, key, content.length, typedLength - content.length,
            )) return false
        offset += key.length
    }
    return offset >= input.length
}

/**
 * Where a candidate belongs in the strip, best band first.
 *
 * Three questions decide it, in this order. Does the candidate convert exactly what was typed, or is
 * it a prediction about text still to come? Failing that, is it a correction — a reading of what was
 * typed on the belief that a key was missed? And did it come from the system dictionary or from a
 * word the user supplied? Exactness dominates: a guess about an unfinished word is never what
 * someone reaching for a finished one wants, however good the source. A correction sits between the
 * two, because whoever typed cleanly wants none of it and whoever mistyped wants nothing else.
 */
internal enum class CandidateTier {
    MOZC_EXACT,
    DICTIONARY_EXACT,
    TYPING_CORRECTION,
    MOZC_PREDICTED,
    DICTIONARY_PREDICTED;

    companion object {
        fun of(
            exact: Boolean,
            fromDictionary: Boolean,
            corrected: Boolean = false,
        ): CandidateTier = when {
            exact && !fromDictionary -> MOZC_EXACT
            exact -> DICTIONARY_EXACT
            corrected -> TYPING_CORRECTION
            !fromDictionary -> MOZC_PREDICTED
            else -> DICTIONARY_PREDICTED
        }
    }
}



/**
 * Groups the candidates into [CandidateTier] bands, keeping the engine's order inside each.
 * For short input, predictions precede exact conversions; corrections remain below both.
 *
 * A stable partition, not a re-ranking: the order within a band is the product of a language model
 * and this user's own learning, which this has no business second-guessing. All it decides is which
 * band comes first.
 *
 * Split out from the proto handling so the focus arithmetic can be tested — the focused index
 * points at a slot, and once the list is reordered that slot holds something else.
 *
 * @param focusedId the id of the focused candidate, or null when nothing is focused
 * @return the reordered list and the index the focus moved to, or -1 for none
 */
internal fun byTier(
    candidates: List<MozcSession.Candidate>,
    focusedId: Int?,
    preferPredictions: Boolean = false,
    maxPredictions: Int = Int.MAX_VALUE,
    maxOtherCandidates: Int = Int.MAX_VALUE,
    tierOf: (Int) -> CandidateTier,
): Pair<List<MozcSession.Candidate>, Int> {
    val ordered =
        if (candidates.size < 2) candidates
        else candidates.sortedBy {
            val tier = tierOf(it.id)
            if (!preferPredictions) tier.ordinal else when (tier) {
                CandidateTier.MOZC_PREDICTED -> 0
                CandidateTier.DICTIONARY_PREDICTED -> 1
                CandidateTier.MOZC_EXACT -> 2
                CandidateTier.DICTIONARY_EXACT -> 3
                CandidateTier.TYPING_CORRECTION -> 4
            }
        }
    var predictionCount = 0
    var otherCount = 0
    val limited = ordered.filter {
        when (tierOf(it.id)) {
            CandidateTier.MOZC_PREDICTED, CandidateTier.DICTIONARY_PREDICTED ->
                predictionCount++ < maxPredictions
            else -> otherCount++ < maxOtherCandidates
        }
    }
    val focused = focusedId?.let { id -> limited.indexOfFirst { it.id == id } } ?: -1
    return limited to focused
}

/** Count the complete input reading, so a short focused segment of a long phrase is not promoted. */
internal fun prefersPredictions(inputReading: String): Boolean =
    inputReading.codePointCount(0, inputReading.length) in 1..3
