package mihon.feature.translation.harness

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import mihon.feature.translation.data.vision.ChineseContentDetector
import mihon.feature.translation.data.vision.DetectorPostProcessor
import mihon.feature.translation.data.vision.MangaOcrColumnSplitter
import mihon.feature.translation.data.vision.MangaOcrPostProcessor
import mihon.feature.translation.data.vision.SfxTextClassifier
import mihon.feature.translation.domain.model.SfxTranslationMode
import mihon.feature.translation.domain.model.TextBlock
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/**
 * Desktop JVM mirror of Android `OnnxTextDetector`, `OnnxMangaOcrEngine`, and post-OCR filtering,
 * sharing the exact pure-JVM processors from `app/src/main/java/mihon/feature/translation/`.
 */
internal class DesktopVisionPipeline(
    modelPaths: DesktopModelCache.VisionModelPaths,
) : AutoCloseable {

    enum class BlockDisposition {
        TRANSLATE,
        SKIPPED_BLANK_CROP,
        REJECTED_HALLUCINATION,
        EMPTY_OCR,
        SKIPPED_PURE_SYMBOL,
        PRESERVED_SHORT_VOCAL,
        SKIPPED_SFX_MODE,
        SKIPPED_CHINESE_BLOCK,
        SKIPPED_CHINESE_PAGE,
    }

    data class BlockDiagnostic(
        val block: TextBlock,
        val rawOcrText: String,
        val disposition: BlockDisposition,
        val ocrElapsedMs: Long,
        val splitSlices: Int = 0,
        val splitAxis: String? = null,
        val splitDebugNote: String? = null,
        val blankMetrics: MangaOcrPostProcessor.InkContrastMetrics? = null,
    )

    data class PageVisionResult(
        val imageWidth: Int,
        val imageHeight: Int,
        val tileCount: Int,
        val rawCandidateCount: Int,
        val detectedBlocks: List<TextBlock>,
        val translatableBlocks: List<TextBlock>,
        val diagnostics: List<BlockDiagnostic>,
        val classification: SfxTextClassifier.ClassificationResult?,
        val chinesePageAnalysis: ChineseContentDetector.PageLanguageAnalysis?,
        val detectElapsedMs: Long,
        val ocrElapsedMs: Long,
    )

    private data class PaddedCropRect(
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    )

    private data class RawDecodeResult(
        val decodedText: String,
        val avgTokenProb: Float,
        val tokenCount: Int,
        val skippedBlankMetrics: MangaOcrPostProcessor.InkContrastMetrics? = null,
    )

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val detectorSession: OrtSession
    private val encoderSession: OrtSession
    private val decoderSession: OrtSession
    private val vocab: List<String>

    init {
        val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        detectorSession = createCpuSession(modelPaths.detectorFile.absolutePath, threads)
        encoderSession = createCpuSession(modelPaths.ocrEncoderFile.absolutePath, threads)
        decoderSession = createCpuSession(modelPaths.ocrDecoderFile.absolutePath, threads)
        vocab = modelPaths.ocrVocabFile.useLines(Charsets.UTF_8) { lines ->
            MangaOcrPostProcessor.parseVocab(lines)
        }
    }

    fun analyzePage(
        image: BufferedImage,
        sfxMode: SfxTranslationMode,
        preserveShortVocals: Boolean,
        forceTranslateChinese: Boolean,
    ): PageVisionResult {
        val width = image.width
        val height = image.height
        val detectMark = TimeSource.Monotonic.markNow()
        val tiles = DetectorPostProcessor.computeVerticalTiles(width, height)
        val rawCandidates = ArrayList<DetectorPostProcessor.RawDetection>()
        for (tile in tiles) {
            rawCandidates.addAll(runTileDetection(image, tile))
        }
        val detectedBlocks = DetectorPostProcessor.finalizeDetections(
            candidates = rawCandidates,
            imageWidth = width,
            imageHeight = height,
        )
        val detectElapsedMs = detectMark.elapsedNow().inWholeMilliseconds

        if (detectedBlocks.isEmpty()) {
            return PageVisionResult(
                imageWidth = width,
                imageHeight = height,
                tileCount = tiles.size,
                rawCandidateCount = rawCandidates.size,
                detectedBlocks = emptyList(),
                translatableBlocks = emptyList(),
                diagnostics = emptyList(),
                classification = null,
                chinesePageAnalysis = null,
                detectElapsedMs = detectElapsedMs,
                ocrElapsedMs = 0L,
            )
        }

        val ocrMark = TimeSource.Monotonic.markNow()
        val preClassifyDiagnostics = LinkedHashMap<Int, BlockDiagnostic>(detectedBlocks.size)
        val nonBlankRecognized = ArrayList<TextBlock>(detectedBlocks.size)

        for (block in detectedBlocks) {
            val diag = recognizeSingleBlock(image, block)
            preClassifyDiagnostics[block.id] = diag
            if (diag.disposition == BlockDisposition.TRANSLATE && diag.block.originalText.isNotBlank()) {
                nonBlankRecognized.add(diag.block)
            }
        }
        val ocrElapsedMs = ocrMark.elapsedNow().inWholeMilliseconds

        if (nonBlankRecognized.isEmpty()) {
            return PageVisionResult(
                imageWidth = width,
                imageHeight = height,
                tileCount = tiles.size,
                rawCandidateCount = rawCandidates.size,
                detectedBlocks = detectedBlocks,
                translatableBlocks = emptyList(),
                diagnostics = detectedBlocks.mapNotNull { preClassifyDiagnostics[it.id] },
                classification = null,
                chinesePageAnalysis = null,
                detectElapsedMs = detectElapsedMs,
                ocrElapsedMs = ocrElapsedMs,
            )
        }

        val classification = SfxTextClassifier.reclassifyBlocks(
            blocks = nonBlankRecognized,
            pageWidth = width,
            pageHeight = height,
        )

        val afterSfxAndVocals = ArrayList<TextBlock>(classification.blocks.size)
        for (reclassified in classification.blocks) {
            val prevDiag = preClassifyDiagnostics.getValue(reclassified.id)
            val disposition = when {
                SfxTextClassifier.isPurePunctuationOrSymbol(reclassified.originalText) ->
                    BlockDisposition.SKIPPED_PURE_SYMBOL
                preserveShortVocals &&
                    SfxTextClassifier.isShortVocalizationOrRepeatedSound(reclassified.originalText) ->
                    BlockDisposition.PRESERVED_SHORT_VOCAL
                sfxMode == SfxTranslationMode.SPEECH_ONLY_KEEP_SFX && reclassified.isSfx ->
                    BlockDisposition.SKIPPED_SFX_MODE
                else -> BlockDisposition.TRANSLATE
            }
            preClassifyDiagnostics[reclassified.id] = prevDiag.copy(
                block = reclassified,
                disposition = disposition,
            )
            if (disposition == BlockDisposition.TRANSLATE) {
                afterSfxAndVocals.add(reclassified)
            }
        }

        var chineseAnalysis: ChineseContentDetector.PageLanguageAnalysis? = null
        val translatable = ArrayList<TextBlock>(afterSfxAndVocals.size)
        if (!forceTranslateChinese && afterSfxAndVocals.isNotEmpty()) {
            val pageZh = ChineseContentDetector.analyzePage(afterSfxAndVocals)
            chineseAnalysis = pageZh
            if (pageZh.isChinese) {
                for (blk in afterSfxAndVocals) {
                    val prev = preClassifyDiagnostics.getValue(blk.id)
                    preClassifyDiagnostics[blk.id] = prev.copy(disposition = BlockDisposition.SKIPPED_CHINESE_PAGE)
                }
            } else {
                for (blk in afterSfxAndVocals) {
                    if (ChineseContentDetector.isChineseBlock(blk.originalText)) {
                        val prev = preClassifyDiagnostics.getValue(blk.id)
                        preClassifyDiagnostics[blk.id] = prev.copy(
                            disposition = BlockDisposition.SKIPPED_CHINESE_BLOCK,
                        )
                    } else {
                        translatable.add(blk)
                    }
                }
            }
        } else {
            translatable.addAll(afterSfxAndVocals)
        }

        return PageVisionResult(
            imageWidth = width,
            imageHeight = height,
            tileCount = tiles.size,
            rawCandidateCount = rawCandidates.size,
            detectedBlocks = detectedBlocks,
            translatableBlocks = translatable,
            diagnostics = detectedBlocks.mapNotNull { preClassifyDiagnostics[it.id] },
            classification = classification,
            chinesePageAnalysis = chineseAnalysis,
            detectElapsedMs = detectElapsedMs,
            ocrElapsedMs = ocrElapsedMs,
        )
    }

    private fun runTileDetection(
        fullImage: BufferedImage,
        tile: DetectorPostProcessor.TileSlice,
    ): List<DetectorPostProcessor.RawDetection> {
        val fullWidth = fullImage.width
        val tileView = if (tile.top == 0 && tile.height == fullImage.height) {
            fullImage
        } else {
            fullImage.getSubimage(0, tile.top, fullWidth, tile.height)
        }

        val inputSize = DetectorPostProcessor.INPUT_SIZE
        val scaled = resizeBilinearRgb(tileView, inputSize, inputSize)
        val floatBuffer = imageToRgbPlanarBuffer(scaled, inputSize)
        val imageShape = longArrayOf(1L, 3L, inputSize.toLong(), inputSize.toLong())

        val createdTensors = ArrayList<OnnxTensor>(3)
        try {
            val imageTensor = OnnxTensor.createTensor(env, floatBuffer, imageShape)
            createdTensors.add(imageTensor)

            val inputs = LinkedHashMap<String, OnnxTensor>(3)
            val inputNames = detectorSession.inputNames
            val imageInputName = when {
                "pixel_values" in inputNames -> "pixel_values"
                "images" in inputNames -> "images"
                else -> detectorSession.inputInfo.entries.firstOrNull { (_, nodeInfo) ->
                    val tensorInfo = nodeInfo.info as? TensorInfo
                    tensorInfo?.type == OnnxJavaType.FLOAT && tensorInfo.shape.size == 4
                }?.key ?: inputNames.first()
            }
            inputs[imageInputName] = imageTensor

            if ("orig_target_sizes" in inputNames) {
                val sizeTensor = createTargetSizesTensor(
                    info = detectorSession.inputInfo["orig_target_sizes"]?.info as? TensorInfo,
                    tileWidth = fullWidth,
                    tileHeight = tile.height,
                )
                createdTensors.add(sizeTensor)
                inputs["orig_target_sizes"] = sizeTensor
            }
            if ("pixel_mask" in inputNames) {
                val maskTensor = createPixelMaskTensor(
                    info = detectorSession.inputInfo["pixel_mask"]?.info as? TensorInfo,
                    size = inputSize,
                )
                createdTensors.add(maskTensor)
                inputs["pixel_mask"] = maskTensor
            }

            detectorSession.run(inputs).use { result ->
                return parseDetectorOutputs(
                    result = result,
                    outputNames = detectorSession.outputNames,
                    tileWidth = fullWidth,
                    tileHeight = tile.height,
                    tileTopOffset = tile.top,
                )
            }
        } finally {
            for (tensor in createdTensors) {
                val _ = runCatching { tensor.close() }
            }
        }
    }

    private fun parseDetectorOutputs(
        result: OrtSession.Result,
        outputNames: Set<String>,
        tileWidth: Int,
        tileHeight: Int,
        tileTopOffset: Int,
    ): List<DetectorPostProcessor.RawDetection> {
        val logitsName = outputNames.firstOrNull { it.equals("logits", ignoreCase = true) }
        val predBoxesName = outputNames.firstOrNull { it.equals("pred_boxes", ignoreCase = true) }
        if (logitsName != null && predBoxesName != null) {
            val logitsTensor = result.get(logitsName).orElse(null) as? OnnxTensor ?: return emptyList()
            val boxesTensor = result.get(predBoxesName).orElse(null) as? OnnxTensor ?: return emptyList()
            val logitsShape = logitsTensor.info.shape
            val numQueries = if (logitsShape.size >= 2) logitsShape[logitsShape.size - 2].toInt() else 0
            val numClasses = if (logitsShape.isNotEmpty()) logitsShape.last().toInt() else 0
            return DetectorPostProcessor.decodeHfRtDetrOutputs(
                logitsFlat = readFloatArray(logitsTensor),
                numQueries = numQueries,
                numClasses = numClasses,
                predBoxesFlat = readFloatArray(boxesTensor),
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                tileTopOffset = tileTopOffset,
            )
        }

        val labelsName = outputNames.firstOrNull { it.contains("label", ignoreCase = true) }
        val boxesName = outputNames.firstOrNull { it.contains("box", ignoreCase = true) }
        val scoresName = outputNames.firstOrNull { it.contains("score", ignoreCase = true) }
        if (labelsName != null && boxesName != null && scoresName != null) {
            val labelsTensor = result.get(labelsName).orElse(null) as? OnnxTensor ?: return emptyList()
            val boxesTensor = result.get(boxesName).orElse(null) as? OnnxTensor ?: return emptyList()
            val scoresTensor = result.get(scoresName).orElse(null) as? OnnxTensor ?: return emptyList()
            return DetectorPostProcessor.decodeOfficialOutputs(
                labels = readIntArray(labelsTensor),
                boxesFlat = readFloatArray(boxesTensor),
                scoresFlat = readFloatArray(scoresTensor),
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                tileTopOffset = tileTopOffset,
            )
        }
        return emptyList()
    }

    private fun recognizeSingleBlock(
        fullImage: BufferedImage,
        block: TextBlock,
    ): BlockDiagnostic {
        val mark = TimeSource.Monotonic.markNow()
        val cropRect = computePaddedCropRect(fullImage.width, fullImage.height, block)
        if (cropRect == null) {
            return BlockDiagnostic(
                block = block,
                rawOcrText = "",
                disposition = BlockDisposition.EMPTY_OCR,
                ocrElapsedMs = mark.elapsedNow().inWholeMilliseconds,
            )
        }

        val gray224 = cropToGrayscale224(fullImage, cropRect)
        val firstRaw = decodeGrayscale224(gray224)
        if (firstRaw.skippedBlankMetrics != null) {
            return BlockDiagnostic(
                block = block.copy(originalText = "", ocrConfidence = 0f),
                rawOcrText = "",
                disposition = BlockDisposition.SKIPPED_BLANK_CROP,
                ocrElapsedMs = mark.elapsedNow().inWholeMilliseconds,
                blankMetrics = firstRaw.skippedBlankMetrics,
            )
        }

        val isFreeText = block.isFreeText || block.isSfx
        val firstRejected = MangaOcrPostProcessor.isLikelyHallucination(
            text = firstRaw.decodedText,
            avgTokenProb = firstRaw.avgTokenProb,
            isFreeText = isFreeText,
            boxWidth = block.width,
            boxHeight = block.height,
            detScore = block.confidence,
        )

        val canInspectSplit = MangaOcrColumnSplitter.canInspectForMultiBandSplit(
            cropWidth = cropRect.width,
            cropHeight = cropRect.height,
            firstPassRawLength = firstRaw.decodedText.length,
            firstPassAvgProb = firstRaw.avgTokenProb,
            firstPassRejectedAsHallucination = firstRejected,
            detScore = block.confidence,
        )

        var splitDebugNote: String? = null
        if (canInspectSplit) {
            val fullCropGray = extractFullCropGrayscale(fullImage, cropRect)
            val splitPlan = MangaOcrColumnSplitter.planSplit(
                grayPixels = fullCropGray,
                cropW = cropRect.width,
                cropH = cropRect.height,
                isVertical = block.isVertical,
            )
            val shouldTrySplit = splitPlan != null &&
                splitPlan.slices.size >= 2 &&
                MangaOcrColumnSplitter.shouldAttemptSplitReOcr(
                    cropWidth = cropRect.width,
                    cropHeight = cropRect.height,
                    firstPassRawLength = firstRaw.decodedText.length,
                    firstPassAvgProb = firstRaw.avgTokenProb,
                    firstPassRejectedAsHallucination = firstRejected,
                    detScore = block.confidence,
                    detectedBands = splitPlan.detectedBands,
                )
            if (splitPlan == null || splitPlan.slices.size < 2) {
                splitDebugNote = "planSplit returned <2 slices on ${cropRect.width}x${cropRect.height}"
            } else if (!shouldTrySplit) {
                splitDebugNote = "skipped split (bands=${splitPlan.detectedBands}, single-pass sufficient)"
            } else {
                val axisLabel = when (splitPlan.axis) {
                    MangaOcrColumnSplitter.SplitAxis.VERTICAL_COLUMNS_RTL -> "vertical"
                    MangaOcrColumnSplitter.SplitAxis.HORIZONTAL_LINES_TTB -> "horizontal"
                }
                val combined = StringBuilder(firstRaw.decodedText.length + 32)
                var weightedProbSum = 0f
                var totalTokens = 0
                for (slice in splitPlan.slices) {
                    val sliceGray224 = MangaOcrColumnSplitter.extractSliceGrayscale224(
                        grayPixels = fullCropGray,
                        cropW = cropRect.width,
                        cropH = cropRect.height,
                        slice = slice,
                        targetSize = OCR_INPUT_SIZE,
                    )
                    val sliceRes = decodeGrayscale224(sliceGray224)
                    if (
                        sliceRes.skippedBlankMetrics == null &&
                        sliceRes.decodedText.isNotBlank() &&
                        sliceRes.tokenCount > 0
                    ) {
                        combined.append(sliceRes.decodedText)
                        weightedProbSum += sliceRes.avgTokenProb * sliceRes.tokenCount.toFloat()
                        totalTokens += sliceRes.tokenCount
                    }
                }
                if (totalTokens > 0) {
                    val splitText = MangaOcrPostProcessor.normalizeJapaneseText(combined.toString())
                    val splitProb = (weightedProbSum / totalTokens.toFloat()).coerceIn(0f, 1f)
                    val splitRejected = MangaOcrPostProcessor.isLikelyHallucination(
                        text = splitText,
                        avgTokenProb = splitProb,
                        isFreeText = isFreeText,
                        boxWidth = block.width,
                        boxHeight = block.height,
                        detScore = block.confidence,
                    )
                    val acceptedSplit = MangaOcrColumnSplitter.shouldAcceptSplitResult(
                        firstRawText = firstRaw.decodedText,
                        firstAvgProb = firstRaw.avgTokenProb,
                        firstRejectedAsHallucination = firstRejected,
                        splitText = splitText,
                        splitAvgProb = splitProb,
                        splitRejectedAsHallucination = splitRejected,
                        detectedBands = splitPlan.detectedBands,
                    )
                    if (acceptedSplit) {
                        val resolvedVertical = when (splitPlan.axis) {
                            MangaOcrColumnSplitter.SplitAxis.HORIZONTAL_LINES_TTB ->
                                if (splitPlan.detectedBands >= MangaOcrColumnSplitter.MIN_MULTIBAND_COUNT) {
                                    false
                                } else {
                                    block.isVertical
                                }
                            MangaOcrColumnSplitter.SplitAxis.VERTICAL_COLUMNS_RTL ->
                                if (splitPlan.detectedBands >= MangaOcrColumnSplitter.MIN_MULTIBAND_COUNT) {
                                    true
                                } else {
                                    block.isVertical
                                }
                        }
                        return BlockDiagnostic(
                            block = block.copy(
                                isVertical = resolvedVertical,
                                originalText = splitText,
                                ocrConfidence = splitProb,
                            ),
                            rawOcrText = splitText,
                            disposition = BlockDisposition.TRANSLATE,
                            ocrElapsedMs = mark.elapsedNow().inWholeMilliseconds,
                            splitSlices = splitPlan.slices.size,
                            splitAxis = "$axisLabel,bands=${splitPlan.detectedBands}",
                        )
                    }
                    splitDebugNote = "rejected split=${splitPlan.slices.size}($axisLabel," +
                        "bands=${splitPlan.detectedBands}) " +
                        "ocr=${"%.2f".format(java.util.Locale.US, splitProb)} " +
                        "hallucinationGate=$splitRejected text=\"$splitText\""
                } else {
                    splitDebugNote = "split=${splitPlan.slices.size}($axisLabel) produced 0 tokens"
                }
            }
        }

        val elapsed = mark.elapsedNow().inWholeMilliseconds
        return when {
            firstRejected -> BlockDiagnostic(
                block = block.copy(originalText = "", ocrConfidence = firstRaw.avgTokenProb),
                rawOcrText = firstRaw.decodedText,
                disposition = BlockDisposition.REJECTED_HALLUCINATION,
                ocrElapsedMs = elapsed,
                splitDebugNote = splitDebugNote,
            )
            firstRaw.decodedText.isBlank() -> BlockDiagnostic(
                block = block.copy(originalText = "", ocrConfidence = firstRaw.avgTokenProb),
                rawOcrText = "",
                disposition = BlockDisposition.EMPTY_OCR,
                ocrElapsedMs = elapsed,
                splitDebugNote = splitDebugNote,
            )
            else -> BlockDiagnostic(
                block = block.copy(originalText = firstRaw.decodedText, ocrConfidence = firstRaw.avgTokenProb),
                rawOcrText = firstRaw.decodedText,
                disposition = BlockDisposition.TRANSLATE,
                ocrElapsedMs = elapsed,
                splitDebugNote = splitDebugNote,
            )
        }
    }

    private fun decodeGrayscale224(grayPixels224: FloatArray): RawDecodeResult {
        val emptyResult = RawDecodeResult(decodedText = "", avgTokenProb = 0f, tokenCount = 0)
        val inkMetrics = MangaOcrPostProcessor.analyzeInkContrast(grayPixels224, OCR_INPUT_SIZE, OCR_INPUT_SIZE)
        if (!inkMetrics.hasSufficientContrast) {
            return emptyResult.copy(skippedBlankMetrics = inkMetrics)
        }

        val normalizedGray224 = MangaOcrPostProcessor.normalizeGrayscaleForOcr(
            grayPixels = grayPixels224,
            width = OCR_INPUT_SIZE,
            height = OCR_INPUT_SIZE,
        )
        val croppedBuffer = grayscale224ToPlanarRgbBuffer(normalizedGray224)
        val imageShape = longArrayOf(1L, 3L, OCR_INPUT_SIZE.toLong(), OCR_INPUT_SIZE.toLong())
        var encoderHiddenTensor: OnnxTensor? = null
        var encoderMaskTensor: OnnxTensor? = null

        try {
            val (hiddenArray, hiddenShape) = OnnxTensor.createTensor(env, croppedBuffer, imageShape).use { pix ->
                val encInputName = if ("pixel_values" in encoderSession.inputNames) {
                    "pixel_values"
                } else {
                    encoderSession.inputNames.first()
                }
                encoderSession.run(mapOf(encInputName to pix)).use { encRes ->
                    val outName = encoderSession.outputNames.firstOrNull {
                        it.contains("last_hidden_state", ignoreCase = true)
                    } ?: encoderSession.outputNames.first()
                    val outTensor = encRes.get(outName).orElse(null) as? OnnxTensor ?: return emptyResult
                    val buf = outTensor.floatBuffer ?: return emptyResult
                    val floats = FloatArray(buf.remaining())
                    buf.get(floats)
                    floats to outTensor.info.shape
                }
            }
            if (hiddenShape.size < 3) return emptyResult
            val encoderSeqLen = hiddenShape[1].toInt()
            encoderHiddenTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(hiddenArray), hiddenShape)

            val decoderInputsInfo = decoderSession.inputInfo
            val decoderInputNames = decoderSession.inputNames
            val inputIdsName = decoderInputNames.firstOrNull { it == "input_ids" }
                ?: decoderInputNames.firstOrNull { it.contains("input_ids", ignoreCase = true) }
                ?: return emptyResult
            val encoderHiddenName = decoderInputNames.firstOrNull { it == "encoder_hidden_states" }
                ?: decoderInputNames.firstOrNull { it.contains("encoder_hidden", ignoreCase = true) }
                ?: return emptyResult
            val encoderMaskName = decoderInputNames.firstOrNull { it == "encoder_attention_mask" }
            if (encoderMaskName != null) {
                val maskInfo = decoderInputsInfo[encoderMaskName]?.info as? TensorInfo
                encoderMaskTensor = createOnesTensor(maskInfo, longArrayOf(1L, encoderSeqLen.toLong()))
            }
            val decoderMaskName = decoderInputNames.firstOrNull {
                it == "attention_mask" || it == "decoder_attention_mask"
            }
            val useCacheBranchName = decoderInputNames.firstOrNull { it == "use_cache_branch" }
            val inputIdsType = (decoderInputsInfo[inputIdsName]?.info as? TensorInfo)?.type

            val sequence = ArrayList<Int>(32)
            sequence.add(MangaOcrPostProcessor.BOS_TOKEN_ID)
            val generatedOnly = ArrayList<Int>(32)
            var probSum = 0f

            while (generatedOnly.size < MangaOcrPostProcessor.MAX_DECODE_TOKENS) {
                val curLen = sequence.size
                val stepTensors = ArrayList<OnnxTensor>(3)
                val prediction = try {
                    val idsTensor = createSequenceIdsTensor(inputIdsType, sequence)
                    stepTensors.add(idsTensor)

                    val stepInputs = LinkedHashMap<String, OnnxTensor>(5)
                    stepInputs[inputIdsName] = idsTensor
                    stepInputs[encoderHiddenName] = encoderHiddenTensor
                    if (encoderMaskName != null && encoderMaskTensor != null) {
                        stepInputs[encoderMaskName] = encoderMaskTensor
                    }
                    if (decoderMaskName != null) {
                        val decMaskInfo = decoderInputsInfo[decoderMaskName]?.info as? TensorInfo
                        val decMask = createOnesTensor(decMaskInfo, longArrayOf(1L, curLen.toLong()))
                        stepTensors.add(decMask)
                        stepInputs[decoderMaskName] = decMask
                    }
                    if (useCacheBranchName != null) {
                        val boolTensor = OnnxTensor.createTensor(
                            env,
                            ByteBuffer.wrap(byteArrayOf(0)),
                            longArrayOf(1L),
                            OnnxJavaType.BOOL,
                        )
                        stepTensors.add(boolTensor)
                        stepInputs[useCacheBranchName] = boolTensor
                    }

                    decoderSession.run(stepInputs).use { decRes ->
                        val logitsName = decoderSession.outputNames.firstOrNull {
                            it.equals("logits", ignoreCase = true)
                        } ?: decoderSession.outputNames.first()
                        val logitsTensor = decRes.get(logitsName).orElse(null) as? OnnxTensor
                            ?: return emptyResult
                        argmaxWithSoftmaxProb(logitsTensor)
                    }
                } finally {
                    for (t in stepTensors) {
                        val _ = runCatching { t.close() }
                    }
                }

                if (prediction.tokenId < 0 || prediction.tokenId == MangaOcrPostProcessor.EOS_TOKEN_ID) {
                    break
                }
                sequence.add(prediction.tokenId)
                generatedOnly.add(prediction.tokenId)
                probSum += prediction.probability

                if (MangaOcrPostProcessor.shouldStopOnRepetition(generatedOnly)) {
                    break
                }
            }

            val avgProb = if (generatedOnly.isNotEmpty()) probSum / generatedOnly.size.toFloat() else 0f
            val decoded = MangaOcrPostProcessor.decodeTokens(generatedOnly, vocab)
            return RawDecodeResult(
                decodedText = decoded,
                avgTokenProb = avgProb,
                tokenCount = generatedOnly.size,
            )
        } finally {
            val _ = runCatching { encoderMaskTensor?.close() }
            val _ = runCatching { encoderHiddenTensor?.close() }
        }
    }

    private fun computePaddedCropRect(imgW: Int, imgH: Int, block: TextBlock): PaddedCropRect? {
        if (imgW <= 1 || imgH <= 1) return null
        val padX = max(2f, block.width * CROP_PAD_RATIO)
        val padY = max(2f, block.height * CROP_PAD_RATIO)
        val left = (block.left - padX).roundToInt().coerceIn(0, imgW - 1)
        val top = (block.top - padY).roundToInt().coerceIn(0, imgH - 1)
        val right = (block.right + padX).roundToInt().coerceIn(left + 1, imgW)
        val bottom = (block.bottom + padY).roundToInt().coerceIn(top + 1, imgH)
        val cropW = right - left
        val cropH = bottom - top
        if (cropW <= 1 || cropH <= 1) return null
        return PaddedCropRect(left = left, top = top, width = cropW, height = cropH)
    }

    private fun cropToGrayscale224(fullImage: BufferedImage, cropRect: PaddedCropRect): FloatArray {
        val sub = fullImage.getSubimage(cropRect.left, cropRect.top, cropRect.width, cropRect.height)
        val resized = resizeBilinearRgb(sub, OCR_INPUT_SIZE, OCR_INPUT_SIZE)
        val area = OCR_INPUT_SIZE * OCR_INPUT_SIZE
        val pixels = resized.getRGB(0, 0, OCR_INPUT_SIZE, OCR_INPUT_SIZE, null, 0, OCR_INPUT_SIZE)
        val gray = FloatArray(area)
        for (i in 0 until area) {
            val argb = pixels[i]
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            gray[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        return gray
    }

    private fun extractFullCropGrayscale(fullImage: BufferedImage, cropRect: PaddedCropRect): FloatArray {
        val area = cropRect.width * cropRect.height
        val pixels = fullImage.getRGB(
            cropRect.left,
            cropRect.top,
            cropRect.width,
            cropRect.height,
            null,
            0,
            cropRect.width,
        )
        val gray = FloatArray(area)
        for (i in 0 until area) {
            val argb = pixels[i]
            val r = (argb shr 16) and 0xFF
            val g = (argb shr 8) and 0xFF
            val b = argb and 0xFF
            gray[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        return gray
    }

    private fun grayscale224ToPlanarRgbBuffer(grayPixels224: FloatArray): FloatBuffer {
        val area = grayPixels224.size
        val planar = FloatArray(3 * area)
        val gOffset = area
        val bOffset = 2 * area
        for (i in 0 until area) {
            val normalized = (grayPixels224[i] / 255f - 0.5f) / 0.5f
            planar[i] = normalized
            planar[gOffset + i] = normalized
            planar[bOffset + i] = normalized
        }
        return FloatBuffer.wrap(planar)
    }

    private fun resizeBilinearRgb(src: BufferedImage, targetW: Int, targetH: Int): BufferedImage {
        if (src.width == targetW && src.height == targetH && src.type == BufferedImage.TYPE_INT_RGB) {
            return src
        }
        val dst = BufferedImage(targetW, targetH, BufferedImage.TYPE_INT_RGB)
        val g = dst.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(src, 0, 0, targetW, targetH, null)
        } finally {
            g.dispose()
        }
        return dst
    }

    private fun imageToRgbPlanarBuffer(image: BufferedImage, size: Int): FloatBuffer {
        val area = size * size
        val pixels = image.getRGB(0, 0, size, size, null, 0, size)
        val planar = FloatArray(3 * area)
        val gOffset = area
        val bOffset = 2 * area
        val inv255 = 1f / 255f
        for (i in 0 until area) {
            val argb = pixels[i]
            planar[i] = ((argb shr 16) and 0xFF) * inv255
            planar[gOffset + i] = ((argb shr 8) and 0xFF) * inv255
            planar[bOffset + i] = (argb and 0xFF) * inv255
        }
        return FloatBuffer.wrap(planar)
    }

    private fun createTargetSizesTensor(info: TensorInfo?, tileWidth: Int, tileHeight: Int): OnnxTensor {
        val shape = longArrayOf(1L, 2L)
        return when (info?.type) {
            OnnxJavaType.INT32 -> OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(intArrayOf(tileWidth, tileHeight)),
                shape,
            )
            OnnxJavaType.FLOAT -> OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(floatArrayOf(tileWidth.toFloat(), tileHeight.toFloat())),
                shape,
            )
            else -> OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(longArrayOf(tileWidth.toLong(), tileHeight.toLong())),
                shape,
            )
        }
    }

    private fun createPixelMaskTensor(info: TensorInfo?, size: Int): OnnxTensor {
        val area = size * size
        val shape = longArrayOf(1L, size.toLong(), size.toLong())
        return when (info?.type) {
            OnnxJavaType.FLOAT -> OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(area) { 1f }), shape)
            OnnxJavaType.INT32 -> OnnxTensor.createTensor(env, IntBuffer.wrap(IntArray(area) { 1 }), shape)
            else -> OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(area) { 1L }), shape)
        }
    }

    private fun createSequenceIdsTensor(type: OnnxJavaType?, tokens: List<Int>): OnnxTensor {
        val shape = longArrayOf(1L, tokens.size.toLong())
        return if (type == OnnxJavaType.INT32) {
            OnnxTensor.createTensor(env, IntBuffer.wrap(IntArray(tokens.size) { tokens[it] }), shape)
        } else {
            OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(tokens.size) { tokens[it].toLong() }), shape)
        }
    }

    private fun createOnesTensor(info: TensorInfo?, shape: LongArray): OnnxTensor {
        val count = shape.fold(1L) { acc, dim -> acc * dim }.toInt()
        return when (info?.type) {
            OnnxJavaType.INT32 -> OnnxTensor.createTensor(env, IntBuffer.wrap(IntArray(count) { 1 }), shape)
            OnnxJavaType.FLOAT -> OnnxTensor.createTensor(env, FloatBuffer.wrap(FloatArray(count) { 1f }), shape)
            else -> OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(count) { 1L }), shape)
        }
    }

    private fun argmaxWithSoftmaxProb(logitsTensor: OnnxTensor): MangaOcrPostProcessor.TokenPrediction {
        val invalid = MangaOcrPostProcessor.TokenPrediction(tokenId = -1, probability = 0f)
        val shape = logitsTensor.info.shape
        if (shape.isEmpty()) return invalid
        val vocabSize = shape.last().toInt()
        if (vocabSize <= 0) return invalid
        val buf = logitsTensor.floatBuffer ?: return invalid
        val totalFloats = buf.remaining()
        if (totalFloats < vocabSize) return invalid
        buf.position(buf.position() + (totalFloats - vocabSize))
        val stepLogits = FloatArray(vocabSize)
        buf.get(stepLogits)
        return MangaOcrPostProcessor.argmaxWithSoftmaxProb(stepLogits)
    }

    private fun readFloatArray(tensor: OnnxTensor): FloatArray {
        val buf = tensor.floatBuffer ?: return FloatArray(0)
        val arr = FloatArray(buf.remaining())
        buf.get(arr)
        return arr
    }

    private fun readIntArray(tensor: OnnxTensor): IntArray {
        return when (tensor.info.type) {
            OnnxJavaType.INT64 -> {
                val buf = tensor.longBuffer ?: return IntArray(0)
                IntArray(buf.remaining()) { buf.get().toInt() }
            }
            OnnxJavaType.INT32 -> {
                val buf = tensor.intBuffer ?: return IntArray(0)
                val arr = IntArray(buf.remaining())
                buf.get(arr)
                arr
            }
            OnnxJavaType.FLOAT -> {
                val buf = tensor.floatBuffer ?: return IntArray(0)
                IntArray(buf.remaining()) { buf.get().toInt() }
            }
            else -> IntArray(0)
        }
    }

    private fun createCpuSession(modelPath: String, threads: Int): OrtSession {
        return OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(threads)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            env.createSession(modelPath, opts)
        }
    }

    override fun close() {
        val _ = runCatching { detectorSession.close() }
        val _ = runCatching { encoderSession.close() }
        val _ = runCatching { decoderSession.close() }
    }

    companion object {
        private const val OCR_INPUT_SIZE = 224
        private const val CROP_PAD_RATIO = 0.06f
    }
}
