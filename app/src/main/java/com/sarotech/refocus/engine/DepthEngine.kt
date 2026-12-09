package com.sarotech.refocus.engine

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.FloatBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

data class DepthAnalysisResult(
    val depthMapBitmap: Bitmap,   // R,G,B = True 3D Depth (255 = Closest Foreground, 0 = Far Infinity)
    val autoFocusX: Float,        // Detected primary subject X (0..1)
    val autoFocusY: Float,        // Detected primary subject Y (0..1)
    val autoFocusDepth: Float,    // Exact 3D depth of primary subject (0..1)
    val engineLabel: String       // e.g. "Depth Anything V2 3D"
)

/**
 * Refocus v3.0 True 3D Depth Estimation Engine:
 * Stage 1: Depth Anything V2 Small (ONNX) -> Continuous pixel-accurate 3D depth
 *          (Foreground -> Subject -> Midground -> Far Background) in ANY pose!
 * Stage 2: Tight 3-Channel RGB Color-Guided Edge Lock (768px) -> Razor-sharp hair, arms & edges
 * Stage 3: Smart Auto-Focus Lock -> Finds primary subject's exact 3D plane (never expands noise!)
 */
class DepthEngine(private val context: Context) {

    private val env = OrtEnvironment.getEnvironment()
    private var session: OrtSession? = null

    private val subjectSegmenter by lazy {
        val opts = SubjectSegmenterOptions.Builder()
            .enableForegroundConfidenceMask()
            .build()
        SubjectSegmentation.getClient(opts)
    }

