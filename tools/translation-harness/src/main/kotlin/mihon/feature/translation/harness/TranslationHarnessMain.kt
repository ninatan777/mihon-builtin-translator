package mihon.feature.translation.harness

import kotlinx.coroutines.runBlocking
import mihon.feature.translation.data.model.TranslationModelId
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TranslationBatchResult
import mihon.feature.translation.domain.model.TranslationContext
import mihon.feature.translation.domain.model.TranslationStyle
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.roundToInt
import kotlin.system.exitProcess
import kotlin.time.TimeSource

enum class HarnessMode {
    FULL,
    OCR_ONLY,
}

data class HarnessCliConfig(
    val inputPath: File?,
    val outDir: File,
    val modelsDir: File,
    val downloadModels: Boolean,
    val mirrorUrl: String,
    val mode: HarnessMode,
    val baseUrl: String,
    val model: String,
    val apiKeyEnv: String,
    val sfxMode: SfxTranslationMode,
    val style: TranslationStyle,
    val fontScale: Float,
    val customFont: File?,
    val preserveShortVocals: Boolean,
    val forceTranslateChinese: Boolean,
    val mangaTitle: String?,
    val glossary: Map<String, String>,
)

fun main(args: Array<String>) {
    if ("--help" in args || "-h" in args) {
        printUsage()
        return
    }

    val config = try {
        parseCliArgs(args)
    } catch (e: IllegalArgumentException) {
        System.err.println("[ERROR] ${e.message}")
        printUsage()
        exitProcess(2)
    }

    val cache = DesktopModelCache(
        modelsDir = config.modelsDir,
        mirrorBaseUrl = config.mirrorUrl,
    )
    val modelPaths = cache.ensureVisionModels(downloadIfMissing = config.downloadModels)

    val input = config.inputPath
    if (input == null) {
        if (config.downloadModels) {
            println("[HARNESS] All 4 vision models are verified in ${config.modelsDir.absolutePath}")
            return
        }
        System.err.println("[ERROR] --input <image-or-folder> is required unless running --download-models alone.")
        printUsage()
        exitProcess(2)
    }

    val imageFiles = collectInputImages(input)
    require(imageFiles.isNotEmpty()) { "No supported image files (.jpg/.jpeg/.png) found at ${input.absolutePath}" }

    config.outDir.mkdirs()
    val cloudClient = DesktopCloudClient(
        baseUrl = config.baseUrl,
        model = config.model,
        apiKeyEnvName = config.apiKeyEnv,
    )
    val typesetter = DesktopTypesetter(customFontFile = config.customFont)

    println(
        "[HARNESS] Mode=${config.mode} | Images=${imageFiles.size} | Models=${config.modelsDir.absolutePath} | " +
            "Out=${config.outDir.absolutePath}",
    )

    DesktopVisionPipeline(modelPaths).use { vision ->
        val slidingHistory = ArrayDeque<List<String>>(2)
        for ((idx, imageFile) in imageFiles.withIndex()) {
            processSingleImage(
                index = idx + 1,
                total = imageFiles.size,
                imageFile = imageFile,
                config = config,
                vision = vision,
                cloudClient = cloudClient,
                typesetter = typesetter,
                slidingHistory = slidingHistory,
            )
        }
    }
}

