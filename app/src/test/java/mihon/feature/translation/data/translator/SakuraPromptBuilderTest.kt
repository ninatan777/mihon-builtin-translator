package mihon.feature.translation.data.translator

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

class SakuraPromptBuilderTest {

    @Test
    fun `builds native Sakura-1_5B ChatML prompt without glossary overhead when no glossary terms match`() {
        val prompt = SakuraPromptBuilder.buildPrompt(
            japaneseText = "  今日もいい天気ですね！ ",
            glossary = mapOf("魔王" to "大魔王"),
        )

        prompt shouldBe
            "<|im_start|>system\n" +
            "${SakuraPromptBuilder.SYSTEM_PROMPT}<|im_end|>\n" +
            "<|im_start|>user\n" +
            "将下面的日文文本翻译成中文：今日もいい天気ですね！<|im_end|>\n" +
            "<|im_start|>assistant\n"
        prompt shouldNotContain "根据以下术语表"
    }

    @Test
    fun `injects only matching glossary entries in Sakura v1_0 arrow format`() {
        val prompt = SakuraPromptBuilder.buildPrompt(
            japaneseText = "先輩、アリスが待ってるよ！",
            glossary = mapOf(
                "先輩" to "学长",
                "アリス" to "爱丽丝",
                "ギルド" to "公会",
            ),
        )

        prompt shouldContain "根据以下术语表（可以为空）：\n先輩->学长\nアリス->爱丽丝\n将下面的日文文本翻译成中文：先輩、アリスが待ってるよ！"
        prompt shouldNotContain "ギルド"
    }

    @Test
    fun `cleanOutput strips ChatML stop tags echoed prefixes and blank lines`() {
        val raw = "  译文：学长，爱丽丝在等你哦！<|im_end|>\n<|im_start|>user\nextra"
        SakuraPromptBuilder.cleanOutput(raw) shouldBe "学长，爱丽丝在等你哦！"
    }
}
