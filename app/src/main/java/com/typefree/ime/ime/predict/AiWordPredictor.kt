package com.typefree.ime.ime.predict

import com.typefree.ime.data.AppSettings
import com.typefree.ime.data.ToneStyle
import com.typefree.ime.network.AiPipelineEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.LinkedHashMap
import java.util.Locale

enum class WordPredictionKind {
    /** Current word being composed from pinyin, e.g. `nihao` -> `你好`. */
    PINYIN_WORD,
    /** Next word after committed context, e.g. `我今天很` -> `开心`. */
    NEXT_WORD
}

fun interface WordPredictionExecutor {
    suspend fun predict(
        kind: WordPredictionKind,
        settings: AppSettings,
        activeStyle: ToneStyle,
        contextBeforeCursor: String,
        pinyinInput: String,
        targetAppName: String
    ): Result<String>
}

data class WordPredictionCacheKey(
    val kind: WordPredictionKind,
    val contextTail: String,
    val pinyinInput: String,
    val styleId: String,
    val backendId: String = AiWordPredictor.LOCAL_BACKEND_ID
)

/**
 * Local-SLM word prediction for TypeFree:
 * - [WordPredictionKind.PINYIN_WORD]: while composing pinyin (`ni hao`), suggest the Chinese
 *   word the user is typing (`你好`).
 * - [WordPredictionKind.NEXT_WORD]: after a committed word, suggest the single word that most
 *   naturally follows the context (`我今天很` -> `开心`).
 *
 * Mirrors [AiSentenceCompleter] lifecycle semantics (debounce, in-flight cancellation, LRU cache,
 * silent failures) but is strictly on-device: the executor is wired to
 * [AiPipelineEngine.completePinyinWord] / [AiPipelineEngine.completeNextWord], which never
 * touch the network. Callers gate it by [AppSettings.aiWordPredictionEnabled], incognito and
 * password fields.
 */