private fun processSingleImage(
    index: Int,
    total: Int,
    imageFile: File,
    config: HarnessCliConfig,
    vision: DesktopVisionPipeline,
    cloudClient: DesktopCloudClient,
    typesetter: DesktopTypesetter,
    slidingHistory: ArrayDeque<List<String>>,
) {
    val pageMark = TimeSource.Monotonic.markNow()
    val rawImage = ImageIO.read(imageFile)
        ?: error("ImageIO could not decode image: ${imageFile.absolutePath}")
    val baseName = imageFile.nameWithoutExtension

    val visionRes = vision.analyzePage(
        image = rawImage,
        sfxMode = config.sfxMode,
        preserveShortVocals = config.preserveShortVocals,
        forceTranslateChinese = config.forceTranslateChinese,
    )

    var cloudOutcome: DesktopCloudClient.CloudCallOutcome? = null
    var translatedBlocks = visionRes.translatableBlocks

    if (config.mode == HarnessMode.FULL && visionRes.translatableBlocks.isNotEmpty()) {
        val priorLines = slidingHistory.flatten()
        val ctx = TranslationContext(
            mangaTitle = config.mangaTitle,
            style = config.style,
            glossary = config.glossary,
            previousPagesContext = priorLines,
        )
        val outcome = runBlocking {
            cloudClient.translateBlocks(visionRes.translatableBlocks, ctx)
        }
        cloudOutcome = outcome
        when (val batch = outcome.batchResult) {
            is TranslationBatchResult.Success -> {
                translatedBlocks = batch.applyTo(visionRes.translatableBlocks)
                val historyLines = translatedBlocks
                    .asSequence()
                    .filter { !it.isSfx && it.originalText.isNotBlank() && it.translatedText.isNotBlank() }
                    .take(6)
                    .map { "${it.originalText.trim()} => ${it.translatedText.trim()}" }
                    .toList()
                if (historyLines.isNotEmpty()) {
                    if (slidingHistory.size >= 2) slidingHistory.removeFirst()
                    slidingHistory.addLast(historyLines)
                }
            }
            is TranslationBatchResult.Failure -> {
                error("Cloud translation failed for ${imageFile.name}: ${batch.error.message}")
            }
        }
    }

    val renderOutcome = if (config.mode == HarnessMode.FULL) {
        typesetter.renderTranslatedPage(
            original = rawImage,
            blocks = translatedBlocks,
            fontScale = config.fontScale,
            sfxMode = config.sfxMode,
        )
    } else {
        typesetter.renderOcrDiagnosticPreview(
            original = rawImage,
            diagnostics = visionRes.diagnostics,
        )
    }

    val translatedOutFile = File(config.outDir, "${baseName}_translated.png")
    val compareOutFile = File(config.outDir, "${baseName}_compare.png")
    val reportOutFile = File(config.outDir, "${baseName}_report.txt")

    ImageIO.write(renderOutcome.translatedImage, "png", translatedOutFile)
    ImageIO.write(renderOutcome.compareImage, "png", compareOutFile)

    val totalElapsedMs = pageMark.elapsedNow().inWholeMilliseconds
    val reportText = buildDiagnosticReport(
        imageFile = imageFile,
        config = config,
        visionRes = visionRes,
        translatedBlocks = translatedBlocks,
        cloudOutcome = cloudOutcome,
        renderOutcome = renderOutcome,
        totalElapsedMs = totalElapsedMs,
    )
    reportOutFile.writeText(reportText, Charsets.UTF_8)

    val cloudSummary = when (val batch = cloudOutcome?.batchResult) {
        is TranslationBatchResult.Success ->
            "cloud=${cloudOutcome.elapsedMs}ms (${batch.promptTokens}in/${batch.completionTokens}out, " +
                "thinking=${cloudOutcome.thinkingMode})"
        else -> "cloud=skipped"
    }
    println(
        "[HARNESS] [$index/$total] ${imageFile.name} (${visionRes.imageWidth}x${visionRes.imageHeight}) -> " +
            "detected=${visionRes.detectedBlocks.size}, translatable=${visionRes.translatableBlocks.size}, " +
            "det=${visionRes.detectElapsedMs}ms, ocr=${visionRes.ocrElapsedMs}ms, $cloudSummary, " +
            "render=${renderOutcome.elapsedMs}ms, total=${totalElapsedMs}ms",
    )
    println("          translated: ${translatedOutFile.absolutePath}")
    println("          compare   : ${compareOutFile.absolutePath}")
    println("          report    : ${reportOutFile.absolutePath}")
}

