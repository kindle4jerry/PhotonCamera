package com.hinnka.mycamera.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.google.ai.edge.litert.CompiledModel
import com.hinnka.mycamera.utils.LargeDirectBuffer
import com.hinnka.mycamera.utils.PLog
import com.hinnka.mycamera.utils.StartupTrace
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import com.google.ai.edge.litert.support.tensorbuffer.TensorBuffer
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/**
 * Runs Depth Anything 3 Small (see [DepthModelManager]) and returns a normalized disparity
 * map (larger is nearer) in the orientation of the input image.
 *
 * The model takes an ImageNet-normalized NCHW FLOAT32 image and outputs positive depth.
 * It runs on the LiteRT GPU accelerator in FP16, in which it is exact; the CPU interpreter
 * is the fallback. Input of the other orientation than the model's is rotated by 90 degrees.
 */
class DepthEstimator(context: Context) {
    private var cpuInterpreter: Interpreter? = null
    private var gpuModel: LiteRtGpuModel? = null
    private var htpModel: QnnAccelerator.HtpModel? = null

    /** Once an HTP model fails to create or produces a degenerate result it is never retried. */
    private var htpDisabled = false
    private lateinit var appContext: Context
    private lateinit var modelFile: File
    private var modelBuffer: MappedByteBuffer? = null
    private lateinit var contract: DepthModelContract
    private var isInitialized = false
    internal val isReady: Boolean
        get() = isInitialized

    init {
        try {
            val modelFile = StartupTrace.measure("DepthEstimator.verifyModel") {
                DepthModelManager.requireVerifiedModelFile(context)
            }
            appContext = context.applicationContext
            this.modelFile = modelFile
            val buffer = StartupTrace.measure("DepthEstimator.mapModelFile") {
                FileInputStream(modelFile).channel.use { channel ->
                    channel.map(FileChannel.MapMode.READ_ONLY, 0L, channel.size())
                }
            }
            modelBuffer = buffer
            Interpreter(buffer, Interpreter.Options().setUseXNNPACK(false)).use {
                contract = inspectDepthModelContract(it)
                check(
                    contract.inputDataType == DataType.FLOAT32 &&
                        contract.outputDataType == DataType.FLOAT32 &&
                        it.outputTensorCount == 1
                ) { "Depth model does not match the Depth Anything 3 contract" }
            }
            // Backend ladder: QNN HTP NPU -> LiteRT GPU -> CPU/XNNPACK, exactly one active.
            htpModel = createHtpModel()
            if (htpModel == null) {
                gpuModel = createGpuModel(appContext, modelFile)
            }
            if (htpModel == null && gpuModel == null) {
                cpuInterpreter = createCpuInterpreter(buffer)
            }
            isInitialized = true
            val backend = when {
                htpModel != null -> "NPU"
                gpuModel != null -> "GPU"
                else -> "CPU"
            }
            PLog.d(
                TAG,
                "Depth model ready: backend=$backend " +
                    "input=${contract.inputWidth}x${contract.inputHeight} output=${contract.outputWidth}x${contract.outputHeight} " +
                    "inputLayout=${if (contract.inputChannelsFirst) "NCHW" else "NHWC"}"
            )
        } catch (e: Exception) {
            close()
            PLog.e(TAG, "Error initializing depth model", e)
        }
    }

    /**
     * The QNN HTP NPU model over the user-installed depth file, or null when the NPU lane
     * is unavailable. The JIT compilation runs wherever this estimator is created (the
     * prewarm path), so the one-time cost never lands on an interaction.
     */
    private fun createHtpModel(): QnnAccelerator.HtpModel? {
        if (htpDisabled || !QnnAccelerator.isAvailable(appContext)) {
            htpDisabled = true
            return null
        }
        val model = QnnAccelerator.createHtpModelFromFile(
            context = appContext,
            tag = TAG,
            file = modelFile,
            profile = QnnAccelerator.Profile.EDIT,
        )
        if (model == null) {
            htpDisabled = true
            return null
        }
        return try {
            warmUp(model)
            model
        } catch (error: Exception) {
            PLog.w(TAG, "QNN HTP unavailable for the depth model, falling back to GPU", error)
            model.close()
            htpDisabled = true
            null
        }
    }

