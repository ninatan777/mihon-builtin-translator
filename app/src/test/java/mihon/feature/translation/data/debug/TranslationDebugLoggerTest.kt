package mihon.feature.translation.data.debug

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import mihon.feature.translation.data.TranslationPreferences
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.time.ZoneOffset

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationDebugLoggerTest {

    @TempDir
    lateinit var logDir: File

    private val fixedEpochMs = LocalDate.of(2026, 12, 24)
        .atTime(12, 30, 15)
        .toInstant(ZoneOffset.UTC)
        .toEpochMilli()

    private fun TestScope.createLogger(
        preferences: TranslationPreferences,
        isDebugBuild: Boolean = true,
    ): TranslationDebugLogger {
        return TranslationDebugLogger(
            preferences = preferences,
            parentScope = backgroundScope,
            isDebugBuild = isDebugBuild,
            ioDispatcher = StandardTestDispatcher(testScheduler),
            appendLineToFile = { fileName, line ->
                logDir.mkdirs()
                FileOutputStream(File(logDir, fileName), true).bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.append(line)
                    writer.newLine()
                }
            },
            locationInfoProvider = {
                TranslationDebugLogger.LogLocationInfo(isCustom = false, path = logDir.absolutePath)
            },
            nowEpochMs = { fixedEpochMs },
            zoneId = ZoneOffset.UTC,
        )
    }

    @Test
    fun `caps ring buffer at 400 entries writes daily log file and supports clearLogs`() = runTest {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            debugLogEnabled.set(true)
        }
        val logger = createLogger(preferences, isDebugBuild = true)

        for (i in 1..450) {
            logger.info("COORD", pageNumber = i) { "Processed event #$i" }
        }
        advanceUntilIdle()

        val buffered = logger.entries.value
        buffered.size shouldBe TranslationDebugLogger.MAX_BUFFER_ENTRIES
        buffered.first().message shouldBe "Processed event #51"
        buffered.last().message shouldBe "Processed event #450"
        buffered.last().formatLine() shouldContain "[I][COORD][P450] Processed event #450"

        logger.currentLogLocationLabel() shouldBe logDir.absolutePath
        logger.formatAllEntries() shouldContain "Processed event #450"

        val expectedLogFile = File(logDir, "translation-debug-2026-12-24.log")
        expectedLogFile.exists() shouldBe true
        val fileLines = expectedLogFile.readLines()
        fileLines.size shouldBe 450
        fileLines.first() shouldContain "Processed event #1"
        fileLines.last() shouldContain "Processed event #450"

        logger.clearLogs()
        logger.entries.value.size shouldBe 0
    }

    @Test
    fun `redacts configured API keys Bearer tokens and sk- prefixes in memory and on disk`() = runTest {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            debugLogEnabled.set(true)
            cloudApiKey.set("customSecretToken_987654")
        }
        val logger = createLogger(preferences, isDebugBuild = true)

        logger.warn("CLOUD", pageNumber = 3) {
            "Headers Authorization: Bearer eyJhbGciOiJIUzI1NiJ9 key=customSecretToken_987654 " +
                "fallback=sk-proj-1234567890abcdef api_key= rawKeyValue999"
        }
        advanceUntilIdle()

        val entryText = logger.entries.value.single().formatLine()
        entryText shouldNotContain "customSecretToken_987654"
        entryText shouldNotContain "eyJhbGciOiJIUzI1NiJ9"
        entryText shouldNotContain "sk-proj-1234567890abcdef"
        entryText shouldNotContain "rawKeyValue999"
        entryText shouldContain "[REDACTED]"

        val diskContent = File(logDir, "translation-debug-2026-12-24.log").readText()
        diskContent shouldNotContain "customSecretToken_987654"
        diskContent shouldNotContain "eyJhbGciOiJIUzI1NiJ9"
        diskContent shouldNotContain "sk-proj-1234567890abcdef"
        diskContent shouldNotContain "rawKeyValue999"
    }

    @Test
    fun `is a strict no-op when release build or debugLogEnabled is false`() = runTest {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            debugLogEnabled.set(true)
        }
        val releaseLogger = createLogger(preferences, isDebugBuild = false)
        var evaluatedInRelease = false
        releaseLogger.info("CLOUD") {
            evaluatedInRelease = true
            "should never evaluate"
        }
        advanceUntilIdle()
        evaluatedInRelease shouldBe false
        releaseLogger.entries.value.size shouldBe 0

        preferences.debugLogEnabled.set(false)
        val disabledLogger = createLogger(preferences, isDebugBuild = true)
        var evaluatedWhenDisabled = false
        disabledLogger.error("COORD") {
            evaluatedWhenDisabled = true
            "should never evaluate when disabled"
        }
        advanceUntilIdle()
        evaluatedWhenDisabled shouldBe false
        disabledLogger.entries.value.size shouldBe 0
        logDir.listFiles().orEmpty().size shouldBe 0
    }
}
