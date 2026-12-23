package eu.kanade.tachiyomi.ui.reader.model

import eu.kanade.tachiyomi.source.model.Page
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import mihon.feature.translation.domain.model.TranslationStatus
import java.io.IOException
import java.io.InputStream

open class ReaderPage(
    @Suppress("OVERRIDE_DEPRECATION")
    override val index: Int,
    url: String = "",
    imageUrl: String? = null,
    musicKey: String? = null,
    var stream: (() -> InputStream)? = null,
) : Page(url, imageUrl, musicKey) {

    val number: Int
        get() = index + 1

    open lateinit var chapter: ReaderChapter

    /** Set by a viewer before the download; filled during [Page.State.DownloadImage]. */
    @Volatile
    var downloadStream: DownloadStream? = null

    val translationTarget: ReaderPage
        get() = if (this is InsertPage) parent else this

    private val _translationStateFlow = MutableStateFlow<TranslationStatus>(TranslationStatus.Idle)
    val translationStateFlow: MutableStateFlow<TranslationStatus>
        get() = translationTarget._translationStateFlow

    private val _translationRevisionFlow = MutableStateFlow(0)
    val translationRevisionFlow: StateFlow<Int>
        get() = translationTarget._translationRevisionFlow

    @Volatile
    private var _translatedStream: (() -> InputStream)? = null
    var translatedStream: (() -> InputStream)?
        get() = translationTarget._translatedStream
        set(value) {
            translationTarget._translatedStream = value
        }

    @Volatile
    private var _showOriginalOverride: Boolean = false
    var showOriginalOverride: Boolean
        get() = translationTarget._showOriginalOverride
        set(value) {
            translationTarget._showOriginalOverride = value
        }

    fun bumpTranslationRevision() {
        translationTarget._translationRevisionFlow.update { it + 1 }
    }

    fun effectiveStream(translationEnabled: Boolean): (() -> InputStream)? {
        val target = translationTarget
        val original = target.stream
        if (!translationEnabled || target._showOriginalOverride) {
            return original
        }
        val translated = target._translatedStream ?: return original
        return {
            try {
                translated()
            } catch (_: IOException) {
                original?.invoke() ?: throw IOException("Page stream unavailable")
            }
        }
    }
}
