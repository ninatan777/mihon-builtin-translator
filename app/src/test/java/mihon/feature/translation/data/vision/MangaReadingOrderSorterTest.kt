package mihon.feature.translation.data.vision

import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import mihon.feature.translation.domain.model.TextBlock
import org.junit.jupiter.api.Test

class MangaReadingOrderSorterTest {

    private fun block(
        label: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): TextBlock {
        return TextBlock(
            id = 0,
            left = left,
            top = top,
            right = right,
            bottom = bottom,
            isVertical = true,
            originalText = label,
        )
    }

    @Test
    fun `orders multi-row manga panels top-to-bottom across rows and right-to-left within each row`() {
        val bottomLeft = block("row2-left", left = 40f, top = 520f, right = 140f, bottom = 700f)
        val topRight = block("row1-right", left = 620f, top = 50f, right = 740f, bottom = 240f)
        val bottomRight = block("row2-right", left = 600f, top = 500f, right = 720f, bottom = 710f)
        val topLeft = block("row1-left", left = 80f, top = 60f, right = 200f, bottom = 250f)
        val topMiddle = block("row1-mid", left = 350f, top = 55f, right = 460f, bottom = 230f)

        val sorted = MangaReadingOrderSorter.sort(
            listOf(bottomLeft, topLeft, bottomRight, topMiddle, topRight),
        )

        sorted.map { it.originalText } shouldBe listOf(
            "row1-right",
            "row1-mid",
            "row1-left",
            "row2-right",
            "row2-left",
        )
        sorted.map { it.id } shouldBe listOf(1, 2, 3, 4, 5)
    }

    @Test
    fun `orders vertically stacked bubbles inside the same right column top-to-bottom before moving left`() {
        val rightUpper = block("right-upper", left = 600f, top = 40f, right = 720f, bottom = 180f)
        val rightLower = block("right-lower", left = 610f, top = 210f, right = 730f, bottom = 360f)
        val leftTall = block("left-tall", left = 80f, top = 50f, right = 220f, bottom = 350f)

        val sorted = MangaReadingOrderSorter.sort(listOf(leftTall, rightLower, rightUpper))

        sorted.map { it.originalText } shouldBe listOf(
            "right-upper",
            "right-lower",
            "left-tall",
        )
        sorted.map { it.id } shouldBe listOf(1, 2, 3)
    }

    @Test
    fun `handles overlapping diagonal cluster where exact XY-cut cannot split cleanly`() {
        // Overlapping boxes forming an irreducible cluster across two row bands
        val upperRight = block("upper-right", left = 400f, top = 100f, right = 650f, bottom = 320f)
        val upperLeft = block("upper-left", left = 150f, top = 120f, right = 430f, bottom = 340f)
        val lowerCenter = block("lower-center", left = 250f, top = 300f, right = 550f, bottom = 520f)

        val sorted = MangaReadingOrderSorter.sort(listOf(lowerCenter, upperLeft, upperRight))

        sorted.first().originalText shouldBe "upper-right"
        sorted.last().originalText shouldBe "lower-center"
        sorted.map { it.id } shouldBe listOf(1, 2, 3)
    }

    @Test
    fun `returns empty list for empty input and normalizes single block ID to 1`() {
        MangaReadingOrderSorter.sort(emptyList()).shouldBeEmpty()

        val single = MangaReadingOrderSorter.sort(
            listOf(block("only", left = 10f, top = 20f, right = 80f, bottom = 120f).copy(id = 99)),
        )
        single.size shouldBe 1
        single.single().id shouldBe 1
    }
}
