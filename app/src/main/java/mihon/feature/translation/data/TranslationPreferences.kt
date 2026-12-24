package mihon.feature.translation.data

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import mihon.feature.translation.domain.model.ContentFilterFallbackStrategy
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TranslationCacheAutoCleanPolicy
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationEngineMode
import mihon.feature.translation.domain.model.TranslationStats
import mihon.feature.translation.domain.model.TranslationStyle
import okio.ByteString.Companion.encodeUtf8
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

@Inject
@SingleIn(AppScope::class)
class TranslationPreferences(
    private val preferenceStore: PreferenceStore,
) {

    val enabledByDefault: Preference<Boolean> = preferenceStore.getBoolean(
        "translation_enabled_by_default",
        false,
    )

    val autoEnableForJapaneseSources: Preference<Boolean> = preferenceStore.getBoolean(
        "translation_auto_enable_ja_sources",
        true,
    )

    val enabledMangaIds: Preference<Set<String>> = preferenceStore.getStringSet(
        "translation_enabled_manga_ids",
        emptySet(),
    )

    val disabledMangaIds: Preference<Set<String>> = preferenceStore.getStringSet(
        "translation_disabled_manga_ids",
        emptySet(),
    )

    val engineMode: Preference<TranslationEngineMode> = preferenceStore.getEnum(
        "translation_engine_mode",
        TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK,
    )

    val contentFilterFallbackStrategy: Preference<ContentFilterFallbackStrategy> = preferenceStore.getEnum(
        "translation_content_filter_fallback_strategy",
        ContentFilterFallbackStrategy.SMART_SPLIT_HYBRID,
    )

    val cloudBaseUrl: Preference<String> = preferenceStore.getString(
        "translation_cloud_base_url",
        DEFAULT_CLOUD_BASE_URL,
    )

    val cloudApiKey: Preference<String> = preferenceStore.getString(
        "translation_cloud_api_key",
        "",
    )

    val cloudModel: Preference<String> = preferenceStore.getString(
        "translation_cloud_model",
        DEFAULT_CLOUD_MODEL,
    )

    val translationStyle: Preference<TranslationStyle> = preferenceStore.getEnum(
        "translation_style",
        TranslationStyle.NATURAL,
    )

    val sfxMode: Preference<SfxTranslationMode> = preferenceStore.getEnum(
        "translation_sfx_mode",
        SfxTranslationMode.TRANSLATE_ALL,
    )

    val preserveShortVocals: Preference<Boolean> = preferenceStore.getBoolean(
        "translation_preserve_short_vocals",
        true,
    )

    val glossaryRaw: Preference<String> = preferenceStore.getString(
        "translation_glossary_raw",
        "",
    )

    val preloadPages: Preference<Int> = preferenceStore.getInt(
        "translation_preload_pages",
        DEFAULT_PRELOAD_PAGES,
    )

    val fontScale: Preference<Float> = preferenceStore.getFloat(
        "translation_font_scale",
        DEFAULT_FONT_SCALE,
    )

    val customFontFileName: Preference<String> = preferenceStore.getString(
        "translation_custom_font_file_name",
        "",
    )

    val debugLogEnabled: Preference<Boolean> = preferenceStore.getBoolean(
        "translation_debug_log_enabled",
        BuildConfig.DEBUG,
    )

    val debugLogOverlayEnabled: Preference<Boolean> = preferenceStore.getBoolean(
        "translation_debug_log_overlay_enabled",
        false,
    )

    val debugLogDirUri: Preference<String> = preferenceStore.getString(
        "translation_debug_log_dir_uri",
        "",
    )

    val modelMirrorBaseUrl: Preference<String> = preferenceStore.getString(
        "translation_model_mirror_base_url",
        DEFAULT_MODEL_MIRROR_URL,
    )

    val cacheMaxSizeMb: Preference<Int> = preferenceStore.getInt(
        "translation_cache_max_size_mb",
        DEFAULT_CACHE_MAX_SIZE_MB,
    )

    val cacheAutoCleanPolicy: Preference<TranslationCacheAutoCleanPolicy> = preferenceStore.getEnum(
        "translation_cache_auto_clean_policy",
        TranslationCacheAutoCleanPolicy.SIZE_LIMIT_ONLY,
    )

    val cacheProtectedMangaIds: Preference<Set<String>> = preferenceStore.getStringSet(
        "translation_cache_protected_manga_ids",
        emptySet(),
    )

    val pretranslatedChapterEntries: Preference<Set<String>> = preferenceStore.getStringSet(
        "translation_pretranslated_chapters",
        emptySet(),
    )

    private val statsPagesTranslated: Preference<Long> = preferenceStore.getLong(
        "translation_stats_pages",
        0L,
    )

    private val statsCloudHits: Preference<Long> = preferenceStore.getLong(
        "translation_stats_cloud_hits",
        0L,
    )

    private val statsLocalFallbackHits: Preference<Long> = preferenceStore.getLong(
        "translation_stats_local_hits",
        0L,
    )

    private val statsPromptTokens: Preference<Long> = preferenceStore.getLong(
        "translation_stats_prompt_tokens",
        0L,
    )

    private val statsCompletionTokens: Preference<Long> = preferenceStore.getLong(
        "translation_stats_completion_tokens",
        0L,
    )

    private val mangaGlossaryPreferences = ConcurrentHashMap<Long, Preference<String>>()

    fun isEnabledForManga(mangaId: Long, sourceLang: String? = null): Boolean {
        return resolveEnabledForManga(
            mangaId = mangaId,
            sourceLang = sourceLang,
            defaultEnabled = enabledByDefault.get(),
            autoEnableJa = autoEnableForJapaneseSources.get(),
            enabledIds = enabledMangaIds.get(),
            disabledIds = disabledMangaIds.get(),
        )
    }

    fun isEnabledForMangaFlow(mangaId: Long, sourceLang: String? = null): Flow<Boolean> {
        return combine(
            enabledByDefault.changes(),
            autoEnableForJapaneseSources.changes(),
            enabledMangaIds.changes(),
            disabledMangaIds.changes(),
        ) { defaultEnabled, autoEnableJa, enabledIds, disabledIds ->
            resolveEnabledForManga(
                mangaId = mangaId,
                sourceLang = sourceLang,
                defaultEnabled = defaultEnabled,
                autoEnableJa = autoEnableJa,
                enabledIds = enabledIds,
                disabledIds = disabledIds,
            )
        }.distinctUntilChanged()
    }

    private fun resolveEnabledForManga(
        mangaId: Long,
        sourceLang: String?,
        defaultEnabled: Boolean,
        autoEnableJa: Boolean,
        enabledIds: Set<String>,
        disabledIds: Set<String>,
    ): Boolean {
        if (mangaId > 0L) {
            val key = mangaId.toString()
            if (key in enabledIds) return true
            if (key in disabledIds) return false
        }
        if (defaultEnabled) return true
        return autoEnableJa && isJapaneseLanguage(sourceLang)
    }

    private fun isJapaneseLanguage(sourceLang: String?): Boolean {
        return sourceLang?.trim()?.startsWith("ja", ignoreCase = true) == true
    }

    fun setEnabledForManga(mangaId: Long, enabled: Boolean) {
        if (mangaId <= 0L) {
            enabledByDefault.set(enabled)
            return
        }
        val key = mangaId.toString()
        if (enabled) {
            enabledMangaIds.set(enabledMangaIds.get() + key)
            disabledMangaIds.set(disabledMangaIds.get() - key)
        } else {
            disabledMangaIds.set(disabledMangaIds.get() + key)
            enabledMangaIds.set(enabledMangaIds.get() - key)
        }
    }

    fun isCacheProtected(mangaId: Long): Boolean {
        if (mangaId <= 0L) return false
        return mangaId.toString() in cacheProtectedMangaIds.get()
    }

    fun isCacheProtectedFlow(mangaId: Long): Flow<Boolean> {
        return cacheProtectedMangaIds.changes()
            .map { ids -> mangaId > 0L && mangaId.toString() in ids }
            .distinctUntilChanged()
    }

    fun setCacheProtected(mangaId: Long, protected: Boolean) {
        if (mangaId <= 0L) return
        val key = mangaId.toString()
        val current = cacheProtectedMangaIds.get()
        cacheProtectedMangaIds.set(
            if (protected) current + key else current - key,
        )
    }

    fun toggleCacheProtected(mangaId: Long): Boolean {
        val next = !isCacheProtected(mangaId)
        setCacheProtected(mangaId, next)
        return next
    }

    fun protectedMangaIdSet(): Set<Long> {
        return cacheProtectedMangaIds.get()
            .mapNotNull { it.toLongOrNull() }
            .filterTo(LinkedHashSet()) { it > 0L }
    }

    @Synchronized
    fun markChapterPretranslated(mangaId: Long, chapterId: Long) {
        if (mangaId <= 0L || chapterId <= 0L) return
        val entry = "$mangaId:$chapterId"
        val current = pretranslatedChapterEntries.get()
        if (entry !in current) {
            pretranslatedChapterEntries.set(current + entry)
        }
    }

    @Synchronized
    fun unmarkChapterPretranslated(mangaId: Long, chapterId: Long) {
        if (mangaId <= 0L || chapterId <= 0L) return
        val entry = "$mangaId:$chapterId"
        val current = pretranslatedChapterEntries.get()
        if (entry in current) {
            pretranslatedChapterEntries.set(current - entry)
        }
    }

    @Synchronized
    fun clearPretranslatedChaptersForManga(mangaId: Long) {
        if (mangaId <= 0L) return
        clearPretranslatedChaptersForMangas(setOf(mangaId))
    }

    @Synchronized
    fun clearPretranslatedChaptersForMangas(mangaIds: Set<Long>) {
        if (mangaIds.isEmpty()) return
        val current = pretranslatedChapterEntries.get()
        if (current.isEmpty()) return
        val filtered = current.filterNotTo(LinkedHashSet()) { raw ->
            val parsedMangaId = raw.substringBefore(':', "").toLongOrNull()
            parsedMangaId != null && parsedMangaId in mangaIds
        }
        if (filtered.size != current.size) {
            pretranslatedChapterEntries.set(filtered)
        }
    }

    @Synchronized
    fun clearAllPretranslatedChapters() {
        if (pretranslatedChapterEntries.get().isNotEmpty()) {
            pretranslatedChapterEntries.set(emptySet())
        }
    }

    fun parsePretranslatedChapterIds(entries: Set<String> = pretranslatedChapterEntries.get()): Set<Long> {
        if (entries.isEmpty()) return emptySet()
        val result = LinkedHashSet<Long>(entries.size)
        for (raw in entries) {
            val colonIndex = raw.indexOf(':')
            if (colonIndex <= 0 || colonIndex >= raw.lastIndex) continue
            val chapterId = raw.substring(colonIndex + 1).toLongOrNull() ?: continue
            if (chapterId > 0L) {
                result.add(chapterId)
            }
        }
        return result
    }

    fun mangaGlossaryPreference(mangaId: Long): Preference<String> {
        return mangaGlossaryPreferences.getOrPut(mangaId) {
            preferenceStore.getString("$MANGA_GLOSSARY_PREFIX$mangaId", "")
        }
    }

    fun getMangaGlossaryRaw(mangaId: Long): String {
        if (mangaId <= 0L) return ""
        return mangaGlossaryPreference(mangaId).get()
    }

    fun setMangaGlossaryRaw(mangaId: Long, raw: String) {
        if (mangaId <= 0L) return
        val pref = mangaGlossaryPreference(mangaId)
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            pref.delete()
        } else {
            pref.set(trimmed)
        }
    }

    fun parseGlossary(raw: String = glossaryRaw.get()): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val separatorIndex = trimmed.indexOf('=')
            if (separatorIndex <= 0) continue
            val sourceTerm = trimmed.substring(0, separatorIndex).trim()
            val targetTerm = trimmed.substring(separatorIndex + 1).trim()
            if (sourceTerm.isNotEmpty() && targetTerm.isNotEmpty()) {
                result[sourceTerm] = targetTerm
            }
        }
        return result
    }

    fun mergedGlossary(mangaId: Long? = null): Map<String, String> {
        val global = parseGlossary(glossaryRaw.get())
        if (mangaId == null || mangaId <= 0L) return global
        val perManga = parseGlossary(getMangaGlossaryRaw(mangaId))
        if (perManga.isEmpty()) return global
        val merged = LinkedHashMap<String, String>(global.size + perManga.size)
        merged.putAll(global)
        merged.putAll(perManga)
        return merged
    }

    fun buildContext(
        mangaTitle: String?,
        mangaId: Long? = null,
        previousPagesContext: List<String> = emptyList(),
    ): TranslationContext {
        return TranslationContext(
            mangaTitle = mangaTitle?.takeIf { it.isNotBlank() },
            style = translationStyle.get(),
            glossary = mergedGlossary(mangaId),
            previousPagesContext = previousPagesContext,
        )
    }

    fun configFingerprint(
        mangaTitle: String?,
        mangaId: Long? = null,
        forceLocal: Boolean = false,
    ): String {
        val effectiveMode = if (forceLocal) {
            TranslationEngineMode.LOCAL_ONLY
        } else {
            engineMode.get()
        }
        val excludeSfx = sfxMode.get() == SfxTranslationMode.SPEECH_ONLY_KEEP_SFX
        val preserveVocals = preserveShortVocals.get()
        val normalizedGlossary = mergedGlossary(mangaId)
            .entries
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key}=${it.value}" }
        val payload = buildString {
            append("$CONFIG_CACHE_VERSION|")
            append(effectiveMode.name)
            append('|')
            if (effectiveMode != TranslationEngineMode.LOCAL_ONLY) {
                append(cloudBaseUrl.get().trim().trimEnd('/'))
                append('|')
                append(cloudModel.get().trim().ifEmpty { DEFAULT_CLOUD_MODEL })
            }
            append('|')
            append(translationStyle.get().name)
            append('|')
            append(excludeSfx)
            append('|')
            append(preserveVocals)
            append('|')
            if (effectiveMode == TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK) {
                append(contentFilterFallbackStrategy.get().name)
                append('|')
            }
            append(mangaTitle?.trim().orEmpty())
            append('|')
            append(normalizedGlossary)
        }
        return payload.encodeUtf8().sha256().hex().take(16)
    }

    fun renderFingerprint(
        scale: Float = fontScale.get(),
        currentSfxMode: SfxTranslationMode = sfxMode.get(),
        fontFileName: String = customFontFileName.get(),
    ): String {
        val clamped = scale.coerceIn(MIN_FONT_SCALE, MAX_FONT_SCALE)
        val percentage = (clamped * 100f).roundToInt()
        val base = "${RENDER_CACHE_VERSION}_scale_${percentage}_sfx_${currentSfxMode.name}"
        val trimmedFont = fontFileName.trim()
        return if (trimmedFont.isEmpty()) {
            base
        } else {
            val fontTag = trimmedFont.encodeUtf8().sha256().hex().take(10)
            "${base}_font_$fontTag"
        }
    }

    fun getStats(): TranslationStats {
        return TranslationStats(
            pagesTranslated = statsPagesTranslated.get(),
            cloudHits = statsCloudHits.get(),
            localFallbackHits = statsLocalFallbackHits.get(),
            promptTokens = statsPromptTokens.get(),
            completionTokens = statsCompletionTokens.get(),
        )
    }

    fun statsFlow(): Flow<TranslationStats> {
        return combine(
            statsPagesTranslated.changes(),
            statsCloudHits.changes(),
            statsLocalFallbackHits.changes(),
            statsPromptTokens.changes(),
            statsCompletionTokens.changes(),
        ) { pages, cloud, local, prompt, completion ->
            TranslationStats(
                pagesTranslated = pages,
                cloudHits = cloud,
                localFallbackHits = local,
                promptTokens = prompt,
                completionTokens = completion,
            )
        }.distinctUntilChanged()
    }

    @Synchronized
    fun recordTranslationUsage(
        isLocalFallback: Boolean,
        promptTokens: Long,
        completionTokens: Long,
    ) {
        statsPagesTranslated.set(statsPagesTranslated.get() + 1L)
        if (isLocalFallback) {
            statsLocalFallbackHits.set(statsLocalFallbackHits.get() + 1L)
        } else {
            statsCloudHits.set(statsCloudHits.get() + 1L)
        }
        if (promptTokens > 0L) {
            statsPromptTokens.set(statsPromptTokens.get() + promptTokens)
        }
        if (completionTokens > 0L) {
            statsCompletionTokens.set(statsCompletionTokens.get() + completionTokens)
        }
    }

    @Synchronized
    fun recordApiTokens(
        promptTokens: Long,
        completionTokens: Long,
    ) {
        if (promptTokens > 0L) {
            statsPromptTokens.set(statsPromptTokens.get() + promptTokens)
        }
        if (completionTokens > 0L) {
            statsCompletionTokens.set(statsCompletionTokens.get() + completionTokens)
        }
    }

    @Synchronized
    fun resetStats() {
        statsPagesTranslated.set(0L)
        statsCloudHits.set(0L)
        statsLocalFallbackHits.set(0L)
        statsPromptTokens.set(0L)
        statsCompletionTokens.set(0L)
    }

    companion object {
        private const val MANGA_GLOSSARY_PREFIX = "translation_glossary_manga_"
        const val DEFAULT_CLOUD_BASE_URL = "https://api.deepseek.com/v1"
        const val DEFAULT_CLOUD_MODEL = "deepseek-chat"
        const val DEFAULT_PRELOAD_PAGES = 2
        const val MIN_PRELOAD_PAGES = 0
        const val MAX_PRELOAD_PAGES = 5
        const val DEFAULT_FONT_SCALE = 1.0f
        const val MIN_FONT_SCALE = 0.7f
        const val MAX_FONT_SCALE = 1.5f
        const val DEFAULT_MODEL_MIRROR_URL = "https://hf-mirror.com"
        const val OFFICIAL_HF_BASE_URL = "https://huggingface.co"
        const val DEFAULT_CACHE_MAX_SIZE_MB = 500
        val CACHE_SIZE_PRESETS_MB: List<Int> = listOf(0, 100, 250, 500, 1024, 2048)
        const val CONFIG_CACHE_VERSION = "v10"
        const val RENDER_CACHE_VERSION = "v6"
    }
}
