package mihon.feature.translation.data.vision

import mihon.feature.translation.domain.model.TextBlock
import kotlin.math.max
import kotlin.math.min

/**
 * Pure JVM manga reading-order sorter: orders panel rows top-to-bottom and bubbles right-to-left
 * within each row (with vertically stacked bubbles in the same column ordered top-to-bottom).
 */
internal object MangaReadingOrderSorter {

    fun sort(blocks: List<TextBlock>): List<TextBlock> {
        if (blocks.isEmpty()) return emptyList()
        if (blocks.size == 1) return listOf(blocks.first().copy(id = 1))

        val ordered = sortRecursive(blocks, preferHorizontalSplit = true)
        return ordered.mapIndexed { index, block ->
            block.copy(id = index + 1)
        }
    }

    private fun sortRecursive(
        blocks: List<TextBlock>,
        preferHorizontalSplit: Boolean,
    ): List<TextBlock> {
        if (blocks.size <= 1) return blocks

        if (preferHorizontalSplit) {
            val hGroups = trySplitHorizontally(blocks)
            if (hGroups.size > 1) {
                return hGroups.flatMap { group ->
                    sortRecursive(group, preferHorizontalSplit = false)
                }
            }
            val vGroups = trySplitVerticallyRtl(blocks)
            if (vGroups.size > 1) {
                return vGroups.flatMap { group ->
                    sortRecursive(group, preferHorizontalSplit = true)
                }
            }
        } else {
            val vGroups = trySplitVerticallyRtl(blocks)
            if (vGroups.size > 1) {
                return vGroups.flatMap { group ->
                    sortRecursive(group, preferHorizontalSplit = true)
                }
            }
            val hGroups = trySplitHorizontally(blocks)
            if (hGroups.size > 1) {
                return hGroups.flatMap { group ->
                    sortRecursive(group, preferHorizontalSplit = false)
                }
            }
        }

        return sortIrreducibleCluster(blocks)
    }

    /**
     * Splits [blocks] top-to-bottom at clear horizontal valleys where all subsequent blocks start
     * below the lowest bottom seen so far.
     */
    private fun trySplitHorizontally(blocks: List<TextBlock>): List<List<TextBlock>> {
        val sortedByTop = blocks.sortedWith(compareBy<TextBlock> { it.top }.thenByDescending { it.right })
        val groups = ArrayList<List<TextBlock>>()
        var startIdx = 0
        var maxBottom = sortedByTop[0].bottom

        for (i in 1 until sortedByTop.size) {
            val current = sortedByTop[i]
            if (current.top >= maxBottom - GAP_EPSILON_PX) {
                groups.add(sortedByTop.subList(startIdx, i))
                startIdx = i
                maxBottom = current.bottom
            } else {
                maxBottom = max(maxBottom, current.bottom)
            }
        }
        groups.add(sortedByTop.subList(startIdx, sortedByTop.size))
        return groups
    }

    /**
     * Splits [blocks] right-to-left at clear vertical valleys where all remaining blocks lie to the left
     * of the leftmost edge seen so far.
     */
    private fun trySplitVerticallyRtl(blocks: List<TextBlock>): List<List<TextBlock>> {
        val sortedByRightDesc = blocks.sortedWith(
            compareByDescending<TextBlock> { it.right }.thenBy { it.top },
        )
        val groups = ArrayList<List<TextBlock>>()
        var startIdx = 0
        var minLeft = sortedByRightDesc[0].left

        for (i in 1 until sortedByRightDesc.size) {
            val current = sortedByRightDesc[i]
            if (current.right <= minLeft + GAP_EPSILON_PX) {
                groups.add(sortedByRightDesc.subList(startIdx, i))
                startIdx = i
                minLeft = current.left
            } else {
                minLeft = min(minLeft, current.left)
            }
        }
        groups.add(sortedByRightDesc.subList(startIdx, sortedByRightDesc.size))
        return groups
    }

    /**
     * Fallback ordering when overlapping boxes prevent an exact XY-cut: clusters into row bands
     * by vertical overlap, then orders right-to-left (or top-to-bottom if horizontally aligned).
     */
    private fun sortIrreducibleCluster(blocks: List<TextBlock>): List<TextBlock> {
        val byTop = blocks.sortedBy { (it.top + it.bottom) * 0.5f }
        val bands = ArrayList<MutableList<TextBlock>>()

        for (block in byTop) {
            val targetBand = bands.lastOrNull { band ->
                band.any { existing -> verticalOverlapRatio(existing, block) >= 0.35f }
            }
            if (targetBand != null) {
                targetBand.add(block)
            } else {
                bands.add(mutableListOf(block))
            }
        }

        val result = ArrayList<TextBlock>(blocks.size)
        for (band in bands) {
            band.sortWith { a, b ->
                if (horizontalOverlapRatio(a, b) >= 0.5f) {
                    a.top.compareTo(b.top)
                } else {
                    val centerDiff = ((b.left + b.right) * 0.5f).compareTo((a.left + a.right) * 0.5f)
                    if (centerDiff != 0) centerDiff else a.top.compareTo(b.top)
                }
            }
            result.addAll(band)
        }
        return result
    }

    private fun verticalOverlapRatio(a: TextBlock, b: TextBlock): Float {
        val overlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        if (overlap <= 0f) return 0f
        val minHeight = min(a.height, b.height).coerceAtLeast(1f)
        return overlap / minHeight
    }

    private fun horizontalOverlapRatio(a: TextBlock, b: TextBlock): Float {
        val overlap = min(a.right, b.right) - max(a.left, b.left)
        if (overlap <= 0f) return 0f
        val minWidth = min(a.width, b.width).coerceAtLeast(1f)
        return overlap / minWidth
    }

    private const val GAP_EPSILON_PX = 2f
}
