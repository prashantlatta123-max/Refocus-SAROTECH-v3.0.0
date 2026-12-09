package com.sarotech.refocus.engine

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

class AiEnhancerEngine {

    suspend fun enhance(
        input: Bitmap,
        mode: EnhanceMode,
        strength: Float = 0.85f,
        onProgress: suspend (Float) -> Unit
    ): Bitmap = withContext(Dispatchers.Default) {
        report(onProgress, 0.08f)

        val targetScale = if (mode == EnhanceMode.HD_UPSCALE_2X) 2f else 1f
        val maxSide = 3000f
        val safeScale = min(targetScale, maxSide / max(input.width, input.height).coerceAtLeast(1))
        val w = (input.width * safeScale).toInt().coerceAtLeast(input.width)
        val h = (input.height * safeScale).toInt().coerceAtLeast(input.height)

        val base = if (w != input.width || h != input.height) {
            Bitmap.createScaledBitmap(input, w, h, true)
        } else {
            input.copy(Bitmap.Config.ARGB_8888, false)
        }

        val n = w * h
        val px = IntArray(n)
        base.getPixels(px, 0, w, 0, 0, w, h)

        val rArr = FloatArray(n)
        val gArr = FloatArray(n)
        val bArr = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            rArr[i] = ((c shr 16) and 0xFF) / 255f
            gArr[i] = ((c shr 8) and 0xFF) / 255f
            bArr[i] = (c and 0xFF) / 255f
        }

        if (mode != EnhanceMode.CLARITY_BOOST) {
            report(onProgress, 0.22f)
            val sigmaColor = if (mode == EnhanceMode.NATURAL_RESTORE) 0.11f else 0.08f
            val inv2Sigma2 = 1f / (2f * sigmaColor * sigmaColor)
            val dR = FloatArray(n)
            val dG = FloatArray(n)
            val dB = FloatArray(n)

            for (y in 0 until h) {
                val y0 = max(0, y - 2)
                val y1 = min(h - 1, y + 2)
                for (x in 0 until w) {
                    val idx = y * w + x
                    val cr = rArr[idx]
                    val cg = gArr[idx]
                    val cb = bArr[idx]

                    var sr = 0f
                    var sg = 0f
                    var sb = 0f
                    var sw = 0f

                    val x0 = max(0, x - 2)
                    val x1 = min(w - 1, x + 2)
                    for (ny in y0..y1) {
                        val row = ny * w
                        for (nx in x0..x1) {
                            val nIdx = row + nx
                            val dr = rArr[nIdx] - cr
                            val dg = gArr[nIdx] - cg
                            val db = bArr[nIdx] - cb
                            val dist2 = dr * dr + dg * dg + db * db
                            val weight = exp(-dist2 * inv2Sigma2)
                            sr += rArr[nIdx] * weight
                            sg += gArr[nIdx] * weight
                            sb += bArr[nIdx] * weight
                            sw += weight
                        }
                    }
                    dR[idx] = sr / sw
                    dG[idx] = sg / sw
                    dB[idx] = sb / sw
                }
                if (y % 220 == 0) report(onProgress, 0.22f + 0.33f * (y.toFloat() / h))
            }
            val denoiseMix = if (mode == EnhanceMode.NATURAL_RESTORE) 0.78f * strength else 0.55f * strength
            for (i in 0 until n) {
                rArr[i] = rArr[i] * (1f - denoiseMix) + dR[i] * denoiseMix
                gArr[i] = gArr[i] * (1f - denoiseMix) + dG[i] * denoiseMix
                bArr[i] = bArr[i] * (1f - denoiseMix) + dB[i] * denoiseMix
            }
        }

        report(onProgress, 0.60f)
        val hist = IntArray(256)
        val luma = FloatArray(n)
        for (i in 0 until n) {
            val l = (0.2126f * rArr[i] + 0.7152f * gArr[i] + 0.0722f * bArr[i]).coerceIn(0f, 1f)
            luma[i] = l
            hist[(l * 255f).toInt()]++
        }
        val loTarget = (n * 0.012f).toInt()
        val hiTarget = (n * 0.988f).toInt()
        var acc = 0
        var loBin = 0
        var hiBin = 255
        for (b in 0..255) {
            acc += hist[b]
            if (acc >= loTarget) { loBin = b; break }
        }
        acc = 0
        for (b in 0..255) {
            acc += hist[b]
            if (acc >= hiTarget) { hiBin = b; break }
        }
        val loVal = (loBin / 255f).coerceAtMost(0.30f)
        val hiVal = (hiBin / 255f).coerceAtLeast(0.70f)
        val range = (hiVal - loVal).coerceAtLeast(0.25f)
        val toneRecoverAmt = when (mode) {
            EnhanceMode.NATURAL_RESTORE -> 0.65f * strength
            EnhanceMode.HD_UPSCALE_2X -> 0.45f * strength
            EnhanceMode.CLARITY_BOOST -> 0.35f * strength
        }

