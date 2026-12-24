package mihon.feature.translation.data.pretranslate

data class PretranslateProgress(
    val mangaId: Long,
    val mangaTitle: String,
    val currentChapterName: String,
    val completedChapters: Int,
    val totalChapters: Int,
    val currentPage: Int,
    val totalPagesInChapter: Int,
    val translatedPages: Int,
    val skippedCachedPages: Int,
    val failedPages: Int,
    val isRunning: Boolean,
) {
    val chapterPageFraction: Float?
        get() = if (totalPagesInChapter > 0) {
            (currentPage.toFloat() / totalPagesInChapter.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}
