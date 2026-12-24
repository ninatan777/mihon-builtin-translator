package mihon.feature.translation.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.getSystemService
import com.hippo.unifile.UniFile
import eu.kanade.presentation.more.settings.Preference
import eu.kanade.presentation.more.settings.screen.SearchableSettings
import eu.kanade.presentation.more.settings.widget.PrefsHorizontalPadding
import eu.kanade.presentation.more.settings.widget.PrefsVerticalPadding
import eu.kanade.presentation.more.settings.widget.TitleFontSize
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.util.system.launchOrToast
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.data.cache.ChapterCache
import mihon.feature.translation.data.TranslationCache
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.debug.TranslationLogLevel
import mihon.feature.translation.data.font.TranslationFontManager
import mihon.feature.translation.data.model.ModelErrorKind
import mihon.feature.translation.data.model.ModelInstallState
import mihon.feature.translation.data.model.TranslationModelId
import mihon.feature.translation.data.model.TranslationModelManager
import mihon.feature.translation.data.pretranslate.ChapterPretranslateManager
import mihon.feature.translation.data.pretranslate.PretranslateProgress
import mihon.feature.translation.data.translator.LocalLlamaTranslator
import mihon.feature.translation.data.translator.OpenAiCompatibleTranslator
import mihon.feature.translation.domain.model.ContentFilterFallbackStrategy
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TranslationCacheAutoCleanPolicy
import mihon.feature.translation.domain.model.TranslationEngineMode
import mihon.feature.translation.domain.model.TranslationStats
import mihon.feature.translation.domain.model.TranslationStyle
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Refresh
import mihon.icons.materialsymbols.roundedfilled.Visibility
import mihon.icons.materialsymbols.roundedfilled.VisibilityOff
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.interactor.GetLibraryManga
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.BaseSliderItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState
import java.text.NumberFormat
import kotlin.math.roundToInt

@Serializable
data object SettingsTranslationScreen : SearchableSettings {

    @ReadOnlyComposable
    @Composable
    override fun getTitleRes() = MR.strings.pref_category_translation