    /**
     * One zero image through the NPU graph. A uniform input has no depth contrast, so the
     * warm-up only verifies buffer sizes and finiteness; the degenerate-range check runs
     * on real inputs.
     */
    private fun warmUp(target: QnnAccelerator.HtpModel) {
        val outputs = target.run(floatInput(IntArray(contract.inputWidth * contract.inputHeight)))
        check(outputs.size == 1 && outputs[0].size == contract.outputWidth * contract.outputHeight) {
            "Depth NPU output size changed: ${outputs.size}x${outputs.firstOrNull()?.size}"
        }
        check(outputs[0].all { it.isFinite() }) { "Depth NPU warm-up produced non-finite values" }
    }

    private fun createGpuModel(context: Context, file: File): LiteRtGpuModel? {
        val precision = CompiledModel.GpuOptions.Precision.FP16
        return try {
            val cache = MlDelegateCacheFactory.create(
                context = context,
                tag = TAG,
                cacheName = "depth_${precision.name.lowercase()}",
                modelAssetName = file.name,
                modelSizeBytes = file.length().toInt(),
                modelFingerprint = DepthModelManager.OFFICIAL_MODEL_SHA256,
            )
            StartupTrace.measure("DepthEstimator.CompiledModel(GPU)") {
                LiteRtGpuModel.fromFile(
                    file = file,
                    cache = cache,
                    precision = precision,
                    inputElementCount = contract.inputWidth * contract.inputHeight * RGB_CHANNELS,
                    outputElementCount = contract.outputWidth * contract.outputHeight,
                )
            }
        } catch (e: Exception) {
            PLog.w(TAG, "LiteRT GPU unavailable for the depth model, falling back to CPU", e)
            null
        }
    }

    private fun createCpuInterpreter(buffer: MappedByteBuffer): Interpreter {
        return StartupTrace.measure("DepthEstimator.Interpreter(CPU)") {
            Interpreter(buffer, Interpreter.Options().setNumThreads(CPU_THREADS).setUseXNNPACK(true))
        }
    }

    /**
     * Estimates depth for the given bitmap.
     * @param inputBitmap Original image bitmap.
     * @return Normalized disparity at the model output resolution (rotated back to the
     * input orientation), or null if failed.
     */
    fun estimateDepth(inputBitmap: Bitmap): RelativeDepthMap? {
        if (!isInitialized) {
            PLog.e(TAG, "DepthEstimator is not initialized")
            return null
        }
        val rotate = contract.inputWidth != contract.inputHeight &&
            (inputBitmap.width > inputBitmap.height) != (contract.inputWidth > contract.inputHeight)
        return try {
            val pixels = readModelInputPixels(inputBitmap, rotate)
            val raw = runHtp(pixels) ?: runGpu(pixels) ?: runCpu(pixels)
            val map = normalize(depthToDisparity(raw), contract.outputWidth, contract.outputHeight)
            if (rotate) rotateBack(map) else map
        } catch (e: Exception) {
            PLog.e(TAG, "Error during depth model inference", e)
            null
        }
    }

    /**
     * Returns null when no HTP model is active. A real-input HTP result without a finite,
     * non-constant range is a delegate failure: the HTP model is dropped for the rest of this
     * estimator's lifetime and the GPU path (or CPU) takes over, mirroring [runGpu].
     */
    private fun runHtp(pixels: IntArray): FloatArray? {
        val htp = htpModel ?: return null
        val outputs = htp.run(floatInput(pixels))
        check(outputs.size == 1) { "Depth NPU model must have one output" }
        val output = outputs[0]
        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        var finite = true
        for (value in output) {
            if (!value.isFinite()) {
                finite = false
                break
            }
            if (value < min) min = value
            if (value > max) max = value
        }
        if (finite && max > min) return output
        PLog.e(TAG, "HTP depth output is degenerate (finite=$finite min=$min max=$max); switching to GPU")
        dropHtpToFallback()
        return null
    }

