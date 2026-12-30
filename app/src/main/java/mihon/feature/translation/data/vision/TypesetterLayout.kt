package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM layout, punctuation mapping, and color sampling helpers for manga typesetting.
 */
internal object TypesetterLayout {

    const val VERTICAL_ASPECT_THRESHOLD = 1.15f
    const val MIN_FONT_SIZE_PX = 10f
    const val MAX_FONT_SIZE_PX = 160f
    const val MIN_FONT_SCALE = 0.7f
    const val MAX_FONT_SCALE = 1.5f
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

    fun withAlpha(color: Int, alpha: Int): Int {
        return ((alpha.coerceIn(0, 255)) shl 24) or (color and 0x00FFFFFF)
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
            MIN_FONT_SCALE,
            MAX_FONT_SCALE,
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
