package mihon.feature.translation.data.vision

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import androidx.core.graphics.scale
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import mihon.core.metro.AppCoroutineScope
import mihon.feature.translation.data.debug.TranslationDebugLogger
import mihon.feature.translation.data.model.TranslationModelId
import mihon.feature.translation.data.model.TranslationModelManager
import mihon.feature.translation.domain.engine.OcrEngine
import mihon.feature.translation.domain.model.TextBlock
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.time.TimeSource

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class OnnxMangaOcrEngine(
    private val modelManager: TranslationModelManager,
    @AppCoroutineScope private val appScope: CoroutineScope,
    private val debugLogger: TranslationDebugLogger,
) : OcrEngine {

    private data class LoadedOcrBundle(
        val version: Long,
        val encoderSession: OrtSession,
        val decoderSession: OrtSession,
        val vocab: List<String>,
    ) {
        fun close() {
            try {
                encoderSession.close()
            } catch (_: Exception) {
            }
            try {
                decoderSession.close()
            } catch (_: Exception) {
            }
        }
    }

    private data class SingleBlockOcrOutcome(
        val rawText: String,
        val acceptedText: String,
        val avgTokenProb: Float,
        val rejectedAsHallucination: Boolean,
        val skippedBlankMetrics: MangaOcrPostProcessor.InkContrastMetrics? = null,
    )

    private val sessionMutex = Mutex()
    private var loadedBundle: LoadedOcrBundle? = null

    init {
        modelManager.registerOnModelChanged { changedIds ->
            if (changedIds.any { it in OCR_MODEL_IDS }) {
                appScope.launch(Dispatchers.IO) {
                    closeSessions()
                }
            }
        }
    }

    override val isAvailable: Boolean
        get() = modelManager.isOcrEngineReady

    override suspend fun recognize(
        bitmap: Bitmap,
        blocks: List<TextBlock>,
        onProgress: ((Float) -> Unit)?,
    ): List<TextBlock> = withContext(Dispatchers.Default) {
        if (blocks.isEmpty() || bitmap.width <= 0 || bitmap.height <= 0 || !isAvailable) {
            return@withContext blocks
        }

        sessionMutex.withLock {
            currentCoroutineContext().ensureActive()
            val bundle = getOrLoadBundleLocked() ?: return@withLock blocks
            val env = OrtEnvironment.getEnvironment()
            val total = blocks.size
            val results = ArrayList<TextBlock>(total)

            onProgress?.invoke(0f)

            for ((index, block) in blocks.withIndex()) {
                currentCoroutineContext().ensureActive()
                val bubbleMark = TimeSource.Monotonic.markNow()
                val outcome = recognizeSingleBlock(
                    env = env,
                    bundle = bundle,
                    fullBitmap = bitmap,
                    block = block,
                )
                val elapsedMs = bubbleMark.elapsedNow().inWholeMilliseconds
                val detFormatted = String.format(Locale.US, "%.2f", block.confidence)
                val ocrFormatted = String.format(Locale.US, "%.2f", outcome.avgTokenProb)
                val skippedBlank = outcome.skippedBlankMetrics
                if (skippedBlank != null) {
                    val meanFmt = String.format(Locale.US, "%.1f", skippedBlank.mean)
                    val stdFmt = String.format(Locale.US, "%.1f", skippedBlank.stdDev)
                    val contrastFmt = String.format(Locale.US, "%.3f", skippedBlank.contrastRatio)
                    debugLogger.info(STAGE) {
                        "Skipped uniform/blank crop block #${block.id} " +
                            "(mean=$meanFmt std=$stdFmt contrast=$contrastFmt)"
                    }
                } else if (outcome.rejectedAsHallucination) {
                    debugLogger.info(STAGE) {
                        "Rejected hallucination block #${block.id} (${elapsedMs}ms, sfx=${block.isSfx}, " +
                            "det=$detFormatted, ocr=$ocrFormatted): \"${outcome.rawText}\""
                    }
                } else {
                    debugLogger.info(STAGE) {
                        "Block #${block.id} (${elapsedMs}ms, sfx=${block.isSfx}, " +
                            "det=$detFormatted, ocr=$ocrFormatted): \"${outcome.acceptedText}\""
                    }
                }
                results.add(
                    block.copy(
                        originalText = outcome.acceptedText,
                        ocrConfidence = outcome.avgTokenProb,
                    ),
                )
                onProgress?.invoke((index + 1).toFloat() / total.toFloat())
            }
            results
        }
    }

    suspend fun closeSessions() {
        sessionMutex.withLock {
            loadedBundle?.close()
            loadedBundle = null
        }
    }

    private fun getOrLoadBundleLocked(): LoadedOcrBundle? {
        val encoderFile = modelManager.getModelFile(TranslationModelId.OCR_ENCODER)
        val decoderFile = modelManager.getModelFile(TranslationModelId.OCR_DECODER)
        val vocabFile = modelManager.getModelFile(TranslationModelId.OCR_VOCAB)
        if (encoderFile == null || decoderFile == null || vocabFile == null) {
            loadedBundle?.close()
            loadedBundle = null
            return null
        }

        val currentVersion = modelManager.modelVersion.value
        val existing = loadedBundle
        if (existing != null && existing.version == currentVersion) {
            return existing
        }

        existing?.close()
        loadedBundle = null

        val loadMark = TimeSource.Monotonic.markNow()
        val vocab = vocabFile.useLines(Charsets.UTF_8) { lines ->
            MangaOcrPostProcessor.parseVocab(lines)
        }
        val env = OrtEnvironment.getEnvironment()
        val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))

        val encoderSession = OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(threads)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            env.createSession(encoderFile.absolutePath, opts)
        }

        val decoderSession = try {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(threads)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                env.createSession(decoderFile.absolutePath, opts)
            }
        } catch (e: Exception) {
            try {
                encoderSession.close()
            } catch (_: Exception) {
            }
            throw e
        }

        val bundle = LoadedOcrBundle(
            version = currentVersion,
            encoderSession = encoderSession,
            decoderSession = decoderSession,
            vocab = vocab,
        )
        loadedBundle = bundle

        debugLogger.info(STAGE) {
            val encInputs = encoderSession.inputNames.joinToString()
            val encOutputs = encoderSession.outputNames.joinToString()
            val decInputs = decoderSession.inputInfo.entries.joinToString { (k, v) -> "$k:${v.info}" }
            val decOutputs = decoderSession.outputNames.joinToString()
            "Loaded Manga-OCR sessions in ${loadMark.elapsedNow().inWholeMilliseconds}ms | " +
                "vocab=${vocab.size} enc=($encInputs -> $encOutputs) dec=([$decInputs] -> $decOutputs)"
        }
        return bundle
    }

    private suspend fun recognizeSingleBlock(
        env: OrtEnvironment,
        bundle: LoadedOcrBundle,
        fullBitmap: Bitmap,
        block: TextBlock,
    ): SingleBlockOcrOutcome {
        val emptyOutcome = SingleBlockOcrOutcome(
            rawText = "",
            acceptedText = "",
            avgTokenProb = 0f,
            rejectedAsHallucination = false,
        )
        val grayPixels224 = cropToGrayscale224(fullBitmap, block) ?: return emptyOutcome
        val inkMetrics = MangaOcrPostProcessor.analyzeInkContrast(grayPixels224, INPUT_SIZE, INPUT_SIZE)
        if (!inkMetrics.hasSufficientContrast) {
            return emptyOutcome.copy(skippedBlankMetrics = inkMetrics)
        }
        val croppedBuffer = grayscale224ToPlanarRgbBuffer(grayPixels224)
        val imageShape = longArrayOf(1L, 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())

        var encoderHiddenTensor: OnnxTensor? = null
        var encoderMaskTensor: OnnxTensor? = null

        try {
            val (hiddenArray, hiddenShape) = OnnxTensor.createTensor(
                env,
                croppedBuffer,
                imageShape,
            ).use { pixelTensor ->
                val encoderInputName = when {
                    "pixel_values" in bundle.encoderSession.inputNames -> "pixel_values"
                    else -> bundle.encoderSession.inputNames.first()
                }
                bundle.encoderSession.run(mapOf(encoderInputName to pixelTensor)).use { encResult ->
                    val outName = bundle.encoderSession.outputNames.firstOrNull {
                        it.contains("last_hidden_state", ignoreCase = true)
                    } ?: bundle.encoderSession.outputNames.first()
                    val outTensor = encResult.get(outName).orElse(null) as? OnnxTensor
                        ?: return emptyOutcome
                    val buf = outTensor.floatBuffer ?: return emptyOutcome
                    val floats = FloatArray(buf.remaining())
                    buf.get(floats)
                    floats to outTensor.info.shape
                }
            }

            if (hiddenShape.size < 3) return emptyOutcome
            val encoderSeqLen = hiddenShape[1].toInt()
            encoderHiddenTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(hiddenArray), hiddenShape)

            val decoderInputsInfo = bundle.decoderSession.inputInfo
            val decoderInputNames = bundle.decoderSession.inputNames

            val inputIdsName = decoderInputNames.firstOrNull { it == "input_ids" }
                ?: decoderInputNames.firstOrNull { it.contains("input_ids", ignoreCase = true) }
                ?: decoderInputsInfo.entries.firstOrNull { (_, info) ->
                    val ti = info.info as? TensorInfo
                    ti?.type == OnnxJavaType.INT64 || ti?.type == OnnxJavaType.INT32
                }?.key
                ?: return emptyOutcome

            val encoderHiddenName = decoderInputNames.firstOrNull { it == "encoder_hidden_states" }
                ?: decoderInputNames.firstOrNull { it.contains("encoder_hidden", ignoreCase = true) }
                ?: decoderInputsInfo.entries.firstOrNull { (name, info) ->
                    val ti = info.info as? TensorInfo
                    name != inputIdsName && ti?.type == OnnxJavaType.FLOAT && ti.shape.size == 3
                }?.key
                ?: return emptyOutcome

            val encoderMaskName = decoderInputNames.firstOrNull { it == "encoder_attention_mask" }
            if (encoderMaskName != null) {
                val maskInfo = decoderInputsInfo[encoderMaskName]?.info as? TensorInfo
                encoderMaskTensor = createOnesTensor(env, maskInfo, longArrayOf(1L, encoderSeqLen.toLong()))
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
                currentCoroutineContext().ensureActive()
                val curLen = sequence.size
                val stepTensorsToClose = ArrayList<OnnxTensor>(3)

                val prediction = try {
                    val idsTensor = createSequenceIdsTensor(env, inputIdsType, sequence)
                    stepTensorsToClose.add(idsTensor)

                    val stepInputs = LinkedHashMap<String, OnnxTensor>(5)
                    stepInputs[inputIdsName] = idsTensor
                    stepInputs[encoderHiddenName] = encoderHiddenTensor

                    if (encoderMaskName != null && encoderMaskTensor != null) {
                        stepInputs[encoderMaskName] = encoderMaskTensor
                    }
                    if (decoderMaskName != null) {
                        val decMaskInfo = decoderInputsInfo[decoderMaskName]?.info as? TensorInfo
                        val decMask = createOnesTensor(env, decMaskInfo, longArrayOf(1L, curLen.toLong()))
                        stepTensorsToClose.add(decMask)
                        stepInputs[decoderMaskName] = decMask
                    }
                    if (useCacheBranchName != null) {
                        val boolTensor = OnnxTensor.createTensor(
                            env,
                            ByteBuffer.wrap(byteArrayOf(0)),
                            longArrayOf(1L),
                            OnnxJavaType.BOOL,
                        )
                        stepTensorsToClose.add(boolTensor)
                        stepInputs[useCacheBranchName] = boolTensor
                    }

                    bundle.decoderSession.run(stepInputs).use { decResult ->
                        val logitsName = bundle.decoderSession.outputNames.firstOrNull {
                            it.equals("logits", ignoreCase = true)
                        } ?: bundle.decoderSession.outputNames.first()
                        val logitsTensor = decResult.get(logitsName).orElse(null) as? OnnxTensor
                            ?: return emptyOutcome
                        argmaxWithSoftmaxProb(logitsTensor)
                    }
                } finally {
                    for (t in stepTensorsToClose) {
                        try {
                            t.close()
                        } catch (_: Exception) {
                        }
                    }
                }

                if (prediction.tokenId < 0 || prediction.tokenId == MangaOcrPostProcessor.EOS_TOKEN_ID) {
                    break
                }
                sequence.add(prediction.tokenId)
                generatedOnly.add(prediction.tokenId)
                probSum += prediction.probability

                if (MangaOcrPostProcessor.shouldStopOnRepetition(generatedOnly)) {
                    debugLogger.warn(STAGE) { "Stopped repetitive OCR token loop on block #${block.id}" }
                    break
                }
            }

            val avgProb = if (generatedOnly.isNotEmpty()) probSum / generatedOnly.size.toFloat() else 0f
            val decoded = MangaOcrPostProcessor.decodeTokens(generatedOnly, bundle.vocab)
            val rejected = MangaOcrPostProcessor.isLikelyHallucination(
                text = decoded,
                avgTokenProb = avgProb,
                isFreeText = block.isFreeText || block.isSfx,
                boxWidth = block.width,
                boxHeight = block.height,
                detScore = block.confidence,
            )
            return SingleBlockOcrOutcome(
                rawText = decoded,
                acceptedText = if (rejected) "" else decoded,
                avgTokenProb = avgProb,
                rejectedAsHallucination = rejected,
            )
        } finally {
            try {
                encoderMaskTensor?.close()
            } catch (_: Exception) {
            }
            try {
                encoderHiddenTensor?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Crops [block] with +6% padding, resizes to 224x224, and extracts `0..255` grayscale luminance values.
     */
    private fun cropToGrayscale224(fullBitmap: Bitmap, block: TextBlock): FloatArray? {
        val imgW = fullBitmap.width
        val imgH = fullBitmap.height
        val padX = max(2f, block.width * CROP_PAD_RATIO)
        val padY = max(2f, block.height * CROP_PAD_RATIO)

        val left = (block.left - padX).roundToInt().coerceIn(0, imgW - 1)
        val top = (block.top - padY).roundToInt().coerceIn(0, imgH - 1)
        val right = (block.right + padX).roundToInt().coerceIn(left + 1, imgW)
        val bottom = (block.bottom + padY).roundToInt().coerceIn(top + 1, imgH)
        val cropW = right - left
        val cropH = bottom - top
        if (cropW <= 1 || cropH <= 1) return null

        var cropped: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val sub = Bitmap.createBitmap(fullBitmap, left, top, cropW, cropH)
            cropped = sub
            val resized = if (sub.width == INPUT_SIZE && sub.height == INPUT_SIZE) {
                sub
            } else {
                sub.scale(INPUT_SIZE, INPUT_SIZE).also { scaled = it }
            }

            val area = INPUT_SIZE * INPUT_SIZE
            val pixels = IntArray(area)
            resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

            val grayPixels = FloatArray(area)
            for (i in 0 until area) {
                val argb = pixels[i]
                val r = (argb shr 16) and 0xFF
                val g = (argb shr 8) and 0xFF
                val b = argb and 0xFF
                grayPixels[i] = 0.299f * r + 0.587f * g + 0.114f * b
            }
            return grayPixels
        } finally {
            if (scaled != null && scaled !== cropped && scaled !== fullBitmap) {
                scaled.recycle()
            }
            if (cropped != null && cropped !== fullBitmap) {
                cropped.recycle()
            }
        }
    }

    /**
     * Normalizes `0..255` [grayPixels224] via `(v / 255f - 0.5f) / 0.5f` into NCHW `[1, 3, 224, 224]`.
     */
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

    private fun createSequenceIdsTensor(
        env: OrtEnvironment,
        type: OnnxJavaType?,
        tokens: List<Int>,
    ): OnnxTensor {
        val shape = longArrayOf(1L, tokens.size.toLong())
        return if (type == OnnxJavaType.INT32) {
            val arr = IntArray(tokens.size) { tokens[it] }
            OnnxTensor.createTensor(env, IntBuffer.wrap(arr), shape)
        } else {
            val arr = LongArray(tokens.size) { tokens[it].toLong() }
            OnnxTensor.createTensor(env, LongBuffer.wrap(arr), shape)
        }
    }

    private fun createOnesTensor(
        env: OrtEnvironment,
        info: TensorInfo?,
        shape: LongArray,
    ): OnnxTensor {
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

        val lastStepStart = totalFloats - vocabSize
        buf.position(buf.position() + lastStepStart)

        val stepLogits = FloatArray(vocabSize)
        buf.get(stepLogits)
        return MangaOcrPostProcessor.argmaxWithSoftmaxProb(stepLogits)
    }

    companion object {
        private const val STAGE = "OCR"
        private const val INPUT_SIZE = 224
        private const val CROP_PAD_RATIO = 0.06f

        private val OCR_MODEL_IDS = setOf(
            TranslationModelId.OCR_ENCODER,
            TranslationModelId.OCR_DECODER,
            TranslationModelId.OCR_VOCAB,
        )
    }
}
