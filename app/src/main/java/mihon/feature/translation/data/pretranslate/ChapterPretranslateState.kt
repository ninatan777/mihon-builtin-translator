package mihon.feature.translation.data.pretranslate

sealed interface ChapterPretranslateState {
    data object Idle : ChapterPretranslateState

    data object Queued : ChapterPretranslateState

    data class Running(
        val completedPages: Int,
        val totalPages: Int,
    ) : ChapterPretranslateState {
        val progressFraction: Float?
            get() = if (totalPages > 0) {
                (completedPages.toFloat() / totalPages.toFloat()).coerceIn(0f, 1f)
            } else {
                null
            }
    }

    data object Completed : ChapterPretranslateState
}
