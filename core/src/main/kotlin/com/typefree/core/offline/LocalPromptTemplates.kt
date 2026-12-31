package com.typefree.core.offline

data class LocalPromptPair(
    val systemPrompt: String,
    val userPrompt: String,
    val maxTokens: Int,
    val templateVersion: Int = LocalPromptTemplates.PROMPT_TEMPLATE_VERSION
)

/**
 * Frozen prompt templates for on-device fine-tuned SLMs (enable_thinking = false).
 *
 * Never reuse the evolving cloud PromptBuilder here; any wording change must bump
 * [PROMPT_TEMPLATE_VERSION] and update the corresponding golden snapshot tests.
 */
object LocalPromptTemplates {

    const val PROMPT_TEMPLATE_VERSION: Int = 1
    const val COMPLETION_MAX_TOKENS: Int = 12
    const val COMPLETION_CONTEXT_MAX_CHARS: Int = 90
    const val NEXT_WORD_MAX_TOKENS: Int = 8
    const val NEXT_WORD_CONTEXT_MAX_CHARS: Int = 90
    const val PINYIN_WORD_MAX_TOKENS: Int = 8
    const val PINYIN_INPUT_MAX_CHARS: Int = 48
    const val PINYIN_CONTEXT_MAX_CHARS: Int = 60
    const val MAX_LOCAL_DICT_TERMS: Int = 12

    private const val DICTATE_MAX_TOKENS: Int = 256
    private const val SPEAK_TO_EDIT_MAX_TOKENS: Int = 384
    private const val TRANSLATE_MAX_TOKENS: Int = 256
    private const val HELP_ME_WRITE_MAX_TOKENS: Int = 384
    private const val MAX_HELP_CHAT_CONTEXT_CHARS: Int = 600

    private const val NEXT_WORD_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:next_word | 仅输出紧接下文的下一个词，禁复读前文与引号。"

    private const val PINYIN_WORD_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:pinyin_word | 仅输出该拼音对应的中文词，禁拼音、引号与解释。"

    private const val DICTATE_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:dictate | 仅输出净写正文，禁回答与前缀。"

    private const val SPEAK_TO_EDIT_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:speak_to_edit | 仅输出替换正文，禁解释前缀。"

    private const val COMPLETION_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:sentence_completion | 仅输出2-20字续写，禁复读前文与引号。"

    private const val TRANSLATE_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:translate | 仅输出目标语译文，禁回答与解释。"

    private const val HELP_ME_WRITE_SYSTEM_PROMPT: String =
        "TypeFree端侧引擎 | 任务:help_me_write | 仅输出可直接发送的成稿正文，禁寒暄。"