    @Composable
    override fun getPreferences(): List<Preference> {
        val context = LocalContext.current
        val graph = remember { context.appGraph }
        val translationPreferences = remember { graph.translationPreferences }
        val translationCache = remember { graph.translationCache }
        val chapterCache = remember { graph.chapterCache }
        val modelManager = remember { graph.translationModelManager }
        val fontManager = remember { graph.translationFontManager }
        val pretranslateManager = remember { graph.chapterPretranslateManager }
        val cloudTranslator = remember { graph.openAiCompatibleTranslator }
        val localTranslator = remember { graph.localLlamaTranslator }
        val debugLogger = remember { graph.translationDebugLogger }
        val getLibraryManga = remember { graph.getLibraryManga }
        val getManga = remember { graph.getManga }
        val pretranslateProgress by pretranslateManager.progress.collectAsState()

        return buildList {
            pretranslateProgress?.let { activePretranslate ->
                add(
                    Preference.PreferenceItem.CustomPreference(
                        title = stringResource(MR.strings.pref_translation_pretranslate_active_title),
                    ) {
                        ActivePretranslateCard(
                            progress = activePretranslate,
                            onCancel = pretranslateManager::cancel,
                        )
                    },
                )
            }
            add(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.enabledByDefault,
                    title = stringResource(MR.strings.pref_translation_enable_by_default),
                    subtitle = stringResource(MR.strings.pref_translation_enable_by_default_summary),
                ),
            )
            add(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.autoEnableForJapaneseSources,
                    title = stringResource(MR.strings.pref_translation_auto_enable_ja),
                    subtitle = stringResource(MR.strings.pref_translation_auto_enable_ja_summary),
                ),
            )
            add(
                Preference.PreferenceItem.SliderPreference(
                    preference = translationPreferences.preloadPages,
                    valueRange = TranslationPreferences.MIN_PRELOAD_PAGES..TranslationPreferences.MAX_PRELOAD_PAGES,
                    title = stringResource(MR.strings.pref_translation_preload_pages),
                    valueText = { count ->
                        if (count == 0) {
                            stringResource(MR.strings.pref_translation_preload_pages_off)
                        } else {
                            stringResource(MR.strings.pref_translation_preload_pages_value, count)
                        }
                    },
                ),
            )
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.engineMode,
                    entries = mapOf(
                        TranslationEngineMode.CLOUD_WITH_LOCAL_FALLBACK to
                            stringResource(MR.strings.pref_translation_engine_cloud_with_fallback),
                        TranslationEngineMode.CLOUD_ONLY to
                            stringResource(MR.strings.pref_translation_engine_cloud_only),
                        TranslationEngineMode.LOCAL_ONLY to
                            stringResource(MR.strings.pref_translation_engine_local_only),
                    ),
                    title = stringResource(MR.strings.pref_translation_engine_mode),
                ),
            )
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.contentFilterFallbackStrategy,
                    entries = mapOf(
                        ContentFilterFallbackStrategy.SMART_SPLIT_HYBRID to
                            stringResource(MR.strings.pref_translation_fallback_smart_split),
                        ContentFilterFallbackStrategy.WHOLE_PAGE_LOCAL to
                            stringResource(MR.strings.pref_translation_fallback_whole_page),
                    ),
                    title = stringResource(MR.strings.pref_translation_fallback_strategy),
                ),
            )
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.translationStyle,
                    entries = mapOf(
                        TranslationStyle.NATURAL to stringResource(MR.strings.pref_translation_style_natural),
                        TranslationStyle.MILD_CLEAN to stringResource(MR.strings.pref_translation_style_mild_clean),
                    ),
                    title = stringResource(MR.strings.pref_translation_style),
                ),
            )
            add(
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.sfxMode,
                    entries = mapOf(
                        SfxTranslationMode.TRANSLATE_ALL to
                            stringResource(MR.strings.pref_translation_sfx_translate_all),
                        SfxTranslationMode.SPEECH_ONLY_KEEP_SFX to
                            stringResource(MR.strings.pref_translation_sfx_speech_only),
                        SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE to
                            stringResource(MR.strings.pref_translation_sfx_floating_outline),
                    ),
                    title = stringResource(MR.strings.pref_translation_sfx_mode),
                ),
            )
            add(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.preserveShortVocals,
                    title = stringResource(MR.strings.pref_translation_preserve_short_vocals),
                    subtitle = stringResource(MR.strings.pref_translation_preserve_short_vocals_summary),
                ),
            )
            add(getFontScalePreference(translationPreferences))
            addAll(getComicFontPreferences(translationPreferences, fontManager))
            add(getCloudApiGroup(translationPreferences, cloudTranslator))
            add(
                getStorageAndModelsGroup(
                    translationPreferences = translationPreferences,
                    translationCache = translationCache,
                    chapterCache = chapterCache,
                    modelManager = modelManager,
                    localTranslator = localTranslator,
                    getLibraryManga = getLibraryManga,
                    getManga = getManga,
                ),
            )
            if (BuildConfig.DEBUG) {
                add(getDebugLogGroup(translationPreferences, debugLogger))
            }
        }
    }

    @Composable
    private fun getFontScalePreference(
        translationPreferences: TranslationPreferences,
    ): Preference.PreferenceItem.CustomPreference {
        val percentFormat = remember { NumberFormat.getPercentInstance() }
        val fontScalePref = translationPreferences.fontScale
        val fontScale by fontScalePref.collectAsState()
        val sliderIntValue = (fontScale * 100f).roundToInt().coerceIn(70, 150)
        val title = stringResource(MR.strings.pref_translation_font_scale)

        return Preference.PreferenceItem.CustomPreference(
            title = title,
        ) {
            BaseSliderItem(
                value = sliderIntValue,
                valueRange = 70..150 step 5,
                steps = 15,
                title = title,
                valueString = percentFormat.format(sliderIntValue / 100f),
                onChange = { newPercent ->
                    val scaled = (newPercent / 100f).coerceIn(
                        TranslationPreferences.MIN_FONT_SCALE,
                        TranslationPreferences.MAX_FONT_SCALE,
                    )
                    fontScalePref.set(scaled)
                },
                titleStyle = MaterialTheme.typography.titleLarge.copy(fontSize = TitleFontSize),
                modifier = Modifier.padding(
                    horizontal = PrefsHorizontalPadding,
                    vertical = PrefsVerticalPadding,
                ),
            )
        }
    }

    @Composable
    private fun getComicFontPreferences(
        translationPreferences: TranslationPreferences,
        fontManager: TranslationFontManager,
    ): List<Preference.PreferenceItem<*, *>> {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val storedFontName by translationPreferences.customFontFileName.collectAsState()
        val customDisplayName = remember(storedFontName) {
            fontManager.displayNameFor(storedFontName)
        }

        val pickFontLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocument(),
        ) { uri ->
            if (uri != null) {
                scope.launch {
                    fontManager.importFontFromUri(uri.toString()).fold(
                        onSuccess = { importedName ->
                            context.toast(
                                context.stringResource(
                                    MR.strings.pref_translation_comic_font_imported_toast,
                                    importedName,
                                ),
                            )
                        },
                        onFailure = { err ->
                            val detail = err.message?.takeIf { it.isNotBlank() }
                            if (detail != null) {
                                context.toast(
                                    context.stringResource(
                                        MR.strings.pref_translation_comic_font_import_failed_detail,
                                        detail,
                                    ),
                                )
                            } else {
                                context.toast(MR.strings.pref_translation_comic_font_invalid_toast)
                            }
                        },
                    )
                }
            }
        }

        val subtitle = if (customDisplayName != null) {
            stringResource(MR.strings.pref_translation_comic_font_custom_summary, customDisplayName)
        } else {
            stringResource(MR.strings.pref_translation_comic_font_default_summary)
        }

        return listOf(
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_translation_comic_font),
                subtitle = subtitle,
                onClick = {
                    pickFontLauncher.launchOrToast(context, arrayOf("*/*"))
                },
            ),
            Preference.PreferenceItem.TextPreference(
                title = stringResource(MR.strings.pref_translation_comic_font_reset),
                visible = customDisplayName != null,
                onClick = {
                    fontManager.resetToDefault()
                    context.toast(MR.strings.pref_translation_comic_font_reset_toast)
                },
            ),
        )
    }

    @Composable
    private fun getCloudApiGroup(
        translationPreferences: TranslationPreferences,
        cloudTranslator: OpenAiCompatibleTranslator,
    ): Preference.PreferenceGroup {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        val apiKey by translationPreferences.cloudApiKey.collectAsState()
        val cloudModel by translationPreferences.cloudModel.collectAsState()
        val glossaryRaw by translationPreferences.glossaryRaw.collectAsState()
        val parsedGlossaryCount = remember(glossaryRaw) {
            translationPreferences.parseGlossary(glossaryRaw).size
        }

        var showApiKeyDialog by remember { mutableStateOf(false) }
        var showModelPickerDialog by remember { mutableStateOf(false) }
        var showGlossaryDialog by remember { mutableStateOf(false) }
        var connectionTestState by remember { mutableStateOf<ConnectionTestState>(ConnectionTestState.Idle) }

        if (showApiKeyDialog) {
            ApiKeyEditDialog(
                initialKey = apiKey,
                onConfirm = { updated ->
                    translationPreferences.cloudApiKey.set(updated.trim())
                    showApiKeyDialog = false
                },
                onDismissRequest = { showApiKeyDialog = false },
            )
        }

        if (showModelPickerDialog) {
            CloudModelPickerDialog(
                initialModel = cloudModel.trim().ifEmpty { TranslationPreferences.DEFAULT_CLOUD_MODEL },
                cloudTranslator = cloudTranslator,
                onConfirm = { selectedModel ->
                    val cleaned = selectedModel.trim().ifEmpty { TranslationPreferences.DEFAULT_CLOUD_MODEL }
                    translationPreferences.cloudModel.set(cleaned)
                    showModelPickerDialog = false
                },
                onDismissRequest = { showModelPickerDialog = false },
            )
        }

        if (showGlossaryDialog) {
            GlossaryEditDialog(
                initialGlossary = glossaryRaw,
                onConfirm = { updated ->
                    translationPreferences.glossaryRaw.set(updated.trim())
                    showGlossaryDialog = false
                },
                onDismissRequest = { showGlossaryDialog = false },
            )
        }

        val apiKeySubtitle = if (apiKey.isBlank()) {
            stringResource(MR.strings.pref_translation_cloud_api_key_not_set)
        } else {
            stringResource(MR.strings.pref_translation_cloud_api_key_configured, maskApiKey(apiKey))
        }

        val glossarySubtitle = if (parsedGlossaryCount == 0) {
            stringResource(MR.strings.pref_translation_glossary_summary_empty)
        } else {
            stringResource(MR.strings.pref_translation_glossary_summary_count, parsedGlossaryCount)
        }

        val testConnectionSubtitle = when (val state = connectionTestState) {
            ConnectionTestState.Idle -> stringResource(MR.strings.pref_translation_test_connection_idle)
            ConnectionTestState.Testing -> stringResource(MR.strings.pref_translation_test_connection_testing)
            is ConnectionTestState.Success -> stringResource(
                MR.strings.pref_translation_test_connection_success,
                state.result.latencyMs,
                state.result.model,
                state.result.translatedSample,
            )
            is ConnectionTestState.Failure -> stringResource(
                MR.strings.pref_translation_test_connection_failed,
                formatTranslationFailure(state.error),
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_translation_category_cloud_api),
            preferenceItems = listOf(
                Preference.PreferenceItem.EditTextPreference(
                    preference = translationPreferences.cloudBaseUrl,
                    title = stringResource(MR.strings.pref_translation_cloud_base_url),
                    onValueChanged = { candidate ->
                        val valid = OpenAiCompatibleTranslator.buildCompletionsEndpoint(candidate) != null
                        if (!valid) {
                            context.toast(MR.strings.pref_translation_cloud_base_url_invalid)
                        }
                        valid
                    },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_cloud_api_key),
                    subtitle = apiKeySubtitle,
                    onClick = { showApiKeyDialog = true },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_cloud_model),
                    subtitle = cloudModel.trim().ifEmpty { TranslationPreferences.DEFAULT_CLOUD_MODEL },
                    onClick = { showModelPickerDialog = true },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_glossary),
                    subtitle = glossarySubtitle,
                    onClick = { showGlossaryDialog = true },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_test_connection),
                    subtitle = testConnectionSubtitle,
                    widget = if (connectionTestState is ConnectionTestState.Testing) {
                        {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    } else {
                        null
                    },
                    onClick = {
                        if (connectionTestState is ConnectionTestState.Testing) return@TextPreference
                        connectionTestState = ConnectionTestState.Testing
                        scope.launch {
                            val outcome = cloudTranslator.testConnection()
                            connectionTestState = outcome.fold(
                                onSuccess = { ConnectionTestState.Success(it) },
                                onFailure = { error -> ConnectionTestState.Failure(error) },
                            )
                        }
                    },
                ),
            ),
        )
    }

    @Composable
    private fun getStorageAndModelsGroup(
        translationPreferences: TranslationPreferences,
        translationCache: TranslationCache,
        chapterCache: ChapterCache,
        modelManager: TranslationModelManager,
        localTranslator: LocalLlamaTranslator,
        getLibraryManga: GetLibraryManga,
        getManga: GetManga,
    ): Preference.PreferenceGroup {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()

        val stats by remember(translationPreferences) {
            translationPreferences.statsFlow()
        }.collectAsState(initial = TranslationStats())

        var cacheRefreshCounter by remember { mutableIntStateOf(0) }
        val cacheReadableSize by produceState("", cacheRefreshCounter) {
            value = translationCache.readableSize()
        }
        val chapterCacheReadableSize by produceState("", cacheRefreshCounter) {
            value = chapterCache.readableSize()
        }

        val protectedIdsRaw by translationPreferences.cacheProtectedMangaIds.collectAsState()
        val protectedCount = remember(protectedIdsRaw) {
            protectedIdsRaw.count { (it.toLongOrNull() ?: 0L) > 0L }
        }

        var showWhitelistDialog by remember { mutableStateOf(false) }
        var showClearCacheDialog by remember { mutableStateOf(false) }

        if (showWhitelistDialog) {
            CacheWhitelistDialog(
                translationPreferences = translationPreferences,
                translationCache = translationCache,
                getLibraryManga = getLibraryManga,
                getManga = getManga,
                refreshKey = cacheRefreshCounter,
                onDismissRequest = { showWhitelistDialog = false },
            )
        }

        if (showClearCacheDialog) {
            ClearTranslationCacheDialog(
                chapterCacheSize = chapterCacheReadableSize,
                protectedCount = protectedCount,
                onConfirm = { includeProtected, alsoClearChapterImages ->
                    showClearCacheDialog = false
                    scope.launch {
                        try {
                            val deletedTranslationCount = translationCache.clear(
                                includeProtected = includeProtected,
                                protectedIds = translationPreferences.protectedMangaIdSet(),
                            )
                            if (alsoClearChapterImages) {
                                val deletedChapterCount = chapterCache.clear()
                                context.toast(
                                    context.stringResource(
                                        MR.strings.pref_translation_cache_cleared_both,
                                        deletedTranslationCount,
                                        deletedChapterCount,
                                    ),
                                )
                            } else {
                                context.toast(
                                    context.stringResource(
                                        MR.strings.pref_translation_cache_cleared,
                                        deletedTranslationCount,
                                    ),
                                )
                            }
                            cacheRefreshCounter++
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            logcat(LogPriority.ERROR, e)
                            context.toast(MR.strings.cache_delete_error)
                        }
                    }
                },
                onDismissRequest = { showClearCacheDialog = false },
            )
        }

        val mirrorBaseUrl by translationPreferences.modelMirrorBaseUrl.collectAsState()
        var showMirrorDialog by remember { mutableStateOf(false) }

        if (showMirrorDialog) {
            ModelMirrorEditDialog(
                initialUrl = mirrorBaseUrl,
                onConfirm = { newUrl ->
                    translationPreferences.modelMirrorBaseUrl.set(newUrl)
                    showMirrorDialog = false
                },
                onDismissRequest = { showMirrorDialog = false },
            )
        }

        val normalizedMirror = mirrorBaseUrl.trim().trimEnd('/')
        val mirrorSubtitle = when (normalizedMirror) {
            "", TranslationPreferences.DEFAULT_MODEL_MIRROR_URL ->
                stringResource(MR.strings.pref_translation_model_mirror_hf_mirror)
            TranslationPreferences.OFFICIAL_HF_BASE_URL ->
                stringResource(MR.strings.pref_translation_model_mirror_official)
            else ->
                stringResource(MR.strings.pref_translation_model_mirror_custom_summary, normalizedMirror)
        }

        val whitelistSubtitle = if (protectedCount == 0) {
            stringResource(MR.strings.pref_translation_cache_whitelist_empty)
        } else {
            stringResource(MR.strings.pref_translation_cache_whitelist_count, protectedCount)
        }

        val maxSizeEntries = mapOf(
            0 to stringResource(MR.strings.pref_translation_cache_max_unlimited),
            100 to stringResource(MR.strings.pref_translation_cache_max_mb_value, 100),
            250 to stringResource(MR.strings.pref_translation_cache_max_mb_value, 250),
            500 to stringResource(MR.strings.pref_translation_cache_max_mb_value, 500),
            1024 to stringResource(MR.strings.pref_translation_cache_max_gb_value, 1),
            2048 to stringResource(MR.strings.pref_translation_cache_max_gb_value, 2),
        )

        val autoCleanEntries = mapOf(
            TranslationCacheAutoCleanPolicy.SIZE_LIMIT_ONLY to
                stringResource(MR.strings.pref_translation_cache_policy_size_only),
            TranslationCacheAutoCleanPolicy.ON_READER_EXIT_CURRENT_MANGA to
                stringResource(MR.strings.pref_translation_cache_policy_on_exit),
            TranslationCacheAutoCleanPolicy.ON_SWITCH_MANGA_CLEAN_OTHERS to
                stringResource(MR.strings.pref_translation_cache_policy_on_switch),
        )

        val modelsTitle = stringResource(MR.strings.pref_translation_models_card_title)

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_translation_category_storage_models),
            preferenceItems = listOf(
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_usage_stats),
                    subtitle = stringResource(
                        MR.strings.pref_translation_usage_stats_summary,
                        stats.pagesTranslated,
                        stats.cloudHits,
                        stats.localFallbackHits,
                        stats.promptTokens,
                        stats.completionTokens,
                    ),
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_reset_usage_stats),
                    visible = stats.pagesTranslated > 0L || stats.totalTokens > 0L,
                    onClick = {
                        translationPreferences.resetStats()
                        context.toast(MR.strings.pref_translation_usage_stats_reset_done)
                    },
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.cacheMaxSizeMb,
                    entries = maxSizeEntries,
                    title = stringResource(MR.strings.pref_translation_cache_max_size),
                    onValueChanged = { newMaxMb ->
                        if (newMaxMb > 0) {
                            val _ = translationCache.enforceSizeLimit(
                                maxBytes = newMaxMb.toLong() * 1024L * 1024L,
                                protectedIds = translationPreferences.protectedMangaIdSet(),
                            )
                            cacheRefreshCounter++
                        }
                        true
                    },
                ),
                Preference.PreferenceItem.ListPreference(
                    preference = translationPreferences.cacheAutoCleanPolicy,
                    entries = autoCleanEntries,
                    title = stringResource(MR.strings.pref_translation_cache_auto_clean),
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_cache_whitelist),
                    subtitle = whitelistSubtitle,
                    onClick = { showWhitelistDialog = true },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_clear_cache),
                    subtitle = stringResource(
                        MR.strings.pref_translation_clear_cache_dual_summary,
                        cacheReadableSize,
                        chapterCacheReadableSize,
                    ),
                    onClick = { showClearCacheDialog = true },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_model_mirror),
                    subtitle = mirrorSubtitle,
                    onClick = { showMirrorDialog = true },
                ),
                Preference.PreferenceItem.CustomPreference(
                    title = modelsTitle,
                ) {
                    OnDeviceModelSlotsCard(
                        modelManager = modelManager,
                        localTranslator = localTranslator,
                    )
                },
            ),
        )
    }

    @Composable
    private fun getDebugLogGroup(
        translationPreferences: TranslationPreferences,
        debugLogger: TranslationDebugLogger,
    ): Preference.PreferenceGroup {
        val context = LocalContext.current
        val debugLogEnabled by translationPreferences.debugLogEnabled.collectAsState()
        val debugLogDirUri by translationPreferences.debugLogDirUri.collectAsState()
        val logEntries by debugLogger.entries.collectAsState()
        var showLogsDialog by remember { mutableStateOf(false) }

        val pickLogDirectory = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.OpenDocumentTree(),
        ) { uri ->
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                try {
                    context.contentResolver.takePersistableUriPermission(uri, flags)
                } catch (e: SecurityException) {
                    logcat(LogPriority.ERROR, e)
                    context.toast(MR.strings.file_picker_uri_permission_unsupported)
                }
                UniFile.fromUri(context, uri)?.let { folder ->
                    translationPreferences.debugLogDirUri.set(folder.uri.toString())
                }
            }
        }

        val locationInfo = remember(debugLogDirUri) { debugLogger.currentLogLocationInfo() }
        val locationSubtitle = if (locationInfo.isCustom) {
            locationInfo.path
        } else {
            stringResource(MR.strings.pref_translation_debug_log_dir_default, locationInfo.path)
        }

        if (showLogsDialog) {
            RealtimeDebugLogsDialog(
                debugLogger = debugLogger,
                onDismissRequest = { showLogsDialog = false },
            )
        }

        return Preference.PreferenceGroup(
            title = stringResource(MR.strings.pref_translation_debug_category),
            preferenceItems = listOf(
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.debugLogEnabled,
                    title = stringResource(MR.strings.pref_translation_debug_enable),
                    subtitle = stringResource(MR.strings.pref_translation_debug_enable_summary),
                ),
                Preference.PreferenceItem.SwitchPreference(
                    preference = translationPreferences.debugLogOverlayEnabled,
                    title = stringResource(MR.strings.pref_translation_debug_overlay),
                    subtitle = stringResource(MR.strings.pref_translation_debug_overlay_summary),
                    visible = debugLogEnabled,
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_debug_log_dir),
                    subtitle = locationSubtitle,
                    visible = debugLogEnabled,
                    onClick = { pickLogDirectory.launchOrToast(context, null) },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_debug_log_dir_reset),
                    visible = debugLogEnabled && debugLogDirUri.isNotBlank(),
                    onClick = {
                        translationPreferences.debugLogDirUri.set("")
                        context.toast(MR.strings.pref_translation_debug_log_dir_reset_done)
                    },
                ),
                Preference.PreferenceItem.TextPreference(
                    title = stringResource(MR.strings.pref_translation_debug_view_logs),
                    subtitle = stringResource(MR.strings.pref_translation_debug_view_logs_summary, logEntries.size),
                    onClick = { showLogsDialog = true },
                ),
            ),
        )
    }

    private fun maskApiKey(key: String): String {
        val trimmed = key.trim()
        if (trimmed.length <= 8) return "••••••••"
        return "${trimmed.take(3)}••••${trimmed.takeLast(4)}"
    }

    private sealed interface ConnectionTestState {
        data object Idle : ConnectionTestState
        data object Testing : ConnectionTestState
        data class Success(val result: OpenAiCompatibleTranslator.TestConnectionResult) : ConnectionTestState
        data class Failure(val error: Throwable) : ConnectionTestState
    }
}

