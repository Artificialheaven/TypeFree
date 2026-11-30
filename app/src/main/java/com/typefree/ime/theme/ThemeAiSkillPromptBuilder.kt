package com.typefree.ime.theme

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import com.typefree.ime.i18n.AppLang
import com.typefree.ime.i18n.AppStrings

/**
 * Builds the official GitHub Skill AI Creator prompt pointing Coding Agents and Web Chat AIs
 * directly to `dengxuezhao/typefree-bazaar` (`skills/typefree-theme-designer/SKILL.md` + `AI_SPEC.md`
 * + `tools/tf_theme.py` offline lossless QR workflow).
 */
object ThemeAiSkillPromptBuilder {

    const val OFFICIAL_BAZAAR_REPO_URL = "https://github.com/dengxuezhao/typefree-bazaar"
    const val OFFICIAL_SKILL_RAW_URL =
        "https://raw.githubusercontent.com/dengxuezhao/typefree-bazaar/main/skills/typefree-theme-designer/SKILL.md"
    const val OFFICIAL_AI_SPEC_RAW_URL =
        "https://raw.githubusercontent.com/dengxuezhao/typefree-bazaar/main/AI_SPEC.md"
    const val OFFICIAL_DICT_SKILL_RAW_URL =
        "https://raw.githubusercontent.com/dengxuezhao/typefree-bazaar/main/skills/typefree-dict-converter/SKILL.md"
    const val OFFICIAL_DICT_SPEC_RAW_URL =
        "https://raw.githubusercontent.com/dengxuezhao/typefree-bazaar/main/DICT_SPEC.md"

    fun buildPrompt(lang: AppLang = AppLang.ZH_CN): String {
        return when (lang) {
            AppLang.EN -> """
Please read the official TypeFree Theme & Layout Creator Skill and specification on GitHub first:
- Repository: $OFFICIAL_BAZAAR_REPO_URL
- Designer Skill: $OFFICIAL_SKILL_RAW_URL
- Schema & WCAG Contrast Spec: $OFFICIAL_AI_SPEC_RAW_URL

Help me design a custom keyboard theme (.tftheme.json) or 2D/split key layout (.tflayout.json):
1. First briefly ask me about my preferred visual style/palette, dark vs light mode, mechanical switch sound (hifi_thocky / cherry_blue / topre_silent / retro_typewriter / water_drop), and whether I also want a custom key layout;
2. If you can run shell commands, clone/use that repo, run `python3 tools/tf_theme.py lint` until 0 errors, and run `python3 tools/tf_theme.py render <file> --out preview.svg` (which embeds a lossless offline TF2:/TFL2: QR code) so I can scan it directly in TypeFree -> Theme Bazaar -> Scan / Import;
3. If you are in a web-only chat, validate contrast per AI_SPEC.md and output the complete JSON block so I can copy it on my phone for 1-tap preview on the TypeFree keyboard top bar.
            """.trimIndent()

            AppLang.ZH_TW -> """
請先閱讀 TypeFree 官方外觀與配列開源倉庫中的 AI Skill 與規範：
- 倉庫主頁：$OFFICIAL_BAZAAR_REPO_URL
- 製作技能說明：$OFFICIAL_SKILL_RAW_URL
- 欄位與對比度規範：$OFFICIAL_AI_SPEC_RAW_URL

請按以下步驟幫我定製專屬鍵盤皮膚（.tftheme.json）或自由配列（.tflayout.json）：
1. 先簡短問我想要的視覺風格/配色、亮暗色偏好、機械軸體聲音（麻將音 hifi_thocky / 青軸 cherry_blue / 靜電容 topre_silent / 打字機 retro_typewriter / 水滴音 water_drop），以及是否需要定製按鍵配列；
2. 若你的環境可執行命令，請拉取該倉庫並執行 `python3 tools/tf_theme.py lint` 校驗零報錯，再執行 `python3 tools/tf_theme.py render <檔案> --out preview.svg` 生成內嵌無損離線二維碼（TF2:/TFL2:）的預覽圖發給我，我用手機 TypeFree「外觀集市 → 掃碼/匯入」即可一鍵填入；
3. 若你是純網頁對話環境，請嚴格按 AI_SPEC.md 校驗對比度後輸出完整 JSON 程式碼區塊，我在手機上複製即可在鍵盤頂欄一鍵試戴。
            """.trimIndent()

            AppLang.ZH_CN -> """
请先阅读 TypeFree 官方外观与配列开源仓库中的 AI Skill 与规范：
- 仓库主页：$OFFICIAL_BAZAAR_REPO_URL
- 制作技能说明：$OFFICIAL_SKILL_RAW_URL
- 字段与对比度规范：$OFFICIAL_AI_SPEC_RAW_URL

请按以下步骤帮我定制专属键盘皮肤（.tftheme.json）或自由配列（.tflayout.json）：
1. 先简短问我想要的视觉风格/配色、亮暗色偏好、机械轴体声音（麻将音 hifi_thocky / 青轴 cherry_blue / 静电容 topre_silent / 打字机 retro_typewriter / 水滴音 water_drop），以及是否需要定制按键配列；
2. 若你的环境可执行命令，请拉取该仓库并运行 `python3 tools/tf_theme.py lint` 校验零报错，再运行 `python3 tools/tf_theme.py render <文件> --out preview.svg` 生成内嵌无损离线二维码（TF2:/TFL2:）的预览图发给我，我用手机 TypeFree「外观集市 → 扫码/导入」即可一键填入；
3. 若你是纯网页对话环境，请严格按 AI_SPEC.md 校验对比度后输出完整 JSON 代码块，我在手机上复制即可在键盘顶栏一键试戴。
            """.trimIndent()
        }
    }

