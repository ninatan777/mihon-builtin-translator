package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.TextBlock

/**
 * Pure JVM script and lexical analyzer that identifies already-translated Chinese manga pages
 * and Chinese scanlation credit/watermark blocks after OCR so they are skipped with zero API cost
 * and untouched original artwork.
 */
internal object ChineseContentDetector {

    // Simplified-only codepoints and colloquial Chinese pronouns/particles absent in Japanese dialogue.
    // Shared Sino-Japanese Kanji (e.g. 別的了会真太都才只对现看去要能想知道誰為話種經個裏還) are intentionally excluded.
    private val CHINESE_MARKER_CHARS: Set<Char> =
        "你您咱啥咋这這们們吗嗎呢吧哪怎么麼没还让给为个里啊哦嗯嘛呀啦呗唄喔哎诶唉嘿咯喽哒错觉说话经种样".toSet()

    private val CHINESE_PHRASES: List<String> = listOf(
        // Common Chinese dialogue bigrams & function phrases
        "我的", "你的", "他的", "她的", "是的", "好的", "不是",
        "没有", "沒有", "什么", "什麼", "怎么", "怎麼", "不要",
        "可以", "知道", "觉得", "覺得", "现在", "現在", "已经", "已經",
        "对不起", "對不起", "谢谢", "謝謝", "干嘛", "幹嘛",
        "为什么", "為什麼", "没关系", "沒關係",
        "这样", "這樣", "这个", "這個", "那个", "那個",
        "我们", "我們", "你们", "你們", "他们", "他們",
        // Scanlation credit & watermark terms
        "汉化", "漢化", "嵌字", "图源", "圖源", "翻译", "翻譯",
        "校对", "校對", "修图", "修圖", "仅供", "僅供",
        "禁转", "禁轉", "禁止转载", "禁止轉載",
        "免费分享", "免費分享", "招募", "交流群",
    )

    data class TextLanguageStats(
        val hanzi: Int,
        val hiragana: Int,
        val katakana: Int,
        val markerHits: Int,
        val phraseHits: Int,
    ) {
        val cjk: Int
            get() = hanzi + hiragana + katakana

        val hanziRatio: Float
            get() = if (cjk > 0) hanzi.toFloat() / cjk.toFloat() else 0f

        val hiraganaRatio: Float
            get() = if (cjk > 0) hiragana.toFloat() / cjk.toFloat() else 0f

        val kanaRatio: Float
            get() = if (cjk > 0) (hiragana + katakana).toFloat() / cjk.toFloat() else 0f
    }

    data class PageLanguageAnalysis(
        val isChinese: Boolean,
        val hanzi: Int,
        val hiragana: Int,
        val katakana: Int,
        val markerHits: Int,
        val phraseHits: Int,
    ) {
        val cjk: Int
            get() = hanzi + hiragana + katakana

        val hanziRatio: Float
            get() = if (cjk > 0) hanzi.toFloat() / cjk.toFloat() else 0f

        val hiraganaRatio: Float
            get() = if (cjk > 0) hiragana.toFloat() / cjk.toFloat() else 0f

        val kanaRatio: Float
            get() = if (cjk > 0) (hiragana + katakana).toFloat() / cjk.toFloat() else 0f
    }

    fun analyzeText(text: String): TextLanguageStats {
        if (text.isBlank()) {
            return TextLanguageStats(
                hanzi = 0,
                hiragana = 0,
                katakana = 0,
                markerHits = 0,
                phraseHits = 0,
            )
        }

        var hanzi = 0
        var hiragana = 0
        var katakana = 0
        var markerHits = 0
        val compact = StringBuilder(text.length)

        for (ch in text) {
            if (!ch.isWhitespace() && ch != '\u3000') {
                compact.append(ch)
            }
            when {
                isHanzi(ch) -> {
                    hanzi++
                    if (ch in CHINESE_MARKER_CHARS) {
                        markerHits++
                    }
                }
                isHiragana(ch) -> hiragana++
                isKatakanaExcludingChoonpu(ch) -> katakana++
            }
        }

        val compactStr = compact.toString()
        var phraseHits = 0
        if (compactStr.length >= 2) {
            for (phrase in CHINESE_PHRASES) {
                if (compactStr.contains(phrase)) {
                    phraseHits++
                }
            }
        }

        return TextLanguageStats(
            hanzi = hanzi,
            hiragana = hiragana,
            katakana = katakana,
            markerHits = markerHits,
            phraseHits = phraseHits,
        )
    }