    private fun ensureOnnxSession(): OrtSession? {
        if (session != null) return session
        val modelFile = File(context.filesDir, "depth_anything_v2.onnx")
        if (!modelFile.exists() || modelFile.length() < 1_000_000L) {
            runCatching {
                context.assets.open("models/depth_anything_v2.onnx").use { inp ->
                    modelFile.outputStream().use { out ->
                        inp.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
            }
        }
        if (!modelFile.exists() || modelFile.length() < 1_000_000L) return null

        return runCatching {
            val opts = OrtSession.SessionOptions().apply {
                // Pure optimized CPU/XNNPACK avoids NNAPI ViT quantization artifacts on mid-range SoCs
                setIntraOpNumThreads(4)
                setInterOpNumThreads(1)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }
            env.createSession(modelFile.absolutePath, opts).also { session = it }
        }.getOrNull()
    }

    suspend fun analyze3DDepth(
        source: Bitmap,
        onStage: suspend (String, Float) -> Unit
    ): DepthAnalysisResult = withContext(Dispatchers.Default) {
        val maxWork = 768
        val scale = min(1f, maxWork.toFloat() / max(source.width, source.height).coerceAtLeast(1))
        val w = (source.width * scale).toInt().coerceAtLeast(64)
        val h = (source.height * scale).toInt().coerceAtLeast(64)
        val workBmp = if (w != source.width || h != source.height) {
            Bitmap.createScaledBitmap(source, w, h, true)
        } else {
            source.copy(Bitmap.Config.ARGB_8888, false)
        }

        // ---------------- STAGE 1: TRUE 3D DEPTH ANYTHING V2 ----------------
        report(onStage, "1/3 Running 3D Depth AI...", 0.15f)
        val raw3D = runDepthAnythingV2(workBmp, w, h)

        val (baseDepth, engineName) = if (raw3D != null) {
            raw3D to "Depth Anything V2 3D"
        } else {
            // Emergency fallback only if asset was stripped
            report(onStage, "1/3 Running Subject Depth...", 0.25f)
            val fallback = buildFallbackDepth(workBmp, w, h)
            fallback to "Subject 3D Fallback"
        }

        // ---------------- STAGE 2: HIGH-RES RGB COLOR-GUIDED EDGE LOCK ----------------
        report(onStage, "2/3 Locking Hair & 3D Edges...", 0.62f)
        val guidePx = IntArray(w * h)
        workBmp.getPixels(guidePx, 0, w, 0, 0, w, h)
        // Tight radius=4 preserves crisp hair, shoulders, railings without bleeding walls onto head!
        val crispDepth = applyColorGuidedFilter(guidePx, baseDepth, w, h, radius = 4, eps = 0.0014f)

        // ---------------- STAGE 3: SMART SUBJECT AUTO-FOCUS LOCK ----------------
        report(onStage, "3/3 Auto-Focusing Subject...", 0.85f)
        val subjMask = runConservativeSubjectMask(workBmp, w, h)

        var focusX = 0.5f
        var focusY = 0.48f
        var focusDepth = crispDepth[(h * 0.48f).toInt().coerceIn(0, h - 1) * w + (w * 0.5f).toInt()]

        if (subjMask != null) {
            val depthSamples = ArrayList<Float>(4096)
            var sumX = 0.0
            var sumY = 0.0
            var count = 0

            // Sample strictly high-confidence interior subject pixels (> 0.78) to avoid ANY halo/wall spill
            for (y in 0 until h step 2) {
                val row = y * w
                for (x in 0 until w step 2) {
                    if (subjMask[row + x] > 0.78f) {
                        depthSamples.add(crispDepth[row + x])
                        sumX += x
                        sumY += y
                        count++
                    }
                }
            }

            if (count > (w * h) / 400 && depthSamples.isNotEmpty()) {
                depthSamples.sort()
                val medianDepth = depthSamples[depthSamples.size / 2]
                focusX = (sumX / count / w).toFloat().coerceIn(0.05f, 0.95f)
                focusY = (sumY / count / h).toFloat().coerceIn(0.05f, 0.95f)
                focusDepth = medianDepth.coerceIn(0.05f, 0.95f)

                // Gently harmonize slight depth wobble strictly INSIDE high-confidence subject core
                // ONLY if the pixel's 3D depth is already near the subject's depth (never grabs background!)
                for (i in 0 until w * h) {
                    val conf = subjMask[i]
                    if (conf > 0.82f) {
                        val d = crispDepth[i]
                        if (kotlin.math.abs(d - medianDepth) < 0.16f) {
                            val pull = ((conf - 0.82f) / 0.18f) * 0.45f
                            crispDepth[i] = d * (1f - pull) + medianDepth * pull
                        }
                    }
                }
            }
        }

        val packedPx = IntArray(w * h)
        for (i in 0 until w * h) {
            val v = (crispDepth[i].coerceIn(0f, 1f) * 255f).toInt()
            packedPx[i] = Color.rgb(v, v, v)
        }
        val depthBmp = Bitmap.createBitmap(packedPx, w, h, Bitmap.Config.ARGB_8888)

        if (workBmp !== source) workBmp.recycle()
        report(onStage, "Done", 1f)

        DepthAnalysisResult(
            depthMapBitmap = depthBmp,
            autoFocusX = focusX,
            autoFocusY = focusY,
            autoFocusDepth = focusDepth,
            engineLabel = engineName
        )
    }

    private fun runDepthAnythingV2(source: Bitmap, outW: Int, outH: Int): FloatArray? {
        val ort = ensureOnnxSession() ?: return null

        val inputName = ort.inputNames.first()
        val info = ort.inputInfo[inputName]?.info as? TensorInfo
        val shape = info?.shape
        val modelH = if (shape != null && shape.size >= 4 && shape[2] > 0) shape[2].toInt() else 518
        val modelW = if (shape != null && shape.size >= 4 && shape[3] > 0) shape[3].toInt() else 518

        val resized = Bitmap.createScaledBitmap(source, modelW, modelH, true)
        val px = IntArray(modelW * modelH)
        resized.getPixels(px, 0, modelW, 0, 0, modelW, modelH)
        resized.recycle()

        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val planeSize = modelW * modelH
        val inputData = FloatArray(3 * planeSize)

        for (i in 0 until planeSize) {
            val c = px[i]
            val r = ((c shr 16) and 0xFF) / 255f
            val g = ((c shr 8) and 0xFF) / 255f
            val b = (c and 0xFF) / 255f
            inputData[i] = (r - mean[0]) / std[0]
            inputData[planeSize + i] = (g - mean[1]) / std[1]
            inputData[2 * planeSize + i] = (b - mean[2]) / std[2]
        }

        return runCatching {
            val tensorShape = longArrayOf(1L, 3L, modelH.toLong(), modelW.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(inputData), tensorShape).use { tensor ->
                ort.run(mapOf(inputName to tensor)).use { res ->
                    val outTensor = res[0] as OnnxTensor
                    val outShape = outTensor.info.shape
                    val oh = outShape[outShape.size - 2].toInt()
                    val ow = outShape[outShape.size - 1].toInt()
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    val raw = FloatArray(ow * oh)
                    fb.get(raw)

                    // Robust 1% - 99% normalization so extreme sky outliers don't crush mid-scene 3D range
                    val sorted = raw.copyOf()
                    sorted.sort()
                    val pLo = sorted[(sorted.size * 0.01f).toInt().coerceIn(0, sorted.lastIndex)]
                    val pHi = sorted[(sorted.size * 0.99f).toInt().coerceIn(0, sorted.lastIndex)]
                    val span = (pHi - pLo).coerceAtLeast(1e-5f)

                    val norm = FloatArray(ow * oh) { i ->
                        ((raw[i] - pLo) / span).coerceIn(0f, 1f)
                    }
                    if (ow == outW && oh == outH) norm else bilinearResize(norm, ow, oh, outW, outH)
                }
            }
        }.getOrNull()
    }

    private suspend fun runConservativeSubjectMask(bmp: Bitmap, w: Int, h: Int): FloatArray? {
        return withTimeoutOrNull(8_000L) {
            runCatching {
                val input = InputImage.fromBitmap(bmp, 0)
                val result = subjectSegmenter.process(input).awaitTask()
                val fb = result.foregroundConfidenceMask ?: return@runCatching null
                fb.rewind()
                if (fb.remaining() < w * h) return@runCatching null
                val out = FloatArray(w * h)
                fb.get(out)
                out
            }.getOrNull()
        }
    }

    private suspend fun buildFallbackDepth(bmp: Bitmap, w: Int, h: Int): FloatArray {
        val subj = runConservativeSubjectMask(bmp, w, h)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val ny = y.toFloat() / h
            // Ground perspective: bottom closer (0.75), top sky far (0.05)
            val basePlane = (0.05f + 0.72f * ny * ny).coerceIn(0.05f, 0.85f)
            val row = y * w
            for (x in 0 until w) {
                val s = subj?.get(row + x) ?: 0f
                out[row + x] = if (s > 0.5f) max(basePlane, 0.78f * s) else basePlane
            }
        }
        return out
    }

    private fun applyColorGuidedFilter(
        guidePx: IntArray,
        p: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        eps: Float
    ): FloatArray {
        val n = w * h
        val rCh = FloatArray(n)
        val gCh = FloatArray(n)
        val bCh = FloatArray(n)
        for (k in 0 until n) {
            val c = guidePx[k]
            rCh[k] = ((c shr 16) and 0xFF) / 255f
            gCh[k] = ((c shr 8) and 0xFF) / 255f
            bCh[k] = (c and 0xFF) / 255f
        }
        val outR = singleChannelGuided(rCh, p, w, h, radius, eps)
        val outG = singleChannelGuided(gCh, p, w, h, radius, eps)
        val outB = singleChannelGuided(bCh, p, w, h, radius, eps)
        return FloatArray(n) { k -> (0.30f * outR[k] + 0.52f * outG[k] + 0.18f * outB[k]).coerceIn(0f, 1f) }
    }

    private fun singleChannelGuided(
        guide: FloatArray,
        p: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        eps: Float
    ): FloatArray {
        val n = w * h
        val meanI = boxFilter(guide, w, h, radius)
        val meanP = boxFilter(p, w, h, radius)
        val ii = FloatArray(n) { guide[it] * guide[it] }
        val ip = FloatArray(n) { guide[it] * p[it] }
        val meanII = boxFilter(ii, w, h, radius)
        val meanIP = boxFilter(ip, w, h, radius)

        val a = FloatArray(n)
        val b = FloatArray(n)
        for (k in 0 until n) {
            val varI = (meanII[k] - meanI[k] * meanI[k]).coerceAtLeast(0f)
            val covIP = meanIP[k] - meanI[k] * meanP[k]
            a[k] = covIP / (varI + eps)
            b[k] = meanP[k] - a[k] * meanI[k]
        }
        val meanA = boxFilter(a, w, h, radius)
        val meanB = boxFilter(b, w, h, radius)
        return FloatArray(n) { k -> (meanA[k] * guide[k] + meanB[k]).coerceIn(0f, 1f) }
    }

    private fun bilinearResize(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray {
        val dst = FloatArray(dw * dh)
        val xRatio = (sw - 1).coerceAtLeast(1).toFloat() / (dw - 1).coerceAtLeast(1)
        val yRatio = (sh - 1).coerceAtLeast(1).toFloat() / (dh - 1).coerceAtLeast(1)
        for (y in 0 until dh) {
            val sy = y * yRatio
            val y0 = sy.toInt().coerceIn(0, sh - 1)
            val y1 = min(y0 + 1, sh - 1)
            val fy = sy - y0
            for (x in 0 until dw) {
                val sx = x * xRatio
                val x0 = sx.toInt().coerceIn(0, sw - 1)
                val x1 = min(x0 + 1, sw - 1)
                val fx = sx - x0
                val v00 = src[y0 * sw + x0]
                val v10 = src[y0 * sw + x1]
                val v01 = src[y1 * sw + x0]
                val v11 = src[y1 * sw + x1]
                val top = v00 + (v10 - v00) * fx
                val bot = v01 + (v11 - v01) * fx
                dst[y * dw + x] = top + (bot - top) * fy
            }
        }
        return dst
    }

    private fun boxFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            var count = 0
            for (x in 0..min(r, w - 1)) { sum += src[row + x]; count++ }
            for (x in 0 until w) {
                tmp[row + x] = sum / count
                val addIdx = x + r + 1
                val remIdx = x - r
                if (addIdx < w) { sum += src[row + addIdx]; count++ }
                if (remIdx >= 0) { sum -= src[row + remIdx]; count-- }
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            var count = 0
            for (y in 0..min(r, h - 1)) { sum += tmp[y * w + x]; count++ }
            for (y in 0 until h) {
                dst[y * w + x] = sum / count
                val addY = y + r + 1
                val remY = y - r
                if (addY < h) { sum += tmp[addY * w + x]; count++ }
                if (remY >= 0) { sum -= tmp[remY * w + x]; count-- }
            }
        }
        return dst
    }

    private suspend fun report(onStage: suspend (String, Float) -> Unit, msg: String, p: Float) {
        withContext(Dispatchers.Main) { onStage(msg, p) }
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { res -> if (cont.isActive) cont.resume(res) }
        addOnFailureListener { ex -> if (cont.isActive) cont.resumeWithException(ex) }
        addOnCanceledListener { cont.cancel() }
    }

    fun close() {
        runCatching { session?.close() }
        runCatching { subjectSegmenter.close() }
        session = null
    }
}
