package mihon.feature.translation.data

import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.feature.translation.domain.model.PageTranslationMeta
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

class TranslationCacheTest {

    @TempDir
    lateinit var tempRoot: File

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private var nowEpochMs = 1_700_000_000_000L

    private fun TestScope.createCache(ttl: Duration = 30.minutes): TranslationCache {
        return TranslationCache(
            rootDir = File(tempRoot, "cache"),
            indexDir = File(tempRoot, "index"),
            json = json,
            scope = backgroundScope,
            formatSize = { bytes -> "$bytes B" },
            metaTtl = ttl,
            renderedTtl = ttl,
            saveDelay = Duration.ZERO,
            dispatcher = StandardTestDispatcher(testScheduler),
            now = { nowEpochMs },
        )
    }

    @Test
    fun `stores meta and rendered layers independently so fontScale change keeps meta hit`() = runTest {
        val cache = createCache()
        val preferences = TranslationPreferences(InMemoryPreferenceStore())
        val configFp = preferences.configFingerprint(mangaTitle = "Test Manga", mangaId = 42L)
        val renderScale100 = preferences.renderFingerprint(scale = 1.0f)
        val renderScale125 = preferences.renderFingerprint(scale = 1.25f)

        val meta = PageTranslationMeta(
            imageHash = "abc123hash",
            blocks = listOf(
                TextBlock(
                    id = 1,
                    left = 10f,
                    top = 20f,
                    right = 80f,
                    bottom = 160f,
                    isVertical = true,
                    originalText = "こんにちは",
                    translatedText = "你好",
                ),
            ),
            engineUsed = "deepseek-chat",
            translatedAtEpochMs = nowEpochMs,
        )
        val renderedBytes = "rendered-webp-100".encodeToByteArray()

        cache.putMeta("abc123hash", configFp, meta)
        cache.putRendered("abc123hash", configFp, renderScale100, renderedBytes)

        cache.getMeta("abc123hash", configFp) shouldBe meta
        cache.getRenderedBytes("abc123hash", configFp, renderScale100) shouldBe renderedBytes
        // Changing font scale misses rendered cache while keeping meta cache intact
        cache.getRenderedBytes("abc123hash", configFp, renderScale125) shouldBe null
        cache.getMeta("abc123hash", configFp) shouldBe meta

        (cache.totalSizeBytes() > renderedBytes.size) shouldBe true
        cache.readableSize() shouldBe "${cache.totalSizeBytes()} B"

        cache.clear() shouldBe 2
        cache.getMeta("abc123hash", configFp) shouldBe null
        cache.getRenderedFile("abc123hash", configFp, renderScale100) shouldBe null
        cache.totalSizeBytes() shouldBe 0L
    }

    @Test
    fun `preferences support Japanese source auto-enable per-manga glossary and stats`() {
        val preferences = TranslationPreferences(InMemoryPreferenceStore())

        // Default: enabledByDefault=false, autoEnableForJapaneseSources=true
        preferences.isEnabledForManga(mangaId = 10L, sourceLang = "ja") shouldBe true
        preferences.isEnabledForManga(mangaId = 10L, sourceLang = "ja-JP") shouldBe true
        preferences.isEnabledForManga(mangaId = 10L, sourceLang = "en") shouldBe false

        // Explicit per-manga disable overrides Japanese auto-enable
        preferences.setEnabledForManga(mangaId = 10L, enabled = false)
        preferences.isEnabledForManga(mangaId = 10L, sourceLang = "ja") shouldBe false

        // Explicit per-manga enable overrides non-Japanese default
        preferences.setEnabledForManga(mangaId = 11L, enabled = true)
        preferences.isEnabledForManga(mangaId = 11L, sourceLang = "en") shouldBe true

        // Per-manga glossary merges on top of global glossary
        preferences.glossaryRaw.set("先輩=前辈\n先生=老师")
        preferences.setMangaGlossaryRaw(10L, "先輩=学长\n魔王=大魔王")
        val merged = preferences.mergedGlossary(10L)
        merged shouldBe mapOf(
            "先輩" to "学长",
            "先生" to "老师",
            "魔王" to "大魔王",
        )

        // Switching between TRANSLATE_ALL and FLOATING_OUTLINE_NO_ERASE shares meta configFingerprint
        preferences.sfxMode.set(SfxTranslationMode.TRANSLATE_ALL)
        val fpAll = preferences.configFingerprint("Manga", 10L)
        val rfpAll = preferences.renderFingerprint()
        preferences.sfxMode.set(SfxTranslationMode.FLOATING_OUTLINE_NO_ERASE)
        val fpFloating = preferences.configFingerprint("Manga", 10L)
        val rfpFloating = preferences.renderFingerprint()
        fpAll shouldBe fpFloating
        rfpAll shouldNotBe rfpFloating

        // Usage stats accumulate and reset cleanly
        preferences.recordTranslationUsage(isLocalFallback = false, promptTokens = 100L, completionTokens = 40L)
        preferences.recordTranslationUsage(isLocalFallback = true, promptTokens = 0L, completionTokens = 0L)
        val stats = preferences.getStats()
        stats.pagesTranslated shouldBe 2L
        stats.cloudHits shouldBe 1L
        stats.localFallbackHits shouldBe 1L
        stats.promptTokens shouldBe 100L
        stats.completionTokens shouldBe 40L
        stats.totalTokens shouldBe 140L

        preferences.resetStats()
        preferences.getStats().pagesTranslated shouldBe 0L
        preferences.getStats().totalTokens shouldBe 0L
    }
}
