package mihon.feature.translation.data.vision

import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM layout, punctuation mapping, and color sampling helpers for [CanvasTypesetter].
 */
internal object TypesetterLayout {

    const val VERTICAL_ASPECT_THRESHOLD = 1.15f
    const val MIN_FONT_SIZE_PX = 10f
    const val MAX_FONT_SIZE_PX = 160f
    private const val LOW_VARIANCE_THRESHOLD = 950f
    private const val DOMINANT_CLUSTER_MIN_RATIO = 0.62f
    private const val COMFORT_SCALE_RATIO = 0.86f
    private const val VERTICAL_CELL_HEIGHT_FACTOR = 1.06f
    private const val VERTICAL_COLUMN_WIDTH_FACTOR = 1.22f
    private const val HORIZONTAL_LINE_HEIGHT_FACTOR = 1.24f
    private const val CONSECUTIVE_ELLIPSIS_ADVANCE = 0.78f
    private const val CONSECUTIVE_DASH_ADVANCE = 0.72f
    private const val CORNER_PUNCTUATION_ADVANCE = 0.85f
    private const val TATE_CHU_YOKO_PUNCT_SCALE = 0.84f
    private const val TATE_CHU_YOKO_ALNUM_SCALE = 0.82f

    private val TATE_CHU_YOKO_PUNCT_PAIRS = setOf(
        "！？", "？！", "！！", "？？",
        "!?", "?!", "!!", "??",
        "!？", "！?", "?！", "？!",
    )

    private const val DARK_INK_COLOR = 0xFF181818.toInt()
    private const val LIGHT_INK_COLOR = 0xFFF5F5F5.toInt()
    private const val DEFAULT_WHITE_BG = 0xFFFFFFFF.toInt()

    private val CLOSING_PUNCTUATION = setOf(
        '。', '，', '、', '！', '？', '：', '；',
        '.', ',', '!', '?', ':', ';',
        '」', '』', '）', ')', '】', '》', '〉', '〕', '｝', '}', '］', ']',
        '﹂', '﹄', '︶', '︼', '︾', '﹀', '︸', '﹈',
        '…', '⋯', '‥',
    )

    private val CORNER_PUNCTUATION = setOf('，', '。', '、')

    private val ELLIPSIS_CHARS = setOf('…', '⋯', '‥')
    private val DASH_CHARS = setOf('—', '–', '―')

    private val OPENING_ROTATED_BRACKETS = setOf(
        '(', '（', '[', '［', '{', '｛',
        '「', '『', '【', '《', '〈', '〔',
    )

    private val CLOSING_ROTATED_BRACKETS = setOf(
        ')', '）', ']', '］', '}', '｝',
        '」', '』', '】', '》', '〉', '〕',
    )

    /**
     * Horizontal punctuation and brackets that must be rotated +90 degrees clockwise on Canvas
     * instead of relying on font-specific Unicode vertical presentation forms.
     */
    internal val ROTATABLE_VERTICAL_PUNCTUATION = setOf(
        '…', '⋯', '‥',
        '—', '–', '―', '-',
        '~', '～', '〜', 'ー',
        '(', ')', '（', '）',
        '[', ']', '［', '］',
        '{', '}', '｛', '｝',
        '「', '」', '『', '』',
        '【', '】', '《', '》',
        '〈', '〉', '〔', '〕',
    )

    enum class BackingStyle {
        SOLID_BUBBLE,
        SOFT_TRANSLUCENT_WITH_STROKE,
        FLOATING_STROKE_ONLY,
    }

    data class BackgroundSample(
        val dominantColor: Int,
        val textColor: Int,
        val variance: Float,
        val isLowVariance: Boolean,
    )

