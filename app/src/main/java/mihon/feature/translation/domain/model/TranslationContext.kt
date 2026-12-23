package mihon.feature.translation.domain.model

data class TranslationContext(
    val mangaTitle: String? = null,
    val sourceLang: String = "ja",
    val targetLang: String = "zh-CN",
    val style: TranslationStyle = TranslationStyle.NATURAL,
    val glossary: Map<String, String> = emptyMap(),
    val previousPagesContext: List<String> = emptyList(),
)