class AiWordPredictor(
    private val scope: CoroutineScope,
    private val debounceMs: Long = DEBOUNCE_MS,
    private val cacheCapacity: Int = DEFAULT_CACHE_CAPACITY,
    private val executor: WordPredictionExecutor = WordPredictionExecutor { _, _, _, _, _, _ ->
        Result.success("")
    },
    private val onCancelRemote: (() -> Unit)? = null
) {

    constructor(
        scope: CoroutineScope,
        aiEngine: AiPipelineEngine,
        debounceMs: Long = DEBOUNCE_MS,
        cacheCapacity: Int = DEFAULT_CACHE_CAPACITY
    ) : this(
        scope = scope,
        debounceMs = debounceMs,
        cacheCapacity = cacheCapacity,
        executor = WordPredictionExecutor { kind, settings, activeStyle, contextBeforeCursor, pinyinInput, targetAppName ->
            when (kind) {
                WordPredictionKind.PINYIN_WORD -> aiEngine.completePinyinWord(
                    settings = settings,
                    activeStyle = activeStyle,
                    contextBeforeCursor = contextBeforeCursor,
                    pinyinInput = pinyinInput,
                    targetAppName = targetAppName
                )
                WordPredictionKind.NEXT_WORD -> aiEngine.completeNextWord(
                    settings = settings,
                    activeStyle = activeStyle,
                    contextBeforeCursor = contextBeforeCursor,
                    targetAppName = targetAppName
                )
            }
        },
        onCancelRemote = { aiEngine.cancelActiveLocalCompletion() }
    )

    private val cacheLock = Any()

    private val lruCache: LinkedHashMap<WordPredictionCacheKey, String> = object : LinkedHashMap<WordPredictionCacheKey, String>(
        cacheCapacity,
        0.75f,
        true
    ) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WordPredictionCacheKey, String>?): Boolean {
            return size > cacheCapacity
        }
    }

    @Volatile
    private var activeJob: Job? = null

    val isPending: Boolean
        get() = activeJob?.isActive == true

    /**
     * Cancels any pending debounce or in-flight local generation. Also asks the engine to cancel
     * the active local completion job so `:local_ai` stops generating tokens for a stale request.
     */
    fun cancel() {
        activeJob?.cancel()
        activeJob = null
        onCancelRemote?.invoke()
    }

    /**
     * Schedules a local word prediction:
     * - Returns `null` without scheduling if [AppSettings.aiWordPredictionEnabled] is `false`,
     *   [isIncognitoMode] is `true`, the required input is blank, or a password field was flagged.
     * - Serves cache hits directly (no request).
     * - Otherwise debounces [debounceMs] before invoking [executor], then cleans the raw output
     *   with [cleanWordSuggestion] and caches non-empty suggestions.
     */
    fun schedule(
        kind: WordPredictionKind,
        contextBeforeCursor: String,
        pinyinInput: String = "",
        settings: AppSettings,
        activeStyle: ToneStyle,
        targetAppName: String = "",
        isIncognitoMode: Boolean = false,
        forbidText: String = "",
        onResult: (String) -> Unit
    ): Job? {
        cancelIfActive()
        if (!settings.aiWordPredictionEnabled || isIncognitoMode) {
            return null
        }
        val contextTail = normalizeContextWindow(contextBeforeCursor)
        val cleanPinyin = normalizePinyinInput(pinyinInput)
        when (kind) {
            WordPredictionKind.NEXT_WORD -> if (contextTail.isEmpty()) return null
            WordPredictionKind.PINYIN_WORD -> if (cleanPinyin.isEmpty()) return null
        }
        val key = WordPredictionCacheKey(
            kind = kind,
            contextTail = contextTail,
            pinyinInput = cleanPinyin,
            styleId = activeStyle.id,
            backendId = LOCAL_BACKEND_ID
        )
        val cachedHit = synchronized(cacheLock) { lruCache[key] }
        if (cachedHit != null) {
            onResult(cachedHit)
            return null
        }

        val job = scope.launch {
            try {
                if (debounceMs > 0L) {
                    delay(debounceMs)
                }
                ensureActive()

                val secondCheck = synchronized(cacheLock) { lruCache[key] }
                if (secondCheck != null) {
                    onResult(secondCheck)
                    return@launch
                }

                val result = executor.predict(
                    kind = kind,
                    settings = settings,
                    activeStyle = activeStyle,
                    contextBeforeCursor = contextTail,
                    pinyinInput = cleanPinyin,
                    targetAppName = targetAppName
                )
                ensureActive()

                result.onSuccess { rawSuggestion ->
                    val cleaned = cleanWordSuggestion(
                        rawOutput = rawSuggestion,
                        contextBeforeCursor = contextTail,
                        pinyinInput = cleanPinyin,
                        forbidText = forbidText
                    )
                    if (cleaned.isNotEmpty()) {
                        synchronized(cacheLock) {
                            lruCache[key] = cleaned
                        }
                        ensureActive()
                        onResult(cleaned)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                // Background word prediction fails silently and never disrupts typing.
            }
        }
        activeJob = job
        return job
    }

    private fun cancelIfActive() {
        activeJob?.cancel()
        activeJob = null
        onCancelRemote?.invoke()
    }

    // ---- cache accessors (mostly for tests / diagnostics) ----

    fun getCached(key: WordPredictionCacheKey): String? = synchronized(cacheLock) { lruCache[key] }

    fun putCached(key: WordPredictionCacheKey, value: String) {
        if (value.isEmpty()) return
        synchronized(cacheLock) { lruCache[key] = value }
    }

    fun cacheSize(): Int = synchronized(cacheLock) { lruCache.size }

    fun clearCache() {
        synchronized(cacheLock) { lruCache.clear() }
    }

    companion object {
        const val DEBOUNCE_MS: Long = 380L
        const val MAX_CONTEXT_CHARS: Int = 200
        const val MAX_WORD_CHARS: Int = 6
        const val MAX_PINYIN_CHARS: Int = 48
        const val MAX_CHIP_DISPLAY_CHARS: Int = 12
        const val DEFAULT_CACHE_CAPACITY: Int = 32
        const val LOCAL_BACKEND_ID: String = "local_word"

        private val WRAPPING_PAIRS: List<Pair<Char, Char>> = listOf(
            '"' to '"',
            '\'' to '\'',
            '“' to '”',
            '‘' to '’',
            '「' to '」',
            '『' to '』',
            '`' to '`'
        )

        private val EXPLANATORY_PREFIXES: List<String> = listOf(
            "下一个词：", "下一个词:", "下一词：", "下一词:",
            "续写：", "续写:",
            "联想：", "联想:",
            "预测：", "预测:",
            "回答：", "回答:",
            "结果：", "结果:",
            "答案：", "答案:",
            "词语：", "词语:",
            "词：", "词:",
            "Output:", "output:", "OUTPUT:",
            "Word:", "word:",
            "Answer:", "answer:"
        )

        private val CJK_RUN_REGEX: Regex = Regex("[\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff]+")

        fun normalizeContextWindow(contextBeforeCursor: String): String {
            val trimmed = contextBeforeCursor.trimEnd()
            if (trimmed.isEmpty()) return ""
            return if (trimmed.length <= MAX_CONTEXT_CHARS) trimmed else trimmed.takeLast(MAX_CONTEXT_CHARS)
        }

        /**
         * Normalizes raw composing pinyin into lowercase ASCII letters + apostrophe separators,
         * e.g. `"Ni Hao"` -> `"nihao"`, `"ni'hao"` -> `"ni'hao"`, capped at [MAX_PINYIN_CHARS].
         */
        fun normalizePinyinInput(raw: String): String {
            if (raw.isBlank()) return ""
            val sb = StringBuilder()
            for (ch in raw.lowercase(Locale.ROOT)) {
                if ((ch in 'a'..'z') || ch == '\'') {
                    if (ch == '\'' && (sb.isEmpty() || sb.last() == '\'')) continue
                    sb.append(ch)
                }
            }
            val collapsed = sb.toString().trim('\'')
            return if (collapsed.length <= MAX_PINYIN_CHARS) collapsed else collapsed.takeLast(MAX_PINYIN_CHARS)
        }

        /**
         * Cleans raw local-SLM output into a short Chinese word (`<= 6` chars):
         * - Takes the first non-blank line; rejects `[EMPTY]` / `[NONE]`.
         * - Removes wrapping quotes and explanatory prefixes (`下一个词：`, `Output:` ...).
         * - Skips any leading pinyin/ASCII echo before the first Hanzi (`nihao 你好` -> `你好`).
         * - Strips a prefix that repeats the tail of [contextBeforeCursor] (`我今天很开心` with
         *   context `我今天很` -> `开心`).
         * - Extracts the leading contiguous Hanzi run, honors [forbidText], caps at [maxChars].
         */
        fun cleanWordSuggestion(
            rawOutput: String,
            contextBeforeCursor: String = "",
            pinyinInput: String = "",
            forbidText: String = "",
            maxChars: Int = MAX_WORD_CHARS
        ): String {
            var text = rawOutput
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() }
                .orEmpty()
            if (text.isEmpty()) return ""
            if (text.contains("[EMPTY", ignoreCase = true) || text.contains("[NONE", ignoreCase = true)) {
                return ""
            }

            // Strip wrapping quotes (possibly nested).
            var changed = true
            while (changed && text.length >= 2) {
                changed = false
                for ((open, close) in WRAPPING_PAIRS) {
                    if (text.first() == open && text.last() == close) {
                        text = text.substring(1, text.length - 1).trim()
                        changed = true
                        break
                    }
                }
            }

            // Strip explanatory prefixes.
            var prefixChanged = true
            while (prefixChanged) {
                prefixChanged = false
                for (prefix in EXPLANATORY_PREFIXES) {
                    if (text.startsWith(prefix, ignoreCase = true)) {
                        text = text.substring(prefix.length).trim()
                        prefixChanged = true
                        break
                    }
                }
            }

            // Drop any leading pinyin / ASCII / punctuation echo before the first Hanzi.
            val firstCjkIdx = text.indexOfFirst { isCjk(it) }
            if (firstCjkIdx < 0) return ""
            if (firstCjkIdx > 0) {
                text = text.substring(firstCjkIdx)
            }

            // Remove overlap with the committed context tail (e.g. context "我今天很" + "我今天很开心").
            val context = normalizeContextWindow(contextBeforeCursor)
            if (context.isNotEmpty() && text.isNotEmpty()) {
                val maxOverlap = minOf(MAX_OVERLAP_CHARS, context.length, text.length)
                for (k in maxOverlap downTo 2) {
                    if (context.endsWith(text.take(k))) {
                        text = text.substring(k).trim()
                        break
                    }
                }
                if (text.isEmpty()) return ""
            }

            val candidate = CJK_RUN_REGEX.find(text)?.value ?: return ""
            if (candidate.isEmpty()) return ""
            if (forbidText.isNotBlank() && candidate == forbidText.trim()) return ""
            val limit = if (maxChars <= 0) MAX_WORD_CHARS else maxChars
            return if (candidate.length <= limit) candidate else candidate.take(limit)
        }

        private const val MAX_OVERLAP_CHARS: Int = 24

        private fun isCjk(ch: Char): Boolean {
            return (ch in '\u3400'..'\u4dbf') ||
                (ch in '\u4e00'..'\u9fff') ||
                (ch in '\uf900'..'\ufaff')
        }
    }
}