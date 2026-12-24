package mihon.feature.translation.data.debug

import androidx.compose.runtime.Immutable

enum class TranslationLogLevel(val shortTag: String) {
    DEBUG("D"),
    INFO("I"),
    WARN("W"),
    ERROR("E"),
}

@Immutable
data class TranslationLogEntry(
    val id: Long,
    val timestampMs: Long,
    val formattedTime: String,
    val level: TranslationLogLevel,
    val stage: String,
    val pageNumber: Int? = null,
    val message: String,
) {
    fun formatLine(): String {
        val pagePart = if (pageNumber != null) "[P$pageNumber]" else ""
        return "$formattedTime [${level.shortTag}][$stage]$pagePart $message"
    }
}
