package mihon.feature.translation.harness

import mihon.feature.translation.data.vision.TypesetterInpainter
import mihon.feature.translation.data.vision.TypesetterInpainter.InpaintMode
import mihon.feature.translation.data.vision.TypesetterInpainter.NormalizedBox
import mihon.feature.translation.data.vision.TypesetterLayout
import mihon.feature.translation.data.vision.TypesetterLayout.TextLayoutPlan
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.geom.Rectangle2D
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/**
 * Desktop AWT mirror of Android `CanvasTypesetter`, executing the exact shared
 * [TypesetterInpainter] pixel masks and [TypesetterLayout] vertical/horizontal/tate-chu-yoko layout.
 */
internal class DesktopTypesetter(
    customFontFile: File? = null,
) {

    data class BlockRenderSummary(
        val blockId: Int,
        val inpaintMode: InpaintMode,
        val modifiedPixels: Int,
        val fontSizePx: Float,
        val vertical: Boolean,
    )

    data class RenderOutcome(
        val translatedImage: BufferedImage,
        val compareImage: BufferedImage,
        val blockSummaries: Map<Int, BlockRenderSummary>,
        val bubbleFillCount: Int,
        val strokeInpaintCount: Int,
        val elapsedMs: Long,
        val fontFamilyUsed: String,
    )

    private val baseFont: Font = loadBaseComicFont(customFontFile)

    fun renderTranslatedPage(
        original: BufferedImage,
        blocks: List<TextBlock>,
        fontScale: Float,
        sfxMode: SfxTranslationMode,
    ): RenderOutcome {
        val mark = TimeSource.Monotonic.markNow()
        val output = copyAsArgb(original)
        val renderable = blocks.filter { TypesetterLayout.shouldRenderBlock(it, sfxMode) }
        val summaries = LinkedHashMap<Int, BlockRenderSummary>(renderable.size)
        var bubbleFilledCount = 0
        var strokeInpaintedCount = 0

        if (renderable.isNotEmpty()) {
            val g2d = output.createGraphics()
            try {
                configureHighQualityGraphics(g2d)
                val imgW = output.width
                val imgH = output.height

                for (block in renderable) {
                    val clampedBox = clampBlockBox(block, imgW, imgH) ?: continue
                    val roi = TypesetterInpainter.computeRoiBounds(clampedBox, imgW, imgH) ?: continue
                    val roiW = roi.width
                    val roiH = roi.height
                    val roiPixels = output.getRGB(roi.left, roi.top, roiW, roiH, null, 0, roiW)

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
                        output.setRGB(roi.left, roi.top, roiW, roiH, roiPixels, 0, roiW)
                    }
                    when (inpaint.mode) {
                        InpaintMode.BUBBLE_INTERIOR_FILL -> bubbleFilledCount++
                        InpaintMode.STROKE_MASK_INPAINT -> strokeInpaintedCount++
                        InpaintMode.NO_ERASE_FLOATING -> Unit
                    }

                    val layoutRect = Rectangle2D.Float(
                        inpaint.layoutBox.left,
                        inpaint.layoutBox.top,
                        inpaint.layoutBox.width,
                        inpaint.layoutBox.height,
                    )
                    val vertical = TypesetterLayout.shouldUseVerticalLayout(block)
                    val plan = TypesetterLayout.computeOptimalLayout(
                        text = block.translatedText,
                        boxWidth = layoutRect.width,
                        boxHeight = layoutRect.height,
                        vertical = vertical,
                        fontScale = fontScale,
                        measureTextWidth = { str, sizePx ->
                            val f = baseFont.deriveFont(Font.BOLD, sizePx)
                            g2d.getFontMetrics(f).stringWidth(str).toFloat()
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
                            g2d = g2d,
                            rect = layoutRect,
                            plan = plan,
                            glowBaseColor = inpaint.strokeColor,
                            canvasW = imgW.toFloat(),
                            canvasH = imgH.toFloat(),
                        )
                    }

                    drawTextPlan(
                        g2d = g2d,
                        rect = layoutRect,
                        plan = plan,
                        textColor = inpaint.textColor,
                        strokeColor = inpaint.strokeColor,
                        drawStroke = drawStroke,
                        strokeWidthPx = strokeWidthPx,
                    )

                    summaries[block.id] = BlockRenderSummary(
                        blockId = block.id,
                        inpaintMode = inpaint.mode,
                        modifiedPixels = inpaint.modifiedPixelCount,
                        fontSizePx = plan.fontSizePx,
                        vertical = vertical,
                    )
                }
            } finally {
                g2d.dispose()
            }
        }

        val compare = buildSideBySideCompare(original, output)
        return RenderOutcome(
            translatedImage = output,
            compareImage = compare,
            blockSummaries = summaries,
            bubbleFillCount = bubbleFilledCount,
            strokeInpaintCount = strokeInpaintedCount,
            elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            fontFamilyUsed = baseFont.fontName,
        )
    }

    /**
     * Renders an annotated OCR diagnostic overlay for `--mode ocr-only` so visual inspection works
     * without making any cloud API call.
     */
    fun renderOcrDiagnosticPreview(
        original: BufferedImage,
        diagnostics: List<DesktopVisionPipeline.BlockDiagnostic>,
    ): RenderOutcome {
        val mark = TimeSource.Monotonic.markNow()
        val output = copyAsArgb(original)
        val g2d = output.createGraphics()
        try {
            configureHighQualityGraphics(g2d)
            g2d.stroke = BasicStroke(2.5f)
            val badgeFont = baseFont.deriveFont(Font.BOLD, 14f)
            g2d.font = badgeFont

            for (diag in diagnostics) {
                val b = diag.block
                val boxColor = when {
                    diag.disposition != DesktopVisionPipeline.BlockDisposition.TRANSLATE -> Color(0x9E, 0x9E, 0x9E)
                    b.isSfx -> Color(0xFF, 0x91, 0x00)
                    b.isFreeText -> Color(0x29, 0x79, 0xFF)
                    else -> Color(0x00, 0xC8, 0x53)
                }
                val x = b.left.roundToInt()
                val y = b.top.roundToInt()
                val w = b.width.roundToInt().coerceAtLeast(2)
                val h = b.height.roundToInt().coerceAtLeast(2)

                g2d.color = Color(boxColor.red, boxColor.green, boxColor.blue, 42)
                g2d.fillRect(x, y, w, h)
                g2d.color = boxColor
                g2d.drawRect(x, y, w, h)

                val tag = "#${b.id}"
                val fm = g2d.fontMetrics
                val tw = fm.stringWidth(tag) + 8
                val th = fm.height
                val badgeY = (y - th).coerceAtLeast(0)
                g2d.color = boxColor
                g2d.fillRect(x, badgeY, tw, th)
                g2d.color = Color.WHITE
                g2d.drawString(tag, x + 4, badgeY + fm.ascent)
            }
        } finally {
            g2d.dispose()
        }

        return RenderOutcome(
            translatedImage = output,
            compareImage = buildSideBySideCompare(original, output),
            blockSummaries = emptyMap(),
            bubbleFillCount = 0,
            strokeInpaintCount = 0,
            elapsedMs = mark.elapsedNow().inWholeMilliseconds,
            fontFamilyUsed = baseFont.fontName,
        )
    }

    private fun drawTightFeatheredTextGlow(
        g2d: Graphics2D,
        rect: Rectangle2D.Float,
        plan: TextLayoutPlan,
        glowBaseColor: Int,
        canvasW: Float,
        canvasH: Float,
    ) {
        val sizedFont = baseFont.deriveFont(Font.BOLD, plan.fontSizePx)
        val fm = g2d.getFontMetrics(sizedFont)
        when (plan) {
            is TextLayoutPlan.Vertical -> {
                val startRightCenterX = rect.centerX.toFloat() +
                    (plan.totalWidthPx * 0.5f) - (plan.columnSpacingPx * 0.5f)
                val halfColW = plan.fontSizePx * 0.54f
                for ((colIndex, column) in plan.columns.withIndex()) {
                    if (column.isEmpty()) continue
                    val colCenterX = startRightCenterX - colIndex * plan.columnSpacingPx
                    val colHeight = plan.columnHeightPx(column)
                    val topY = rect.centerY.toFloat() - colHeight * 0.5f
                    val botY = topY + colHeight
                    drawFeatheredCapsuleLayers(
                        g2d = g2d,
                        coreLeft = colCenterX - halfColW,
                        coreTop = topY - plan.fontSizePx * 0.12f,
                        coreRight = colCenterX + halfColW,
                        coreBottom = botY + plan.fontSizePx * 0.12f,
                        fontSizePx = plan.fontSizePx,
                        glowBaseColor = glowBaseColor,
                        canvasW = canvasW,
                        canvasH = canvasH,
                    )
                }
            }
            is TextLayoutPlan.Horizontal -> {
                val centerX = rect.centerX.toFloat()
                val startLineTopY = rect.centerY.toFloat() - plan.totalHeightPx * 0.5f
                for ((lineIndex, line) in plan.lines.withIndex()) {
                    if (line.isEmpty()) continue
                    val lineW = fm.stringWidth(line).toFloat()
                    if (lineW <= 0f) continue
                    val topY = startLineTopY + lineIndex * plan.lineHeightPx
                    val botY = topY + plan.lineHeightPx
                    drawFeatheredCapsuleLayers(
                        g2d = g2d,
                        coreLeft = centerX - lineW * 0.5f - plan.fontSizePx * 0.12f,
                        coreTop = topY,
                        coreRight = centerX + lineW * 0.5f + plan.fontSizePx * 0.12f,
                        coreBottom = botY,
                        fontSizePx = plan.fontSizePx,
                        glowBaseColor = glowBaseColor,
                        canvasW = canvasW,
                        canvasH = canvasH,
                    )
                }
            }
        }
    }

    private fun drawFeatheredCapsuleLayers(
        g2d: Graphics2D,
        coreLeft: Float,
        coreTop: Float,
        coreRight: Float,
        coreBottom: Float,
        fontSizePx: Float,
        glowBaseColor: Int,
        canvasW: Float,
        canvasH: Float,
    ) {
        for (layer in GLOW_FEATHER_EXPANSIONS.indices) {
            val expand = fontSizePx * GLOW_FEATHER_EXPANSIONS[layer]
            val left = (coreLeft - expand).coerceAtLeast(0f)
            val top = (coreTop - expand).coerceAtLeast(0f)
            val right = (coreRight + expand).coerceAtMost(canvasW)
            val bottom = (coreBottom + expand).coerceAtMost(canvasH)
            val w = (right - left).coerceAtLeast(0f)
            val h = (bottom - top).coerceAtLeast(0f)
            val arc = min(w, h) * 0.90f
            g2d.color = argbColor(TypesetterLayout.withAlpha(glowBaseColor, GLOW_FEATHER_ALPHAS[layer]))
            g2d.fill(RoundRectangle2D.Float(left, top, w, h, arc, arc))
        }
    }

    private fun drawTextPlan(
        g2d: Graphics2D,
        rect: Rectangle2D.Float,
        plan: TextLayoutPlan,
        textColor: Int,
        strokeColor: Int,
        drawStroke: Boolean,
        strokeWidthPx: Float,
    ) {
        val sizedFont = baseFont.deriveFont(Font.BOLD, plan.fontSizePx)
        val fm = g2d.getFontMetrics(sizedFont)
        val glyphCenterOffsetY = (fm.ascent - fm.descent) * 0.5f
        val fillCol = argbColor(textColor)
        val strokeCol = argbColor(strokeColor)

        when (plan) {
            is TextLayoutPlan.Vertical -> {
                val startRightCenterX = rect.centerX.toFloat() +
                    (plan.totalWidthPx * 0.5f) - (plan.columnSpacingPx * 0.5f)
                val maxCellWidthPx = plan.columnSpacingPx * 0.92f

                for ((colIndex, column) in plan.columns.withIndex()) {
                    if (column.isEmpty()) continue
                    val colCenterX = startRightCenterX - colIndex * plan.columnSpacingPx
                    val colHeight = plan.columnHeightPx(column)
                    var cursorY = rect.centerY.toFloat() - colHeight * 0.5f

                    for (glyph in column) {
                        val glyphCellHeight = plan.cellHeightPx * glyph.cellAdvanceFactor
                        val cx = colCenterX + glyph.offsetXFraction * plan.fontSizePx
                        val cy = cursorY + glyphCellHeight * 0.5f + glyph.offsetYFraction * plan.fontSizePx
                        cursorY += glyphCellHeight

                        drawVerticalGlyph(
                            g2d = g2d,
                            sizedFont = sizedFont,
                            glyph = glyph,
                            cx = cx,
                            cy = cy,
                            baseFontSizePx = plan.fontSizePx,
                            maxCellWidthPx = maxCellWidthPx,
                            baseStrokeWidthPx = strokeWidthPx,
                            glyphCenterOffsetY = glyphCenterOffsetY,
                            drawStroke = drawStroke,
                            fillColor = fillCol,
                            strokeColor = strokeCol,
                        )
                    }
                }
            }
            is TextLayoutPlan.Horizontal -> {
                val centerX = rect.centerX.toFloat()
                val startLineCenterY = rect.centerY.toFloat() -
                    (plan.totalHeightPx * 0.5f) + (plan.lineHeightPx * 0.5f)
                for ((lineIndex, line) in plan.lines.withIndex()) {
                    if (line.isEmpty()) continue
                    val lineW = fm.stringWidth(line).toFloat()
                    val drawX = centerX - lineW * 0.5f
                    val baselineY = startLineCenterY + lineIndex * plan.lineHeightPx + glyphCenterOffsetY
                    drawStrokedAndFilledString(
                        g2d = g2d,
                        font = sizedFont,
                        text = line,
                        x = drawX,
                        y = baselineY,
                        drawStroke = drawStroke,
                        strokeWidthPx = strokeWidthPx,
                        fillColor = fillCol,
                        strokeColor = strokeCol,
                    )
                }
            }
        }
    }

    private fun drawVerticalGlyph(
        g2d: Graphics2D,
        sizedFont: Font,
        glyph: TypesetterLayout.VerticalGlyph,
        cx: Float,
        cy: Float,
        baseFontSizePx: Float,
        maxCellWidthPx: Float,
        baseStrokeWidthPx: Float,
        glyphCenterOffsetY: Float,
        drawStroke: Boolean,
        fillColor: Color,
        strokeColor: Color,
    ) {
        if (glyph.isTateChuYoko) {
            drawTateChuYokoGlyph(
                g2d = g2d,
                glyph = glyph,
                cx = cx,
                cy = cy,
                baseFontSizePx = baseFontSizePx,
                maxCellWidthPx = maxCellWidthPx,
                baseStrokeWidthPx = baseStrokeWidthPx,
                drawStroke = drawStroke,
                fillColor = fillColor,
                strokeColor = strokeColor,
            )
            return
        }

        val str = glyph.text
        val savedTx: AffineTransform = g2d.transform
        try {
            if (glyph.rotateDegrees != 0f || glyph.centerByInkBounds) {
                val gv = sizedFont.createGlyphVector(g2d.fontRenderContext, str)
                val vb = gv.visualBounds
                val drawX = -(vb.x + vb.width * 0.5).toFloat()
                val drawY = -(vb.y + vb.height * 0.5).toFloat()
                g2d.translate(cx.toDouble(), cy.toDouble())
                if (glyph.rotateDegrees != 0f) {
                    g2d.rotate(Math.toRadians(glyph.rotateDegrees.toDouble()))
                }
                drawGlyphVectorWithStroke(
                    g2d = g2d,
                    gv = gv,
                    x = drawX,
                    y = drawY,
                    drawStroke = drawStroke,
                    strokeWidthPx = baseStrokeWidthPx,
                    fillColor = fillColor,
                    strokeColor = strokeColor,
                )
            } else {
                val fm = g2d.getFontMetrics(sizedFont)
                val drawX = cx - fm.stringWidth(str) * 0.5f
                val drawY = cy + glyphCenterOffsetY
                drawStrokedAndFilledString(
                    g2d = g2d,
                    font = sizedFont,
                    text = str,
                    x = drawX,
                    y = drawY,
                    drawStroke = drawStroke,
                    strokeWidthPx = baseStrokeWidthPx,
                    fillColor = fillColor,
                    strokeColor = strokeColor,
                )
            }
        } finally {
            g2d.transform = savedTx
        }
    }

    private fun drawTateChuYokoGlyph(
        g2d: Graphics2D,
        glyph: TypesetterLayout.VerticalGlyph,
        cx: Float,
        cy: Float,
        baseFontSizePx: Float,
        maxCellWidthPx: Float,
        baseStrokeWidthPx: Float,
        drawStroke: Boolean,
        fillColor: Color,
        strokeColor: Color,
    ) {
        val str = glyph.text
        var targetSize = (baseFontSizePx * glyph.fontScaleFactor).coerceAtLeast(TypesetterLayout.MIN_FONT_SIZE_PX)
        var tcyFont = baseFont.deriveFont(Font.BOLD, targetSize)
        var effectiveStroke = if (drawStroke) {
            max(MIN_STROKE_WIDTH_PX * 0.8f, baseStrokeWidthPx * glyph.fontScaleFactor)
        } else {
            0f
        }

        val savedTx = g2d.transform
        try {
            val isFullwidthPunctPair = str.length == 2 && str.all { it == '！' || it == '？' }
            if (isFullwidthPunctPair) {
                val gv0 = tcyFont.createGlyphVector(g2d.fontRenderContext, str[0].toString())
                val gv1 = tcyFont.createGlyphVector(g2d.fontRenderContext, str[1].toString())
                val b0 = gv0.visualBounds
                val b1 = gv1.visualBounds
                val gap = targetSize * 0.14
                val totalW = b0.width + gap + b1.width
                val startX = -totalW * 0.5
                val x0 = (startX - b0.x).toFloat()
                val x1 = (startX + b0.width + gap - b1.x).toFloat()
                val unionTop = min(b0.y, b1.y)
                val unionBottom = max(b0.y + b0.height, b1.y + b1.height)
                val drawY = -((unionTop + unionBottom) * 0.5).toFloat()

                g2d.translate(cx.toDouble(), cy.toDouble())
                drawGlyphVectorWithStroke(g2d, gv0, x0, drawY, drawStroke, effectiveStroke, fillColor, strokeColor)
                drawGlyphVectorWithStroke(g2d, gv1, x1, drawY, drawStroke, effectiveStroke, fillColor, strokeColor)
                return
            }

            val measuredW = g2d.getFontMetrics(tcyFont).stringWidth(str).toFloat()
            if (measuredW > maxCellWidthPx && measuredW > 0f && maxCellWidthPx > 0f) {
                val fitScale = (maxCellWidthPx / measuredW).coerceIn(0.65f, 1f)
                targetSize *= fitScale
                tcyFont = baseFont.deriveFont(Font.BOLD, targetSize)
                effectiveStroke *= fitScale
            }

            val gv = tcyFont.createGlyphVector(g2d.fontRenderContext, str)
            val vb = gv.visualBounds
            val drawX = -(vb.x + vb.width * 0.5).toFloat()
            val drawY = -(vb.y + vb.height * 0.5).toFloat()
            g2d.translate(cx.toDouble(), cy.toDouble())
            drawGlyphVectorWithStroke(g2d, gv, x = drawX, y = drawY, drawStroke, effectiveStroke, fillColor, strokeColor)
        } finally {
            g2d.transform = savedTx
        }
    }

    private fun drawStrokedAndFilledString(
        g2d: Graphics2D,
        font: Font,
        text: String,
        x: Float,
        y: Float,
        drawStroke: Boolean,
        strokeWidthPx: Float,
        fillColor: Color,
        strokeColor: Color,
    ) {
        val gv = font.createGlyphVector(g2d.fontRenderContext, text)
        drawGlyphVectorWithStroke(g2d, gv, x, y, drawStroke, strokeWidthPx, fillColor, strokeColor)
    }

    private fun drawGlyphVectorWithStroke(
        g2d: Graphics2D,
        gv: java.awt.font.GlyphVector,
        x: Float,
        y: Float,
        drawStroke: Boolean,
        strokeWidthPx: Float,
        fillColor: Color,
        strokeColor: Color,
    ) {
        val outline = gv.getOutline(x, y)
        if (drawStroke && strokeWidthPx > 0f) {
            g2d.color = strokeColor
            g2d.stroke = BasicStroke(strokeWidthPx, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g2d.draw(outline)
        }
        g2d.color = fillColor
        g2d.fill(outline)
    }

    private fun clampBlockBox(block: TextBlock, imageWidth: Int, imageHeight: Int): NormalizedBox? {
        val left = block.left.coerceIn(0f, imageWidth.toFloat())
        val top = block.top.coerceIn(0f, imageHeight.toFloat())
        val right = block.right.coerceIn(0f, imageWidth.toFloat())
        val bottom = block.bottom.coerceIn(0f, imageHeight.toFloat())
        if (right - left < 4f || bottom - top < 4f) return null
        return NormalizedBox(left = left, top = top, right = right, bottom = bottom)
    }

    companion object {
        private const val MIN_STROKE_WIDTH_PX = 2.5f
        private const val INPAINTED_FLOATING_STROKE_RATIO = 0.14f
        private const val FLOATING_NO_ERASE_STROKE_RATIO = 0.18f
        private val GLOW_FEATHER_EXPANSIONS = floatArrayOf(0.26f, 0.14f, 0.04f)
        private val GLOW_FEATHER_ALPHAS = intArrayOf(34, 66, 98)
        private const val COMPARE_DIVIDER_PX = 12

        private val PREFERRED_CJK_FAMILIES = listOf(
            "Resource Han Rounded CN",
            "Source Han Sans SC",
            "Noto Sans CJK SC",
            "Microsoft YaHei UI",
            "Microsoft YaHei",
            "PingFang SC",
            "SimHei",
        )

        fun copyAsArgb(src: BufferedImage): BufferedImage {
            val dst = BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_ARGB)
            val g = dst.createGraphics()
            try {
                g.drawImage(src, 0, 0, null)
            } finally {
                g.dispose()
            }
            return dst
        }

        private fun buildSideBySideCompare(left: BufferedImage, right: BufferedImage): BufferedImage {
            val w = left.width
            val h = max(left.height, right.height)
            val compare = BufferedImage(w * 2 + COMPARE_DIVIDER_PX, h, BufferedImage.TYPE_INT_RGB)
            val g = compare.createGraphics()
            try {
                g.color = Color(0x1E, 0x20, 0x26)
                g.fillRect(0, 0, compare.width, h)
                g.drawImage(left, 0, 0, null)
                g.drawImage(right, w + COMPARE_DIVIDER_PX, 0, null)
            } finally {
                g.dispose()
            }
            return compare
        }

        private fun configureHighQualityGraphics(g2d: Graphics2D) {
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2d.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2d.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g2d.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
        }

        private fun argbColor(argb: Int): Color {
            val a = (argb ushr 24) and 0xFF
            val r = (argb ushr 16) and 0xFF
            val g = (argb ushr 8) and 0xFF
            val b = argb and 0xFF
            return Color(r, g, b, a)
        }

        private fun loadBaseComicFont(customFontFile: File?): Font {
            if (customFontFile != null) {
                require(customFontFile.isFile) { "Custom font file not found: ${customFontFile.absolutePath}" }
                return Font.createFont(Font.TRUETYPE_FONT, customFontFile).deriveFont(Font.BOLD, 24f)
            }
            val available = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .availableFontFamilyNames
                .associateBy { it.lowercase() }
            for (candidate in PREFERRED_CJK_FAMILIES) {
                val match = available[candidate.lowercase()]
                if (match != null) {
                    return Font(match, Font.BOLD, 24)
                }
            }
            return Font(Font.SANS_SERIF, Font.BOLD, 24)
        }
    }
}
