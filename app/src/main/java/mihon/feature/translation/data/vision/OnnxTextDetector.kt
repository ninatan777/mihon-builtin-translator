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
import mihon.feature.translation.domain.engine.TextDetector
import mihon.feature.translation.domain.model.TextBlock
import java.io.File
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import kotlin.math.min
import kotlin.time.TimeSource

@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class OnnxTextDetector(
    private val modelManager: TranslationModelManager,
    @AppCoroutineScope private val appScope: kotlinx.coroutines.CoroutineScope,
    private val debugLogger: TranslationDebugLogger,
) : TextDetector {

    private val sessionMutex = Mutex()
    private var cachedSession: OrtSession? = null
    private var loadedVersion: Long = -1L
    private var loadedFilePath: String? = null

    init {
        modelManager.registerOnModelChanged { changedIds ->
            if (TranslationModelId.DETECTOR in changedIds) {
                appScope.launch(Dispatchers.IO) {
                    closeSessions()
                }
            }
        }
    }

    override val isAvailable: Boolean
        get() = modelManager.isDetectorReady

    override suspend fun detect(bitmap: Bitmap): List<TextBlock> = withContext(Dispatchers.Default) {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0 || !isAvailable) return@withContext emptyList()

        val startMark = TimeSource.Monotonic.markNow()
        val tiles = DetectorPostProcessor.computeVerticalTiles(
            imageWidth = width,
            imageHeight = height,
        )

        val allDetections = sessionMutex.withLock {
            currentCoroutineContext().ensureActive()
            val session = getOrLoadSessionLocked() ?: return@withLock emptyList()
            val env = OrtEnvironment.getEnvironment()
            val collected = ArrayList<DetectorPostProcessor.RawDetection>()

            for (tile in tiles) {
                currentCoroutineContext().ensureActive()
                val tileDetections = runTileDetection(
                    env = env,
                    session = session,
                    fullBitmap = bitmap,
                    tile = tile,
                )
                collected.addAll(tileDetections)
            }
            collected
        }

        val finalBlocks = DetectorPostProcessor.finalizeDetections(
            candidates = allDetections,
            imageWidth = width,
            imageHeight = height,
        )

        val elapsedMs = startMark.elapsedNow().inWholeMilliseconds
        debugLogger.info(STAGE) {
            "Detected ${finalBlocks.size} text blocks (raw=${allDetections.size}, tiles=${tiles.size}) " +
                "on ${width}x$height in ${elapsedMs}ms"
        }
        finalBlocks
    }

    override suspend fun warmUp(): Unit = withContext(Dispatchers.IO) {
        if (!isAvailable) return@withContext
        sessionMutex.withLock {
            currentCoroutineContext().ensureActive()
            val _ = getOrLoadSessionLocked()
        }
    }

    override suspend fun closeSessions() {
        sessionMutex.withLock {
            closeSessionLocked()
        }
    }

    private fun closeSessionLocked() {
        try {
            cachedSession?.close()
        } catch (_: Exception) {
        } finally {
            cachedSession = null
            loadedVersion = -1L
            loadedFilePath = null
        }
    }

    private fun getOrLoadSessionLocked(): OrtSession? {
        val modelFile: File = modelManager.getModelFile(TranslationModelId.DETECTOR) ?: run {
            closeSessionLocked()
            return null
        }
        val currentVersion = modelManager.modelVersion.value
        val existing = cachedSession
        if (existing != null && loadedVersion == currentVersion && loadedFilePath == modelFile.absolutePath) {
            return existing
        }

        closeSessionLocked()
        val loadMark = TimeSource.Monotonic.markNow()
        val env = OrtEnvironment.getEnvironment()
        val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val (session, ep) = createSessionWithXnnpackFallback(
            env = env,
            modelPath = modelFile.absolutePath,
            threads = threads,
        )
        cachedSession = session
        loadedVersion = currentVersion
        loadedFilePath = modelFile.absolutePath
        debugLogger.info(STAGE) {
            val inputsDesc = session.inputInfo.entries.joinToString { (k, v) -> "$k:${v.info}" }
            val outputsDesc = session.outputInfo.entries.joinToString { (k, v) -> "$k:${v.info}" }
            "Loaded detector_int8.onnx (ep=$ep) in ${loadMark.elapsedNow().inWholeMilliseconds}ms | " +
                "inputs=[$inputsDesc] outputs=[$outputsDesc]"
        }
        return session
    }

    private fun createSessionWithXnnpackFallback(
        env: OrtEnvironment,
        modelPath: String,
        threads: Int,
    ): Pair<OrtSession, String> {
        val xnnpackSession = runCatching {
            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(threads)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                opts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                env.createSession(modelPath, opts)
            }
        }.getOrNull()
        if (xnnpackSession != null) {
            return xnnpackSession to "xnnpack"
        }

        val cpuSession = OrtSession.SessionOptions().use { opts ->
            opts.setIntraOpNumThreads(threads)
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            env.createSession(modelPath, opts)
        }
        return cpuSession to "cpu"
    }

    private fun runTileDetection(
        env: OrtEnvironment,
        session: OrtSession,
        fullBitmap: Bitmap,
        tile: DetectorPostProcessor.TileSlice,
    ): List<DetectorPostProcessor.RawDetection> {
        val fullWidth = fullBitmap.width
        val isFullImage = tile.top == 0 && tile.height == fullBitmap.height
        val tileBitmap = if (isFullImage) {
            fullBitmap
        } else {
            Bitmap.createBitmap(fullBitmap, 0, tile.top, fullWidth, tile.height)
        }

        var resizedBitmap: Bitmap? = null
        val createdTensors = ArrayList<OnnxTensor>(3)
        try {
            val inputSize = DetectorPostProcessor.INPUT_SIZE
            val scaled = if (tileBitmap.width == inputSize && tileBitmap.height == inputSize) {
                tileBitmap
            } else {
                tileBitmap.scale(inputSize, inputSize).also {
                    resizedBitmap = it
                }
            }

            val floatBuffer = bitmapToRgbPlanarBuffer(scaled, inputSize)
            val imageShape = longArrayOf(1L, 3L, inputSize.toLong(), inputSize.toLong())
            val imageTensor = OnnxTensor.createTensor(env, floatBuffer, imageShape)
            createdTensors.add(imageTensor)

            val inputs = LinkedHashMap<String, OnnxTensor>(3)
            val inputNames = session.inputNames

            val imageInputName = when {
                "pixel_values" in inputNames -> "pixel_values"
                "images" in inputNames -> "images"
                else -> session.inputInfo.entries.firstOrNull { (_, nodeInfo) ->
                    val tensorInfo = nodeInfo.info as? TensorInfo
                    tensorInfo?.type == OnnxJavaType.FLOAT && tensorInfo.shape.size == 4
                }?.key ?: inputNames.first()
            }
            inputs[imageInputName] = imageTensor

            if ("orig_target_sizes" in inputNames) {
                val sizeTensor = createTargetSizesTensor(
                    env = env,
                    info = session.inputInfo["orig_target_sizes"]?.info as? TensorInfo,
                    tileWidth = fullWidth,
                    tileHeight = tile.height,
                )
                createdTensors.add(sizeTensor)
                inputs["orig_target_sizes"] = sizeTensor
            }

            if ("pixel_mask" in inputNames) {
                val maskTensor = createPixelMaskTensor(
                    env = env,
                    info = session.inputInfo["pixel_mask"]?.info as? TensorInfo,
                    size = inputSize,
                )
                createdTensors.add(maskTensor)
                inputs["pixel_mask"] = maskTensor
            }

            session.run(inputs).use { result ->
                return parseSessionOutputs(
                    result = result,
                    outputNames = session.outputNames,
                    tileWidth = fullWidth,
                    tileHeight = tile.height,
                    tileTopOffset = tile.top,
                )
            }
        } finally {
            for (tensor in createdTensors) {
                try {
                    tensor.close()
                } catch (_: Exception) {
                }
            }
            if (
                resizedBitmap != null &&
                resizedBitmap !== tileBitmap &&
                resizedBitmap !== fullBitmap &&
                !resizedBitmap.isRecycled
            ) {
                resizedBitmap.recycle()
            }
            if (!isFullImage && tileBitmap !== fullBitmap && !tileBitmap.isRecycled) {
                tileBitmap.recycle()
            }
        }
    }

    private fun parseSessionOutputs(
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

        // Positional fallback: 2 outputs -> HF [logits, pred_boxes], 3 outputs -> Official [labels, boxes, scores]
        val orderedTensors = outputNames.mapNotNull { result.get(it).orElse(null) as? OnnxTensor }
        if (orderedTensors.size == 2) {
            val firstShape = orderedTensors[0].info.shape
            val secondShape = orderedTensors[1].info.shape
            val (logitsTensor, boxesTensor) = if (secondShape.lastOrNull() == 4L && firstShape.lastOrNull() != 4L) {
                orderedTensors[0] to orderedTensors[1]
            } else {
                orderedTensors[1] to orderedTensors[0]
            }
            val shape = logitsTensor.info.shape
            val numQueries = if (shape.size >= 2) shape[shape.size - 2].toInt() else 0
            val numClasses = if (shape.isNotEmpty()) shape.last().toInt() else 0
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
        if (orderedTensors.size >= 3) {
            return DetectorPostProcessor.decodeOfficialOutputs(
                labels = readIntArray(orderedTensors[0]),
                boxesFlat = readFloatArray(orderedTensors[1]),
                scoresFlat = readFloatArray(orderedTensors[2]),
                tileWidth = tileWidth,
                tileHeight = tileHeight,
                tileTopOffset = tileTopOffset,
            )
        }

        return emptyList()
    }

    private fun bitmapToRgbPlanarBuffer(bitmap: Bitmap, size: Int): FloatBuffer {
        val area = size * size
        val pixels = IntArray(area)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)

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

    private fun createTargetSizesTensor(
        env: OrtEnvironment,
        info: TensorInfo?,
        tileWidth: Int,
        tileHeight: Int,
    ): OnnxTensor {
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

    private fun createPixelMaskTensor(
        env: OrtEnvironment,
        info: TensorInfo?,
        size: Int,
    ): OnnxTensor {
        val area = size * size
        val shape = longArrayOf(1L, size.toLong(), size.toLong())
        return when (info?.type) {
            OnnxJavaType.FLOAT -> OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(FloatArray(area) { 1f }),
                shape,
            )
            OnnxJavaType.INT32 -> OnnxTensor.createTensor(
                env,
                IntBuffer.wrap(IntArray(area) { 1 }),
                shape,
            )
            else -> OnnxTensor.createTensor(
                env,
                LongBuffer.wrap(LongArray(area) { 1L }),
                shape,
            )
        }
    }

    private fun readFloatArray(tensor: OnnxTensor): FloatArray {
        val buf = tensor.floatBuffer ?: return FloatArray(0)
        val arr = FloatArray(buf.remaining())
        buf.get(arr)
        return arr
    }

    private fun readIntArray(tensor: OnnxTensor): IntArray {
        when (tensor.info.type) {
            OnnxJavaType.INT64 -> {
                val buf = tensor.longBuffer ?: return IntArray(0)
                return IntArray(buf.remaining()) { buf.get().toInt() }
            }
            OnnxJavaType.INT32 -> {
                val buf = tensor.intBuffer ?: return IntArray(0)
                val arr = IntArray(buf.remaining())
                buf.get(arr)
                return arr
            }
            OnnxJavaType.FLOAT -> {
                val buf = tensor.floatBuffer ?: return IntArray(0)
                return IntArray(buf.remaining()) { buf.get().toInt() }
            }
            else -> return IntArray(0)
        }
    }

    companion object {
        private const val STAGE = "DETECT"
    }
}
