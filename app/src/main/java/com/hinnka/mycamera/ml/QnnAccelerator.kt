package com.hinnka.mycamera.ml

import android.content.Context
import android.os.Build
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.BuiltinNpuAcceleratorProvider
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import com.hinnka.mycamera.utils.PLog
import java.io.File

/**
 * Qualcomm AI Engine Direct (QNN) NPU lane for LiteRT.
 *
 * LiteRT has no delegate channel anymore, so NPU models go through the same CompiledModel
 * API the GPU lane uses, with [Accelerator.NPU] and the Qualcomm compiler plugin and
 * dispatch libraries from litert-npu-runtime-qualcomm, backed by the QAIRT runtime
 * libraries (HTP v79 Skel/Stub for SM8750).
 *
 * Compilation is JIT: the .tflite graph is lowered to the HTP in FP16 when the model is
 * created, in seconds for the bundled models. The Kotlin API has no on-disk compilation
 * cache, so per-use model lanes must not use the NPU - only process-resident models do.
 * A failing NPU lane always falls back to the caller's existing GPU/CPU lane.
 *
 * Models come from the app's own sources exactly like before: bundled assets through
 * [createHtpModelFromAsset], user-installed model files through [createHtpModelFromFile].
 * The NPU lane never downloads or replaces model files itself.
 */
internal object QnnAccelerator {
    private const val TAG = "QnnAccelerator"

    /** Per-call-site HTP performance modes. */
    enum class Profile {
        /**
         * Continuous realtime lanes (face detection during preview). Default clocks: the NPU
         * is not voted up while no inference runs, which keeps the preview power profile.
         */
        PREVIEW,

        /** One-shot lanes (editing, capture-path models). Burst clocks while the graph runs. */
        EDIT,
    }

    @Volatile
    private var environment: Environment? = null
    private val environmentLock = Any()

    fun isAvailable(context: Context): Boolean = environment(context) != null

    private fun environment(context: Context): Environment? {
        environment?.let { return it }
        return synchronized(environmentLock) {
            environment ?: createEnvironment(context.applicationContext).also { environment = it }
        }
    }

    /**
     * The process-wide NPU environment, or null on unsupported devices. LiteRT's builtin
     * accelerator provider discovers the compiler plugin, dispatch library and QAIRT
     * libraries packaged inside the APK's native library directory.
     */
    private fun createEnvironment(appContext: Context): Environment? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val manufacturer = Build.SOC_MANUFACTURER
        if (!manufacturer.contains("qti", ignoreCase = true) &&
            !manufacturer.contains("qualcomm", ignoreCase = true)
        ) {
            return null
        }
        return try {
            Environment.create(BuiltinNpuAcceleratorProvider(appContext)).also { env ->
                PLog.i(TAG, "LiteRT NPU environment ready on ${Build.SOC_MODEL}: $env")
            }
        } catch (error: Throwable) {
            PLog.w(TAG, "LiteRT NPU environment unavailable", error)
            null
        }
    }

    /**
     * A CompiledModel bound to its NPU tensor buffers. Instances are not thread-safe;
     * create, run and close on one thread, exactly like the LiteRT GPU model.
     */
    internal class HtpModel internal constructor(
        private val model: CompiledModel,
        private val inputBuffers: List<TensorBuffer>,
        private val outputBuffers: List<TensorBuffer>,
    ) : AutoCloseable {
        /**
         * Runs one inference with [inputs] (one FloatArray per model input) and returns the
         * flat float array of every output in model order. Callers map the outputs through
         * the contract verified on the plain CPU interpreter, since the compiled model
         * exposes buffer sizes but not shapes or element types.
         */
        fun run(vararg inputs: FloatArray): Array<FloatArray> {
            check(inputs.size == inputBuffers.size) {
                "NPU model expects ${inputBuffers.size} input(s), got ${inputs.size}"
            }
            for (index in inputs.indices) {
                inputBuffers[index].writeFloat(inputs[index])
            }
            model.run(inputBuffers, outputBuffers)
            return Array(outputBuffers.size) { index -> outputBuffers[index].readFloat() }
        }

        override fun close() {
            inputBuffers.forEach(TensorBuffer::close)
            outputBuffers.forEach(TensorBuffer::close)
            model.close()
        }
    }

    /** Creates the NPU model for a bundled asset, or null when the NPU lane is unavailable. */
    fun createHtpModelFromAsset(
        context: Context,
        tag: String,
        assetName: String,
        profile: Profile,
    ): HtpModel? {
        val env = environment(context) ?: return null
        return try {
            val model = CompiledModel.create(context.assets, assetName, npuOptions(profile), env)
            HtpModel(model, model.createInputBuffers(), model.createOutputBuffers())
        } catch (error: Throwable) {
            PLog.w(tag, "NPU model unavailable: asset=$assetName", error)
            null
        }
    }

    /**
     * Creates the NPU model for a user-installed model file (HuggingFace-downloaded models
     * live in noBackupFilesDir), or null when the NPU lane is unavailable.
     */
    fun createHtpModelFromFile(
        context: Context,
        tag: String,
        file: File,
        profile: Profile,
    ): HtpModel? {
        val env = environment(context) ?: return null
        return try {
            val model = CompiledModel.create(file.absolutePath, npuOptions(profile), env)
            HtpModel(model, model.createInputBuffers(), model.createOutputBuffers())
        } catch (error: Throwable) {
            PLog.w(tag, "NPU model unavailable: file=${file.name}", error)
            null
        }
    }

    private fun npuOptions(profile: Profile): CompiledModel.Options {
        return CompiledModel.Options(Accelerator.NPU).apply {
            qualcommOptions = CompiledModel.QualcommOptions(
                htpPerformanceMode = if (profile == Profile.PREVIEW) {
                    CompiledModel.QualcommOptions.HtpPerformanceMode.DEFAULT
                } else {
                    CompiledModel.QualcommOptions.HtpPerformanceMode.BURST
                },
            )
        }
    }
}
