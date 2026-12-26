package mihon.feature.translation.data.debug

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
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
    fun `defaults OFF and supports opt-in logging with secret redaction in release builds`() = runTest {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            cloudApiKey.set("releaseSecretKey_12345")
        }
        // Default OFF for both debugLogEnabled and debugLogOverlayEnabled
        preferences.debugLogEnabled.get() shouldBe false
        preferences.debugLogOverlayEnabled.get() shouldBe false

        val releaseLogger = createLogger(preferences, isDebugBuild = false)
        var evaluatedWhileOff = false
        releaseLogger.info("CLOUD") {
            evaluatedWhileOff = true
            "should never evaluate when disabled"
        }
        advanceUntilIdle()
        evaluatedWhileOff shouldBe false
        releaseLogger.entries.value.size shouldBe 0
        logDir.listFiles().orEmpty().size shouldBe 0

        // Turning debugLogEnabled ON in a Release build activates memory + disk logging with redaction
        preferences.debugLogEnabled.set(true)
        releaseLogger.info("CLOUD", pageNumber = 2) {
            "Release opt-in call Authorization: Bearer sk-live-abcdef123456 key=releaseSecretKey_12345"
        }
        advanceUntilIdle()

        val line = releaseLogger.entries.value.single().formatLine()
        line shouldContain "[I][CLOUD][P2]"
        line shouldNotContain "releaseSecretKey_12345"
        line shouldNotContain "sk-live-abcdef123456"
        line shouldContain "[REDACTED]"

        val diskText = File(logDir, "translation-debug-2026-12-24.log").readText()
        diskText shouldContain "[I][CLOUD][P2]"
        diskText shouldNotContain "releaseSecretKey_12345"
        diskText shouldNotContain "sk-live-abcdef123456"
    }

    @Test
    fun `withPageContext tags implicit stage logs per coroutine without concurrent cross-talk`() = runTest {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            debugLogEnabled.set(true)
        }
        val logger = createLogger(preferences, isDebugBuild = false)

        withContext(Dispatchers.Default) {
            val page1Job = async {
                logger.withPageContext(1) {
                    logger.info("CLOUD") { "POST page1 start" }
                    yield()
                    logger.info("TYPESET") { "Rendered page1 blocks" }
                    logger.info("COORD", pageNumber = 99) { "Explicit page override wins" }
                }
            }
            val page2PrefetchJob = async {
                logger.withPageContext(2) {
                    logger.info("DETECT") { "Speculative detect page2" }
                    yield()
                    logger.info("OCR") { "Speculative OCR block #1 page2" }
                }
            }
            val _ = awaitAll(page1Job, page2PrefetchJob)
        }
        advanceUntilIdle()

        val entriesByMsg = logger.entries.value.associateBy { it.message }
        entriesByMsg.getValue("POST page1 start").pageNumber shouldBe 1
        entriesByMsg.getValue("Rendered page1 blocks").pageNumber shouldBe 1
        entriesByMsg.getValue("Explicit page override wins").pageNumber shouldBe 99
        entriesByMsg.getValue("Speculative detect page2").pageNumber shouldBe 2
        entriesByMsg.getValue("Speculative OCR block #1 page2").pageNumber shouldBe 2
    }

    @Test
    fun `formatEntriesForPage scopes to latest manga session and falls back to last 40 session entries`() = runTest {
        val preferences = TranslationPreferences(InMemoryPreferenceStore()).apply {
            debugLogEnabled.set(true)
        }
        val logger = createLogger(preferences, isDebugBuild = false)

        // Empty buffer returns 0 lines
        val emptySnap = logger.formatEntriesForPage(pageNumber = 1, appVersion = "0.21.3.4")
        emptySnap.lineCount shouldBe 0
        emptySnap.text shouldBe ""
        emptySnap.usedSessionFallback shouldBe false

        // Older session (Book 101) has a P2 entry that must NOT leak into Book 202's P2 snapshot
        logger.info("COORD") { "Began manga session token=1 mangaId=101 (prevMangaId=-1)" }
        logger.info("READER") { "Opened reader mangaId=101 lang=ja translationEnabled=true token=1" }
        logger.info("OCR", pageNumber = 2) { "OLD_SESSION_P2_LEAK_GUARD" }

        // Latest session (Book 202)
        logger.info("COORD") { "Began manga session token=2 mangaId=202 (prevMangaId=101)" }
        logger.info("READER") { "Opened reader mangaId=202 lang=ja translationEnabled=true token=2" }
        for (i in 1..45) {
            logger.info("OCR", pageNumber = 1) { "Book202 P1 line #$i" }
        }
        logger.info("DETECT", pageNumber = 2) { "Book202 P2 detect 4 blocks" }
        logger.info("CLOUD", pageNumber = 2) { "Book202 P2 HTTP 200 OK" }
        advanceUntilIdle()

        val p2Snap = logger.formatEntriesForPage(pageNumber = 2, appVersion = "0.21.3.4")
        p2Snap.usedSessionFallback shouldBe false
        p2Snap.lineCount shouldBe 2
        p2Snap.text shouldContain "Mihon Translator v0.21.3.4 | Page P2 (2 entries)"
        p2Snap.text shouldContain "Began manga session token=2 mangaId=202"
        p2Snap.text shouldContain "Opened reader mangaId=202"
        p2Snap.text shouldContain "Book202 P2 detect 4 blocks"
        p2Snap.text shouldContain "Book202 P2 HTTP 200 OK"
        p2Snap.text shouldNotContain "OLD_SESSION_P2_LEAK_GUARD"
        p2Snap.text shouldNotContain "Book202 P1 line #1"

        // Page 8 has 0 entries in Book 202 -> falls back to session headers + last 40 entries of Book 202
        val fallbackSnap = logger.formatEntriesForPage(pageNumber = 8, appVersion = "0.21.3.4")
        fallbackSnap.usedSessionFallback shouldBe true
        fallbackSnap.lineCount shouldBe 42 // 2 session headers + last 40 entries
        fallbackSnap.text shouldContain "session fallback: 42 entries"
        fallbackSnap.text shouldContain "Began manga session token=2 mangaId=202"
        fallbackSnap.text shouldContain "Book202 P2 HTTP 200 OK"
        fallbackSnap.text shouldNotContain "OLD_SESSION_P2_LEAK_GUARD"
    }
}