private fun buildDiagnosticReport(
    imageFile: File,
    config: HarnessCliConfig,
    visionRes: DesktopVisionPipeline.PageVisionResult,
    translatedBlocks: List<mihon.feature.translation.domain.model.TextBlock>,
    cloudOutcome: DesktopCloudClient.CloudCallOutcome?,
    renderOutcome: DesktopTypesetter.RenderOutcome,
    totalElapsedMs: Long,
): String {
    val translatedById = translatedBlocks.associateBy { it.id }
    return buildString {
        appendLine("=== Mihon Built-in Translator — Desktop End-to-End Harness Report ===")
        appendLine("Input       : ${imageFile.absolutePath}")
        appendLine("Dimensions  : ${visionRes.imageWidth} x ${visionRes.imageHeight} (tiles=${visionRes.tileCount})")
        appendLine(
            "Mode        : ${config.mode} | sfxMode=${config.sfxMode} | style=${config.style} | " +
                "fontScale=${config.fontScale} | preserveShortVocals=${config.preserveShortVocals}",
        )
        appendLine("Font Used   : ${renderOutcome.fontFamilyUsed}")
        appendLine()
        appendLine("--- Timings & Usage ---")
        appendLine(
            "Detect      : ${visionRes.detectElapsedMs} ms " +
                "(rawCandidates=${visionRes.rawCandidateCount}, kept=${visionRes.detectedBlocks.size})",
        )
        appendLine("Manga-OCR   : ${visionRes.ocrElapsedMs} ms")
        if (cloudOutcome != null) {
            val batch = cloudOutcome.batchResult
            if (batch is TranslationBatchResult.Success) {
                appendLine(
                    "Cloud LLM   : ${cloudOutcome.elapsedMs} ms | model=${batch.engineUsed} | " +
                        "thinking=${cloudOutcome.thinkingMode} | attempts=${cloudOutcome.attempts} | " +
                        "tokens=${batch.promptTokens} in / ${batch.completionTokens} out",
                )
            }
        } else {
            appendLine("Cloud LLM   : skipped (mode=${config.mode})")
        }
        appendLine(
            "Typesetter  : ${renderOutcome.elapsedMs} ms " +
                "(bubbleInteriorFill=${renderOutcome.bubbleFillCount}, " +
                "strokeMaskInpaint=${renderOutcome.strokeInpaintCount})",
        )
        appendLine("Total       : $totalElapsedMs ms")
        appendLine()

        visionRes.classification?.let { cls ->
            appendLine("--- Classification Summary ---")
            appendLine(
                "bubbleDialogue=${cls.bubbleDialogueCount}, " +
                    "freePromotedToDialogue=${cls.promotedFreeDialogueCount}, " +
                    "retainedSfx=${cls.retainedSfxCount}",
            )
        }
        visionRes.chinesePageAnalysis?.let { zh ->
            appendLine(
                "ChineseCheck: isChinese=${zh.isChinese} (hanzi=${zh.hanzi}, hiragana=${zh.hiragana}, " +
                    "katakana=${zh.katakana}, markers=${zh.markerHits}, phrases=${zh.phraseHits})",
            )
        }
        appendLine()
        appendLine("--- Per-Block Details (${visionRes.diagnostics.size} blocks) ---")
        for (diag in visionRes.diagnostics) {
            val b = translatedById[diag.block.id] ?: diag.block
            val boxStr = "[${b.left.roundToInt()},${b.top.roundToInt()}.." +
                "${b.right.roundToInt()},${b.bottom.roundToInt()}]"
            val kindStr = when {
                b.isSfx -> "SFX"
                b.isFreeText -> "FREE_DIALOGUE"
                else -> "BUBBLE"
            }
            val orientStr = if (b.isVertical) "V" else "H"
            val detFmt = String.format(Locale.US, "%.2f", b.confidence)
            val ocrFmt = String.format(Locale.US, "%.2f", b.ocrConfidence)
            val splitTag = if (diag.splitSlices >= 2) " split=${diag.splitSlices}(${diag.splitAxis})" else ""
            val renderInfo = renderOutcome.blockSummaries[b.id]?.let { rs ->
                " | render=${rs.inpaintMode} font=${String.format(Locale.US, "%.1f", rs.fontSizePx)}px"
            }.orEmpty()

            appendLine(
                "#%02d %s %-13s %s det=%s ocr=%s (%dms%s) [%s]%s".format(
                    Locale.US,
                    b.id,
                    boxStr,
                    kindStr,
                    orientStr,
                    detFmt,
                    ocrFmt,
                    diag.ocrElapsedMs,
                    splitTag,
                    diag.disposition,
                    renderInfo,
                ),
            )
            if (diag.rawOcrText.isNotEmpty() || b.originalText.isNotEmpty()) {
                appendLine("    JP: ${b.originalText.ifEmpty { diag.rawOcrText }}")
            }
            if (b.translatedText.isNotEmpty()) {
                appendLine("    ZH: ${b.translatedText}")
            }
            diag.splitDebugNote?.let { note ->
                appendLine("    SplitNote: $note")
            }
            diag.blankMetrics?.let { bm ->
                val meanFmt = String.format(Locale.US, "%.1f", bm.mean)
                val stdFmt = String.format(Locale.US, "%.1f", bm.stdDev)
                val contrastFmt = String.format(Locale.US, "%.3f", bm.contrastRatio)
                appendLine("    BlankGate: mean=$meanFmt std=$stdFmt contrast=$contrastFmt")
            }
        }
    }
}