        for (i in 0 until n) {
            val rS = ((rArr[i] - loVal) / range).coerceIn(0f, 1f)
            val gS = ((gArr[i] - loVal) / range).coerceIn(0f, 1f)
            val bS = ((bArr[i] - loVal) / range).coerceIn(0f, 1f)
            rArr[i] = rArr[i] * (1f - toneRecoverAmt) + rS * toneRecoverAmt
            gArr[i] = gArr[i] * (1f - toneRecoverAmt) + gS * toneRecoverAmt
            bArr[i] = bArr[i] * (1f - toneRecoverAmt) + bS * toneRecoverAmt
            luma[i] = (0.2126f * rArr[i] + 0.7152f * gArr[i] + 0.0722f * bArr[i]).coerceIn(0f, 1f)
        }

        report(onProgress, 0.78f)
        val fineBlur = fastBoxBlur(luma, w, h, 2)
        val medBlur = fastBoxBlur(luma, w, h, 9)

        val fineAmt = when (mode) {
            EnhanceMode.NATURAL_RESTORE -> 0.75f * strength
            EnhanceMode.HD_UPSCALE_2X -> 0.95f * strength
            EnhanceMode.CLARITY_BOOST -> 1.15f * strength
        }
        val medAmt = when (mode) {
            EnhanceMode.NATURAL_RESTORE -> 0.25f * strength
            EnhanceMode.HD_UPSCALE_2X -> 0.22f * strength
            EnhanceMode.CLARITY_BOOST -> 0.42f * strength
        }
        val vibAmt = 0.16f * strength

        val outPx = IntArray(n)
        for (i in 0 until n) {
            val l = luma[i]
            val fineDetail = l - fineBlur[i]
            val medDetail = l - medBlur[i]
            val edgeGate = (abs(fineDetail) / 0.025f).coerceIn(0f, 1f)
            val deltaL = (fineDetail * fineAmt * edgeGate + medDetail * medAmt).coerceIn(-0.22f, 0.22f)

            val shadowLift = if (mode == EnhanceMode.NATURAL_RESTORE) {
                (1f - l) * (1f - l) * 0.08f * strength
            } else 0f

            var nr = (rArr[i] + deltaL + shadowLift).coerceIn(0f, 1f)
            var ng = (gArr[i] + deltaL + shadowLift).coerceIn(0f, 1f)
            var nb = (bArr[i] + deltaL + shadowLift).coerceIn(0f, 1f)

            val maxC = max(nr, max(ng, nb))
            val minC = min(nr, min(ng, nb))
            val sat = maxC - minC
            val boost = vibAmt * (1f - sat)
            val nl = 0.2126f * nr + 0.7152f * ng + 0.0722f * nb
            nr = (nl + (nr - nl) * (1f + boost)).coerceIn(0f, 1f)
            ng = (nl + (ng - nl) * (1f + boost)).coerceIn(0f, 1f)
            nb = (nl + (nb - nl) * (1f + boost)).coerceIn(0f, 1f)

            outPx[i] = (0xFF shl 24) or
                ((nr * 255f).toInt() shl 16) or
                ((ng * 255f).toInt() shl 8) or
                (nb * 255f).toInt()
        }

        val result = Bitmap.createBitmap(outPx, w, h, Bitmap.Config.ARGB_8888)
        base.recycle()
        report(onProgress, 1f)
        result
    }

    private fun fastBoxBlur(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h)
        val dst = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            var cnt = 0
            for (x in 0..min(r, w - 1)) { sum += src[row + x]; cnt++ }
            for (x in 0 until w) {
                tmp[row + x] = sum / cnt
                val add = x + r + 1
                val rem = x - r
                if (add < w) { sum += src[row + add]; cnt++ }
                if (rem >= 0) { sum -= src[row + rem]; cnt-- }
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            var cnt = 0
            for (y in 0..min(r, h - 1)) { sum += tmp[y * w + x]; cnt++ }
            for (y in 0 until h) {
                dst[y * w + x] = sum / cnt
                val add = y + r + 1
                val rem = y - r
                if (add < h) { sum += tmp[add * w + x]; cnt++ }
                if (rem >= 0) { sum -= tmp[rem * w + x]; cnt-- }
            }
        }
        return dst
    }

    private suspend fun report(onProgress: suspend (Float) -> Unit, p: Float) {
        withContext(Dispatchers.Main) { onProgress(p) }
    }
}
