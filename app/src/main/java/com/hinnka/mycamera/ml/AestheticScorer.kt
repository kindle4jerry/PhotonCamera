package com.hinnka.mycamera.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import com.hinnka.mycamera.utils.PLog
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Aesthetic score of one image with CLIP ViT-B/32 + LAION aesthetic head ([AestheticModelManager]).
 *
 * The model takes the CLIP view of the image: the centered square, resized to 224 x 224, sRGB in
 * [0, 1] (CLIP normalization is inside the model). The score is on the LAION scale, roughly 1..10.
 *
 * Backend ladder: the QNN HTP NPU first, the CPU/XNNPACK interpreter as the fallback. The
 * model file is user-installed and large, so its JIT compilation (a one-time, process-lifetime
 * event) happens wherever [open] is called - the gallery's background scoring worker, never
 * an interaction. A failing NPU warm-up falls back to the CPU at open time; a failing live
 * NPU inference switches once, permanently. Instances are not thread-safe; use one from a
 * single sequential context.
 */
class AestheticScorer private constructor(
    private var interpreter: Interpreter?,
    private var htpModel: QnnAccelerator.HtpModel?,
    private val modelBuffer: ByteBuffer,
) : AutoCloseable {
    private val input = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    private val output = ByteBuffer.allocateDirect(Float.SIZE_BYTES).order(ByteOrder.nativeOrder())
    private val inputFloats = FloatArray(SIZE * SIZE * 3)
    private val pixels = IntArray(SIZE * SIZE)

    private var closed = false

    fun score(bitmap: Bitmap): Float = try {
        runScore(bitmap)
    } catch (error: Exception) {
        if (htpModel == null || closed) throw error
        PLog.w(TAG, "Aesthetic NPU inference failed; switching to CPU/XNNPACK", error)
        switchToCpu()
        runScore(bitmap)
    }

    private fun runScore(bitmap: Bitmap): Float {
        val view = clipView(bitmap)
        try {
            view.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        } finally {
            view.recycle()
        }
        var index = 0
        for (pixel in pixels) {
            inputFloats[index++] = ((pixel shr 16) and 0xFF) / 255f
            inputFloats[index++] = ((pixel shr 8) and 0xFF) / 255f
            inputFloats[index++] = (pixel and 0xFF) / 255f
        }
        val score = if (htpModel != null) {
            val outputs = htpModel!!.run(inputFloats)
            check(outputs.size == 1 && outputs[0].size == 1) { "Aesthetic NPU output size changed" }
            outputs[0][0]
        } else {
            input.rewind()
            input.asFloatBuffer().put(inputFloats)
            output.rewind()
            requireNotNull(interpreter).run(input, output)
            output.rewind()
            output.float
        }
        check(score.isFinite()) { "Aesthetic model produced a non-finite score" }
        return score
    }

    /** Drops the NPU model and builds the CPU/XNNPACK interpreter; runs once per lifetime. */
    private fun switchToCpu() {
        htpModel?.close()
        htpModel = null
        if (interpreter == null) {
            interpreter = createCpuInterpreter(modelBuffer)
        }
    }

    override fun close() {
        closed = true
        htpModel?.close()
        interpreter?.close()
    }

    companion object {
        private const val TAG = "AestheticScorer"
        private const val SIZE = 224
        private const val CPU_THREADS = 4

        /** Opens the installed model. Throws when it is not installed or does not match the contract. */
        fun open(context: Context): AestheticScorer {
            val appContext = context.applicationContext
            val file = AestheticModelManager.installedModelFileOrNull(appContext)
                ?: throw IllegalStateException("Aesthetic model is not installed")
            val model = FileInputStream(file).channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }
            QnnAccelerator.createHtpModelFromFile(
                context = appContext,
                tag = TAG,
                file = file,
                profile = QnnAccelerator.Profile.EDIT,
            )?.let { htp ->
                try {
                    warmUp(htp)
                    PLog.d(TAG, "Aesthetic scorer backend: NPU/HTP")
                    return AestheticScorer(interpreter = null, htpModel = htp, modelBuffer = model)
                } catch (error: Exception) {
                    PLog.w(TAG, "Aesthetic NPU path failed; using CPU/XNNPACK", error)
                    htp.close()
                }
            }
            val interpreter = createCpuInterpreter(model)
            try {
                checkContract(interpreter)
            } catch (e: Exception) {
                interpreter.close()
                throw e
            }
            PLog.d(TAG, "Aesthetic scorer backend: CPU/XNNPACK")
            return AestheticScorer(interpreter = interpreter, htpModel = null, modelBuffer = model)
        }

        /** One zero-image inference through the NPU graph; verifies buffer sizes and finiteness. */
        private fun warmUp(htp: QnnAccelerator.HtpModel) {
            val outputs = htp.run(FloatArray(SIZE * SIZE * 3))
            check(outputs.size == 1 && outputs[0].size == 1) {
                "Aesthetic NPU output size changed: ${outputs.size}x${outputs.firstOrNull()?.size}"
            }
            check(outputs[0][0].isFinite()) { "Aesthetic NPU warm-up produced a non-finite score" }
        }

        private fun createCpuInterpreter(model: ByteBuffer): Interpreter =
            Interpreter(model, Interpreter.Options().setNumThreads(CPU_THREADS).setUseXNNPACK(true))

        /** Model contract check, shared with [AestheticModelManager] at install time. */
        internal fun checkContract(interpreter: Interpreter) {
            check(interpreter.inputTensorCount == 1 && interpreter.outputTensorCount == 1) {
                "Aesthetic model must have one input and one output"
            }
            val input = interpreter.getInputTensor(0)
            val output = interpreter.getOutputTensor(0)
            check(
                input.shape().contentEquals(intArrayOf(1, SIZE, SIZE, 3)) &&
                    output.shape().contentEquals(intArrayOf(1, 1))
            ) {
                "Unexpected aesthetic tensor shapes: input=${input.shape().contentToString()} " +
                    "output=${output.shape().contentToString()}"
            }
            check(input.dataType() == DataType.FLOAT32 && output.dataType() == DataType.FLOAT32) {
                "Unexpected aesthetic tensor types: input=${input.dataType()} output=${output.dataType()}"
            }
        }

        /** The centered square of [bitmap], bilinear-resized to 224 x 224 sRGB ARGB_8888. */
        private fun clipView(bitmap: Bitmap): Bitmap {
            val source = if (bitmap.config == Bitmap.Config.HARDWARE) {
                bitmap.copy(Bitmap.Config.ARGB_8888, false)
            } else {
                bitmap
            }
            try {
                val side = minOf(source.width, source.height)
                require(side > 0) { "Empty bitmap" }
                val left = (source.width - side) / 2
                val top = (source.height - side) / 2
                val view = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
                Canvas(view).drawBitmap(
                    source,
                    Rect(left, top, left + side, top + side),
                    Rect(0, 0, SIZE, SIZE),
                    Paint(Paint.FILTER_BITMAP_FLAG)
                )
                return view
            } finally {
                if (source !== bitmap) source.recycle()
            }
        }
    }
}
