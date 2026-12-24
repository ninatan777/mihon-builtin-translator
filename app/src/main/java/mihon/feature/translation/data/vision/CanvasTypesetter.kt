package mihon.feature.translation.data.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.get
import androidx.core.graphics.withTranslation
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.font.TranslationFontManager
import mihon.feature.translation.data.vision.TypesetterLayout.BackingStyle
import mihon.feature.translation.data.vision.TypesetterLayout.TextLayoutPlan
import mihon.feature.translation.domain.engine.ImageTypesetter
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.max
import kotlin.math.min
import kotlin.time.TimeSource

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class CanvasTypesetter(
    private val fontManager: TranslationFontManager,
    private val debugLogger: TranslationDebugLogger,
) : ImageTypesetter {

    override suspend fun render(
        original: Bitmap,
        blocks: List<TextBlock>,
        fontScale: Float,
        sfxMode: SfxTranslationMode,
    ): Bitmap = withContext(Dispatchers.Default) {
        val mark = TimeSource.Monotonic.markNow()
        val output = original.copy(Bitmap.Config.ARGB_8888, true)
            ?: return@withContext original
        val renderable = blocks.filter { TypesetterLayout.shouldRenderBlock(it, sfxMode) }
        if (renderable.isEmpty()) {
            return@withContext output
        }

        val canvas = Canvas(output)
        val activeTypeface = fontManager.currentTypeface()
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = activeTypeface
            style = Paint.Style.FILL
        }
        val strokePaint = Paint(fillPaint).apply {
            style = Paint.Style.STROKE
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val backingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        val imageWidth = output.width
        val imageHeight = output.height

        for (block in renderable) {
            val rect = clampBlockRect(block, imageWidth, imageHeight) ?: continue
            val borderPixels = sampleBorderRing(output, rect)
            val sample = TypesetterLayout.analyzeBorderPixels(
                pixels = borderPixels,
                explicitBackgroundColor = block.backgroundColor,
                explicitTextColor = block.textColor,
            )
            val backingStyle = TypesetterLayout.resolveBackingStyle(block, sample, sfxMode)

            drawBacking(canvas, rect, sample, backingStyle, backingPaint)

            val vertical = TypesetterLayout.shouldUseVerticalLayout(block)
            val plan = TypesetterLayout.computeOptimalLayout(
                text = block.translatedText,
                boxWidth = rect.width(),
                boxHeight = rect.height(),
                vertical = vertical,
                fontScale = fontScale,
                measureTextWidth = { str, sizePx ->
                    fillPaint.textSize = sizePx
                    fillPaint.measureText(str)
                },
            )

            val needsStroke = backingStyle != BackingStyle.SOLID_BUBBLE
            drawTextPlan(
                canvas = canvas,
                rect = rect,
                plan = plan,
                textColor = sample.textColor,
                strokeColor = sample.dominantColor,
                drawStroke = needsStroke,
                fillPaint = fillPaint,
                strokePaint = strokePaint,
            )
        }

        debugLogger.debug("TYPESET") {
            "Rendered ${renderable.size} blocks on ${imageWidth}x$imageHeight " +
                "fontScale=$fontScale sfx=$sfxMode in ${mark.elapsedNow().inWholeMilliseconds}ms"
        }
        output
    }

    private fun clampBlockRect(block: TextBlock, imageWidth: Int, imageHeight: Int): RectF? {
        val left = block.left.coerceIn(0f, imageWidth.toFloat())
        val top = block.top.coerceIn(0f, imageHeight.toFloat())
        val right = block.right.coerceIn(0f, imageWidth.toFloat())
        val bottom = block.bottom.coerceIn(0f, imageHeight.toFloat())
        if (right - left < 4f || bottom - top < 4f) return null
        return RectF(left, top, right, bottom)
    }

    private fun sampleBorderRing(bitmap: Bitmap, rect: RectF): IntArray {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return IntArray(0)

        val margin = max(2, (min(rect.width(), rect.height()) * 0.05f).toInt())
        val x0 = (rect.left.toInt() - margin).coerceIn(0, width - 1)
        val y0 = (rect.top.toInt() - margin).coerceIn(0, height - 1)
        val x1 = (rect.right.toInt() + margin).coerceIn(0, width - 1)
        val y1 = (rect.bottom.toInt() + margin).coerceIn(0, height - 1)

        val stepX = max(1, (x1 - x0) / 16)
        val stepY = max(1, (y1 - y0) / 16)
        val samples = ArrayList<Int>(72)

        var x = x0
        while (x <= x1) {
            samples.add(bitmap[x, y0])
            samples.add(bitmap[x, y1])
            x += stepX
        }
        var y = y0 + stepY
        while (y < y1) {
            samples.add(bitmap[x0, y])
            samples.add(bitmap[x1, y])
            y += stepY
        }

        return samples.toIntArray()
    }

    private fun drawBacking(
        canvas: Canvas,
        rect: RectF,
        sample: TypesetterLayout.BackgroundSample,
        backingStyle: BackingStyle,
        backingPaint: Paint,
    ) {
        if (backingStyle == BackingStyle.FLOATING_STROKE_ONLY) return

        val padRatio = if (backingStyle == BackingStyle.SOFT_TRANSLUCENT_WITH_STROKE) {
            SOFT_BACKING_PADDING_RATIO
        } else {
            SOLID_BACKING_PADDING_RATIO
        }
        val pad = min(rect.width(), rect.height()) * padRatio
        val padded = RectF(
            (rect.left - pad).coerceAtLeast(0f),
            (rect.top - pad).coerceAtLeast(0f),
            (rect.right + pad).coerceAtMost(canvas.width.toFloat()),
            (rect.bottom + pad).coerceAtMost(canvas.height.toFloat()),
        )

        when (backingStyle) {
            BackingStyle.SOLID_BUBBLE -> {
                backingPaint.color = sample.dominantColor
                val aspect = padded.width() / padded.height().coerceAtLeast(1f)
                if (aspect in 0.65f..1.5f) {
                    val cornerRadius = min(padded.width(), padded.height()) * 0.28f
                    canvas.drawRoundRect(padded, cornerRadius, cornerRadius, backingPaint)
                } else {
                    val cornerRadius = min(padded.width(), padded.height()) * 0.22f
                    canvas.drawRoundRect(padded, cornerRadius, cornerRadius, backingPaint)
                }
            }
            BackingStyle.SOFT_TRANSLUCENT_WITH_STROKE -> {
                backingPaint.color = TypesetterLayout.withAlpha(sample.dominantColor, SOFT_BACKING_ALPHA)
                val cornerRadius = min(padded.width(), padded.height()) * 0.18f
                canvas.drawRoundRect(padded, cornerRadius, cornerRadius, backingPaint)
            }
            BackingStyle.FLOATING_STROKE_ONLY -> Unit
        }
    }

    private fun drawTextPlan(
        canvas: Canvas,
        rect: RectF,
        plan: TextLayoutPlan,
        textColor: Int,
        strokeColor: Int,
        drawStroke: Boolean,
        fillPaint: Paint,
        strokePaint: Paint,
    ) {
        fillPaint.textSize = plan.fontSizePx
        fillPaint.color = textColor
        strokePaint.textSize = plan.fontSizePx
        strokePaint.color = strokeColor
        strokePaint.strokeWidth = max(2.5f, plan.fontSizePx * 0.18f)

        val metrics = fillPaint.fontMetrics
        val glyphCenterOffsetY = -(metrics.ascent + metrics.descent) * 0.5f

        when (plan) {
            is TextLayoutPlan.Vertical -> {
                fillPaint.textAlign = Paint.Align.CENTER
                strokePaint.textAlign = Paint.Align.CENTER
                val boundsScratch = Rect()

                val totalWidth = plan.totalWidthPx
                val startRightCenterX = rect.centerX() + (totalWidth * 0.5f) - (plan.columnSpacingPx * 0.5f)

                for ((colIndex, column) in plan.columns.withIndex()) {
                    if (column.isEmpty()) continue
                    val colCenterX = startRightCenterX - colIndex * plan.columnSpacingPx
                    val colHeight = plan.columnHeightPx(column)
                    var cursorY = rect.centerY() - (colHeight * 0.5f)

                    for (glyph in column) {
                        val glyphCellHeight = plan.cellHeightPx * glyph.cellAdvanceFactor
                        val cx = colCenterX + glyph.offsetXFraction * plan.fontSizePx
                        val cy = cursorY + (glyphCellHeight * 0.5f) +
                            glyph.offsetYFraction * plan.fontSizePx
                        cursorY += glyphCellHeight

                        drawVerticalGlyph(
                            canvas = canvas,
                            glyph = glyph,
                            cx = cx,
                            cy = cy,
                            glyphCenterOffsetY = glyphCenterOffsetY,
                            drawStroke = drawStroke,
                            fillPaint = fillPaint,
                            strokePaint = strokePaint,
                            boundsScratch = boundsScratch,
                        )
                    }
                }
            }
            is TextLayoutPlan.Horizontal -> {
                fillPaint.textAlign = Paint.Align.CENTER
                strokePaint.textAlign = Paint.Align.CENTER

                val totalHeight = plan.totalHeightPx
                val centerX = rect.centerX()
                val startLineCenterY = rect.centerY() - (totalHeight * 0.5f) + (plan.lineHeightPx * 0.5f)

                for ((lineIndex, line) in plan.lines.withIndex()) {
                    if (line.isEmpty()) continue
                    val baselineY = startLineCenterY + lineIndex * plan.lineHeightPx + glyphCenterOffsetY
                    if (drawStroke) {
                        canvas.drawText(line, centerX, baselineY, strokePaint)
                    }
                    canvas.drawText(line, centerX, baselineY, fillPaint)
                }
            }
        }
    }

    private fun drawVerticalGlyph(
        canvas: Canvas,
        glyph: TypesetterLayout.VerticalGlyph,
        cx: Float,
        cy: Float,
        glyphCenterOffsetY: Float,
        drawStroke: Boolean,
        fillPaint: Paint,
        strokePaint: Paint,
        boundsScratch: Rect,
    ) {
        val str = glyph.char.toString()
        if (glyph.rotateDegrees != 0f || glyph.centerByInkBounds) {
            val prevFillAlign = fillPaint.textAlign
            val prevStrokeAlign = strokePaint.textAlign
            fillPaint.textAlign = Paint.Align.LEFT
            strokePaint.textAlign = Paint.Align.LEFT
            fillPaint.getTextBounds(str, 0, str.length, boundsScratch)

            val drawX: Float
            val drawY: Float
            if (!boundsScratch.isEmpty) {
                drawX = -(boundsScratch.left + boundsScratch.right) * 0.5f
                drawY = -(boundsScratch.top + boundsScratch.bottom) * 0.5f
            } else {
                drawX = -fillPaint.measureText(str) * 0.5f
                drawY = glyphCenterOffsetY
            }

            try {
                canvas.withTranslation(cx, cy) {
                    if (glyph.rotateDegrees != 0f) {
                        rotate(glyph.rotateDegrees)
                    }
                    if (drawStroke) {
                        drawText(str, drawX, drawY, strokePaint)
                    }
                    drawText(str, drawX, drawY, fillPaint)
                }
            } finally {
                fillPaint.textAlign = prevFillAlign
                strokePaint.textAlign = prevStrokeAlign
            }
        } else {
            if (drawStroke) {
                canvas.drawText(str, cx, cy + glyphCenterOffsetY, strokePaint)
            }
            canvas.drawText(str, cx, cy + glyphCenterOffsetY, fillPaint)
        }
    }

    companion object {
        private const val SOLID_BACKING_PADDING_RATIO = 0.06f
        private const val SOFT_BACKING_PADDING_RATIO = 0.08f
        private const val SOFT_BACKING_ALPHA = 242
    }
}