    data class VerticalGlyph(
        val text: String,
        val rotateDegrees: Float = 0f,
        val offsetXFraction: Float = 0f,
        val offsetYFraction: Float = 0f,
        val cellAdvanceFactor: Float = 1f,
        val centerByInkBounds: Boolean = false,
        val fontScaleFactor: Float = 1f,
        val isTateChuYoko: Boolean = false,
    ) {
        constructor(
            char: Char,
            rotateDegrees: Float = 0f,
            offsetXFraction: Float = 0f,
            offsetYFraction: Float = 0f,
            cellAdvanceFactor: Float = 1f,
            centerByInkBounds: Boolean = false,
        ) : this(
            text = char.toString(),
            rotateDegrees = rotateDegrees,
            offsetXFraction = offsetXFraction,
            offsetYFraction = offsetYFraction,
            cellAdvanceFactor = cellAdvanceFactor,
            centerByInkBounds = centerByInkBounds,
        )

        val char: Char
            get() = text.first()
    }

    sealed interface TextLayoutPlan {
        val fontSizePx: Float

        data class Vertical(
            override val fontSizePx: Float,
            val columns: List<List<VerticalGlyph>>,
            val cellHeightPx: Float,
            val columnSpacingPx: Float,
        ) : TextLayoutPlan {
            val totalWidthPx: Float
                get() = columns.size * columnSpacingPx
            val totalHeightPx: Float
                get() = columns.maxOfOrNull(::columnHeightPx) ?: 0f

            fun columnHeightPx(column: List<VerticalGlyph>): Float {
                var sum = 0f
                for (glyph in column) {
                    sum += glyph.cellAdvanceFactor * cellHeightPx
                }
                return sum
            }
        }

        data class Horizontal(
            override val fontSizePx: Float,
            val lines: List<String>,
            val lineHeightPx: Float,
            val maxLineWidthPx: Float,
        ) : TextLayoutPlan {
            val totalHeightPx: Float
                get() = lines.size * lineHeightPx
        }
    }

    fun shouldRenderBlock(block: TextBlock, sfxMode: SfxTranslationMode): Boolean {
        if (block.translatedText.isBlank()) return false
        if (block.width < 4f || block.height < 4f) return false
        if (block.isSfx && sfxMode == SfxTranslationMode.SPEECH_ONLY_KEEP_SFX) return false
        return true
    }

    fun shouldUseVerticalLayout(block: TextBlock): Boolean {
        return block.isVertical || block.height > block.width * VERTICAL_ASPECT_THRESHOLD
    }

    fun resolveBackingStyle(
        block: TextBlock,
        sample: BackgroundSample,
        sfxMode: SfxTranslationMode,
    ): BackingStyle {
        if (block.isSfx && sfxMode == SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE) {
            return BackingStyle.FLOATING_STROKE_ONLY
        }
        return if (sample.isLowVariance) {
            BackingStyle.SOLID_BUBBLE
        } else {
            BackingStyle.SOFT_TRANSLUCENT_WITH_STROKE
        }
    }

    fun mapVerticalGlyph(ch: Char): VerticalGlyph {
        return when (ch) {
            in ROTATABLE_VERTICAL_PUNCTUATION -> {
                val bracketNudgeY = when (ch) {
                    in OPENING_ROTATED_BRACKETS -> 0.08f
                    in CLOSING_ROTATED_BRACKETS -> -0.08f
                    else -> 0f
                }
                VerticalGlyph(
                    char = ch,
                    rotateDegrees = 90f,
                    offsetYFraction = bracketNudgeY,
                    centerByInkBounds = true,
                )
            }
            in CORNER_PUNCTUATION -> VerticalGlyph(
                char = ch,
                offsetXFraction = 0.26f,
                offsetYFraction = -0.22f,
                cellAdvanceFactor = CORNER_PUNCTUATION_ADVANCE,
                centerByInkBounds = true,
            )
            else -> VerticalGlyph(ch)
        }
    }

