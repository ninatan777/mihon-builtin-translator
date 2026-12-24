package mihon.feature.translation.data.vision

import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.floats.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DetectorPostProcessorTest {

    @Test
    fun `computeVerticalTiles keeps standard page intact and slices long strip with overlap`() {
        val singleTile = DetectorPostProcessor.computeVerticalTiles(imageWidth = 1000, imageHeight = 1500)
        singleTile shouldBe listOf(DetectorPostProcessor.TileSlice(top = 0, height = 1500))

        val webtoonTiles = DetectorPostProcessor.computeVerticalTiles(
            imageWidth = 800,
            imageHeight = 3600,
            overlapRatio = 0.20f,
        )
        webtoonTiles.size shouldBeGreaterThan 2
        webtoonTiles.first().top shouldBe 0
        webtoonTiles.last().bottom shouldBe 3600
        // Adjacent tiles must overlap by ~20%
        val overlapPx = webtoonTiles[0].bottom - webtoonTiles[1].top
        overlapPx.toFloat() shouldBeGreaterThan (webtoonTiles[0].height * 0.15f)
    }

    @Test
    fun `decodeHfRtDetrOutputs applies sigmoid ignores class 0 bubble and distinguishes speech vs SFX`() {
        // 3 queries, 3 classes: [0=bubble, 1=text_bubble, 2=text_free]
        val logits = floatArrayOf(
            // Query 0: high class 0 (bubble container), very low class 1 & 2 -> must be ignored!
            5.0f, -4.0f, -4.0f,
            // Query 1: high class 1 (text_bubble) -> sigmoid(2.2) ≈ 0.90, isSfx = false
            -2.0f, 2.2f, -3.0f,
            // Query 2: high class 2 (text_free) -> sigmoid(1.8) ≈ 0.86, isSfx = true
            -1.0f, -2.0f, 1.8f,
        )
        // Normalized (cx, cy, w, h) on a 1000x1000 tile at tileTopOffset = 500
        val boxes = floatArrayOf(
            0.5f, 0.5f, 0.4f, 0.4f,
            0.8f, 0.2f, 0.1f, 0.3f,
            0.2f, 0.3f, 0.2f, 0.08f,
        )

        val raw = DetectorPostProcessor.decodeHfRtDetrOutputs(
            logitsFlat = logits,
            numQueries = 3,
            numClasses = 3,
            predBoxesFlat = boxes,
            tileWidth = 1000,
            tileHeight = 1000,
            tileTopOffset = 500,
        )

        raw shouldHaveSize 2
        val speech = raw.first { it.classId == DetectorPostProcessor.CLASS_TEXT_BUBBLE }
        speech.left shouldBe 750f
        speech.right shouldBe 850f
        speech.top shouldBe 550f
        speech.bottom shouldBe 850f
        speech.score shouldBeGreaterThan 0.85f

        val sfx = raw.first { it.classId == DetectorPostProcessor.CLASS_TEXT_FREE }
        sfx.left shouldBe 100f
        sfx.right shouldBe 300f
        sfx.top shouldBe 760f
        sfx.bottom shouldBe 840f
    }

    @Test
    fun `decodeOfficialOutputs filters class 0 and low scores and applies tile offset`() {
        val labels = intArrayOf(
            DetectorPostProcessor.CLASS_BUBBLE,
            DetectorPostProcessor.CLASS_TEXT_BUBBLE,
            DetectorPostProcessor.CLASS_TEXT_FREE,
        )
        val scores = floatArrayOf(0.99f, 0.82f, 0.20f)
        val boxes = floatArrayOf(
            10f, 10f, 200f, 200f,
            100f, 50f, 180f, 250f,
            300f, 60f, 400f, 120f,
        )

        val decoded = DetectorPostProcessor.decodeOfficialOutputs(
            labels = labels,
            boxesFlat = boxes,
            scoresFlat = scores,
            tileWidth = 800,
            tileHeight = 1200,
            tileTopOffset = 1000,
        )

        decoded shouldHaveSize 1
        decoded.single().top shouldBe 1050f
        decoded.single().bottom shouldBe 1250f
        decoded.single().classId shouldBe DetectorPostProcessor.CLASS_TEXT_BUBBLE
    }

    @Test
    fun `finalizeDetections drops tiny boxes deduplicates seam overlaps via NMS sets isVertical and sorts RTL`() {
        val candidates = listOf(
            // Duplicate detection of the same speech bubble across two overlapping tiles
            DetectorPostProcessor.RawDetection(
                left = 600f,
                top = 950f,
                right = 680f,
                bottom = 1150f,
                score = 0.72f,
                classId = DetectorPostProcessor.CLASS_TEXT_BUBBLE,
            ),
            DetectorPostProcessor.RawDetection(
                left = 602f,
                top = 952f,
                right = 682f,
                bottom = 1148f,
                score = 0.91f,
                classId = DetectorPostProcessor.CLASS_TEXT_BUBBLE,
            ),
            // Horizontal SFX box on the left side of the same row
            DetectorPostProcessor.RawDetection(
                left = 100f,
                top = 980f,
                right = 260f,
                bottom = 1040f,
                score = 0.80f,
                classId = DetectorPostProcessor.CLASS_TEXT_FREE,
            ),
            // Tiny noise box (< 12px) -> must be dropped
            DetectorPostProcessor.RawDetection(
                left = 400f,
                top = 100f,
                right = 408f,
                bottom = 109f,
                score = 0.95f,
                classId = DetectorPostProcessor.CLASS_TEXT_BUBBLE,
            ),
        )

        val blocks = DetectorPostProcessor.finalizeDetections(
            candidates = candidates,
            imageWidth = 800,
            imageHeight = 2400,
        )

        blocks shouldHaveSize 2
        // Right bubble comes first in RTL manga reading order
        blocks[0].id shouldBe 1
        blocks[0].isVertical shouldBe true
        blocks[0].isSfx shouldBe false
        blocks[0].confidence shouldBe 0.91f

        // Left horizontal SFX comes second
        blocks[1].id shouldBe 2
        blocks[1].isVertical shouldBe false
        blocks[1].isSfx shouldBe true
    }
}