@Composable
private fun ApiKeyEditDialog(
    initialKey: String,
    onConfirm: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val textFieldState = rememberTextFieldState(initialKey)
    var hideKey by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.pref_translation_cloud_api_key)) },
        text = {
            OutlinedSecureTextField(
                state = textFieldState,
                modifier = Modifier.fillMaxWidth(),
                trailingIcon = {
                    IconButton(onClick = { hideKey = !hideKey }) {
                        Icon(
                            imageVector = if (hideKey) {
                                MaterialSymbols.RoundedFilled.Visibility
                            } else {
                                MaterialSymbols.RoundedFilled.VisibilityOff
                            },
                            contentDescription = null,
                        )
                    }
                },
                textObfuscationMode = if (hideKey) {
                    TextObfuscationMode.Hidden
                } else {
                    TextObfuscationMode.Visible
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                ),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(textFieldState.text.toString()) }) {
                Text(stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

private sealed interface UpstreamModelsLoadState {
    data object Loading : UpstreamModelsLoadState
    data class Loaded(val models: List<String>) : UpstreamModelsLoadState
    data class Error(val error: Throwable) : UpstreamModelsLoadState
}

@Composable
private fun CloudModelPickerDialog(
    initialModel: String,
    cloudTranslator: OpenAiCompatibleTranslator,
    onConfirm: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val manualFieldState = rememberTextFieldState(initialModel)
    val filterFieldState = rememberTextFieldState("")
    var refreshNonce by remember { mutableIntStateOf(0) }
    var loadState by remember { mutableStateOf<UpstreamModelsLoadState>(UpstreamModelsLoadState.Loading) }

    LaunchedEffect(refreshNonce) {
        loadState = UpstreamModelsLoadState.Loading
        val result = cloudTranslator.fetchAvailableModels()
        loadState = result.fold(
            onSuccess = { UpstreamModelsLoadState.Loaded(it) },
            onFailure = { UpstreamModelsLoadState.Error(it) },
        )
    }

    val currentInput = manualFieldState.text.toString().trim()

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.pref_translation_cloud_model)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    state = manualFieldState,
                    label = { Text(stringResource(MR.strings.pref_translation_cloud_model_manual_label)) },
                    lineLimits = TextFieldLineLimits.SingleLine,
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val statusText = when (val current = loadState) {
                        UpstreamModelsLoadState.Loading ->
                            stringResource(MR.strings.pref_translation_cloud_model_fetching)
                        is UpstreamModelsLoadState.Loaded -> if (current.models.isEmpty()) {
                            stringResource(MR.strings.pref_translation_cloud_model_empty)
                        } else {
                            stringResource(
                                MR.strings.pref_translation_cloud_model_found_count,
                                current.models.size,
                            )
                        }
                        is UpstreamModelsLoadState.Error ->
                            stringResource(
                                MR.strings.pref_translation_cloud_model_fetch_failed,
                                formatTranslationFailure(current.error),
                            )
                    }
                    val statusColor = if (loadState is UpstreamModelsLoadState.Error) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                        modifier = Modifier.weight(1f),
                    )
                    if (loadState is UpstreamModelsLoadState.Loading) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .padding(start = 8.dp)
                                .size(18.dp),
                            strokeWidth = 2.dp,
                        )
                    } else {
                        IconButton(
                            onClick = { refreshNonce++ },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Rounded.Refresh,
                                contentDescription = stringResource(
                                    MR.strings.pref_translation_cloud_model_refresh,
                                ),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }

                val loadedModels = (loadState as? UpstreamModelsLoadState.Loaded)?.models.orEmpty()
                if (loadedModels.isNotEmpty()) {
                    if (loadedModels.size > 4) {
                        OutlinedTextField(
                            state = filterFieldState,
                            placeholder = {
                                Text(stringResource(MR.strings.pref_translation_cloud_model_filter_hint))
                            },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    val query = filterFieldState.text.toString().trim()
                    val filteredModels = remember(loadedModels, query) {
                        if (query.isEmpty()) {
                            loadedModels
                        } else {
                            loadedModels.filter { it.contains(query, ignoreCase = true) }
                        }
                    }

                    HorizontalDivider()
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                    ) {
                        items(
                            items = filteredModels,
                            key = { it },
                        ) { modelId ->
                            val selected = currentInput == modelId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        manualFieldState.setTextAndPlaceCursorAtEnd(modelId)
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = selected,
                                    onClick = {
                                        manualFieldState.setTextAndPlaceCursorAtEnd(modelId)
                                    },
                                )
                                Text(
                                    text = modelId,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(manualFieldState.text.toString()) }) {
                Text(stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun GlossaryEditDialog(
    initialGlossary: String,
    onConfirm: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val textFieldState = rememberTextFieldState(initialGlossary)

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.pref_translation_glossary)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(MR.strings.pref_translation_glossary_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    state = textFieldState,
                    lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 5, maxHeightInLines = 12),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(textFieldState.text.toString()) }) {
                Text(stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

private enum class MirrorPreset {
    HF_MIRROR,
    OFFICIAL,
    CUSTOM,
}

@Composable
private fun ModelMirrorEditDialog(
    initialUrl: String,
    onConfirm: (String) -> Unit,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val normalizedInitial = initialUrl.trim().trimEnd('/')
    val initialPreset = when (normalizedInitial) {
        "", TranslationPreferences.DEFAULT_MODEL_MIRROR_URL -> MirrorPreset.HF_MIRROR
        TranslationPreferences.OFFICIAL_HF_BASE_URL -> MirrorPreset.OFFICIAL
        else -> MirrorPreset.CUSTOM
    }

    var selectedPreset by remember { mutableStateOf(initialPreset) }
    val customUrlFieldState = rememberTextFieldState(
        if (initialPreset == MirrorPreset.CUSTOM) normalizedInitial else initialUrl,
    )

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.pref_translation_model_mirror)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(MR.strings.pref_translation_model_mirror_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MirrorOptionRow(
                    selected = selectedPreset == MirrorPreset.HF_MIRROR,
                    label = stringResource(MR.strings.pref_translation_model_mirror_hf_mirror),
                    onClick = { selectedPreset = MirrorPreset.HF_MIRROR },
                )
                MirrorOptionRow(
                    selected = selectedPreset == MirrorPreset.OFFICIAL,
                    label = stringResource(MR.strings.pref_translation_model_mirror_official),
                    onClick = { selectedPreset = MirrorPreset.OFFICIAL },
                )
                MirrorOptionRow(
                    selected = selectedPreset == MirrorPreset.CUSTOM,
                    label = stringResource(MR.strings.pref_translation_model_mirror_custom),
                    onClick = { selectedPreset = MirrorPreset.CUSTOM },
                )
                if (selectedPreset == MirrorPreset.CUSTOM) {
                    OutlinedTextField(
                        state = customUrlFieldState,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Done,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val resolved = when (selectedPreset) {
                        MirrorPreset.HF_MIRROR -> TranslationPreferences.DEFAULT_MODEL_MIRROR_URL
                        MirrorPreset.OFFICIAL -> TranslationPreferences.OFFICIAL_HF_BASE_URL
                        MirrorPreset.CUSTOM -> customUrlFieldState.text.toString().trim().trimEnd('/')
                    }
                    val parsed = resolved.toHttpUrlOrNull()
                    if (parsed == null || (parsed.scheme != "http" && parsed.scheme != "https")) {
                        context.toast(MR.strings.pref_translation_cloud_base_url_invalid)
                    } else {
                        onConfirm(resolved)
                    }
                },
            ) {
                Text(stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}

@Composable
private fun MirrorOptionRow(
    selected: Boolean,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(
            selected = selected,
            onClick = onClick,
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(start = 4.dp),
        )
    }
}

private sealed interface LocalModelTestState {
    data object Idle : LocalModelTestState
    data object Testing : LocalModelTestState
    data class Success(val result: LocalLlamaTranslator.TestLocalModelResult) : LocalModelTestState
    data class Failure(val error: Throwable) : LocalModelTestState
}

@Composable
private fun OnDeviceModelSlotsCard(
    modelManager: TranslationModelManager,
    localTranslator: LocalLlamaTranslator,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelStates by modelManager.states.collectAsState()
    val isSakuraLoadedInMemory by localTranslator.isLoadedInMemory.collectAsState()
    var localTestState by remember { mutableStateOf<LocalModelTestState>(LocalModelTestState.Idle) }

    var pendingImportModelId by remember { mutableStateOf<TranslationModelId?>(null) }
    val importModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val targetId = pendingImportModelId
        pendingImportModelId = null
        if (uri != null && targetId != null) {
            val _ = modelManager.importModelFromUri(targetId, uri.toString())
        }
    }

    val m2Entries = TranslationModelId.M2_VISION_MODELS
    val installedCount = m2Entries.count { modelStates[it] is ModelInstallState.Installed }
    val allInstalled = installedCount == m2Entries.size
    val anyActiveDownload = m2Entries.any { id ->
        val state = modelStates[id]
        state is ModelInstallState.Downloading || state is ModelInstallState.Verifying
    }

    val totalSuiteBytes = m2Entries.sumOf { id ->
        when (val state = modelStates[id]) {
            is ModelInstallState.Installed -> state.fileSizeBytes
            is ModelInstallState.Downloading -> state.totalBytes.takeIf { it > 0L } ?: id.expectedBytes
            else -> id.expectedBytes
        }
    }
    val completedSuiteBytes = m2Entries.sumOf { id ->
        when (val state = modelStates[id]) {
            is ModelInstallState.Installed -> state.fileSizeBytes
            is ModelInstallState.Downloading -> state.downloadedBytes
            ModelInstallState.Verifying -> id.expectedBytes
            else -> 0L
        }
    }
    val remainingBytes = m2Entries.sumOf { id ->
        if (modelStates[id] is ModelInstallState.Installed) 0L else id.expectedBytes
    }

    val sakuraId = TranslationModelId.LOCAL_LLM_SAKURA_1_5B
    val sakuraState = modelStates[sakuraId] ?: ModelInstallState.NotInstalled
    val isSakuraInstalled = sakuraState is ModelInstallState.Installed

    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PrefsHorizontalPadding, vertical = PrefsVerticalPadding),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(MR.strings.pref_translation_models_card_title),
                style = MaterialTheme.typography.titleMedium,
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(MR.strings.pref_translation_model_m2_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                val suiteStatusText = when {
                    allInstalled -> stringResource(
                        MR.strings.pref_translation_model_m2_ready,
                        formatBytes(context, completedSuiteBytes),
                    )
                    anyActiveDownload -> stringResource(
                        MR.strings.pref_translation_model_m2_downloading_summary,
                        formatBytes(context, completedSuiteBytes),
                        formatBytes(context, totalSuiteBytes),
                    )
                    else -> stringResource(
                        MR.strings.pref_translation_model_m2_partial,
                        installedCount,
                        m2Entries.size,
                        formatBytes(context, TranslationModelId.TOTAL_M2_SUITE_BYTES),
                    )
                }
                Text(
                    text = suiteStatusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (allInstalled) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                if (anyActiveDownload) {
                    val aggregateProgress = if (totalSuiteBytes > 0L) {
                        (completedSuiteBytes.toFloat() / totalSuiteBytes.toFloat()).coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    LinearProgressIndicator(
                        progress = { aggregateProgress },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { modelManager.cancelAllDownloads() },
                    ) {
                        Text(stringResource(MR.strings.pref_translation_model_cancel_all))
                    }
                } else if (!allInstalled) {
                    FilledTonalButton(
                        onClick = {
                            val _ = modelManager.downloadAllModels()
                        },
                    ) {
                        Text(
                            stringResource(
                                MR.strings.pref_translation_model_download_all,
                                formatBytes(context, remainingBytes),
                            ),
                        )
                    }
                }
            }

            m2Entries.forEach { modelId ->
                HorizontalDivider()
                OnDeviceModelRow(
                    modelId = modelId,
                    state = modelStates[modelId] ?: ModelInstallState.NotInstalled,
                    onDownload = {
                        val _ = modelManager.downloadModel(modelId)
                    },
                    onCancel = { modelManager.cancelDownload(modelId) },
                    onImport = {
                        pendingImportModelId = modelId
                        importModelLauncher.launchOrToast(context, arrayOf("*/*"))
                    },
                    onDelete = {
                        scope.launch {
                            modelManager.deleteModel(modelId)
                        }
                    },
                )
            }

            HorizontalDivider()
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(MR.strings.pref_translation_model_m3_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    text = stringResource(MR.strings.pref_translation_model_m3_status),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OnDeviceModelRow(
                    modelId = sakuraId,
                    state = sakuraState,
                    onDownload = {
                        val _ = modelManager.downloadModel(sakuraId)
                    },
                    onCancel = { modelManager.cancelDownload(sakuraId) },
                    onImport = {
                        pendingImportModelId = sakuraId
                        importModelLauncher.launchOrToast(context, arrayOf("*/*"))
                    },
                    onDelete = {
                        scope.launch {
                            localTranslator.unloadNow()
                            modelManager.deleteModel(sakuraId)
                            localTestState = LocalModelTestState.Idle
                        }
                    },
                )

                if (isSakuraInstalled) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilledTonalButton(
                            enabled = localTestState !is LocalModelTestState.Testing,
                            onClick = {
                                if (localTestState is LocalModelTestState.Testing) return@FilledTonalButton
                                localTestState = LocalModelTestState.Testing
                                scope.launch {
                                    val outcome = localTranslator.testLocalModel()
                                    localTestState = outcome.fold(
                                        onSuccess = { LocalModelTestState.Success(it) },
                                        onFailure = { LocalModelTestState.Failure(it) },
                                    )
                                }
                            },
                        ) {
                            Text(stringResource(MR.strings.pref_translation_test_local_model))
                        }
                        if (isSakuraLoadedInMemory) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        localTranslator.unloadNow()
                                        context.toast(MR.strings.pref_translation_model_unloaded_toast)
                                    }
                                },
                            ) {
                                Text(stringResource(MR.strings.pref_translation_model_action_unload))
                            }
                        }
                    }

                    when (val testState = localTestState) {
                        LocalModelTestState.Idle -> Unit
                        LocalModelTestState.Testing -> {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = stringResource(MR.strings.pref_translation_test_local_testing),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        is LocalModelTestState.Success -> {
                            Text(
                                text = stringResource(
                                    MR.strings.pref_translation_test_local_success,
                                    testState.result.latencyMs,
                                    testState.result.translatedSample,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        is LocalModelTestState.Failure -> {
                            Text(
                                text = stringResource(
                                    MR.strings.pref_translation_test_local_failed,
                                    formatTranslationFailure(testState.error),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OnDeviceModelRow(
    modelId: TranslationModelId,
    state: ModelInstallState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onImport: () -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val modelDisplayName = when (modelId) {
        TranslationModelId.DETECTOR -> stringResource(MR.strings.pref_translation_model_detector_name)
        TranslationModelId.OCR_ENCODER -> stringResource(MR.strings.pref_translation_model_ocr_encoder_name)
        TranslationModelId.OCR_DECODER -> stringResource(MR.strings.pref_translation_model_ocr_decoder_name)
        TranslationModelId.OCR_VOCAB -> stringResource(MR.strings.pref_translation_model_ocr_vocab_name)
        TranslationModelId.LOCAL_LLM_SAKURA_1_5B -> stringResource(MR.strings.pref_translation_model_sakura_name)
    }

    val statusText = when (state) {
        ModelInstallState.NotInstalled -> stringResource(
            MR.strings.pref_translation_model_state_not_installed,
            modelId.localFileName,
            formatBytes(context, modelId.expectedBytes),
        )
        is ModelInstallState.Downloading -> stringResource(
            MR.strings.pref_translation_model_state_downloading,
            modelId.localFileName,
            formatBytes(context, state.downloadedBytes),
            formatBytes(context, state.totalBytes.takeIf { it > 0L } ?: modelId.expectedBytes),
        )
        ModelInstallState.Verifying -> stringResource(
            MR.strings.pref_translation_model_state_verifying,
            modelId.localFileName,
        )
        is ModelInstallState.Installed -> if (state.importedManually) {
            stringResource(
                MR.strings.pref_translation_model_state_imported,
                modelId.localFileName,
                formatBytes(context, state.fileSizeBytes),
            )
        } else {
            stringResource(
                MR.strings.pref_translation_model_state_installed,
                modelId.localFileName,
                formatBytes(context, state.fileSizeBytes),
            )
        }
        is ModelInstallState.Error -> formatModelInstallError(modelId.localFileName, state)
    }

    val statusColor = when (state) {
        is ModelInstallState.Error -> MaterialTheme.colorScheme.error
        is ModelInstallState.Installed -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = modelDisplayName,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            color = statusColor,
        )

        when (state) {
            is ModelInstallState.Downloading -> {
                val p = state.progress
                if (p != null) {
                    LinearProgressIndicator(
                        progress = { p },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            ModelInstallState.Verifying -> {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            else -> Unit
        }

        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when (state) {
                ModelInstallState.NotInstalled -> {
                    TextButton(onClick = onDownload) {
                        Text(stringResource(MR.strings.pref_translation_model_action_download))
                    }
                    TextButton(onClick = onImport) {
                        Text(stringResource(MR.strings.pref_translation_model_action_import))
                    }
                }
                is ModelInstallState.Error -> {
                    TextButton(onClick = onDownload) {
                        Text(stringResource(MR.strings.pref_translation_model_action_retry))
                    }
                    TextButton(onClick = onImport) {
                        Text(stringResource(MR.strings.pref_translation_model_action_import))
                    }
                }
                is ModelInstallState.Downloading -> {
                    TextButton(onClick = onCancel) {
                        Text(stringResource(MR.strings.action_cancel))
                    }
                }
                ModelInstallState.Verifying -> Unit
                is ModelInstallState.Installed -> {
                    TextButton(onClick = onImport) {
                        Text(stringResource(MR.strings.pref_translation_model_action_import))
                    }
                    TextButton(onClick = onDelete) {
                        Text(
                            text = stringResource(MR.strings.pref_translation_model_action_delete),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun formatModelInstallError(
    fileName: String,
    error: ModelInstallState.Error,
): String {
    return when (error.kind) {
        ModelErrorKind.NETWORK -> stringResource(MR.strings.pref_translation_model_error_network, fileName)
        ModelErrorKind.HTTP -> if (error.httpCode != null) {
            stringResource(MR.strings.pref_translation_model_error_http_code, fileName, error.httpCode)
        } else {
            stringResource(MR.strings.pref_translation_model_error_http_url, fileName)
        }
        ModelErrorKind.HASH_MISMATCH -> stringResource(MR.strings.pref_translation_model_error_hash, fileName)
        ModelErrorKind.INVALID_FILE -> stringResource(MR.strings.pref_translation_model_error_invalid_file, fileName)
        ModelErrorKind.IO -> stringResource(MR.strings.pref_translation_model_error_io, fileName)
    }
}

private fun formatBytes(context: Context, bytes: Long): String {
    return Formatter.formatFileSize(context, bytes.coerceAtLeast(0L))
}

@Composable
private fun RealtimeDebugLogsDialog(
    debugLogger: TranslationDebugLogger,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val entries by debugLogger.entries.collectAsState()
    val listState = rememberLazyListState()

    LaunchedEffect(entries.lastOrNull()?.id) {
        if (entries.isNotEmpty()) {
            listState.scrollToItem(entries.lastIndex)
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = {
            Text("${stringResource(MR.strings.pref_translation_debug_view_logs)} (${entries.size})")
        },
        text = {
            if (entries.isEmpty()) {
                Text(
                    text = stringResource(MR.strings.pref_translation_debug_logs_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(
                        items = entries,
                        key = { it.id },
                    ) { item ->
                        val color = when (item.level) {
                            TranslationLogLevel.ERROR -> MaterialTheme.colorScheme.error
                            TranslationLogLevel.WARN -> MaterialTheme.colorScheme.tertiary
                            TranslationLogLevel.INFO -> MaterialTheme.colorScheme.onSurface
                            TranslationLogLevel.DEBUG -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                        Text(
                            text = item.formatLine(),
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            fontFamily = FontFamily.Monospace,
                            color = color,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (entries.isNotEmpty()) {
                    TextButton(
                        onClick = {
                            val clipboard = context.getSystemService<ClipboardManager>()
                            val text = debugLogger.formatAllEntries()
                            clipboard?.setPrimaryClip(ClipData.newPlainText("translation_debug_logs", text))
                            context.toast(MR.strings.pref_translation_debug_copied)
                        },
                    ) {
                        Text(stringResource(MR.strings.pref_translation_debug_copy_all))
                    }
                    TextButton(
                        onClick = {
                            debugLogger.clearLogs()
                            context.toast(MR.strings.pref_translation_debug_cleared)
                        },
                    ) {
                        Text(stringResource(MR.strings.pref_translation_debug_clear))
                    }
                }
                TextButton(onClick = onDismissRequest) {
                    Text(stringResource(MR.strings.action_ok))
                }
            }
        },
    )
}

private data class WhitelistMangaCandidate(
    val id: Long,
    val title: String,
    val cachedBytes: Long,
)

@Composable
private fun CacheWhitelistDialog(
    translationPreferences: TranslationPreferences,
    translationCache: TranslationCache,
    getLibraryManga: GetLibraryManga,
    getManga: GetManga,
    refreshKey: Int,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val protectedIdsRaw by translationPreferences.cacheProtectedMangaIds.collectAsState()
    val protectedIds = remember(protectedIdsRaw) {
        protectedIdsRaw.mapNotNull { it.toLongOrNull() }.filterTo(HashSet()) { it > 0L }
    }

    val searchFieldState = rememberTextFieldState("")
    val candidates by produceState<List<WhitelistMangaCandidate>?>(initialValue = null, refreshKey) {
        val cachedSummary = translationCache.cachedMangaSummary()
        val libraryItems = getLibraryManga.await()
        val byId = LinkedHashMap<Long, WhitelistMangaCandidate>()

        for (item in libraryItems) {
            val manga = item.manga
            byId[manga.id] = WhitelistMangaCandidate(
                id = manga.id,
                title = manga.title,
                cachedBytes = cachedSummary[manga.id] ?: 0L,
            )
        }

        val extraIds = LinkedHashSet<Long>()
        extraIds.addAll(cachedSummary.keys)
        extraIds.addAll(translationPreferences.protectedMangaIdSet())

        for (extraId in extraIds) {
            if (extraId <= 0L || extraId in byId) continue
            val resolved = getManga.await(extraId)
            val fallbackTitle = context.stringResource(
                MR.strings.pref_translation_cache_whitelist_entry_unknown,
                extraId,
            )
            byId[extraId] = WhitelistMangaCandidate(
                id = extraId,
                title = resolved?.title?.takeIf { it.isNotBlank() } ?: fallbackTitle,
                cachedBytes = cachedSummary[extraId] ?: 0L,
            )
        }

        val initialProtected = translationPreferences.protectedMangaIdSet()
        value = byId.values.sortedWith(
            compareByDescending<WhitelistMangaCandidate> { it.id in initialProtected }
                .thenByDescending { it.cachedBytes }
                .thenBy { it.title },
        )
    }

    val query = searchFieldState.text.toString().trim()
    val loadedCandidates = candidates
    val filteredCandidates = remember(loadedCandidates, query) {
        if (loadedCandidates == null) {
            emptyList()
        } else if (query.isEmpty()) {
            loadedCandidates
        } else {
            loadedCandidates.filter { it.title.contains(query, ignoreCase = true) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.pref_translation_cache_whitelist)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(MR.strings.pref_translation_cache_whitelist_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loadedCandidates == null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                } else if (loadedCandidates.isEmpty()) {
                    Text(
                        text = stringResource(MR.strings.pref_translation_cache_whitelist_no_entries),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    if (loadedCandidates.size > 5) {
                        OutlinedTextField(
                            state = searchFieldState,
                            placeholder = {
                                Text(stringResource(MR.strings.pref_translation_cache_whitelist_search))
                            },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                    ) {
                        items(
                            items = filteredCandidates,
                            key = { it.id },
                        ) { candidate ->
                            val isChecked = candidate.id in protectedIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        translationPreferences.setCacheProtected(candidate.id, !isChecked)
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(
                                    checked = isChecked,
                                    onCheckedChange = { checked ->
                                        translationPreferences.setCacheProtected(candidate.id, checked)
                                    },
                                )
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(start = 8.dp),
                                ) {
                                    Text(
                                        text = candidate.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    if (candidate.cachedBytes > 0L) {
                                        Text(
                                            text = formatBytes(context, candidate.cachedBytes),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_ok))
            }
        },
    )
}

@Composable
private fun ActivePretranslateCard(
    progress: PretranslateProgress,
    onCancel: () -> Unit,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = PrefsHorizontalPadding, vertical = 6.dp),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = stringResource(MR.strings.pref_translation_pretranslate_active_title),
                    style = MaterialTheme.typography.titleSmall,
                )
                TextButton(onClick = onCancel) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            }
            if (progress.mangaTitle.isNotBlank()) {
                Text(
                    text = progress.mangaTitle,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val statusLine = if (progress.currentChapterName.isNotBlank()) {
                stringResource(
                    MR.strings.translation_pretranslate_notification_progress,
                    progress.currentChapterName,
                    progress.currentPage,
                    progress.totalPagesInChapter,
                    progress.completedChapters + 1,
                    progress.totalChapters,
                )
            } else {
                stringResource(MR.strings.translation_pretranslate_preparing)
            }
            Text(
                text = statusLine,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val fraction = progress.chapterPageFraction
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Text(
                text = stringResource(
                    MR.strings.pref_translation_pretranslate_stats_summary,
                    progress.translatedPages,
                    progress.skippedCachedPages,
                    progress.failedPages,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ClearTranslationCacheDialog(
    chapterCacheSize: String,
    protectedCount: Int,
    onConfirm: (includeProtected: Boolean, alsoClearChapterImages: Boolean) -> Unit,
    onDismissRequest: () -> Unit,
) {
    var alsoClearChapterImages by remember { mutableStateOf(false) }
    var clearAllIncludingProtected by remember { mutableStateOf(protectedCount == 0) }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(stringResource(MR.strings.pref_translation_clear_cache)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(MR.strings.pref_translation_clear_cache_target_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
                MirrorOptionRow(
                    selected = !alsoClearChapterImages,
                    label = stringResource(MR.strings.pref_translation_clear_cache_target_translation_only),
                    onClick = { alsoClearChapterImages = false },
                )
                MirrorOptionRow(
                    selected = alsoClearChapterImages,
                    label = stringResource(MR.strings.pref_translation_clear_cache_target_both),
                    onClick = { alsoClearChapterImages = true },
                )
                Text(
                    text = stringResource(
                        MR.strings.pref_translation_clear_cache_chapter_note,
                        chapterCacheSize,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (protectedCount > 0) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                    Text(
                        text = stringResource(
                            MR.strings.pref_translation_clear_cache_dialog_message,
                            protectedCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    MirrorOptionRow(
                        selected = !clearAllIncludingProtected,
                        label = stringResource(MR.strings.pref_translation_clear_cache_non_whitelisted),
                        onClick = { clearAllIncludingProtected = false },
                    )
                    MirrorOptionRow(
                        selected = clearAllIncludingProtected,
                        label = stringResource(MR.strings.pref_translation_clear_cache_all),
                        onClick = { clearAllIncludingProtected = true },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(clearAllIncludingProtected, alsoClearChapterImages) }) {
                Text(stringResource(MR.strings.action_ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text(stringResource(MR.strings.action_cancel))
            }
        },
    )
}