    fun analyzeBorderPixels(
        pixels: IntArray,
        explicitBackgroundColor: Int? = null,
        explicitTextColor: Int? = null,
    ): BackgroundSample {
        if (pixels.isEmpty()) {
            val bg = explicitBackgroundColor?.let(::withOpaqueAlpha) ?: DEFAULT_WHITE_BG
            val fg = explicitTextColor?.let(::withOpaqueAlpha) ?: contrastingTextColor(bg)
            return BackgroundSample(
                dominantColor = bg,
                textColor = fg,
                variance = 0f,
                isLowVariance = true,
            )
        }

        // Quantize RGB into 8x8x8 buckets so thin black ink lines crossing a bubble border don't skew fill color
        val bucketCounts = IntArray(512)
        val bucketSumR = LongArray(512)
        val bucketSumG = LongArray(512)
        val bucketSumB = LongArray(512)

        var lumSum = 0.0
        var lumSqSum = 0.0

        for (argb in pixels) {
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            val bucket = ((r shr 5) shl 6) or ((g shr 5) shl 3) or (b shr 5)
            bucketCounts[bucket]++
            bucketSumR[bucket] += r.toLong()
            bucketSumG[bucket] += g.toLong()
            bucketSumB[bucket] += b.toLong()

            val lum = luminance(r, g, b).toDouble()
            lumSum += lum
            lumSqSum += lum * lum
        }

        var bestBucket = 0
        var bestCount = 0
        for (i in bucketCounts.indices) {
            if (bucketCounts[i] > bestCount) {
                bestCount = bucketCounts[i]
                bestBucket = i
            }
        }

        val dominantR = (bucketSumR[bestBucket] / bestCount).toInt().coerceIn(0, 255)
        val dominantG = (bucketSumG[bestBucket] / bestCount).toInt().coerceIn(0, 255)
        val dominantB = (bucketSumB[bestBucket] / bestCount).toInt().coerceIn(0, 255)

        // Include immediately adjacent buckets when computing cluster ratio so subtle JPEG noise stays low-variance
        val bestBr = (bestBucket shr 6) and 0x07
        val bestBg = (bestBucket shr 3) and 0x07
        val bestBb = bestBucket and 0x07
        var clusterCount = 0
        for (dr in -1..1) {
            val nr = bestBr + dr
            if (nr !in 0..7) continue
            for (dg in -1..1) {
                val ng = bestBg + dg
                if (ng !in 0..7) continue
                for (db in -1..1) {
                    val nb = bestBb + db
                    if (nb !in 0..7) continue
                    clusterCount += bucketCounts[(nr shl 6) or (ng shl 3) or nb]
                }
            }
        }

        val count = pixels.size.toDouble()
        val meanLum = lumSum / count
        val variance = (lumSqSum / count - meanLum * meanLum).coerceAtLeast(0.0).toFloat()
        val clusterRatio = clusterCount.toFloat() / pixels.size.toFloat()

        val sampledDominant = packRgb(dominantR, dominantG, dominantB)
        val finalBg = explicitBackgroundColor?.let(::withOpaqueAlpha) ?: sampledDominant
        val finalFg = explicitTextColor?.let(::withOpaqueAlpha) ?: contrastingTextColor(finalBg)
        val isLowVariance = variance <= LOW_VARIANCE_THRESHOLD || clusterRatio >= DOMINANT_CLUSTER_MIN_RATIO

        return BackgroundSample(
            dominantColor = finalBg,
            textColor = finalFg,
            variance = variance,
            isLowVariance = isLowVariance,
        )
    }

    fun contrastingTextColor(backgroundColor: Int): Int {
        val r = (backgroundColor shr 16) and 0xFF
        val g = (backgroundColor shr 8) and 0xFF
        val b = backgroundColor and 0xFF
        return if (luminance(r, g, b) >= 140f) DARK_INK_COLOR else LIGHT_INK_COLOR
    }

    fun withAlpha(color: Int, alpha: Int): Int {
        return ((alpha.coerceIn(0, 255)) shl 24) or (color and 0x00FFFFFF)
    }

