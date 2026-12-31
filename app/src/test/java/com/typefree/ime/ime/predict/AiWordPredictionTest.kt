package com.typefree.ime.ime.predict

import android.text.InputType
import android.view.inputmethod.InputConnection
import com.typefree.core.offline.LocalModelSlot
import com.typefree.core.offline.OfflineMode
import com.typefree.core.offline.OfflineModelCatalog
import com.typefree.ime.data.AppRepository
import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.HistoryRetention
import com.typefree.ime.data.InputScheme
import com.typefree.ime.data.OfflineModelConfig
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.ime.ImeHostCallbacks
import com.typefree.ime.ime.ImeUiState
import com.typefree.ime.ime.KeyboardTabMode
import com.typefree.ime.ime.TypingController
import com.typefree.ime.ime.UndoSnapshot
import com.typefree.ime.ime.engine.EngineResult
import com.typefree.ime.ime.engine.EngineState
import com.typefree.ime.ime.engine.FlypyInputEngine
import com.typefree.ime.ime.engine.InputEngine
import com.typefree.ime.ime.engine.KeyInput
import com.typefree.ime.ime.flypy.FlypyDictionary
import com.typefree.ime.ime.flypy.FlypyEngine
import com.typefree.ime.localai.GenRequest
import com.typefree.ime.localai.ILocalAiService
import com.typefree.ime.localai.ITokenCallback
import com.typefree.ime.localai.LocalAiServiceClient
import com.typefree.ime.localai.LocalModelRegistry
import com.typefree.ime.localai.LocalModelRuntimeBridge
import com.typefree.ime.localai.RuntimeMetrics
import com.typefree.ime.network.AiPipelineEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests for local on-device SLM word prediction:
 * - pinyin current-word prediction (`nihao` -> `你好`) while composing
 * - next-word prediction from committed context (`我今天很` -> `开心`)
 * - output cleanup, debounce/cache, incognito/password blocking, legacy fallback
 */
class AiWordPredictionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val defaultStyle: ToneStyle = DefaultPresets.defaultStyles().first()

    private val local08bSettings = AppSettings(
        inputScheme = InputScheme.FLYPY_TABLE,
        predictionEnabled = true,
        aiWordPredictionEnabled = true,
        offlineConfig = OfflineModelConfig(
            mode = OfflineMode.OFFLINE_ONLY,
            slmSlotOn = true,
            selectedSlmModelId = OfflineModelCatalog.ID_SLM_CORE_0_8B
        )
    )

    // =========================================================================
    // 1. Output cleanup & pinyin normalization
    // =========================================================================

    @Test
    fun `cleanWordSuggestion strips context overlap, quotes, prefixes and pinyin echo`() {
        // Next-word completion: model repeats the context tail -> keep only the new word
        assertEquals(
            "开心",
            AiWordPredictor.cleanWordSuggestion("我今天很开心", contextBeforeCursor = "我今天很")
        )
        assertEquals(
            "开心",
            AiWordPredictor.cleanWordSuggestion("开心", contextBeforeCursor = "我今天很")
        )
        assertEquals(
            "开心",
            AiWordPredictor.cleanWordSuggestion("下一个词：开心", contextBeforeCursor = "我今天很")
        )
        assertEquals(
            "开心",
            AiWordPredictor.cleanWordSuggestion("「开心。」", contextBeforeCursor = "我今天很")
        )
        assertEquals(
            "开心",
            AiWordPredictor.cleanWordSuggestion("Output: 开心", contextBeforeCursor = "我今天很")
        )

        // Pinyin word completion: model echoes pinyin before the Chinese word
        assertEquals("你好", AiWordPredictor.cleanWordSuggestion("nihao 你好", pinyinInput = "nihao"))
        assertEquals("你好", AiWordPredictor.cleanWordSuggestion("nǐ hǎo 你好", pinyinInput = "nihao"))
        assertEquals("你好", AiWordPredictor.cleanWordSuggestion("你好", pinyinInput = "niha"))

        // Rejections / caps
        assertEquals("", AiWordPredictor.cleanWordSuggestion(""))
        assertEquals("", AiWordPredictor.cleanWordSuggestion("   \n  "))
        assertEquals("", AiWordPredictor.cleanWordSuggestion("[EMPTY]"))
        assertEquals("", AiWordPredictor.cleanWordSuggestion("hello world"))
        assertEquals("", AiWordPredictor.cleanWordSuggestion("你好", forbidText = "你好"))
        // Full echo of context leaves nothing new
        assertEquals(
            "",
            AiWordPredictor.cleanWordSuggestion("我今天很", contextBeforeCursor = "我今天很")
        )
        assertEquals("一二三四五六", AiWordPredictor.cleanWordSuggestion("一二三四五六七八九"))
    }

    @Test
    fun `normalizePinyinInput tolerates spaces, apostrophes, caps and digits`() {
        assertEquals("nihao", AiWordPredictor.normalizePinyinInput("Ni Hao"))
        assertEquals("ni'hao", AiWordPredictor.normalizePinyinInput("ni'hao"))
        assertEquals("nihao", AiWordPredictor.normalizePinyinInput("Nihao123"))
        assertEquals("nihao", AiWordPredictor.normalizePinyinInput("''nihao''"))
        assertEquals("", AiWordPredictor.normalizePinyinInput("   "))
        assertEquals(
            AiWordPredictor.MAX_PINYIN_CHARS,
            AiWordPredictor.normalizePinyinInput("a".repeat(70)).length
        )
    }

    // =========================================================================
    // 2. AiWordPredictor: debounce, cancel, cache, gating
    // =========================================================================

    @Test
    fun `AiWordPredictor debounces, cancels on new keystroke, caches hits and respects gating`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val calls = AtomicInteger(0)
            val predictor = AiWordPredictor(
                scope = scope,
                debounceMs = 150L,
                executor = { kind, _, _, _, _, _ ->
                    calls.incrementAndGet()
                    when (kind) {
                        WordPredictionKind.PINYIN_WORD -> Result.success("nihao 你好")
                        WordPredictionKind.NEXT_WORD -> Result.success("我今天很开心")
                    }
                }
            )
            assertEquals(380L, AiWordPredictor.DEBOUNCE_MS)

            // 1. Keystroke inside debounce window cancels the request
            var received: String? = null
            predictor.schedule(
                kind = WordPredictionKind.PINYIN_WORD,
                contextBeforeCursor = "在吗",
                pinyinInput = "nihao",
                settings = local08bSettings,
                activeStyle = defaultStyle,
                onResult = { received = it }
            )
            assertTrue(predictor.isPending)
            delay(50L)
            predictor.cancel()
            delay(200L)
            assertEquals(0, calls.get())
            assertNull(received)

            // 2. Letting debounce elapse triggers exactly one execution and cleans the output
            val job = predictor.schedule(
                kind = WordPredictionKind.PINYIN_WORD,
                contextBeforeCursor = "在吗",
                pinyinInput = "nihao",
                settings = local08bSettings,
                activeStyle = defaultStyle,
                onResult = { received = it }
            )
            assertNotNull(job)
            job?.join()
            assertEquals("你好", received)
            assertEquals(1, calls.get())
            assertEquals(1, predictor.cacheSize())

            // 3. Re-querying the same pinyin hits the cache without another execution
            var cached: String? = null
            val cachedJob = predictor.schedule(
                kind = WordPredictionKind.PINYIN_WORD,
                contextBeforeCursor = "在吗",
                pinyinInput = "nihao",
                settings = local08bSettings,
                activeStyle = defaultStyle,
                onResult = { cached = it }
            )
            assertNull(cachedJob)
            assertEquals("你好", cached)
            assertEquals(1, calls.get())

            // 4. Next-word completion strips the repeated context
            var next: String? = null
            predictor.schedule(
                kind = WordPredictionKind.NEXT_WORD,
                contextBeforeCursor = "我今天很",
                settings = local08bSettings,
                activeStyle = defaultStyle,
                onResult = { next = it }
            )?.join()
            assertEquals("开心", next)

            // 5. Feature disabled / incognito never executes
            val disabledSettings = local08bSettings.copy(aiWordPredictionEnabled = false)
            assertNull(
                predictor.schedule(
                    kind = WordPredictionKind.PINYIN_WORD,
                    contextBeforeCursor = "",
                    pinyinInput = "nihao",
                    settings = disabledSettings,
                    activeStyle = defaultStyle,
                    onResult = {}
                )
            )
            assertNull(
                predictor.schedule(
                    kind = WordPredictionKind.PINYIN_WORD,
                    contextBeforeCursor = "",
                    pinyinInput = "nihao",
                    settings = local08bSettings,
                    activeStyle = defaultStyle,
                    isIncognitoMode = true,
                    onResult = {}
                )
            )
            delay(100L)
            assertEquals(2, calls.get())
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // 3. PredictionCoordinator: local word prediction precedence + legacy fallback
    // =========================================================================

    @Test
    fun `PredictionCoordinator schedules next-word and pinyin predictions when word predictor is available`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val state = MutableStateFlow(
                ImeUiState(tabMode = KeyboardTabMode.QWERTY, isFlypyChineseMode = true)
            )
            val predictor = AiWordPredictor(
                scope = scope,
                debounceMs = 0L,
                executor = { kind, _, _, _, _, _ ->
                    when (kind) {
                        WordPredictionKind.PINYIN_WORD -> Result.success("你好")
                        WordPredictionKind.NEXT_WORD -> Result.success("我今天很开心")
                    }
                }
            )
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = state,
                settingsProvider = {
                    AppSettings(
                        predictionEnabled = true,
                        aiWordPredictionEnabled = true,
                        aiCompletionEnabled = false
                    )
                },
                predictionStore = PredictionStore.inMemory(),
                staticPredictor = StaticPredictor(),
                aiWordPredictor = predictor,
                aiWordPredictionAvailable = { true },
                idleDismissMs = 60_000L
            )

            // Committed context "我今天很" -> next word "开心" flows into the AI chip slot
            coordinator.onWordCommitted("我今天很")
            assertEquals("开心", state.value.aiCompletionSuggestion)

            // Tapping the chip clears the suggestion
            assertEquals("开心", coordinator.selectAiCompletion())
            assertNull(state.value.aiCompletionSuggestion)

            // Composing pinyin "nihao" -> current-word suggestion "你好" in the pinyin strip slot
            state.update { it.copy(flypyComposingCode = "nihao", preeditDisplay = "nihao") }
            coordinator.onComposingInputChanged(
                isComposing = true,
                composingCode = "nihao",
                preeditDisplay = "nihao"
            )
            assertEquals("你好", state.value.aiWordSuggestion)

            // Ending composition clears the pinyin suggestion
            coordinator.onComposingInputChanged(
                isComposing = false,
                composingCode = "",
                preeditDisplay = ""
            )
            assertNull(state.value.aiWordSuggestion)

            // Pinyin input shorter than 2 letters never triggers a prediction
            coordinator.onComposingInputChanged(true, "n", "n")
            assertNull(state.value.aiWordSuggestion)

            // Incognito blocks both pinyin and next-word predictions
            state.update { it.copy(flypyComposingCode = "", preeditDisplay = "") }
            coordinator.setIncognitoMode(true)
            state.update { it.copy(flypyComposingCode = "nihao", preeditDisplay = "nihao") }
            coordinator.onComposingInputChanged(true, "nihao", "nihao")
            assertNull(state.value.aiWordSuggestion)
            state.update { it.copy(flypyComposingCode = "", preeditDisplay = "") }
            coordinator.onWordCommitted("我今天很")
            assertNull(state.value.aiCompletionSuggestion)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `PredictionCoordinator keeps legacy aiCompletionEnabled sentence path when no local word predictor`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val state = MutableStateFlow(
                ImeUiState(tabMode = KeyboardTabMode.QWERTY, isFlypyChineseMode = true)
            )
            val legacyCompleter = AiSentenceCompleter(
                scope = scope,
                debounceMs = 0L,
                executor = { _, _, _, _ -> Result.success("顺祝商祺") }
            )
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = state,
                settingsProvider = {
                    AppSettings(
                        predictionEnabled = true,
                        aiCompletionEnabled = true,
                        aiWordPredictionEnabled = true
                    )
                },
                predictionStore = PredictionStore.inMemory(),
                staticPredictor = StaticPredictor(),
                aiSentenceCompleter = legacyCompleter,
                // Default aiWordPredictionAvailable = { false } -> legacy L3 path must run.
                idleDismissMs = 60_000L
            )
            coordinator.onWordCommitted("感谢您的支持")
            assertEquals("顺祝商祺", state.value.aiCompletionSuggestion)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `PredictionCoordinator blocks pinyin prediction in password fields`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val passwordState = MutableStateFlow(
                ImeUiState(
                    tabMode = KeyboardTabMode.QWERTY,
                    isFlypyChineseMode = true,
                    currentInputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                )
            )
            val calls = AtomicInteger(0)
            val predictor = AiWordPredictor(
                scope = scope,
                debounceMs = 0L,
                executor = { _, _, _, _, _, _ ->
                    calls.incrementAndGet()
                    Result.success("你好")
                }
            )
            val coordinator = PredictionCoordinator(
                scope = scope,
                stateFlow = passwordState,
                settingsProvider = {
                    AppSettings(predictionEnabled = true, aiWordPredictionEnabled = true)
                },
                predictionStore = PredictionStore.inMemory(),
                staticPredictor = StaticPredictor(),
                aiWordPredictor = predictor,
                aiWordPredictionAvailable = { true },
                idleDismissMs = 60_000L
            )
            passwordState.update { it.copy(flypyComposingCode = "nihao", preeditDisplay = "nihao") }
            coordinator.onComposingInputChanged(true, "nihao", "nihao")
            delay(30L)
            assertEquals(0, calls.get())
            assertNull(passwordState.value.aiWordSuggestion)
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // 4. AiPipelineEngine local-only path with FakeLocalAiService
    // =========================================================================

    @Test
    fun `AiPipelineEngine local word prediction uses installed SLM, sends prompts and cleans output`() = runBlocking {
        val svc = CapturingLocalAiService()
        val client = LocalAiServiceClient.createForTesting(serviceProvider = { svc })
        val fakeBridge = object : LocalModelRuntimeBridge {
            override val isServiceAlive: StateFlow<Boolean> = MutableStateFlow(true)
            override suspend fun unloadSlot(slot: LocalModelSlot) = Unit
            override suspend fun unloadAll() = Unit
            override suspend fun probeModel(slot: LocalModelSlot, modelId: String, dirPath: String): Result<Unit> =
                Result.success(Unit)
        }
        val registry = LocalModelRegistry(
            rootDir = tempFolder.newFolder("local_models_words"),
            runtimeBridge = fakeBridge,
            availableBytesProvider = { 20L * 1024L * 1024L * 1024L },
            slmEngineAvailableProvider = { true }
        )
        registry.installModel(OfflineModelCatalog.ID_SLM_CORE_0_8B)
        val engine = AiPipelineEngine(localAiClient = client, localModelRegistry = registry)

        assertTrue(engine.hasLocalWordModel(local08bSettings))

        // 1. Next word: context "我今天很" + model echo "我今天很开心" -> "开心"
        svc.response = "我今天很开心"
        assertEquals(
            "开心",
            engine.completeNextWord(local08bSettings, defaultStyle, "我今天很").getOrThrow()
        )
        val nextReq = svc.requests.last()
        assertEquals("next_word", nextReq.taskName)
        assertTrue(nextReq.userPrompt.contains("我今天很"))
        assertTrue(nextReq.systemPrompt.contains("next_word"))
        assertEquals(8, nextReq.maxTokens)

        // 2. Pinyin word: "nihao" + model echo "nihao 你好" -> "你好"
        svc.response = "nihao 你好"
        assertEquals(
            "你好",
            engine.completePinyinWord(local08bSettings, defaultStyle, "在吗", "nihao").getOrThrow()
        )
        val pinyinReq = svc.requests.last()
        assertEquals("pinyin_word", pinyinReq.taskName)
        assertTrue(pinyinReq.userPrompt.contains("nihao"))
        assertTrue(pinyinReq.systemPrompt.contains("pinyin_word"))
        assertTrue(svc.requests.size >= 2)

        // 3. Without an installed local SLM: no availability and empty (not error) results
        val noModelEngine = AiPipelineEngine(localAiClient = client, localModelRegistry = null)
        assertFalse(noModelEngine.hasLocalWordModel(local08bSettings))
        assertEquals(
            "",
            noModelEngine.completeNextWord(local08bSettings, defaultStyle, "我今天很").getOrThrow()
        )
        assertEquals(
            "",
            noModelEngine.completePinyinWord(local08bSettings, defaultStyle, "在吗", "nihao").getOrThrow()
        )
    }

    // =========================================================================
    // 5. TypingController end-to-end: nihao -> 你好 -> next word -> 开心
    // =========================================================================

    @Test
    fun `TypingController predicts pinyin word while composing and commits selection into next-word suggestion`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val host = FakeImeHost(
                scope = scope,
                currentSettings = AppSettings(
                    inputScheme = InputScheme.RIME_PINYIN,
                    predictionEnabled = true,
                    aiWordPredictionEnabled = true,
                    aiCompletionEnabled = false
                )
            )
            val predictor = AiWordPredictor(
                scope = scope,
                debounceMs = 0L,
                executor = { kind, _, _, _, _, _ ->
                    when (kind) {
                        WordPredictionKind.PINYIN_WORD -> Result.success("nihao 你好")
                        WordPredictionKind.NEXT_WORD -> Result.success("开心")
                    }
                }
            )
            val fakeRime = FakePinyinInputEngine()
            val controller = TypingController(
                host = host,
                flypyInputEngine = FlypyInputEngine(FlypyEngine(buildSampleFlypyDictionary())),
                predictionStore = PredictionStore.inMemory(),
                staticPredictor = StaticPredictor(),
                aiWordPredictorOverride = predictor,
                predictionIdleDismissMs = 60_000L,
                settingsOverride = {
                    AppSettings(
                        inputScheme = InputScheme.RIME_PINYIN,
                        predictionEnabled = true,
                        aiWordPredictionEnabled = true,
                        aiCompletionEnabled = false
                    )
                }
            )
            // Standard flavor types full pinyin through Rime; wire a fake full-pinyin engine
            // so "nihao" stays composing beyond Flypy's 4-code limit.
            controller.rimeInputEngine = fakeRime
            controller.isRimeReady = true

            // Compose "nihao": no dictionary hit, preview candidate only; AI pinyin chip appears
            for (ch in "nihao") {
                controller.commitQwertyChar(ch.toString())
            }
            assertTrue(host.stateFlow.value.isFlypyComposing)
            assertEquals("nihao", host.stateFlow.value.flypyComposingCode)
            assertEquals("你好", host.stateFlow.value.aiWordSuggestion)
            assertTrue(host.committedTexts.isEmpty())

            // Tap the pinyin AI chip -> commits "你好", clears composing, schedules next word
            controller.selectAiWordSuggestion("你好")
            assertEquals(listOf("你好"), host.committedTexts)
            assertFalse(host.stateFlow.value.isFlypyComposing)
            assertNull(host.stateFlow.value.aiWordSuggestion)
            assertEquals("开心", host.stateFlow.value.aiCompletionSuggestion)
            assertTrue(host.stateFlow.value.isPredictionBarVisible)

            // Tap the next-word AI chip -> commits "开心"
            controller.selectAiCompletion()
            assertEquals(listOf("你好", "开心"), host.committedTexts)
            assertNull(host.stateFlow.value.aiCompletionSuggestion)
        } finally {
            scope.cancel()
        }
    }

    // =========================================================================
    // Helpers
    // =========================================================================

    private fun buildSampleFlypyDictionary(): FlypyDictionary {
        val mainTsv = """
            jntm	今天
            womn	我们
        """.trimIndent()
        val dzTsv = "jntm\t今"
        return FlypyDictionary.loadFromStreams(
            ByteArrayInputStream(mainTsv.toByteArray(Charsets.UTF_8)),
            ByteArrayInputStream(dzTsv.toByteArray(Charsets.UTF_8))
        )
    }

    private class FakePinyinInputEngine : InputEngine {
        private val stateFlow = MutableStateFlow(EngineState())
        override val state: StateFlow<EngineState> get() = stateFlow

        override fun onKey(key: KeyInput): EngineResult {
            if (key is KeyInput.CharKey) {
                val code = stateFlow.value.rawCode + key.char
                stateFlow.value = EngineState(
                    preedit = code,
                    rawCode = code,
                    isComposing = code.isNotEmpty()
                )
                return EngineResult.Consumed
            }
            return EngineResult.PassThrough
        }

        override fun select(index: Int): EngineResult = EngineResult.PassThrough
        override fun clear() {
            stateFlow.value = EngineState()
        }

        override fun flush(): String = ""
    }

    private class CapturingLocalAiService : ILocalAiService.Default() {
        @Volatile
        var response: String = ""

        val requests = mutableListOf<GenRequest>()

        override fun protocolVersion(): Int = 1

        override fun generate(rid: Long, req: GenRequest?, cb: ITokenCallback?) {
            if (req != null) {
                synchronized(requests) { requests.add(req) }
            }
            val text = response
            val generation = req?.expectedGeneration ?: 0L
            cb?.onTokenBatch(rid, text, 8, generation)
            cb?.onCompleted(rid, text, generation, 95L, 210L, 8)
        }

        override fun getRuntimeMetrics(): RuntimeMetrics = RuntimeMetrics(
            totalPssKb = 512 * 1024,
            lastAsrLatencyMs = 65L,
            lastSlmTtftMs = 95L,
            lastSlmTokensPerSec = 38.5f,
            slmEngineAvailable = true
        )
    }

    private class FakeImeHost(
        override val scope: CoroutineScope,
        initialState: ImeUiState = ImeUiState(
            tabMode = KeyboardTabMode.QWERTY,
            isFlypyChineseMode = true
        ),
        var currentSettings: AppSettings = AppSettings(
            inputScheme = InputScheme.FLYPY_TABLE,
            predictionEnabled = true,
            aiCompletionEnabled = false
        ),
        override val aiEngine: AiPipelineEngine = AiPipelineEngine()
    ) : ImeHostCallbacks {

        override val repository: AppRepository
            get() = throw UnsupportedOperationException("FakeImeHost uses safeSettings fallback")

        override val stateFlow: MutableStateFlow<ImeUiState> = MutableStateFlow(initialState)

        val committedTexts = mutableListOf<String>()
        var surroundingBuffer: String = ""

        override fun currentInputConnection(): InputConnection? = null
        override fun performKeyFeedback(strong: Boolean) {}
        override fun performHaptic(strong: Boolean) {}
        override fun showQuickActionToast(message: String) {}

        override fun commitDirectText(
            text: String,
            recordUndo: Boolean,
            markManualEdit: Boolean,
            playFeedback: Boolean
        ) {
            committedTexts.add(text)
            surroundingBuffer += text
        }

        override fun pushUndoSnapshot(snapshot: UndoSnapshot?) {}
        override fun peekTopUndoSnapshot(): UndoSnapshot? = null
        override fun recordManualEditTouch() {}
        override fun tryAutoLearnFromRecentEdit() {}
        override fun onDictationCommittedForAutoLearn(fullBufferAfterCommit: String) {}
        override fun clearAutoLearnBaseline() {}
        override fun readSelectedTextSafely(): String = ""
        override fun readSurroundingBeforeCursor(maxChars: Int): String = surroundingBuffer.takeLast(maxChars)
        override fun readFullEditorTextSafely(): String = surroundingBuffer
        override fun readSystemClipboardText(): String = ""
        override fun syncSystemClipboardIfNeeded(allowFreshBanner: Boolean) {}
        override fun archiveWavForHistory(wavFile: File, retention: HistoryRetention): File = wavFile
        override fun getLastRecordingWavFile(): File = File("dummy.wav")
        override fun hasRetryWavFile(): Boolean = false
    }
}