    /** Drops the HTP backend and guarantees that a GPU or CPU backend exists for the next run. */
    private fun dropHtpToFallback() {
        htpModel?.close()
        htpModel = null
        htpDisabled = true
        gpuModel = createGpuModel(appContext, modelFile)
        if (gpuModel == null && cpuInterpreter == null) {
            cpuInterpreter = createCpuInterpreter(modelBuffer!!)
        }
    }

    /**
     * Returns null when no GPU model is active. A GPU result without a finite, non-constant
     * range is a delegate failure (seen on some Qualcomm drivers): the GPU model is dropped
     * for the rest of this estimator's lifetime and the CPU path is used.
     */
    private fun runGpu(pixels: IntArray): FloatArray? {
        val gpu = gpuModel ?: return null
        val output = gpu.run(floatInput(pixels))
        var min = Float.POSITIVE_INFINITY
        var max = Float.NEGATIVE_INFINITY
        var finite = true
        for (value in output) {
            if (!value.isFinite()) {
                finite = false
                break
            }
            if (value < min) min = value
            if (value > max) max = value
        }
        if (finite && max > min) return output
        PLog.e(TAG, "GPU depth output is degenerate (finite=$finite min=$min max=$max); switching to CPU")
        gpu.close()
        gpuModel = null
        cpuInterpreter = createCpuInterpreter(modelBuffer!!)
        return null
    }

    private fun runCpu(pixels: IntArray): FloatArray {
        val interpreter = cpuInterpreter ?: error("CPU depth interpreter is not available")
        val outputBuffer = TensorBuffer.createFixedSize(
            interpreter.getOutputTensor(contract.outputTensorIndex).shape(),
            DataType.FLOAT32,
        )
        val input = floatInput(pixels)
        val inputBuffer = LargeDirectBuffer.allocate(input.size.toLong() * Float.SIZE_BYTES, "Depth model input")
            ?: throw OutOfMemoryError("Failed to allocate depth model input buffer")
        try {
            inputBuffer.asFloatBuffer().put(input)
            inputBuffer.rewind()
            interpreter.run(inputBuffer, outputBuffer.buffer)
        } finally {
            LargeDirectBuffer.free(inputBuffer)
        }
        return outputBuffer.floatArray
    }