    fun copyPromptToClipboard(context: Context, lang: AppLang) {
        val prompt = buildPrompt(lang)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("TypeFree AI Theme Skill Prompt", prompt))
        Toast.makeText(
            context,
            AppStrings.pick(
                lang,
                "✓ 已复制 GitHub Skill 制作指令，发给任意 AI 即可开始制作",
                "✓ Copied GitHub Skill prompt — paste it into any AI to start",
                "✓ 已複製 GitHub Skill 製作指令，發給任意 AI 即可開始製作"
            ),
            Toast.LENGTH_LONG
        ).show()
    }

    fun buildDictConverterPrompt(lang: AppLang = AppLang.ZH_CN): String {
        return when (lang) {
            AppLang.EN -> """
Please read the official TypeFree Custom Dictionary & Rime Schema Converter Skill on GitHub first:
- Repository: $OFFICIAL_BAZAAR_REPO_URL
- Dictionary Converter Skill: $OFFICIAL_DICT_SKILL_RAW_URL
- Supported Lexicon & Schema Standards: $OFFICIAL_DICT_SPEC_RAW_URL

Help me convert my word list / Sogou .scel / CSV / TXT / desktop Rime folder into TypeFree's exact import standard:
1. Ask me (if not obvious) whether I use Full Pinyin / Shuangpin / T9 (`cn_dicts` `.dict.yaml`), a Shape/Sound-Shape Codetable (`ext/` `.dict.yaml` or `.tsv`), a full custom Rime schema (`.zip`), or AI Voice Hotwords (`.hotwords.txt`);
2. If you can run shell commands, clone/use that repo and run `python3 tools/tf_dict.py` (`convert` / `pack-schema` + `lint`) to verify UTF-8 (no BOM), `...` YAML separator, and valid Tab columns with 0 errors;
3. Give me the converted file (or paste-ready text) and tell me the exact 1-step import entry inside TypeFree.
            """.trimIndent()

            AppLang.ZH_TW -> """
請先閱讀 TypeFree 官方詞庫與 Rime 方案轉換開源倉庫中的 AI Skill 與規範：
- 倉庫主頁：$OFFICIAL_BAZAAR_REPO_URL
- 詞庫轉換技能說明：$OFFICIAL_DICT_SKILL_RAW_URL
- 支援詞庫與碼表標準：$OFFICIAL_DICT_SPEC_RAW_URL

請幫我把詞庫檔案（如搜狗細胞詞庫 .scel、Excel/CSV 術語表、純文字詞表或電腦端 Rime 資料夾）轉換為 TypeFree 支援的標準格式：
1. 若未說明，請先簡短確認我使用的是「全拼 / 九鍵 / 雙拼」（匯出 `.dict.yaml`）、「音形 / 五筆 / 虎碼等碼表」（匯出子詞庫 `.dict.yaml` 或 `.tsv`）、「完整自訂 Rime 方案包」（匯出 `.zip`），還是「AI 語音識別糾錯熱詞」（匯出 `標準詞 = 同音誤詞` 列表）；
2. 若你的環境可執行命令，請拉取該倉庫並執行 `python3 tools/tf_dict.py`（`convert` / `pack-schema` 與 `lint`）確保無 BOM UTF-8、`...` 表頭分隔與 Tab 欄位零報錯；
3. 交付轉換結果並附上 TypeFree 內對應的一步匯入路徑。
            """.trimIndent()

            AppLang.ZH_CN -> """
请先阅读 TypeFree 官方词库与 Rime 方案转换开源仓库中的 AI Skill 与规范：
- 仓库主页：$OFFICIAL_BAZAAR_REPO_URL
- 词库转换技能说明：$OFFICIAL_DICT_SKILL_RAW_URL
- 支持词库与码表标准：$OFFICIAL_DICT_SPEC_RAW_URL

请帮我把词库文件（如搜狗细胞词库 .scel、深蓝导出 txt、Excel/CSV 行业术语表、无拼音纯词表或电脑端 Rime 文件夹）转换为 TypeFree 支持的标准格式：
1. 若未说明，请先简短确认我使用的是「全拼 / 九键 / 双拼」（生成 `.dict.yaml`）、「音形 / 五笔 / 虎码等形码」（生成扩展子词库 `.dict.yaml` 或 `.tsv`）、「完整自定义 Rime 方案包」（打包 `.zip`），还是「AI 语音识别同音纠错热词」（生成 `标准词 = 同音误词` 文本）；
2. 若你的环境可执行命令，请拉取该仓库并运行 `python3 tools/tf_dict.py`（`convert` / `pack-schema` 与 `lint`），确保无 BOM UTF-8、独立 `...` 分隔行与 Tab 列顺序零报错；
3. 输出转换后的标准文件（或可直接复制的文本）并附上 TypeFree 内对应的一步导入入口。
            """.trimIndent()
        }
    }

    fun copyDictPromptToClipboard(context: Context, lang: AppLang) {
        val prompt = buildDictConverterPrompt(lang)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("TypeFree AI Dict Converter Prompt", prompt))
        Toast.makeText(
            context,
            AppStrings.pick(
                lang,
                "✓ 已复制词库转换 GitHub Skill 指令，连同你的词表发给任意 AI 即可自动转换",
                "✓ Copied Dictionary Converter Skill prompt — send it with your word list to any AI",
                "✓ 已複製詞庫轉換 GitHub Skill 指令，連同你的詞表發給任意 AI 即可自動轉換"
            ),
            Toast.LENGTH_LONG
        ).show()
    }
}
