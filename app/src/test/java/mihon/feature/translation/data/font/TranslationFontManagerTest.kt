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
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.roundToInt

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

    private fun buildSyntheticVariableSfnt(
        sfntTag: Int,
        minWeight: Float,
        defaultWeight: Float,
        maxWeight: Float,
        wrapInTtc: Boolean = false,
    ): ByteArray {
        // Build an 'fvar' table with 2 axes: 'wdth' [75..125] and 'wght' [minWeight..maxWeight]
        val fvarBytes = ByteArrayOutputStream().also { fvarOut ->
            DataOutputStream(fvarOut).use { d ->
                d.writeShort(1) // majorVersion
                d.writeShort(0) // minorVersion
                d.writeShort(16) // axesArrayOffset
                d.writeShort(2) // reserved
                d.writeShort(2) // axisCount = 2
                d.writeShort(20) // axisSize = 20
                d.writeShort(0) // instanceCount
                d.writeShort(0) // instanceSize

                // Axis 0: 'wdth'
                d.writeBytes("wdth")
                d.writeInt((75f * 65536f).roundToInt())
                d.writeInt((100f * 65536f).roundToInt())
                d.writeInt((125f * 65536f).roundToInt())
                d.writeShort(0)
                d.writeShort(256)

                // Axis 1: 'wght'
                d.writeBytes("wght")
                d.writeInt((minWeight * 65536f).roundToInt())
                d.writeInt((defaultWeight * 65536f).roundToInt())
                d.writeInt((maxWeight * 65536f).roundToInt())
                d.writeShort(0)
                d.writeShort(257)
            }
        }.toByteArray()

        val ttcHeaderLen = if (wrapInTtc) 16 else 0
        val sfntDirLen = 12 + 2 * 16 // 2 tables: 'head' and 'fvar'
        val headTableOffset = ttcHeaderLen + sfntDirLen
        val headTableLen = 16
        val fvarTableOffset = headTableOffset + headTableLen

        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            if (wrapInTtc) {
                d.writeBytes("ttcf")
                d.writeShort(1)
                d.writeShort(0)
                d.writeInt(1) // numFonts = 1
                d.writeInt(ttcHeaderLen) // offset to first font's SFNT header
            }
            d.writeInt(sfntTag)
            d.writeShort(2) // numTables = 2
            d.writeShort(32)
            d.writeShort(1)
            d.writeShort(0)

            // Table record 0: 'head'
            d.writeBytes("head")
            d.writeInt(0)
            d.writeInt(headTableOffset)
            d.writeInt(headTableLen)

            // Table record 1: 'fvar'
            d.writeBytes("fvar")
            d.writeInt(0)
            d.writeInt(fvarTableOffset)
            d.writeInt(fvarBytes.size)

            d.write(ByteArray(headTableLen))
            d.write(fvarBytes)
        }
        return out.toByteArray()
    }

    @Test
    fun `parses SFNT fvar wght axis across ttf otf and ttc and clamps default comic weight to 500`() {
        // 1. Static .ttf / .otf without 'fvar' returns null
        TranslationFontManager.parseVariableWeightAxis(fakeTtfBytes()) shouldBe null
        TranslationFontManager.parseVariableWeightAxis(fakeOtfBytes()) shouldBe null

        // 2. Variable .otf ('OTTO', e.g. ResourceHanRoundedCN-VF.otf [100..900], default 200) -> clamps to 500
        val vfOtfBytes = buildSyntheticVariableSfnt(
            sfntTag = 0x4F54544F,
            minWeight = 100f,
            defaultWeight = 200f,
            maxWeight = 900f,
        )
        val vfOtfFile = File(tempDir, "ResourceHanRoundedCN-VF.otf").apply { writeBytes(vfOtfBytes) }
        val otfAxis = TranslationFontManager.parseVariableWeightAxis(vfOtfFile)
        otfAxis shouldNotBe null
        otfAxis!!.minValue shouldBe 100f
        otfAxis.defaultValue shouldBe 200f
        otfAxis.maxValue shouldBe 900f
        TranslationFontManager.formatWeightVariationSetting(otfAxis) shouldBe "'wght' 500"

        // 3. Bold-range variable .ttf (0x00010000, [600..900]) -> clamps 500 up to 600
        val boldVfTtf = buildSyntheticVariableSfnt(
            sfntTag = 0x00010000,
            minWeight = 600f,
            defaultWeight = 700f,
            maxWeight = 900f,
        )
        val boldAxis = TranslationFontManager.parseVariableWeightAxis(boldVfTtf)!!
        TranslationFontManager.formatWeightVariationSetting(boldAxis) shouldBe "'wght' 600"

        // 4. Light-range variable .ttc collection ([100..400]) -> clamps 500 down to 400
        val lightVfTtc = buildSyntheticVariableSfnt(
            sfntTag = 0x4F54544F,
            minWeight = 100f,
            defaultWeight = 300f,
            maxWeight = 400f,
            wrapInTtc = true,
        )
        val ttcFile = File(tempDir, "VariableCollection.ttc").apply { writeBytes(lightVfTtc) }
        val ttcAxis = TranslationFontManager.parseVariableWeightAxis(ttcFile)!!
        TranslationFontManager.formatWeightVariationSetting(ttcAxis) shouldBe "'wght' 400"
    }
}