    /**
     * Resizes (and, for [rotate], turns 90 degrees clockwise) the image into the model input
     * size in one Canvas draw, so RGBA_F16 captures never create a full-resolution
     * ARGB_8888 intermediate bitmap.
     */
    private fun readModelInputPixels(inputBitmap: Bitmap, rotate: Boolean): IntArray {
        val width = contract.inputWidth
        val height = contract.inputHeight
        val prepared = if (
            !rotate &&
            inputBitmap.config == Bitmap.Config.ARGB_8888 &&
            inputBitmap.width == width &&
            inputBitmap.height == height
        ) {
            inputBitmap
        } else {
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { output ->
                val canvas = Canvas(output)
                if (rotate) {
                    // (u, v) -> (width - v, u): the image's top edge becomes the right edge.
                    canvas.translate(width.toFloat(), 0f)
                    canvas.rotate(90f)
                    canvas.drawBitmap(inputBitmap, null, Rect(0, 0, height, width), Paint(Paint.FILTER_BITMAP_FLAG))
                } else {
                    canvas.drawBitmap(inputBitmap, null, Rect(0, 0, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
                }
            }
        }
        val pixels = IntArray(width * height)
        prepared.getPixels(pixels, 0, width, 0, 0, width, height)
        if (prepared !== inputBitmap) prepared.recycle()
        return pixels
    }

    /** ImageNet-normalized RGB channel value. */
    private fun channelValue(pixel: Int, channel: Int): Float {
        val value = when (channel) {
            0 -> (pixel shr 16) and 0xFF
            1 -> (pixel shr 8) and 0xFF
            else -> pixel and 0xFF
        } / 255.0f
        return (value - IMAGENET_MEAN[channel]) / IMAGENET_STD[channel]
    }

    private fun floatInput(pixels: IntArray): FloatArray {
        val out = FloatArray(pixels.size * RGB_CHANNELS)
        if (contract.inputChannelsFirst) {
            for (channel in 0 until RGB_CHANNELS) {
                val base = channel * pixels.size
                for (i in pixels.indices) out[base + i] = channelValue(pixels[i], channel)
            }
        } else {
            for (i in pixels.indices) {
                for (channel in 0 until RGB_CHANNELS) out[i * RGB_CHANNELS + channel] = channelValue(pixels[i], channel)
            }
        }
        return out
    }

    /** The model outputs positive depth; disparity is its reciprocal. */
    private fun depthToDisparity(depth: FloatArray): FloatArray {
        return FloatArray(depth.size) { i ->
            val d = depth[i]
            if (d > 0f) 1f / d else Float.NaN
        }
    }

    /** Normalizes to [0, 1] between the 2nd and 98th percentiles of the finite values. */
    private fun normalize(values: FloatArray, width: Int, height: Int): RelativeDepthMap {
        val normalizedValues = FloatArray(width * height)
        val validValues = FloatArray(values.size)
        var validCount = 0
        for (value in values) {
            if (value.isFinite()) validValues[validCount++] = value
        }
        if (validCount == 0) {
            PLog.e(TAG, "Depth output has no finite values")
            return RelativeDepthMap(width, height, normalizedValues)
        }

        validValues.sort(0, validCount)
        val loIndex = (validCount * CLIP_PERCENTILE).toInt().coerceIn(0, validCount - 1)
        val hiIndex = (validCount * (1.0f - CLIP_PERCENTILE)).toInt().coerceIn(0, validCount - 1)
        var min = validValues[loIndex]
        var max = validValues[hiIndex]
        if (min >= max) {
            min = validValues[0]
            max = validValues[validCount - 1]
        }
        val range = (max - min).takeIf { it > 0f } ?: 1f

        val limit = minOf(values.size, normalizedValues.size)
        for (i in 0 until limit) {
            val value = if (values[i].isFinite()) values[i] else min
            normalizedValues[i] = ((value - min) / range).coerceIn(0.0f, 1.0f)
        }
        return RelativeDepthMap(width, height, normalizedValues)
    }

    /** Inverse of the clockwise input rotation: map (px, py) came from image (py, ow - 1 - px). */
    private fun rotateBack(map: RelativeDepthMap): RelativeDepthMap {
        val ow = map.width
        val oh = map.height
        val values = FloatArray(ow * oh)
        // The restored map is oh wide and ow tall.
        for (y in 0 until ow) {
            for (x in 0 until oh) {
                values[y * oh + x] = map.values[x * ow + (ow - 1 - y)]
            }
        }
        return RelativeDepthMap(oh, ow, values)
    }

    fun close() {
        htpModel?.close()
        htpModel = null
        gpuModel?.close()
        gpuModel = null
        cpuInterpreter?.close()
        cpuInterpreter = null
        modelBuffer = null
        isInitialized = false
    }

    companion object {
        private const val TAG = "DepthEstimator"
        private const val CPU_THREADS = 4
        private const val RGB_CHANNELS = 3
        private const val CLIP_PERCENTILE = 0.02f
        private val IMAGENET_MEAN = floatArrayOf(0.485f, 0.456f, 0.406f)
        private val IMAGENET_STD = floatArrayOf(0.229f, 0.224f, 0.225f)
    }
}
