package mihon.feature.translation.domain.model

enum class TranslationCacheAutoCleanPolicy {
    SIZE_LIMIT_ONLY,
    ON_READER_EXIT_CURRENT_MANGA,
    ON_SWITCH_MANGA_CLEAN_OTHERS,
}
