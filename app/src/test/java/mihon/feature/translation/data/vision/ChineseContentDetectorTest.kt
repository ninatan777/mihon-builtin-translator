package mihon.feature.translation.data.vision

import io.kotest.matchers.shouldBe
import mihon.feature.translation.domain.model.TextBlock
import org.junit.jupiter.api.Test

class ChineseContentDetectorTest {

    private fun block(id: Int, text: String): TextBlock {
        return TextBlock(
            id = id,
            left = 10f,
            top = 10f * id,
            right = 90f,
            bottom = 10f * id + 120f,
            isVertical = true,
            originalText = text,
        )
    }

    @Test
    fun `detects Simplified and Traditional Chinese dialogue pages even with minor OCR kana noise or choonpu`() {
        // Simplified Chinese page where Manga-OCR misread '一' as 'ー' and hallucinated 2 stray kana characters
        val simplifiedPage = listOf(
            block(1, "你们现在打算去哪里啊？ー起走吧！"),
            block(2, "我觉得这样已经没有问题了，不用担心トか。"),
        )
        val simpAnalysis = ChineseContentDetector.analyzePage(simplifiedPage)
        simpAnalysis.isChinese shouldBe true
        // Prolonged sound mark 'ー' must NOT be counted as katakana!
        simpAnalysis.katakana shouldBe 1
        simpAnalysis.hiragana shouldBe 1

        // Traditional Chinese scanlated page
        val traditionalPage = listOf(
            block(1, "對不起，我不知道為什麼會變成這樣…"),
            block(2, "沒關係，我們已經準備好了！"),
        )
        ChineseContentDetector.analyzePage(traditionalPage).isChinese shouldBe true

        // High-Hanzi literary Chinese monologue (>=14 Hanzi, 0 kana, even without colloquial markers)
        val literaryChinesePage = listOf(
            block(1, "天地玄黄宇宙洪荒日月盈昃辰宿列张寒来暑往秋收冬藏"),
        )
        ChineseContentDetector.analyzePage(literaryChinesePage).isChinese shouldBe true
    }

    @Test
    fun `detects short Chinese dialogue and 4-char pure-Hanzi scanlation watermark pages`() {
        // Rule (b): >= 5 Hanzi with Chinese markers/phrases
        val shortColloquialPage = listOf(
            block(1, "你在干嘛呢？"),
        )
        ChineseContentDetector.analyzePage(shortColloquialPage).isChinese shouldBe true

        // Rule (c): >= 4 Hanzi, 0 kana, with explicit Chinese phrase
        val shortCreditPage = listOf(
            block(1, "禁止转载"),
        )
        ChineseContentDetector.analyzePage(shortCreditPage).isChinese shouldBe true
    }

    @Test
    fun `never skips Japanese dialogue or short pure-Kanji Japanese signs like 生徒会長`() {
        // Explicit prompt guard: short pure-Kanji Japanese titles/signs without kana
        val pureKanjiJpSigns = listOf(
            block(1, "生徒会長"),
            block(2, "生徒会長行"),
        )
        val signAnalysis = ChineseContentDetector.analyzePage(pureKanjiJpSigns)
        signAnalysis.hanzi shouldBe 9
        signAnalysis.isChinese shouldBe false

        for (jpSign in listOf("第一話完", "立入禁止", "準備完了", "東京駅", "最終決戦")) {
            ChineseContentDetector.analyzePage(listOf(block(1, jpSign))).isChinese shouldBe false
            ChineseContentDetector.isChineseBlock(jpSign) shouldBe false
        }

        // Normal & Kanji-heavy Japanese manga dialogue (shared Kanji like 別/会/真/話/種/経/個/還 must NOT false-trigger)
        val kanjiHeavyJapanesePage = listOf(
            block(1, "生徒会長の判断は本当に正しいのか、誰にも分からない。"),
            block(2, "別の種類の問題が既に発生しているはずだ！"),
            block(3, "もう一度確認してみよう。"),
        )
        ChineseContentDetector.analyzePage(kanjiHeavyJapanesePage).isChinese shouldBe false
    }

    @Test
    fun `isChineseBlock isolates scanlation credit boxes without matching Japanese bubbles`() {
        ChineseContentDetector.isChineseBlock("本汉化仅供学习交流，禁止转载！") shouldBe true
        ChineseContentDetector.isChineseBlock("圖源：阿明  翻譯：小櫻  嵌字：阿凱") shouldBe true
        ChineseContentDetector.isChineseBlock("汉化组招募翻译与修图嵌字交流群") shouldBe true
        ChineseContentDetector.isChineseBlock("你们怎么还没过来呀？") shouldBe true

        // Japanese dialogue and short Kanji signs must return false
        ChineseContentDetector.isChineseBlock("おはよう、先輩！") shouldBe false
        ChineseContentDetector.isChineseBlock("生徒会長室") shouldBe false
        ChineseContentDetector.isChineseBlock("本当にありがとう！") shouldBe false
    }
}