private fun collectInputImages(input: File): List<File> {
    require(input.exists()) { "Input path does not exist: ${input.absolutePath}" }
    val exts = setOf("jpg", "jpeg", "png")
    return if (input.isFile) {
        listOf(input)
    } else {
        input.listFiles()
            .orEmpty()
            .filter { it.isFile && it.extension.lowercase() in exts }
            .sortedBy { it.name.lowercase() }
    }
}

private fun parseCliArgs(args: Array<String>): HarnessCliConfig {
    var inputPath: File? = null
    var outDir = File("out")
    var modelsDirOverride: String? = null
    var downloadModels = false
    var mirrorUrl = TranslationModelId.DEFAULT_MIRROR_BASE_URL
    var mode = HarnessMode.FULL
    var baseUrl = DesktopCloudClient.DEFAULT_BASE_URL
    var model = DesktopCloudClient.DEFAULT_MODEL
    var apiKeyEnv = DesktopCloudClient.DEFAULT_API_KEY_ENV
    var sfxMode = SfxTranslationMode.TRANSLATE_ALL
    var style = TranslationStyle.NATURAL
    var fontScale = 1.0f
    var customFont: File? = null
    var preserveShortVocals = true
    var forceTranslateChinese = false
    var mangaTitle: String? = null
    val glossary = LinkedHashMap<String, String>()

    var i = 0
    while (i < args.size) {
        when (val arg = args[i]) {
            "--input", "-i" -> {
                inputPath = File(requireNextArg(args, ++i, arg))
            }
            "--out-dir", "-o" -> {
                outDir = File(requireNextArg(args, ++i, arg))
            }
            "--models-dir" -> {
                modelsDirOverride = requireNextArg(args, ++i, arg)
            }
            "--download-models" -> {
                downloadModels = true
            }
            "--mirror" -> {
                mirrorUrl = requireNextArg(args, ++i, arg)
            }
            "--mode" -> {
                mode = when (val raw = requireNextArg(args, ++i, arg).lowercase()) {
                    "full" -> HarnessMode.FULL
                    "ocr-only", "ocr" -> HarnessMode.OCR_ONLY
                    else -> throw IllegalArgumentException("Unknown --mode '$raw' (expected 'full' or 'ocr-only')")
                }
            }
            "--base-url" -> {
                baseUrl = requireNextArg(args, ++i, arg)
            }
            "--model" -> {
                model = requireNextArg(args, ++i, arg)
            }
            "--api-key-env" -> {
                apiKeyEnv = requireNextArg(args, ++i, arg)
            }
            "--sfx-mode" -> {
                val raw = requireNextArg(args, ++i, arg)
                sfxMode = SfxTranslationMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: throw IllegalArgumentException(
                        "Invalid --sfx-mode '$raw' (options: ${SfxTranslationMode.entries.joinToString { it.name }})",
                    )
            }
            "--style" -> {
                val raw = requireNextArg(args, ++i, arg)
                style = TranslationStyle.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                    ?: throw IllegalArgumentException(
                        "Invalid --style '$raw' (options: ${TranslationStyle.entries.joinToString { it.name }})",
                    )
            }
            "--font-scale" -> {
                fontScale = requireNextArg(args, ++i, arg).toFloatOrNull()
                    ?: throw IllegalArgumentException("Invalid float for --font-scale")
            }
            "--font" -> {
                customFont = File(requireNextArg(args, ++i, arg))
            }
            "--preserve-short-vocals" -> {
                preserveShortVocals = requireNextArg(args, ++i, arg).toBooleanStrictOrNull()
                    ?: throw IllegalArgumentException("Expected true/false for --preserve-short-vocals")
            }
            "--force-translate" -> {
                forceTranslateChinese = true
            }
            "--manga-title" -> {
                mangaTitle = requireNextArg(args, ++i, arg)
            }
            "--glossary" -> {
                parseGlossaryArg(requireNextArg(args, ++i, arg), glossary)
            }
            else -> throw IllegalArgumentException("Unrecognized argument: $arg")
        }
        i++
    }

    return HarnessCliConfig(
        inputPath = inputPath,
        outDir = outDir,
        modelsDir = DesktopModelCache.resolveDefaultModelsDir(modelsDirOverride),
        downloadModels = downloadModels,
        mirrorUrl = mirrorUrl,
        mode = mode,
        baseUrl = baseUrl,
        model = model,
        apiKeyEnv = apiKeyEnv,
        sfxMode = sfxMode,
        style = style,
        fontScale = fontScale,
        customFont = customFont,
        preserveShortVocals = preserveShortVocals,
        forceTranslateChinese = forceTranslateChinese,
        mangaTitle = mangaTitle,
        glossary = glossary,
    )
}