    private fun withOpaqueAlpha(color: Int): Int = withAlpha(color, 0xFF)

    private fun packRgb(r: Int, g: Int, b: Int): Int {
        return (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    }

    private fun luminance(r: Int, g: Int, b: Int): Float {
        return 0.299f * r + 0.587f * g + 0.114f * b
    }

    fun computeOptimalLayout(
        text: String,
        boxWidth: Float,
        boxHeight: Float,
        vertical: Boolean,
        fontScale: Float,
        measureTextWidth: (String, Float) -> Float = ::defaultMeasureTextWidth,
    ): TextLayoutPlan {
        val normalizedText = normalizeText(text)
        val usableWidth = (boxWidth * 0.92f).coerceAtLeast(MIN_FONT_SIZE_PX)
        val usableHeight = (boxHeight * 0.92f).coerceAtLeast(MIN_FONT_SIZE_PX)
        val clampedScale = fontScale.coerceIn(
            TranslationPreferences.MIN_FONT_SCALE,
            TranslationPreferences.MAX_FONT_SCALE,
        )

        val upperBound = min(MAX_FONT_SIZE_PX, max(MIN_FONT_SIZE_PX, min(usableWidth, usableHeight)))

        var low = MIN_FONT_SIZE_PX
        var high = upperBound
        repeat(14) {
            val mid = (low + high) * 0.5f
            val plan = buildPlanAtSize(normalizedText, usableWidth, usableHeight, vertical, mid, measureTextWidth)
            if (fitsWithin(plan, usableWidth, usableHeight)) {
                low = mid
            } else {
                high = mid
            }
        }

        val maxFittingSize = low
        val targetSize = (maxFittingSize * COMFORT_SCALE_RATIO * clampedScale)
            .coerceIn(MIN_FONT_SIZE_PX, maxFittingSize)

        return buildPlanAtSize(
            text = normalizedText,
            usableWidth = usableWidth,
            usableHeight = usableHeight,
            vertical = vertical,
            fontSizePx = targetSize,
            measureTextWidth = measureTextWidth,
        )
    }

    private fun fitsWithin(
        plan: TextLayoutPlan,
        usableWidth: Float,
        usableHeight: Float,
    ): Boolean {
        return when (plan) {
            is TextLayoutPlan.Vertical ->
                plan.totalWidthPx <= usableWidth + 0.5f && plan.totalHeightPx <= usableHeight + 0.5f
            is TextLayoutPlan.Horizontal ->
                plan.maxLineWidthPx <= usableWidth + 0.5f && plan.totalHeightPx <= usableHeight + 0.5f
        }
    }

    private fun buildPlanAtSize(
        text: String,
        usableWidth: Float,
        usableHeight: Float,
        vertical: Boolean,
        fontSizePx: Float,
        measureTextWidth: (String, Float) -> Float,
    ): TextLayoutPlan {
        return if (vertical) {
            val cellHeight = fontSizePx * VERTICAL_CELL_HEIGHT_FACTOR
            val columnSpacing = fontSizePx * VERTICAL_COLUMN_WIDTH_FACTOR
            val maxCharsPerColumn = max(1, (usableHeight / cellHeight).toInt())
            val columns = wrapVerticalColumns(text, maxCharsPerColumn)
            TextLayoutPlan.Vertical(
                fontSizePx = fontSizePx,
                columns = columns,
                cellHeightPx = cellHeight,
                columnSpacingPx = columnSpacing,
            )
        } else {
            val lineHeight = fontSizePx * HORIZONTAL_LINE_HEIGHT_FACTOR
            val lines = wrapHorizontalLines(text, usableWidth, fontSizePx, measureTextWidth)
            val maxLineWidth = lines.maxOfOrNull { measureTextWidth(it, fontSizePx) } ?: 0f
            TextLayoutPlan.Horizontal(
                fontSizePx = fontSizePx,
                lines = lines,
                lineHeightPx = lineHeight,
                maxLineWidthPx = maxLineWidth,
            )
        }
    }

    internal fun tokenizeVerticalGlyphs(paragraph: String): List<VerticalGlyph> {
        val glyphs = ArrayList<VerticalGlyph>(paragraph.length)
        var i = 0
        while (i < paragraph.length) {
            if (i + 1 < paragraph.length) {
                val pair = paragraph.substring(i, i + 2)
                if (pair in TATE_CHU_YOKO_PUNCT_PAIRS) {
                    glyphs.add(
                        VerticalGlyph(
                            text = pair,
                            centerByInkBounds = true,
                            fontScaleFactor = TATE_CHU_YOKO_PUNCT_SCALE,
                            isTateChuYoko = true,
                        ),
                    )
                    i += 2
                    continue
                }
                if (
                    isTateChuYokoAlnum(paragraph[i]) &&
                    isTateChuYokoAlnum(paragraph[i + 1]) &&
                    (i == 0 || !isAsciiAlnumBoundary(paragraph[i - 1])) &&
                    (i + 2 >= paragraph.length || !isAsciiAlnumBoundary(paragraph[i + 2]))
                ) {
                    glyphs.add(
                        VerticalGlyph(
                            text = pair,
                            centerByInkBounds = true,
                            fontScaleFactor = TATE_CHU_YOKO_ALNUM_SCALE,
                            isTateChuYoko = true,
                        ),
                    )
                    i += 2
                    continue
                }
            }
            glyphs.add(mapVerticalGlyph(paragraph[i]))
            i++
        }
        return glyphs
    }

    private fun isTateChuYokoAlnum(ch: Char): Boolean {
        return ch in '0'..'9' || ch in 'A'..'Z'
    }

    private fun isAsciiAlnumBoundary(ch: Char): Boolean {
        return ch in '0'..'9' || ch in 'A'..'Z' || ch in 'a'..'z'
    }

    internal fun wrapVerticalColumns(
        text: String,
        maxCharsPerColumn: Int,
    ): List<List<VerticalGlyph>> {
        val columns = mutableListOf<MutableList<VerticalGlyph>>()
        val paragraphs = text.split('\n')

        for (paragraph in paragraphs) {
            val trimmed = paragraph.trim()
            if (trimmed.isEmpty()) continue
            var current = mutableListOf<VerticalGlyph>()
            val tokens = tokenizeVerticalGlyphs(trimmed)

            for (glyph in tokens) {
                if (current.size >= maxCharsPerColumn) {
                    // Avoid starting a new column with closing punctuation when possible
                    if (glyph.char in CLOSING_PUNCTUATION && current.size > 1 && maxCharsPerColumn > 1) {
                        val carried = current.removeAt(current.lastIndex)
                        columns.add(current)
                        current = mutableListOf(carried, glyph)
                    } else {
                        columns.add(current)
                        current = mutableListOf(glyph)
                    }
                } else {
                    current.add(glyph)
                }
            }
            if (current.isNotEmpty()) {
                columns.add(current)
            }
        }

        if (columns.isEmpty()) {
            columns.add(mutableListOf())
        }
        return columns.map(::applyCohesiveVerticalSpacing)
    }

    private fun applyCohesiveVerticalSpacing(column: List<VerticalGlyph>): List<VerticalGlyph> {
        if (column.size <= 1) return column
        return column.mapIndexed { index, glyph ->
            if (glyph.isTateChuYoko) return@mapIndexed glyph
            val ch = glyph.char
            val prevGlyph = column.getOrNull(index - 1)?.takeIf { !it.isTateChuYoko }
            val nextGlyph = column.getOrNull(index + 1)?.takeIf { !it.isTateChuYoko }
            val prevChar = prevGlyph?.char
            val nextChar = nextGlyph?.char
            when {
                ch in ELLIPSIS_CHARS && (prevChar in ELLIPSIS_CHARS || nextChar in ELLIPSIS_CHARS) ->
                    glyph.copy(cellAdvanceFactor = CONSECUTIVE_ELLIPSIS_ADVANCE)
                ch in DASH_CHARS && (prevChar in DASH_CHARS || nextChar in DASH_CHARS) ->
                    glyph.copy(cellAdvanceFactor = CONSECUTIVE_DASH_ADVANCE)
                else -> glyph
            }
        }
    }

    internal fun wrapHorizontalLines(
        text: String,
        maxWidthPx: Float,
        fontSizePx: Float,
        measureTextWidth: (String, Float) -> Float = ::defaultMeasureTextWidth,
    ): List<String> {
        val lines = mutableListOf<String>()
        val paragraphs = text.split('\n')

        for (paragraph in paragraphs) {
            val trimmed = paragraph.trim()
            if (trimmed.isEmpty()) continue

            val tokens = tokenizeForHorizontalWrap(trimmed)
            val current = StringBuilder()

            for (token in tokens) {
                if (current.isEmpty()) {
                    if (measureTextWidth(token, fontSizePx) <= maxWidthPx || token.length <= 1) {
                        current.append(token)
                    } else {
                        splitLongToken(token, maxWidthPx, fontSizePx, measureTextWidth, lines, current)
                    }
                    continue
                }

                val candidate = current.toString() + token
                if (measureTextWidth(candidate, fontSizePx) <= maxWidthPx) {
                    current.append(token)
                } else if (token.length == 1 && token[0] in CLOSING_PUNCTUATION && current.length > 1) {
                    val lastChar = current[current.length - 1]
                    current.setLength(current.length - 1)
                    lines.add(current.toString().trimEnd())
                    current.clear()
                    current.append(lastChar).append(token)
                } else {
                    lines.add(current.toString().trimEnd())
                    current.clear()
                    val leadingTrimmed = token.trimStart()
                    if (leadingTrimmed.isNotEmpty()) {
                        if (measureTextWidth(leadingTrimmed, fontSizePx) <= maxWidthPx || leadingTrimmed.length <= 1) {
                            current.append(leadingTrimmed)
                        } else {
                            splitLongToken(leadingTrimmed, maxWidthPx, fontSizePx, measureTextWidth, lines, current)
                        }
                    }
                }
            }

            if (current.isNotEmpty()) {
                lines.add(current.toString().trimEnd())
            }
        }

        return lines.ifEmpty { listOf("") }
    }

    private fun splitLongToken(
        token: String,
        maxWidthPx: Float,
        fontSizePx: Float,
        measureTextWidth: (String, Float) -> Float,
        lines: MutableList<String>,
        current: StringBuilder,
    ) {
        for (ch in token) {
            val candidate = current.toString() + ch
            if (current.isNotEmpty() && measureTextWidth(candidate, fontSizePx) > maxWidthPx) {
                lines.add(current.toString())
                current.clear()
            }
            current.append(ch)
        }
    }

    private fun tokenizeForHorizontalWrap(paragraph: String): List<String> {
        val tokens = mutableListOf<String>()
        val asciiWord = StringBuilder()

        fun flushAscii() {
            if (asciiWord.isNotEmpty()) {
                tokens.add(asciiWord.toString())
                asciiWord.clear()
            }
        }

        for (ch in paragraph) {
            if (ch.code in 0x21..0x7E && ch.isLetterOrDigit()) {
                asciiWord.append(ch)
            } else {
                flushAscii()
                tokens.add(ch.toString())
            }
        }
        flushAscii()
        return tokens
    }

    private fun normalizeText(text: String): String {
        return text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("...", "…")
            .replace("--", "—")
            .trim()
    }

    internal fun defaultMeasureTextWidth(text: String, fontSizePx: Float): Float {
        var units = 0f
        for (ch in text) {
            units += if (ch.code <= 0x7F) 0.56f else 1.0f
        }
        return units * fontSizePx
    }
}
