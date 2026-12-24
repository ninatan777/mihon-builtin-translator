package mihon.feature.translation.data.font

import android.graphics.Typeface
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationPreferences
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayInputStream
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationFontManagerTest {

    @TempDir
    lateinit var tempDir: File

    private fun fakeTtfBytes(): ByteArray {
        return ByteArray(256) { idx ->
            when (idx) {
                0 -> 0x00
                1 -> 0x01
                2 -> 0x00
                3 -> 0x00
                else -> (idx % 97).toByte()
            }
        }
    }

    private fun fakeOtfBytes(): ByteArray {
        return ByteArray(256) { idx ->
            when (idx) {
                0 -> 'O'.code.toByte()
                1 -> 'T'.code.toByte()
                2 -> 'T'.code.toByte()
                3 -> 'O'.code.toByte()
                else -> (idx % 89).toByte()
            }
        }
    }

    @Test
    fun `imports valid ttf and otf fonts rejects non-font files updates renderFingerprint and resets cleanly`() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val fontsDir = File(tempDir, "fonts")
            val preferences = TranslationPreferences(InMemoryPreferenceStore())
            val defaultTypeface = mockk<Typeface>()
            val customTtfTypeface = mockk<Typeface>()
            val customOtfTypeface = mockk<Typeface>()

            var nextLoadedTypeface: Typeface? = customTtfTypeface
            val manager = TranslationFontManager(
                fontsDir = fontsDir,
                preferences = preferences,
                openUriInputStream = { null },
                resolveUriDisplayName = { null },
                typefaceLoader = { nextLoadedTypeface },
                defaultTypefaceProvider = { defaultTypeface },
                dispatcher = dispatcher,
            )

            val defaultRenderFp = preferences.renderFingerprint()
            TranslationFontManager.MAX_FONT_FILE_BYTES shouldBe 160L * 1024L * 1024L
            manager.currentTypeface() shouldBe defaultTypeface
            manager.displayNameFor() shouldBe null

            // Reject non-font arbitrary text/ZIP bytes
            val invalidBytes = ByteArray(200) { 'X'.code.toByte() }
            val rejected = manager.importFontStream("not_a_font.ttf") {
                ByteArrayInputStream(invalidBytes)
            }
            rejected.isFailure shouldBe true
            preferences.customFontFileName.get() shouldBe ""
            manager.currentTypeface() shouldBe defaultTypeface

            // Import valid .ttf font
            val importedTtf = manager.importFontStream("MangaWild.ttf") {
                ByteArrayInputStream(fakeTtfBytes())
            }
            importedTtf.isSuccess shouldBe true
            importedTtf.getOrThrow() shouldBe "MangaWild.ttf"
            manager.displayNameFor() shouldBe "MangaWild.ttf"
            manager.currentTypeface() shouldBe customTtfTypeface
            val ttfRenderFp = preferences.renderFingerprint()
            ttfRenderFp shouldNotBe defaultRenderFp

            // Importing a different .otf font replaces old file on disk and updates renderFingerprint
            nextLoadedTypeface = customOtfTypeface
            val importedOtf = manager.importFontStream("ComicSansJP.otf") {
                ByteArrayInputStream(fakeOtfBytes())
            }
            importedOtf.isSuccess shouldBe true
            importedOtf.getOrThrow() shouldBe "ComicSansJP.otf"
            manager.currentTypeface() shouldBe customOtfTypeface
            fontsDir.listFiles()?.count { it.isFile } shouldBe 1
            val otfRenderFp = preferences.renderFingerprint()
            otfRenderFp shouldNotBe ttfRenderFp

            // Reset restores default typeface, clears disk files, and restores original renderFingerprint
            manager.resetToDefault()
            preferences.customFontFileName.get() shouldBe ""
            manager.displayNameFor() shouldBe null
            manager.currentTypeface() shouldBe defaultTypeface
            preferences.renderFingerprint() shouldBe defaultRenderFp
            fontsDir.listFiles()?.count { it.isFile } shouldBe 0
        }
}
