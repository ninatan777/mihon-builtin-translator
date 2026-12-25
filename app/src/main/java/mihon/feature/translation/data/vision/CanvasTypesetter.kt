package mihon.feature.translation.data.vision

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import androidx.core.graphics.withTranslation
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.font.TranslationFontManager
import mihon.feature.translation.data.vision.TypesetterInpainter.InpaintMode
import mihon.feature.translation.data.vision.TypesetterInpainter.NormalizedBox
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
        var renderCompleted = false
        try {
            val renderable = blocks.filter { TypesetterLayout.shouldRenderBlock(it, sfxMode) }
            if (renderable.isEmpty()) {
                renderCompleted = true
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
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }

            val imageWidth = output.width
            val imageHeight = output.height
            var bubbleFilledCount = 0
            var strokeInpaintedCount = 0

            for (block in renderable) {
                val clampedBox = clampBlockBox(block, imageWidth, imageHeight) ?: continue
                val roi = TypesetterInpainter.computeRoiBounds(clampedBox, imageWidth, imageHeight) ?: continue
                val roiW = roi.width
                val roiH = roi.height
                val roiPixels = IntArray(roiW * roiH)
                output.getPixels(roiPixels, 0, roiW, roi.left, roi.top, roiW, roiH)

                val inpaint = TypesetterInpainter.inpaintRoi(
                    roiPixels = roiPixels,
                    roiWidth = roiW,
                    roiHeight = roiH,
                    roiLeft = roi.left,
                    roiTop = roi.top,
                    blockRect = clampedBox,
                    isFreeText = block.isFreeText,
                    isSfx = block.isSfx,
                    sfxMode = sfxMode,
                    explicitBackgroundColor = block.backgroundColor,
                    explicitTextColor = block.textColor,
                )

                if (inpaint.modifiedPixelCount > 0) {
                    output.setPixels(roiPixels, 0, roiW, roi.left, roi.top, roiW, roiH)
                }
                when (inpaint.mode) {
                    InpaintMode.BUBBLE_INTERIOR_FILL -> bubbleFilledCount++
                    InpaintMode.STROKE_MASK_INPAINT -> strokeInpaintedCount++
                    InpaintMode.NO_ERASE_FLOATING -> Unit
                }

                val layoutRect = RectF(
                    inpaint.layoutBox.left,
                    inpaint.layoutBox.top,
                    inpaint.layoutBox.right,
                    inpaint.layoutBox.bottom,
                )
                val vertical = TypesetterLayout.shouldUseVerticalLayout(block)
                val plan = TypesetterLayout.computeOptimalLayout(
                    text = block.translatedText,
                    boxWidth = layoutRect.width(),
                    boxHeight = layoutRect.height(),
                    vertical = vertical,
                    fontScale = fontScale,
                    measureTextWidth = { str, sizePx ->
                        fillPaint.textSize = sizePx
                        fillPaint.measureText(str)
                    },
                )

                val drawStroke = inpaint.mode != InpaintMode.BUBBLE_INTERIOR_FILL
                val strokeRatio = if (inpaint.mode == InpaintMode.NO_ERASE_FLOATING) {
                    FLOATING_NO_ERASE_STROKE_RATIO
                } else {
                    INPAINTED_FLOATING_STROKE_RATIO
                }
                val strokeWidthPx = if (drawStroke) {
                    max(MIN_STROKE_WIDTH_PX, plan.fontSizePx * strokeRatio)
                } else {
                    0f
                }

                if (inpaint.mode == InpaintMode.STROKE_MASK_INPAINT && inpaint.needsClutterGlow) {
                    drawTightFeatheredTextGlow(
                        canvas = canvas,
                        rect = layoutRect,
                        plan = plan,
                        glowBaseColor = inpaint.strokeColor,
                        fillPaint = fillPaint,
                        glowPaint = glowPaint,
                    )
                }

                drawTextPlan(
                    canvas = canvas,
                    rect = layoutRect,
                    plan = plan,
                    textColor = inpaint.textColor,
                    strokeColor = inpaint.strokeColor,
                    drawStroke = drawStroke,
                    strokeWidthPx = strokeWidthPx,
                    fillPaint = fillPaint,
                    strokePaint = strokePaint,
                )
            }

            debugLogger.debug("TYPESET") {
                "Rendered ${renderable.size} blocks (bubble=$bubbleFilledCount, inpaint=$strokeInpaintedCount) " +
                    "on ${imageWidth}x$imageHeight fontScale=$fontScale sfx=$sfxMode " +
                    "in ${mark.elapsedNow().inWholeMilliseconds}ms"
            }
            renderCompleted = true
            output
        } finally {
            if (!renderCompleted && output !== original && !output.isRecycled) {
                output.recycle()
            }
        }
    }

    private fun clampBlockBox(block: TextBlock, imageWidth: Int, imageHeight: Int): NormalizedBox? {
        val left = block.left.coerceIn(0f, imageWidth.toFloat())
        val top = block.top.coerceIn(0f, imageHeight.toFloat())
        val right = block.right.coerceIn(0f, imageWidth.toFloat())
        val bottom = block.bottom.coerceIn(0f, imageHeight.toFloat())
        if (right - left < 4f || bottom - top < 4f) return null
        return NormalizedBox(left = left, top = top, right = right, bottom = bottom)
    }

    /**
     * Draws a tight 3-step feathered glow strictly around the laid-out glyph columns/lines (never a loose box
     * over the full detection rect) when unbubbled text sits over extreme high-variance artwork clutter.
     */
    private fun drawTightFeatheredTextGlow(
        canvas: Canvas,
        rect: RectF,
        plan: TextLayoutPlan,
        glowBaseColor: Int,
        fillPaint: Paint,
        glowPaint: Paint,
    ) {
        fillPaint.textSize = plan.fontSizePx
        val capsuleScratch = RectF()

        when (plan) {
            is TextLayoutPlan.Vertical -> {
                val totalWidth = plan.totalWidthPx
                val startRightCenterX = rect.centerX() + (totalWidth * 0.5f) - (plan.columnSpacingPx * 0.5f)
                val halfColW = plan.fontSizePx * 0.54f

                for ((colIndex, column) in plan.columns.withIndex()) {
                    if (column.isEmpty()) continue
                    val colCenterX = startRightCenterX - colIndex * plan.columnSpacingPx
                    val colHeight = plan.columnHeightPx(column)
                    val topY = rect.centerY() - colHeight * 0.5f
                    val botY = topY + colHeight
                    drawFeatheredCapsuleLayers(
                        canvas = canvas,
                        coreLeft = colCenterX - halfColW,
                        coreTop = topY - plan.fontSizePx * 0.12f,
                        coreRight = colCenterX + halfColW,
                        coreBottom = botY + plan.fontSizePx * 0.12f,
                        fontSizePx = plan.fontSizePx,
                        glowBaseColor = glowBaseColor,
                        glowPaint = glowPaint,
                        scratch = capsuleScratch,
                    )
                }
            }
            is TextLayoutPlan.Horizontal -> {
                val totalHeight = plan.totalHeightPx
                val centerX = rect.centerX()
                val startLineTopY = rect.centerY() - totalHeight * 0.5f

                for ((lineIndex, line) in plan.lines.withIndex()) {
                    if (line.isEmpty()) continue
                    val lineW = fillPaint.measureText(line)
                    if (lineW <= 0f) continue
                    val topY = startLineTopY + lineIndex * plan.lineHeightPx
                    val botY = topY + plan.lineHeightPx
                    drawFeatheredCapsuleLayers(
                        canvas = canvas,
                        coreLeft = centerX - lineW * 0.5f - plan.fontSizePx * 0.12f,
                        coreTop = topY,
                        coreRight = centerX + lineW * 0.5f + plan.fontSizePx * 0.12f,
                        coreBottom = botY,
                        fontSizePx = plan.fontSizePx,
                        glowBaseColor = glowBaseColor,
                        glowPaint = glowPaint,
                        scratch = capsuleScratch,
                    )
                }
            }
        }
    }

    private fun drawFeatheredCapsuleLayers(
        canvas: Canvas,
        coreLeft: Float,
        coreTop: Float,
        coreRight: Float,
        coreBottom: Float,
        fontSizePx: Float,
        glowBaseColor: Int,
        glowPaint: Paint,
        scratch: RectF,
    ) {
        for (layer in 0 until GLOW_FEATHER_EXPANSIONS.size) {
            val expand = fontSizePx * GLOW_FEATHER_EXPANSIONS[layer]
            scratch.set(
                (coreLeft - expand).coerceAtLeast(0f),
                (coreTop - expand).coerceAtLeast(0f),
                (coreRight + expand).coerceAtMost(canvas.width.toFloat()),
                (coreBottom + expand).coerceAtMost(canvas.height.toFloat()),
            )
            val radius = min(scratch.width(), scratch.height()) * 0.45f
            glowPaint.color = TypesetterLayout.withAlpha(glowBaseColor, GLOW_FEATHER_ALPHAS[layer])
            canvas.drawRoundRect(scratch, radius, radius, glowPaint)
        }
    }

    private fun drawTextPlan(
        canvas: Canvas,
        rect: RectF,
        plan: TextLayoutPlan,
        textColor: Int,
        strokeColor: Int,
        drawStroke: Boolean,
        strokeWidthPx: Float,
        fillPaint: Paint,
        strokePaint: Paint,
    ) {
        fillPaint.textSize = plan.fontSizePx
        fillPaint.color = textColor
        strokePaint.textSize = plan.fontSizePx
        strokePaint.color = strokeColor
        strokePaint.strokeWidth = strokeWidthPx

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
                            baseFontSizePx = plan.fontSizePx,
                            maxCellWidthPx = plan.columnSpacingPx * 0.92f,
                            baseStrokeWidthPx = strokeWidthPx,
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
        baseFontSizePx: Float,
        maxCellWidthPx: Float,
        baseStrokeWidthPx: Float,
        glyphCenterOffsetY: Float,
        drawStroke: Boolean,
        fillPaint: Paint,
        strokePaint: Paint,
        boundsScratch: Rect,
    ) {
        if (glyph.isTateChuYoko) {
            drawTateChuYokoGlyph(
                canvas = canvas,
                glyph = glyph,
                cx = cx,
                cy = cy,
                baseFontSizePx = baseFontSizePx,
                maxCellWidthPx = maxCellWidthPx,
                baseStrokeWidthPx = baseStrokeWidthPx,
                glyphCenterOffsetY = glyphCenterOffsetY,
                drawStroke = drawStroke,
                fillPaint = fillPaint,
                strokePaint = strokePaint,
                boundsScratch = boundsScratch,
            )
            return
        }

        val str = glyph.text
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

    private fun drawTateChuYokoGlyph(
        canvas: Canvas,
        glyph: TypesetterLayout.VerticalGlyph,
        cx: Float,
        cy: Float,
        baseFontSizePx: Float,
        maxCellWidthPx: Float,
        baseStrokeWidthPx: Float,
        glyphCenterOffsetY: Float,
        drawStroke: Boolean,
        fillPaint: Paint,
        strokePaint: Paint,
        boundsScratch: Rect,
    ) {
        val str = glyph.text
        val prevFillSize = fillPaint.textSize
        val prevStrokeSize = strokePaint.textSize
        val prevStrokeWidth = strokePaint.strokeWidth
        val prevFillAlign = fillPaint.textAlign
        val prevStrokeAlign = strokePaint.textAlign

        try {
            fillPaint.textAlign = Paint.Align.LEFT
            strokePaint.textAlign = Paint.Align.LEFT
            val targetSize = (baseFontSizePx * glyph.fontScaleFactor).coerceAtLeast(TypesetterLayout.MIN_FONT_SIZE_PX)
            fillPaint.textSize = targetSize
            strokePaint.textSize = targetSize
            strokePaint.strokeWidth = if (drawStroke) {
                max(MIN_STROKE_WIDTH_PX * 0.8f, baseStrokeWidthPx * glyph.fontScaleFactor)
            } else {
                0f
            }

            val isFullwidthPunctPair = str.length == 2 && str.all { it == '！' || it == '？' }
            if (isFullwidthPunctPair) {
                val firstStr = str[0].toString()
                val secondStr = str[1].toString()
                fillPaint.getTextBounds(firstStr, 0, 1, boundsScratch)
                val b0Left = boundsScratch.left
                val b0Width = boundsScratch.width().coerceAtLeast(1)
                val b0Top = boundsScratch.top
                val b0Bottom = boundsScratch.bottom

                fillPaint.getTextBounds(secondStr, 0, 1, boundsScratch)
                val b1Left = boundsScratch.left
                val b1Width = boundsScratch.width().coerceAtLeast(1)
                val b1Top = boundsScratch.top
                val b1Bottom = boundsScratch.bottom

                val gap = targetSize * 0.14f
                val totalInkWidth = b0Width + gap + b1Width
                val startInkX = -totalInkWidth * 0.5f
                val drawX0 = startInkX - b0Left
                val drawX1 = startInkX + b0Width + gap - b1Left
                val unionTop = min(b0Top, b1Top)
                val unionBottom = max(b0Bottom, b1Bottom)
                val drawY = -(unionTop + unionBottom) * 0.5f

                canvas.withTranslation(cx, cy) {
                    if (drawStroke) {
                        drawText(firstStr, drawX0, drawY, strokePaint)
                        drawText(secondStr, drawX1, drawY, strokePaint)
                    }
                    drawText(firstStr, drawX0, drawY, fillPaint)
                    drawText(secondStr, drawX1, drawY, fillPaint)
                }
                return
            }

            val measuredW = fillPaint.measureText(str)
            if (measuredW > maxCellWidthPx && measuredW > 0f && maxCellWidthPx > 0f) {
                val fitScale = (maxCellWidthPx / measuredW).coerceIn(0.65f, 1f)
                val fittedSize = targetSize * fitScale
                fillPaint.textSize = fittedSize
                strokePaint.textSize = fittedSize
                if (drawStroke) {
                    strokePaint.strokeWidth *= fitScale
                }
            }

            fillPaint.getTextBounds(str, 0, str.length, boundsScratch)
            val drawX: Float
            val drawY: Float
            if (!boundsScratch.isEmpty) {
                drawX = -(boundsScratch.left + boundsScratch.right) * 0.5f
                drawY = -(boundsScratch.top + boundsScratch.bottom) * 0.5f
            } else {
                drawX = -fillPaint.measureText(str) * 0.5f
                drawY = glyphCenterOffsetY * glyph.fontScaleFactor
            }

            canvas.withTranslation(cx, cy) {
                if (drawStroke) {
                    drawText(str, drawX, drawY, strokePaint)
                }
                drawText(str, drawX, drawY, fillPaint)
            }
        } finally {
            fillPaint.textSize = prevFillSize
            strokePaint.textSize = prevStrokeSize
            strokePaint.strokeWidth = prevStrokeWidth
            fillPaint.textAlign = prevFillAlign
            strokePaint.textAlign = prevStrokeAlign
        }
    }

    companion object {
        private const val MIN_STROKE_WIDTH_PX = 2.5f
        private const val INPAINTED_FLOATING_STROKE_RATIO = 0.14f
        private const val FLOATING_NO_ERASE_STROKE_RATIO = 0.18f
        private val GLOW_FEATHER_EXPANSIONS = floatArrayOf(0.26f, 0.14f, 0.04f)
        private val GLOW_FEATHER_ALPHAS = intArrayOf(34, 66, 98)
    }
}
