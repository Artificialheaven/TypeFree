package com.typefree.ime.ime.predict

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.ime.ImeLogic
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.KeyboardTabMode
import com.typefree.ime.ime.flypy.FlypyCandidate
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates L1 ([StaticPredictor]), L2 ([PredictionStore]), and L3 ([AiSentenceCompleter])
 * predictions, auto-dismiss lifecycle rules, and incognito protection for TypeFree v2.7.
 */
class PredictionCoordinator(
    private val scope: CoroutineScope,
    private val stateFlow: MutableStateFlow<ImeUiState>,
    private val settingsProvider: () -> AppSettings = { AppSettings() },
    private val activeStyleResolver: (packageName: String, inputType: Int) -> ToneStyle = { _, _ ->
        DefaultPresets.defaultStyles().first()
    },
    private val surroundingTextReader: (maxChars: Int) -> String = { "" },
    val predictionStore: PredictionStore = PredictionStore.inMemory(),
    val staticPredictor: StaticPredictor = StaticPredictor(),
    val aiSentenceCompleter: AiSentenceCompleter = AiSentenceCompleter(scope = scope),
    val aiWordPredictor: AiWordPredictor = AiWordPredictor(scope = scope),
    /**
     * Whether local-SLM word prediction can run right now (installed local model / injected
     * test predictor). Kept `false` by default so legacy coordinator unit tests and setups
     * without a local SLM preserve the pure L3 [aiSentenceCompleter] behavior.
     */
    private val aiWordPredictionAvailable: () -> Boolean = { false },
    private val idleDismissMs: Long = IDLE_DISMISS_MS,
    private val maxCandidates: Int = DEFAULT_MAX_CANDIDATES
) {

    @Volatile
    var lastCommittedWord: String? = null
        internal set

    @Volatile
    var secondLastCommittedWord: String? = null
        internal set

    @Volatile
    var isIncognitoMode: Boolean = false
        private set

    private var idleDismissJob: Job? = null

    init {
        // Observe panel / mode transitions on stateFlow so switching tabs or opening
        // Clipboard / ToolPanel automatically exits prediction mode.
        val initial = stateFlow.value
        var lastTab: KeyboardTabMode = initial.tabMode
        var lastClipboard: Boolean = initial.isClipboardOpen
        var lastToolPanel: Boolean = initial.isToolPanelOpen
        var lastChineseMode: Boolean = initial.isFlypyChineseMode
        scope.launch {
            stateFlow.collect { curr ->
                val tabChanged = curr.tabMode != lastTab
                val clipboardOpened = !lastClipboard && curr.isClipboardOpen
                val toolPanelOpened = !lastToolPanel && curr.isToolPanelOpen
                val exitedChinese = lastChineseMode && !curr.isFlypyChineseMode

                lastTab = curr.tabMode
                lastClipboard = curr.isClipboardOpen
                lastToolPanel = curr.isToolPanelOpen
                lastChineseMode = curr.isFlypyChineseMode

                if (tabChanged || clipboardOpened || toolPanelOpened || exitedChinese) {
                    if (curr.predictionCandidates.isNotEmpty() ||
                        curr.postCommitEmojiSuggestions.isNotEmpty() ||
                        curr.aiCompletionSuggestion != null ||
                        curr.aiWordSuggestion != null ||
                        idleDismissJob?.isActive == true ||
                        aiSentenceCompleter.isPending ||
                        aiWordPredictor.isPending
                    ) {
                        onPanelSwitched()
                    } else {
                        secondLastCommittedWord = null
                        lastCommittedWord = null
                    }
                }
            }
        }
    }

    private fun effectiveIncognito(): Boolean {
        return isIncognitoMode ||
            stateFlow.value.isIncognitoMode ||
            predictionStore.isIncognitoMode ||
            settingsProvider().manualIncognitoMode
    }

    private fun isWordPredictionBlocked(): Boolean {
        return effectiveIncognito() || ImeLogic.isPasswordEditorInputType(stateFlow.value.currentInputType)
    }

    fun setIncognitoMode(incognito: Boolean) {
        isIncognitoMode = incognito
        predictionStore.isIncognitoMode = incognito
        if (incognito) {
            secondLastCommittedWord = null
            lastCommittedWord = null
            aiSentenceCompleter.cancel()
            aiWordPredictor.cancel()
            stateFlow.update {
                it.copy(
                    isIncognitoMode = true,
                    aiCompletionSuggestion = null,
                    aiWordSuggestion = null
                )
            }
        } else {
            stateFlow.update {
                it.copy(isIncognitoMode = false)
            }
        }
    }

    /**
     * Merges L2 personal trigrams & bigrams ([PredictionStore]) before L1 static predictions ([StaticPredictor]),
     * deduplicating and excluding self-repetition of [prevWord].
     */
    fun mergePredictions(
        prevWord: String,
        limit: Int = maxCandidates,
        prevPrevWord: String? = secondLastCommittedWord
    ): List<FlypyCandidate> {
        if (limit <= 0) return emptyList()
        val cleanPrev = prevWord.trim()
        if (!PredictionStore.isValidWord(cleanPrev)) return emptyList()

        val l2Words = predictionStore.queryNextWordsWithContext(
            prevPrevWord = prevPrevWord,
            prevWord = cleanPrev,
            limit = limit
        )
        val l1Words = staticPredictor.predictWords(cleanPrev, limit = limit)

        val merged = ArrayList<FlypyCandidate>(limit)
        val seen = HashSet<String>(limit * 2)
        seen.add(cleanPrev) // Exclude self-repetition

        for (w in l2Words) {
            val trimmed = w.trim()
            if (trimmed.isNotEmpty() && PredictionStore.isValidWord(trimmed) && seen.add(trimmed)) {
                merged.add(FlypyCandidate(text = trimmed))
                if (merged.size >= limit) return merged
            }
        }

        for (w in l1Words) {
            val trimmed = w.trim()
            if (trimmed.isNotEmpty() && PredictionStore.isValidWord(trimmed) && seen.add(trimmed)) {
                merged.add(FlypyCandidate(text = trimmed))
                if (merged.size >= limit) return merged
            }
        }

        return merged
    }

    /**
     * Called when a word or symbol is committed from the input engine or prediction bar.
     */
    fun onWordCommitted(committedText: String, isComposing: Boolean = false) {
        aiSentenceCompleter.cancel()
        aiWordPredictor.cancel()
        cancelIdleTimer()

        val trimmed = committedText.trim()
        if (trimmed.isEmpty()) {
            dismissPredictions(resetChain = false)
            return
        }

        // 1. Pure punctuation / symbol input -> break bigram/trigram chain and exit prediction bar immediately
        if (PredictionStore.isPunctuationOrSymbolOnly(trimmed)) {
            onPunctuationCommitted()
            return
        }

        // 2. Word + trailing punctuation (e.g. "你好，" from comma/period top-up) -> record n-gram then break chain
        val leadingWord = trimmed.dropLastWhile { PredictionStore.isPunctuationChar(it) }.trim()
        if (leadingWord.length < trimmed.length) {
            val prev = lastCommittedWord
            val prevPrev = secondLastCommittedWord
            if (!effectiveIncognito() && prev != null && PredictionStore.isValidWord(leadingWord)) {
                predictionStore.recordBigram(prev, leadingWord, isIncognito = false)
                if (prevPrev != null) {
                    predictionStore.recordTrigram(prevPrev, prev, leadingWord, isIncognito = false)
                }
            }
            onPunctuationCommitted()
            return
        }

        // 3. Normal committed word
        val isValid = PredictionStore.isValidWord(trimmed)
        if (isValid) {
            val prev = lastCommittedWord
            val prevPrev = secondLastCommittedWord
            if (!effectiveIncognito() && prev != null) {
                predictionStore.recordBigram(prev, trimmed, isIncognito = false)
                if (prevPrev != null) {
                    predictionStore.recordTrigram(prevPrev, prev, trimmed, isIncognito = false)
                }
            }
            secondLastCommittedWord = prev
            lastCommittedWord = trimmed
        } else {
            secondLastCommittedWord = null
            lastCommittedWord = null
        }

        if (isComposing) {
            stateFlow.update {
                it.copy(
                    predictionCandidates = emptyList(),
                    aiCompletionSuggestion = null,
                    aiWordSuggestion = null
                )
            }
            return
        }

        val settings = settingsProvider()
        val nextPredictions = if (settings.predictionEnabled && isValid) {
            mergePredictions(
                prevWord = trimmed,
                limit = maxCandidates,
                prevPrevWord = secondLastCommittedWord
            )
        } else {
            emptyList()
        }

        stateFlow.update {
            it.copy(
                predictionCandidates = nextPredictions,
                aiCompletionSuggestion = null,
                aiWordSuggestion = null
            )
        }

        // Local-SLM word prediction takes precedence when an installed local model is available;
        // otherwise fall back to the legacy L3 AI sentence completion (cloud or local SLM).
        val runWordPrediction = settings.aiWordPredictionEnabled &&
            aiWordPredictionAvailable() &&
            !isWordPredictionBlocked() &&
            isValid
        val runSentenceCompletion = !runWordPrediction &&
            settings.aiCompletionEnabled &&
            !effectiveIncognito() &&
            isValid
        val surrounding = if (runWordPrediction || runSentenceCompletion) {
            surroundingTextReader(AiSentenceCompleter.MAX_CONTEXT_CHARS)
        } else {
            ""
        }
        val contextWindow = if (surrounding.isNotBlank()) surrounding else trimmed
        val uiSnap = stateFlow.value
        val activeStyle = activeStyleResolver(uiSnap.targetPackage, uiSnap.currentInputType)

        if (runWordPrediction) {
            aiWordPredictor.schedule(
                kind = WordPredictionKind.NEXT_WORD,
                contextBeforeCursor = contextWindow,
                settings = settings,
                activeStyle = activeStyle,
                targetAppName = uiSnap.targetAppName,
                isIncognitoMode = false,
                onResult = { suggestion ->
                    if (!stateFlow.value.isFlypyComposing) {
                        stateFlow.update { curr ->
                            curr.copy(aiCompletionSuggestion = suggestion)
                        }
                        restartIdleTimer()
                    }
                }
            )
        } else if (runSentenceCompletion) {
            aiSentenceCompleter.scheduleCompletion(
                contextBeforeCursor = contextWindow,
                settings = settings,
                activeStyle = activeStyle,
                targetAppName = uiSnap.targetAppName,
                isIncognitoMode = effectiveIncognito(),
                onResult = { suggestion ->
                    if (!stateFlow.value.isFlypyComposing) {
                        stateFlow.update { curr ->
                            curr.copy(aiCompletionSuggestion = suggestion)
                        }
                        if (!suggestion.isNullOrBlank()) {
                            restartIdleTimer()
                        }
                    }
                }
            )
        }

        if (nextPredictions.isNotEmpty() || runWordPrediction || runSentenceCompletion) {
            restartIdleTimer()
        }
    }

    /**
     * Called from [TypingController] after every engine state sync so pinyin current-word
     * prediction follows the composing code (`ni` -> `你`, `nihao` -> `你好`).
     * Schedules a local-SLM request when composing a Chinese pinyin word with `>= 2` letters;
     * otherwise clears any pending/suggested word.
     */
    fun onComposingInputChanged(
        isComposing: Boolean,
        composingCode: String,
        preeditDisplay: String
    ) {
        val settings = settingsProvider()
        val uiSnap = stateFlow.value
        val normalizedCode = AiWordPredictor.normalizePinyinInput(
            composingCode.ifBlank { preeditDisplay }
        )
        val blocked = isWordPredictionBlocked()
        val enabled = isComposing &&
            uiSnap.isFlypyChineseMode &&
            normalizedCode.length >= MIN_PINYIN_CODE_LENGTH &&
            settings.aiWordPredictionEnabled &&
            aiWordPredictionAvailable() &&
            !blocked
        if (!enabled) {
            aiWordPredictor.cancel()
            stateFlow.update {
                if (it.aiWordSuggestion == null) it else it.copy(aiWordSuggestion = null)
            }
            return
        }
        val surrounding = surroundingTextReader(AiWordPredictor.MAX_CONTEXT_CHARS)
        val activeStyle = activeStyleResolver(uiSnap.targetPackage, uiSnap.currentInputType)
        aiWordPredictor.schedule(
            kind = WordPredictionKind.PINYIN_WORD,
            contextBeforeCursor = surrounding,
            pinyinInput = normalizedCode,
            settings = settings,
            activeStyle = activeStyle,
            targetAppName = uiSnap.targetAppName,
            isIncognitoMode = false,
            onResult = { suggestion ->
                val current = stateFlow.value
                if (current.isFlypyComposing &&
                    AiWordPredictor.normalizePinyinInput(
                        current.flypyComposingCode.ifBlank { current.preeditDisplay }
                    ) == normalizedCode
                ) {
                    stateFlow.update { it.copy(aiWordSuggestion = suggestion) }
                }
            }
        )
    }

    /**
     * Cancels pending L3 AI request and 4s idle timer on any new key press.
     */
    fun onUserKeyPressed() {
        aiSentenceCompleter.cancel()
        aiWordPredictor.cancel()
        cancelIdleTimer()
    }

    /**
     * Called when the user enters `isComposing` (starts typing a new code):
     * exits the prediction bar and cancels L3/idle timer while keeping [lastCommittedWord]
     * so the bigram transition can be learned when the new composing word is committed.
     */
    fun onComposingStarted() {
        dismissPredictions(resetChain = false)
    }

    /**
     * Punctuation input immediately exits predictions and breaks the [lastCommittedWord] chain.
     */
    fun onPunctuationCommitted() {
        dismissPredictions(resetChain = true)
    }

    /**
     * Backspace immediately exits predictions and breaks the [lastCommittedWord] chain.
     */
    fun onBackspacePressed() {
        dismissPredictions(resetChain = true)
    }

    /**
     * Switching panels (`selectTabMode`, opening clipboard, opening tool panel) immediately exits predictions.
     */
    fun onPanelSwitched() {
        dismissPredictions(resetChain = true)
    }

    /**
     * Dismisses the prediction bar (`×` button or auto-exit), clearing `predictionCandidates`
     * and `aiCompletionSuggestion` and restoring the 34dp top bar.
     */
    fun dismissPredictions(resetChain: Boolean = false) {
        aiSentenceCompleter.cancel()
        aiWordPredictor.cancel()
        cancelIdleTimer()
        if (resetChain) {
            secondLastCommittedWord = null
            lastCommittedWord = null
        }
        stateFlow.update {
            if (
                it.predictionCandidates.isEmpty() &&
                it.postCommitEmojiSuggestions.isEmpty() &&
                it.aiCompletionSuggestion == null &&
                it.aiWordSuggestion == null
            ) {
                it
            } else {
                it.copy(
                    predictionCandidates = emptyList(),
                    postCommitEmojiSuggestions = emptyList(),
                    aiCompletionSuggestion = null,
                    aiWordSuggestion = null
                )
            }
        }
    }

    /**
     * Ensures the 4-second auto-dismiss idle timer is active (used when post-commit emoji
     * suggestions appear even if text bigram predictions are empty).
     */
    fun ensureIdleDismissTimerRunning() {
        restartIdleTimer()
    }

    /**
     * Clears text predictions and breaks the Chinese n-gram chain while preserving
     * `postCommitEmojiSuggestions` and resetting the 4s idle timer so users can tap
     * multiple consecutive emojis (e.g. `😂😂😂`) before typing again or dismissing.
     */
    fun clearTextPredictionsKeepEmojiAndRestartTimer() {
        aiSentenceCompleter.cancel()
        aiWordPredictor.cancel()
        secondLastCommittedWord = null
        lastCommittedWord = null
        stateFlow.update {
            if (it.predictionCandidates.isEmpty() &&
                it.aiCompletionSuggestion == null &&
                it.aiWordSuggestion == null
            ) {
                it
            } else {
                it.copy(
                    predictionCandidates = emptyList(),
                    aiCompletionSuggestion = null,
                    aiWordSuggestion = null
                )
            }
        }
        restartIdleTimer()
    }

    /**
     * Selects the prediction candidate at [index], advancing the prediction chain to the selected word.
     * Returns the selected word text, or `null` if [index] is out of bounds.
     */
    fun selectPredictionCandidate(index: Int): String? {
        val picked = stateFlow.value.predictionCandidates.getOrNull(index)?.text ?: return null
        onWordCommitted(committedText = picked, isComposing = false)
        return picked
    }

    /**
     * Adopts the full L3 AI completion suggestion and clears the prediction bar.
     * Returns the adopted suggestion text, or `null` if none is present.
     */
    fun selectAiCompletion(): String? {
        val suggestion = stateFlow.value.aiCompletionSuggestion?.takeIf { it.isNotBlank() } ?: return null
        dismissPredictions(resetChain = true)
        return suggestion
    }

    /**
     * Exposed for deterministic testing or timer callback when 4s idle window elapses.
     */
    fun onIdleTimeout() {
        dismissPredictions(resetChain = false)
    }

    private fun restartIdleTimer() {
        cancelIdleTimer()
        if (idleDismissMs <= 0L) return
        idleDismissJob = scope.launch {
            delay(idleDismissMs)
            onIdleTimeout()
        }
    }

    private fun cancelIdleTimer() {
        idleDismissJob?.cancel()
        idleDismissJob = null
    }

    companion object {
        const val IDLE_DISMISS_MS: Long = 4_000L
        const val DEFAULT_MAX_CANDIDATES: Int = 8
        private const val MIN_PINYIN_CODE_LENGTH: Int = 2
    }
}