private fun parseGlossaryArg(raw: String, out: MutableMap<String, String>) {
    val file = File(raw)
    val lines = if (file.isFile) file.readLines(Charsets.UTF_8) else raw.split(',', '\n')
    for (line in lines) {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
        val eq = trimmed.indexOf('=')
        if (eq > 0 && eq < trimmed.lastIndex) {
            val k = trimmed.substring(0, eq).trim()
            val v = trimmed.substring(eq + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                out[k] = v
            }
        }
    }
}

private fun requireNextArg(args: Array<String>, index: Int, flag: String): String {
    if (index >= args.size) {
        throw IllegalArgumentException("Missing value after $flag")
    }
    return args[index]
}

private fun printUsage() {
    println(
        """
        Mihon Standalone Desktop Translation Harness
        Usage:
          .\run.ps1 --download-models
          .\run.ps1 --input <image.jpg|dir> --out-dir <dir> [--mode full|ocr-only]

        Options:
          --input, -i <path>               Input manga page (.jpg/.jpeg/.png) or directory of pages
          --out-dir, -o <dir>              Output directory for _translated.png, _compare.png, _report.txt
          --mode <full|ocr-only>           'full' runs Detect+OCR+Cloud+Typeset; 'ocr-only' skips Cloud LLM
          --models-dir <dir>               ONNX cache dir (default: ~/.mihon-dev-harness/models)
          --download-models                Download missing ~184 MB ONNX vision models before running
          --mirror <url>                   Model mirror base URL (default: https://hf-mirror.com)
          --base-url <url>                 OpenAI-compatible API base URL (default: https://api.deepseek.com/v1)
          --model <id>                     Cloud model ID (default: deepseek-chat)
          --api-key-env <name>             Environment variable holding API key (default: DEEPSEEK_API_KEY)
          --sfx-mode <mode>                TRANSLATE_ALL | SPEECH_ONLY_KEEP_SFX | FLOATING_OUTLINE_NO_ERASE
          --style <style>                  NATURAL | MILD_CLEAN
          --font-scale <0.7..1.5>          Typesetter font scale (default: 1.0)
          --font <file.ttf/.otf>           Optional custom CJK comic font file
          --preserve-short-vocals <bool>   Keep short vocalizations like んっ/はぁはぁ untouched (default: true)
          --force-translate                Bypass already-Chinese page/block auto-skip
          --glossary <file|src=dst,...>    Optional glossary file or comma-separated pairs
        """.trimIndent(),
    )
}
