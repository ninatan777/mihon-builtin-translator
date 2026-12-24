package mihon.feature.translation.data

import io.kotest.matchers.longs.shouldBeLessThanOrEqual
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

    @Test
    fun `enforces LRU size limit down to 80 percent while never evicting whitelisted manga`() = runTest {
        val cache = createCache()
        val fp = "cfg1"
        val rfp = "v4_scale_100"

        fun dummyMeta(hash: String) = PageTranslationMeta(
            imageHash = hash,
            blocks = listOf(
                TextBlock(1, 0f, 0f, 50f, 50f, isVertical = true, originalText = "あ", translatedText = "啊"),
            ),
            engineUsed = "deepseek-chat",
            translatedAtEpochMs = nowEpochMs,
        )

        // Write 4 entries (~1000B rendered each), advancing clock so write order is manga 1 -> 2 -> 3 -> 4
        val payload = ByteArray(1000) { 0x5A }

        // Manga 1 is written earliest, but will be whitelisted!
        nowEpochMs = 1_000L
        cache.putMeta("h1", fp, dummyMeta("h1"), mangaId = 1L)
        cache.putRendered("h1", fp, rfp, payload, mangaId = 1L)

        // Manga 2 (not protected, old)
        nowEpochMs = 2_000L
        cache.putMeta("h2", fp, dummyMeta("h2"), mangaId = 2L)
        cache.putRendered("h2", fp, rfp, payload, mangaId = 2L)

        // Manga 3 (not protected, written before Manga 4, then accessed again at t=5_000L!)
        nowEpochMs = 3_000L
        cache.putMeta("h3", fp, dummyMeta("h3"), mangaId = 3L)
        cache.putRendered("h3", fp, rfp, payload, mangaId = 3L)

        // Manga 4 (not protected, written at t=4_000L, not touched again)
        nowEpochMs = 4_000L
        cache.putMeta("h4", fp, dummyMeta("h4"), mangaId = 4L)
        cache.putRendered("h4", fp, rfp, payload, mangaId = 4L)

        // Touch Manga 3 at t=5_000L so Manga 3 becomes fresher than Manga 2 and Manga 4
        nowEpochMs = 5_000L
        cache.getRenderedBytes("h3", fp, rfp, mangaId = 3L) shouldNotBe null
        cache.getMeta("h3", fp, mangaId = 3L) shouldNotBe null

        // Enforce maxBytes = 3200B -> 80% target = 2560B (room for protected Manga 1 + recently-used Manga 3)
        val evictedCount = cache.enforceSizeLimit(maxBytes = 3200L, protectedIds = setOf(1L))
        (evictedCount >= 2) shouldBe true
        cache.totalSizeBytes() shouldBeLessThanOrEqual 2560L

        // Whitelisted Manga 1 (despite oldest initial timestamp) MUST remain intact
        cache.getRenderedBytes("h1", fp, rfp) shouldNotBe null
        cache.getMeta("h1", fp) shouldNotBe null

        // Oldest non-protected Manga 2 MUST be evicted
        cache.getRenderedBytes("h2", fp, rfp) shouldBe null

        // Recently-accessed Manga 3 remains intact ahead of Manga 4
        cache.getRenderedBytes("h3", fp, rfp) shouldNotBe null
        cache.getRenderedBytes("h4", fp, rfp) shouldBe null
    }

    @Test
    fun `supports manga-scoped eviction switch cleanup selective clear and manifest reload`() = runTest {
        val cache = createCache()
        val fp = "cfg_switch"
        val rfp = "v4_scale_100"
        val bytes = ByteArray(512) { 0x33 }

        fun makeMeta(hash: String) = PageTranslationMeta(
            imageHash = hash,
            blocks = emptyList(),
            engineUsed = "deepseek-chat",
            translatedAtEpochMs = nowEpochMs,
        )

        val m10 = makeMeta("m10_p0")
        cache.putMeta("m10_p0", fp, m10, mangaId = 10L)
        cache.putRendered("m10_p0", fp, rfp, bytes, mangaId = 10L)

        val m20 = makeMeta("m20_p0")
        cache.putMeta("m20_p0", fp, m20, mangaId = 20L)
        cache.putRendered("m20_p0", fp, rfp, bytes, mangaId = 20L)

        val m30 = makeMeta("m30_p0")
        cache.putMeta("m30_p0", fp, m30, mangaId = 30L)
        cache.putRendered("m30_p0", fp, rfp, bytes, mangaId = 30L)

        val summary = cache.cachedMangaSummary()
        summary.keys shouldBe setOf(10L, 20L, 30L)

        // Reload a fresh TranslationCache over the same directories to verify cache_manifest.json persistence
        val reloaded = createCache()
        reloaded.cachedMangaSummary().keys shouldBe setOf(10L, 20L, 30L)

        // Evict single manga (30L)
        reloaded.evictManga(30L) shouldBe 2
        reloaded.getRenderedBytes("m30_p0", fp, rfp) shouldBe null
        reloaded.getRenderedBytes("m10_p0", fp, rfp) shouldNotBe null
        reloaded.getRenderedBytes("m20_p0", fp, rfp) shouldNotBe null

        // Re-seed 30L, then evictNonProtectedExcept(keepMangaId = 20L, protectedIds = setOf(10L))
        reloaded.putMeta("m30_p0", fp, m30, mangaId = 30L)
        reloaded.putRendered("m30_p0", fp, rfp, bytes, mangaId = 30L)
        reloaded.evictNonProtectedExcept(keepMangaId = 20L, protectedIds = setOf(10L)) shouldBe 2
        reloaded.cachedMangaSummary().keys shouldBe setOf(10L, 20L)

        // Selective clear(includeProtected = false) removes 20L while preserving whitelisted 10L
        reloaded.clear(includeProtected = false, protectedIds = setOf(10L)) shouldBe 2
        reloaded.cachedMangaSummary().keys shouldBe setOf(10L)
        reloaded.getRenderedBytes("m10_p0", fp, rfp) shouldNotBe null

        // Full clear(includeProtected = true) wipes everything including protected
        (reloaded.clear(includeProtected = true, protectedIds = setOf(10L)) >= 2) shouldBe true
        reloaded.totalSizeBytes() shouldBe 0L
        reloaded.cachedMangaSummary() shouldBe emptyMap()
    }

    @Test
    fun `gatherTranslatedSampleLines collects unique non-SFX dialogue lines for target manga only`() = runTest {
        val cache = createCache()
        val fp = "cfg_sample"

        val manga1Page = PageTranslationMeta(
            imageHash = "m1_p1",
            blocks = listOf(
                TextBlock(
                    id = 1,
                    left = 0f,
                    top = 0f,
                    right = 50f,
                    bottom = 120f,
                    isVertical = true,
                    originalText = "天草先輩！",
                    translatedText = "天草学长！",
                    isSfx = false,
                ),
                TextBlock(
                    id = 2,
                    left = 60f,
                    top = 0f,
                    right = 100f,
                    bottom = 120f,
                    isVertical = true,
                    originalText = "ドキッ",
                    translatedText = "扑通",
                    isSfx = true,
                ),
            ),
            engineUsed = "deepseek-chat",
            translatedAtEpochMs = nowEpochMs,
        )
        val manga2Page = PageTranslationMeta(
            imageHash = "m2_p1",
            blocks = listOf(
                TextBlock(
                    id = 1,
                    left = 0f,
                    top = 0f,
                    right = 50f,
                    bottom = 120f,
                    isVertical = true,
                    originalText = "別の漫画の台詞",
                    translatedText = "另一部漫画的台词",
                    isSfx = false,
                ),
            ),
            engineUsed = "deepseek-chat",
            translatedAtEpochMs = nowEpochMs,
        )

        cache.putMeta("m1_p1", fp, manga1Page, mangaId = 101L)
        cache.putMeta("m2_p1", fp, manga2Page, mangaId = 202L)

        cache.gatherTranslatedSampleLines(mangaId = 101L) shouldBe listOf("天草先輩！ => 天草学长！")
        cache.gatherTranslatedSampleLines(mangaId = 202L) shouldBe listOf("別の漫画の台詞 => 另一部漫画的台词")
        cache.gatherTranslatedSampleLines(mangaId = 999L) shouldBe emptyList()
    }
}
