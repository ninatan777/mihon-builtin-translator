package mihon.feature.translation.di

import android.app.ActivityManager
import android.content.Context
import androidx.core.content.getSystemService
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.BindingContainer
import dev.zacsweers.metro.Provides
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.Json
import mihon.core.metro.AppCoroutineScope
import mihon.core.metro.IsDebugBuild
import mihon.data.cache.ChapterCache
import mihon.feature.translation.data.TranslationCache
import mihon.feature.translation.data.TranslationCoordinator
import mihon.feature.translation.data.TranslationPreferences
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.model.TranslationModelManager
import mihon.feature.translation.data.pretranslate.ChapterPretranslateManager
import mihon.feature.translation.data.translator.FallbackTranslator
import mihon.feature.translation.data.translator.LocalLlamaTranslator
import mihon.feature.translation.data.translator.OpenAiCompatibleTranslator
import mihon.feature.translation.domain.engine.ImageTypesetter
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.engine.TextTranslator
import okhttp3.Protocol
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.source.service.SourceManager
import kotlin.time.Duration.Companion.seconds

@BindingContainer
object TranslationBindings {

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationDebugLogger(
        context: Context,
        preferences: TranslationPreferences,
        @AppCoroutineScope scope: CoroutineScope,
        @IsDebugBuild isDebugBuild: Boolean,
    ): TranslationDebugLogger {
        return TranslationDebugLogger(
            context = context,
            preferences = preferences,
            parentScope = scope,
            isDebugBuild = isDebugBuild,
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationModelManager(
        context: Context,
        networkHelper: NetworkHelper,
        preferences: TranslationPreferences,
        @AppCoroutineScope scope: CoroutineScope,
        debugLogger: TranslationDebugLogger,
    ): TranslationModelManager {
        val downloadClient = networkHelper.client.newBuilder()
            .apply { interceptors().removeAll { it is CloudflareInterceptor } }
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(true)
            .cache(null)
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(30.seconds)
            .readTimeout(60.seconds)
            .callTimeout(0.seconds)
            .build()
        return TranslationModelManager(
            context = context,
            client = downloadClient,
            preferences = preferences,
            parentScope = scope,
            debugLogger = debugLogger,
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationCache(
        context: Context,
        json: Json,
        preferences: TranslationPreferences,
        @AppCoroutineScope scope: CoroutineScope,
        debugLogger: TranslationDebugLogger,
    ): TranslationCache {
        return TranslationCache(
            context = context,
            json = json,
            scope = scope,
            debugLogger = debugLogger,
            protectedIdsProvider = preferences::protectedMangaIdSet,
            onCacheClearedOrEvicted = { evictedIds ->
                if (evictedIds == null) {
                    preferences.clearAllPretranslatedChapters()
                } else {
                    preferences.clearPretranslatedChaptersForMangas(evictedIds)
                }
            },
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesOpenAiCompatibleTranslator(
        networkHelper: NetworkHelper,
        json: Json,
        preferences: TranslationPreferences,
        debugLogger: TranslationDebugLogger,
    ): OpenAiCompatibleTranslator {
        val apiClient = networkHelper.client.newBuilder()
            .apply { interceptors().removeAll { it is CloudflareInterceptor } }
            .cache(null)
            .readTimeout(60.seconds)
            .build()
        return OpenAiCompatibleTranslator(
            client = apiClient,
            json = json,
            preferences = preferences,
            debugLogger = debugLogger,
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesLocalLlamaTranslator(
        modelManager: TranslationModelManager,
        @AppCoroutineScope scope: CoroutineScope,
        debugLogger: TranslationDebugLogger,
    ): LocalLlamaTranslator {
        return LocalLlamaTranslator(
            modelManager = modelManager,
            parentScope = scope,
            debugLogger = debugLogger,
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesFallbackTranslator(
        preferences: TranslationPreferences,
        cloudTranslator: OpenAiCompatibleTranslator,
        localTranslator: LocalLlamaTranslator,
        debugLogger: TranslationDebugLogger,
    ): FallbackTranslator {
        return FallbackTranslator(
            preferences = preferences,
            cloudTranslator = cloudTranslator,
            localTranslator = localTranslator,
            debugLogger = debugLogger,
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesTextTranslator(
        fallbackTranslator: FallbackTranslator,
    ): TextTranslator = fallbackTranslator

    @Provides
    @SingleIn(AppScope::class)
    fun providesTranslationCoordinator(
        context: Context,
        textDetector: TextDetector,
        ocrEngine: OcrEngine,
        textTranslator: TextTranslator,
        imageTypesetter: ImageTypesetter,
        cache: TranslationCache,
        preferences: TranslationPreferences,
        debugLogger: TranslationDebugLogger,
        @AppCoroutineScope appScope: CoroutineScope,
    ): TranslationCoordinator {
        val activityManager = context.getSystemService<ActivityManager>()
        return TranslationCoordinator(
            textDetector = textDetector,
            ocrEngine = ocrEngine,
            textTranslator = textTranslator,
            imageTypesetter = imageTypesetter,
            cache = cache,
            preferences = preferences,
            parentScope = appScope,
            debugLogger = debugLogger,
            isLowRamDevice = {
                activityManager?.isLowRamDevice == true ||
                    TranslationCoordinator.defaultIsLowRam()
            },
        )
    }

    @Provides
    @SingleIn(AppScope::class)
    fun providesChapterPretranslateManager(
        context: Context,
        @AppCoroutineScope appScope: CoroutineScope,
        preferences: TranslationPreferences,
        coordinator: TranslationCoordinator,
        getManga: GetManga,
        getChapter: GetChapter,
        sourceManager: SourceManager,
        downloadManager: DownloadManager,
        downloadProvider: DownloadProvider,
        chapterCache: ChapterCache,
        debugLogger: TranslationDebugLogger,
    ): ChapterPretranslateManager {
        return ChapterPretranslateManager(
            context = context,
            appScope = appScope,
            preferences = preferences,
            coordinator = coordinator,
            getManga = getManga,
            getChapter = getChapter,
            sourceManager = sourceManager,
            downloadManager = downloadManager,
            downloadProvider = downloadProvider,
            chapterCache = chapterCache,
            debugLogger = debugLogger,
        )
    }
}