    fun buildDictatePrompt(
        rawTranscript: String,
        dictionaryTerms: List<String> = emptyList(),
        toneHint: String = "",
        appName: String = "通用"
    ): LocalPromptPair {
        val sb = StringBuilder()
        val cleanTone = toneHint.trim().ifEmpty { "自然口语 — 保持自然通顺、简洁干净，适合日常即时通讯直接发送。" }
        val cleanApp = appName.trim().ifEmpty { "通用" }
        sb.append("<scene_and_tone>\n目标应用：").append(cleanApp).append("\n风格：").append(cleanTone).append("\n</scene_and_tone>\n")
        val topDict = normalizeTopDictionary(dictionaryTerms)
        if (topDict.isNotEmpty()) {
            sb.append("<personal_dictionary>\n").append(topDict.joinToString("\n")).append("\n</personal_dictionary>\n")
        }
        sb.append("<raw_speech_transcript>\n").append(rawTranscript.trim()).append("\n</raw_speech_transcript>\n\n请直接输出整理后的最终上屏文本（仅输出正文）：")
        return LocalPromptPair(
            systemPrompt = DICTATE_SYSTEM_PROMPT,
            userPrompt = sb.toString(),
            maxTokens = DICTATE_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    fun buildSpeakToEditPrompt(
        selectedText: String,
        voiceInstruction: String,
        dictionaryTerms: List<String> = emptyList(),
        toneHint: String = ""
    ): LocalPromptPair {
        val sb = StringBuilder()
        val cleanTone = toneHint.trim().ifEmpty { "清晰精炼 — 直奔主题，无废话。" }
        sb.append("<scene_and_tone>\n风格：").append(cleanTone).append("\n</scene_and_tone>\n")
        val topDict = normalizeTopDictionary(dictionaryTerms)
        if (topDict.isNotEmpty()) {
            sb.append("<personal_dictionary>\n").append(topDict.joinToString("\n")).append("\n</personal_dictionary>\n")
        }
        sb.append("<selected_text>\n").append(selectedText.trim()).append("\n</selected_text>\n\n")
            .append("<voice_instruction>\n").append(voiceInstruction.trim()).append("\n</voice_instruction>\n\n请直接输出替换后的文本结果：")
        return LocalPromptPair(
            systemPrompt = SPEAK_TO_EDIT_SYSTEM_PROMPT,
            userPrompt = sb.toString(),
            maxTokens = SPEAK_TO_EDIT_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    fun buildSentenceCompletionPrompt(
        cursorBeforeContext: String,
        toneHint: String = "",
        appName: String = "通用"
    ): LocalPromptPair {
        val clippedContext = cursorBeforeContext.takeLast(COMPLETION_CONTEXT_MAX_CHARS)
        val cleanTone = toneHint.trim().ifEmpty { "日常简洁 — 自然流畅，贴合聊天或办公习惯。" }
        val cleanApp = appName.trim().ifEmpty { "通用" }
        val userPrompt =
            "<scene_and_tone>\n目标应用：$cleanApp\n风格：$cleanTone\n</scene_and_tone>\n" +
                "<cursor_before_context>\n$clippedContext\n</cursor_before_context>\n\n" +
                "请直接输出自然续写的后半句（最多 20 字，不重复前文，不加引号）："
        return LocalPromptPair(
            systemPrompt = COMPLETION_SYSTEM_PROMPT,
            userPrompt = userPrompt,
            maxTokens = COMPLETION_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    /**
     * Next-word prediction: given the committed text before the cursor, output only the single
     * word that most naturally follows it (e.g. "我今天很" -> "开心"). Local SLM only.
     */
    fun buildNextWordPrompt(
        cursorBeforeContext: String,
        toneHint: String = "",
        appName: String = "通用"
    ): LocalPromptPair {
        val clippedContext = cursorBeforeContext.takeLast(NEXT_WORD_CONTEXT_MAX_CHARS)
        val cleanTone = toneHint.trim().ifEmpty { "日常简洁 — 自然流畅，贴合聊天或办公习惯。" }
        val cleanApp = appName.trim().ifEmpty { "通用" }
        val userPrompt =
            "<scene_and_tone>\n目标应用：$cleanApp\n风格：$cleanTone\n</scene_and_tone>\n" +
                "<cursor_before_context>\n$clippedContext\n</cursor_before_context>\n\n" +
                "请直接输出紧接上文的下一个词（最多 6 字，不重复前文，不加引号）："
        return LocalPromptPair(
            systemPrompt = NEXT_WORD_SYSTEM_PROMPT,
            userPrompt = userPrompt,
            maxTokens = NEXT_WORD_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    /**
     * Pinyin current-word prediction: convert the pinyin being composed (e.g. "nihao")
     * into the Chinese word the user is most likely typing (e.g. "你好"). Local SLM only.
     */
    fun buildPinyinWordPrompt(
        pinyinInput: String,
        cursorBeforeContext: String = "",
        toneHint: String = "",
        appName: String = "通用"
    ): LocalPromptPair {
        val clippedPinyin = pinyinInput.trim().takeLast(PINYIN_INPUT_MAX_CHARS)
        val cleanTone = toneHint.trim().ifEmpty { "日常简洁 — 自然流畅，贴合聊天或办公习惯。" }
        val cleanApp = appName.trim().ifEmpty { "通用" }
        val sb = StringBuilder()
        sb.append("<scene_and_tone>\n目标应用：").append(cleanApp).append("\n风格：").append(cleanTone).append("\n</scene_and_tone>\n")
        sb.append("<pinyin_input>\n").append(clippedPinyin).append("\n</pinyin_input>\n")
        val clippedContext = cursorBeforeContext.trim().takeLast(PINYIN_CONTEXT_MAX_CHARS)
        if (clippedContext.isNotEmpty()) {
            sb.append("<cursor_before_context>\n").append(clippedContext).append("\n</cursor_before_context>\n")
        }
        sb.append("\n请直接输出该拼音对应的中文词（最多 6 字，不输出拼音、引号或解释）：")
        return LocalPromptPair(
            systemPrompt = PINYIN_WORD_SYSTEM_PROMPT,
            userPrompt = sb.toString(),
            maxTokens = PINYIN_WORD_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    fun buildTranslatePrompt(
        rawTranscript: String,
        targetLanguage: String,
        dictionaryTerms: List<String> = emptyList()
    ): LocalPromptPair {
        val cleanLang = targetLanguage.trim()
        val sb = StringBuilder()
        sb.append("<target_language>").append(cleanLang).append("</target_language>\n")
        sb.append("<scene_and_tone>\n风格：自然地道 — 母语级自然表达，符合对话语境。\n</scene_and_tone>\n")
        val topDict = normalizeTopDictionary(dictionaryTerms)
        if (topDict.isNotEmpty()) {
            sb.append("<personal_dictionary>\n").append(topDict.joinToString("\n")).append("\n</personal_dictionary>\n")
        }
        sb.append("<raw_speech_transcript>\n").append(rawTranscript.trim()).append("\n</raw_speech_transcript>\n\n请直接输出【").append(cleanLang).append("】译文：")
        return LocalPromptPair(
            systemPrompt = TRANSLATE_SYSTEM_PROMPT,
            userPrompt = sb.toString(),
            maxTokens = TRANSLATE_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    fun buildHelpMeWritePrompt(
        writingRequest: String,
        editorDraft: String = "",
        chatContext: String = "",
        dictionaryTerms: List<String> = emptyList(),
        toneHint: String = "",
        appName: String = "通用"
    ): LocalPromptPair {
        val sb = StringBuilder()
        val cleanTone = toneHint.trim().ifEmpty { "得体职场 — 礼貌平视、不卑微、简洁有条理。" }
        val cleanApp = appName.trim().ifEmpty { "通用" }
        sb.append("<scene_and_tone>\n目标应用：").append(cleanApp).append("\n风格：").append(cleanTone).append("\n</scene_and_tone>\n")
        val topDict = normalizeTopDictionary(dictionaryTerms)
        if (topDict.isNotEmpty()) {
            sb.append("<personal_dictionary>\n").append(topDict.joinToString("\n")).append("\n</personal_dictionary>\n")
        }
        val cleanDraft = editorDraft.trim()
        if (cleanDraft.isNotEmpty()) {
            sb.append("<editor_draft>\n").append(cleanDraft).append("\n</editor_draft>\n")
        }
        val cleanChat = chatContext.trim().takeLast(MAX_HELP_CHAT_CONTEXT_CHARS)
        if (cleanChat.isNotEmpty()) {
            sb.append("<chat_context>\n").append(cleanChat).append("\n</chat_context>\n")
        }
        sb.append("<writing_request>\n").append(writingRequest.trim()).append("\n</writing_request>\n\n请直接输出可直接发送的成稿正文：")
        return LocalPromptPair(
            systemPrompt = HELP_ME_WRITE_SYSTEM_PROMPT,
            userPrompt = sb.toString(),
            maxTokens = HELP_ME_WRITE_MAX_TOKENS,
            templateVersion = PROMPT_TEMPLATE_VERSION
        )
    }

    private fun normalizeTopDictionary(terms: List<String>): List<String> {
        if (terms.isEmpty()) return emptyList()
        return terms
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(MAX_LOCAL_DICT_TERMS)
            .toList()
    }
}