    /**
     * Identifies an individual Chinese scanlation credit, watermark, or Chinese dialogue block
     * (e.g. on an otherwise Japanese raw page) so it can be excluded before calling the translator.
     */
    fun isChineseBlock(text: String): Boolean {
        val stats = analyzeText(text)
        return stats.hiragana == 0 &&
            stats.katakana <= 1 &&
            stats.hanzi >= 5 &&
            (stats.phraseHits >= 1 || stats.markerHits >= 2)
    }

    /**
     * Evaluates all translatable [blocks] on a page to detect already-Chinese scanlated pages.
     */
    fun analyzePage(blocks: List<TextBlock>): PageLanguageAnalysis {
        if (blocks.isEmpty()) {
            return PageLanguageAnalysis(
                isChinese = false,
                hanzi = 0,
                hiragana = 0,
                katakana = 0,
                markerHits = 0,
                phraseHits = 0,
            )
        }

        var totalHanzi = 0
        var totalHiragana = 0
        var totalKatakana = 0
        var totalMarkers = 0
        var totalPhrases = 0

        for (block in blocks) {
            val stats = analyzeText(block.originalText)
            totalHanzi += stats.hanzi
            totalHiragana += stats.hiragana
            totalKatakana += stats.katakana
            totalMarkers += stats.markerHits
            totalPhrases += stats.phraseHits
        }

        val totalCjk = totalHanzi + totalHiragana + totalKatakana
        if (totalCjk <= 0) {
            return PageLanguageAnalysis(
                isChinese = false,
                hanzi = 0,
                hiragana = 0,
                katakana = 0,
                markerHits = totalMarkers,
                phraseHits = totalPhrases,
            )
        }

        val hanziRatio = totalHanzi.toFloat() / totalCjk.toFloat()
        val hiraganaRatio = totalHiragana.toFloat() / totalCjk.toFloat()
        val kanaRatio = (totalHiragana + totalKatakana).toFloat() / totalCjk.toFloat()

        val highVolumeChineseDialogue = totalHanzi >= 14 &&
            hanziRatio >= 0.72f &&
            hiraganaRatio <= 0.08f &&
            kanaRatio <= 0.22f

        val mediumChineseWithMarkersOrPhrases = totalHanzi >= 5 &&
            hiraganaRatio <= 0.06f &&
            kanaRatio <= 0.16f &&
            (totalPhrases >= 1 || totalMarkers >= 2)

        val shortPureHanziChinesePhrase = totalHanzi >= 4 &&
            totalHiragana == 0 &&
            totalKatakana == 0 &&
            totalPhrases >= 1

        val isChinese = highVolumeChineseDialogue ||
            mediumChineseWithMarkersOrPhrases ||
            shortPureHanziChinesePhrase

        return PageLanguageAnalysis(
            isChinese = isChinese,
            hanzi = totalHanzi,
            hiragana = totalHiragana,
            katakana = totalKatakana,
            markerHits = totalMarkers,
            phraseHits = totalPhrases,
        )
    }

    private fun isHanzi(ch: Char): Boolean {
        return ch in '\u4E00'..'\u9FFF' || ch in '\u3400'..'\u4DBF'
    }

    private fun isHiragana(ch: Char): Boolean {
        return ch in '\u3041'..'\u3096' || ch in '\u309D'..'\u309F'
    }

    // Prolonged sound mark 'ー' (\u30FC) is intentionally excluded so Chinese '一' misread as 'ー'
    // never inflates katakana ratio.
    private fun isKatakanaExcludingChoonpu(ch: Char): Boolean {
        return ch in '\u30A1'..'\u30FA' || ch in '\u30FD'..'\u30FF'
    }
}
