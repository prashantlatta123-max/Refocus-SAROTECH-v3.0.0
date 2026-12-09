package com.sarotech.refocus.engine

import android.graphics.Bitmap
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Refocus v3.0 2-Pass Optical DSLR 3D Bokeh Renderer:
 * Pass 1 (Bokeh Gather): 96-sample Linear-Light Depth-Aware Optical CoC Bokeh
 *         - True 3-Layer Optics: Foreground blur bleeds smoothly over focus plane;
 *           Background blur strictly rejects closer in-focus subject pixels (ZERO halo!)
 *         - 7 Bokeh Styles + 5 Aperture Blade Shapes
 * Pass 2 (Creamy Smooth & Grade):
 *         - Eliminates ALL dotted/ringing sampling grain on blurred regions while keeping
 *           the in-focus focal plane 100% pixel-sharp
 *         - Independent Subject / Out-of-focus Zone Grading, Clarity, Halation, Vignette, 35mm Grain
 *         - Interactive 3D Heatmap & Live Depth Brush Overlay + Split Line
 */
class BokehRenderer {

    private val glExecutor = Executors.newSingleThreadExecutor()
    private val glDispatcher = glExecutor.asCoroutineDispatcher()

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var pass1Program = 0
    private var pass2Program = 0
    private var maxTexSize = 4096
    private var initialized = false

    private val vertexData: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
                )
            )
            position(0)
        }

    suspend fun render(
        source: Bitmap,
        depthMap: Bitmap,
        params: RefocusParams,
        splitPos: Float = -1f
    ): Bitmap = withContext(glDispatcher) {
        if (!initialized) initGl()
        if (pass1Program == 0 || pass2Program == 0) {
            return@withContext source.copy(Bitmap.Config.ARGB_8888, false)
        }

        val safeScale = min(1f, maxTexSize.toFloat() / maxOf(source.width, source.height).coerceAtLeast(1))
        val workingSrc = if (safeScale < 1f) {
            Bitmap.createScaledBitmap(
                source,
                (source.width * safeScale).toInt().coerceAtLeast(1),
                (source.height * safeScale).toInt().coerceAtLeast(1),
                true
            )
        } else source

        val w = workingSrc.width
        val h = workingSrc.height

        val imgTex = uploadTexture(workingSrc)
        val depthTex = uploadTexture(depthMap)

        val fbos = IntArray(2)
        val fboTex = IntArray(2)
        GLES30.glGenFramebuffers(2, fbos, 0)
        GLES30.glGenTextures(2, fboTex, 0)

        for (i in 0..1) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[i])
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, w, h, 0,
                GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null
            )
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[i])
            GLES30.glFramebufferTexture2D(
                GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0,
                GLES30.GL_TEXTURE_2D, fboTex[i], 0
            )
        }

        // ---------------- PASS 1: 3D OPTICAL BOKEH GATHER ----------------
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[0])
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(pass1Program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, imgTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass1Program, "uImage"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass1Program, "uDepth"), 1)

        GLES30.glUniform2f(GLES30.glGetUniformLocation(pass1Program, "uTexelSize"), 1f / w, 1f / h)
        GLES30.glUniform2f(GLES30.glGetUniformLocation(pass1Program, "uFocusPos"), params.focusX, params.focusY)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uFocusDepth"), params.focusDepth)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uDofRange"), params.dofRange)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass1Program, "uFgBlurEnabled"), if (params.foregroundBlur) 1 else 0)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uFgBlurAmount"), params.fgBlurAmount)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uAperture"), params.currentFStop)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uBlurStrength"), params.blurStrength)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass1Program, "uBokehStyle"), params.bokehStyle.id)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uEffectAmount"), params.effectAmount)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass1Program, "uBladeMode"), params.bladeShape.id)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uBloom"), params.highlightBloom)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uLightThreshold"), params.lightThreshold)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass1Program, "uCatsEye"), params.catsEye)

        drawQuad()

        // ---------------- PASS 2: ANTI-GRAIN CREAMY SMOOTH + ZONE GRADE + FILM ----------------
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbos[1])
        GLES30.glViewport(0, 0, w, h)
        GLES30.glUseProgram(pass2Program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, fboTex[0])
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass2Program, "uBokehTex"), 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, imgTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass2Program, "uOrigImage"), 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, depthTex)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass2Program, "uDepth"), 2)

        GLES30.glUniform2f(GLES30.glGetUniformLocation(pass2Program, "uTexelSize"), 1f / w, 1f / h)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass2Program, "uFocusDepth"), params.focusDepth)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass2Program, "uDofRange"), params.dofRange)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass2Program, "uBokehStyle"), params.bokehStyle.id)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass2Program, "uEffectAmount"), params.effectAmount)
        GLES30.glUniform1f(GLES30.glGetUniformLocation(pass2Program, "uSplitPos"), splitPos)
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(pass2Program, "uFgGrade"),
            params.fgGrade.exposure, params.fgGrade.contrast, params.fgGrade.warmth, params.fgGrade.saturation
        )
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(pass2Program, "uBgGrade"),
            params.bgGrade.exposure, params.bgGrade.contrast, params.bgGrade.warmth, params.bgGrade.saturation
        )
        GLES30.glUniform4f(
            GLES30.glGetUniformLocation(pass2Program, "uFilm"),
            params.filmGrain, params.vignette, params.halation, params.clarity
        )
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass2Program, "uShowDepth"), if (params.showDepthMap) 1 else 0)
        GLES30.glUniform1i(GLES30.glGetUniformLocation(pass2Program, "uShowBrushOverlay"), if (params.showBrushOverlay) 1 else 0)

        drawQuad()

        val pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixels)
        pixels.rewind()

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        result.copyPixelsFromBuffer(pixels)

        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glDeleteTextures(4, intArrayOf(imgTex, depthTex, fboTex[0], fboTex[1]), 0)
        GLES30.glDeleteFramebuffers(2, fbos, 0)
        if (workingSrc !== source) workingSrc.recycle()
        result
    }

    private fun drawQuad() {
        vertexData.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, vertexData)
        vertexData.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, vertexData)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun uploadTexture(bitmap: Bitmap): Int {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bitmap, 0)
        return tex[0]
    }

    private fun initGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        EGL14.eglInitialize(eglDisplay, version, 0, version, 1)

        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val es3Attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        EGL14.eglChooseConfig(eglDisplay, es3Attribs, 0, configs, 0, 1, numConfigs, 0)
        if (numConfigs[0] == 0 || configs[0] == null) {
            val es2Fallback = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE
            )
            EGL14.eglChooseConfig(eglDisplay, es2Fallback, 0, configs, 0, 1, numConfigs, 0)
        }
        val chosen = configs[0] ?: return

        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, chosen, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)

        val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, chosen, surfAttribs, 0)
        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)

        val maxArr = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, maxArr, 0)
        if (maxArr[0] > 0) maxTexSize = min(maxArr[0], 4096)

        pass1Program = buildProgram(VERTEX_SHADER, PASS1_BOKEH_SHADER)
        pass2Program = buildProgram(VERTEX_SHADER, PASS2_SMOOTH_GRADE_SHADER)
        initialized = true
    }

    private fun buildProgram(vs: String, fs: String): Int {
        val vShader = compileShader(GLES30.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES30.GL_FRAGMENT_SHADER, fs)
        val prog = GLES30.glCreateProgram()
        GLES30.glAttachShader(prog, vShader)
        GLES30.glAttachShader(prog, fShader)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vShader)
        GLES30.glDeleteShader(fShader)
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        return shader
    }

    fun release() {
        glExecutor.execute {
            if (initialized) {
                GLES30.glDeleteProgram(pass1Program)
                GLES30.glDeleteProgram(pass2Program)
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(eglDisplay, eglSurface)
                EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
                initialized = false
            }
        }
        glExecutor.shutdown()
    }

    companion object {
        private const val VERTEX_SHADER = """#version 300 es
            layout(location = 0) in vec2 aPos;
            layout(location = 1) in vec2 aUv;
            out vec2 vUv;
            void main() {
                vUv = aUv;
                gl_Position = vec4(aPos, 0.0, 1.0);
            }
        """

        private const val PASS1_BOKEH_SHADER = """#version 300 es
            precision highp float;

            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uImage;
            uniform sampler2D uDepth;
            uniform vec2 uTexelSize;
            uniform vec2 uFocusPos;
            uniform float uFocusDepth;
            uniform float uDofRange;
            uniform int uFgBlurEnabled;
            uniform float uFgBlurAmount;
            uniform float uAperture;
            uniform float uBlurStrength;
            uniform int uBokehStyle;
            uniform float uEffectAmount;
            uniform int uBladeMode;
            uniform float uBloom;
            uniform float uLightThreshold;
            uniform float uCatsEye;

            vec3 toLinear(vec3 c) { return pow(max(c, vec3(1e-5)), vec3(2.2)); }
            vec3 toSrgb(vec3 c)   { return pow(max(c, vec3(1e-5)), vec3(1.0 / 2.2)); }
            float luma(vec3 c)    { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

            // Signed CoC: > 0 = Near Foreground, 0 = Sharp Focal Plane, < 0 = Far Background
            float signedCoC(float d) {
                float diff = d - uFocusDepth;
                float halfDof = uDofRange * 0.5;
                if (abs(diff) <= halfDof) return 0.0;
                if (diff > 0.0) {
                    if (uFgBlurEnabled == 0) return 0.0;
                    float fg = (diff - halfDof) / max(0.08, 1.0 - uFocusDepth - halfDof);
                    return clamp(fg * uFgBlurAmount, 0.0, 1.0);
                } else {
                    float bg = (-diff - halfDof) / max(0.08, uFocusDepth - halfDof);
                    return -clamp(bg, 0.0, 1.0);
                }
            }

            float bladeWeight(vec2 p) {
                if (uBladeMode == 0) return 1.0;
                if (uBladeMode == 1 || uBladeMode == 2) {
                    float n = (uBladeMode == 1) ? 6.0 : 8.0;
                    float a = atan(p.y, p.x);
                    float r = length(p);
                    float sector = 6.2831853 / n;
                    float polyR = cos(sector * 0.5) / cos(mod(a + sector * 0.5, sector) - sector * 0.5);
                    return smoothstep(polyR * 1.03, polyR * 0.86, r);
                }
                if (uBladeMode == 3) {
                    vec2 q = vec2(p.x * 1.25, -p.y * 1.25 + 0.12);
                    float a = dot(q, q) - 0.58;
                    float h = a * a * a - q.x * q.x * q.y * q.y * q.y;
                    return smoothstep(0.06, -0.04, h);
                }
                float r = length(p);
                float ang = atan(p.y, p.x);
                float wave = 0.5 + 0.5 * cos(5.0 * (ang + 1.5707963));
                float rMax = 0.42 + 0.58 * pow(max(wave, 1e-4), 1.5);
                return smoothstep(rMax * 1.05, rMax * 0.88, r);
            }

            void main() {
                vec3 centerRgb = texture(uImage, vUv).rgb;
                float centerDepth = texture(uDepth, vUv).r;

                float apNorm = clamp((16.0 - uAperture) / 15.05, 0.0, 1.0);
                float apStrength = (apNorm < 0.005) ? 0.0 : pow(apNorm, 1.15);
                float maxPx = min(1.0 / uTexelSize.x, 1.0 / uTexelSize.y) * 0.042 * uBlurStrength * apStrength;

                float cSigned;
                if (uBokehStyle == 5) {
                    // Tilt-Shift Miniature linear band
                    float bandHalf = 0.05 + 0.22 * uEffectAmount;
                    float distBand = max(abs(vUv.y - uFocusPos.y) - bandHalf, 0.0);
                    cSigned = -clamp(distBand / max(0.08, 0.52 - bandHalf), 0.0, 1.0);
                } else {
                    cSigned = signedCoC(centerDepth);
                }

                float centerAbsCoC = abs(cSigned);
                float searchRadius = max(centerAbsCoC * maxPx, (uFgBlurEnabled == 1 && uBokehStyle != 5) ? maxPx * 0.45 : 0.0);

                if (maxPx < 0.6 || (centerAbsCoC < 0.005 && uFgBlurEnabled == 0)) {
                    fragColor = vec4(centerRgb, centerAbsCoC);
                    return;
                }

                // Style 4: Radial Motion Zoom Blur
                if (uBokehStyle == 4) {
                    if (centerAbsCoC < 0.01) {
                        fragColor = vec4(centerRgb, 0.0);
                        return;
                    }
                    vec2 dir = vUv - uFocusPos;
                    float dist = length(dir);
                    if (dist < 0.002) {
                        fragColor = vec4(centerRgb, 0.0);
                        return;
                    }
                    vec2 unitDir = dir / dist;
                    float streak = centerAbsCoC * maxPx * (0.55 + 1.35 * uEffectAmount) * clamp(dist * 2.0, 0.2, 1.25);
                    vec3 accum = toLinear(centerRgb);
                    float totalW = 1.0;
                    const int ZSAMPLES = 40;
                    for (int i = 1; i <= ZSAMPLES; i++) {
                        float t = (float(i) / float(ZSAMPLES) - 0.5) * 2.0;
                        vec2 sUv = clamp(vUv + unitDir * t * streak * uTexelSize, 0.001, 0.999);
                        float sDepth = texture(uDepth, sUv).r;
                        float sCoC = abs(signedCoC(sDepth));
                        if (sDepth > centerDepth + 0.05 && sCoC < centerAbsCoC * 0.5) continue;
                        vec3 sLin = toLinear(texture(uImage, sUv).rgb);
                        float hi = smoothstep(uLightThreshold, 1.0, luma(sLin));
                        float w = (1.0 - abs(t) * 0.42) * (1.0 + hi * uBloom * 2.8);
                        accum += sLin * w;
                        totalW += w;
                    }
                    fragColor = vec4(toSrgb(accum / totalW), centerAbsCoC);
                    return;
                }

                // 96-Sample Golden-Spiral Depth-Occluded Linear-Light Optical Gather
                const int SAMPLES = 96;
                const float GOLDEN_ANGLE = 2.39996323;
                vec2 fromCenter = vUv - 0.5;
                float edgeDist = length(fromCenter);

                // Separate background/focal accumulation vs foreground bleed-over accumulation
                vec3 accum = toLinear(centerRgb);
                float totalWeight = 1.0;
                vec3 fgAccum = vec3(0.0);
                float fgWeight = 0.0;

                float effectiveRadius = max(centerAbsCoC * maxPx, 0.0);
                float gatherPx = (centerAbsCoC > 0.01) ? effectiveRadius : searchRadius;

                if (gatherPx > 0.65) {
                    for (int i = 1; i <= SAMPLES; i++) {
                        float fi = float(i);
                        float rNorm = sqrt(fi / float(SAMPLES));
                        float theta = fi * GOLDEN_ANGLE;
                        vec2 unitOffset = vec2(cos(theta), sin(theta)) * rNorm;

                        // Style 1: Swirly Helios Petzval tangential twist
                        if (uBokehStyle == 1 && edgeDist > 0.04) {
                            vec2 rad = fromCenter / edgeDist;
                            vec2 tang = vec2(-rad.y, rad.x);
                            float swirl = clamp(edgeDist * 1.65, 0.0, 1.0) * (0.35 + 0.95 * uEffectAmount);
                            unitOffset = tang * (dot(unitOffset, tang) * (1.0 + 0.85 * swirl))
                                       + rad  * (dot(unitOffset, rad)  * max(0.20, 1.0 - 0.70 * swirl));
                        }

                        // Style 2: Anamorphic Cinema Vertical Oval Bokeh
                        if (uBokehStyle == 2) {
                            unitOffset.y *= (1.0 + 1.10 * uEffectAmount);
                            unitOffset.x *= (1.0 - 0.35 * uEffectAmount);
                        }

                        // Cat's Eye optical edge vignetting
                        if (uCatsEye > 0.01 && edgeDist > 0.10) {
                            vec2 radDir = fromCenter / edgeDist;
                            float align = dot(unitOffset, radDir);
                            if (abs(align) > (1.0 - uCatsEye * edgeDist * 0.92)) continue;
                        }

                        float bW = bladeWeight(unitOffset);
                        if (bW < 0.04) continue;

                        vec2 sUv = clamp(vUv + unitOffset * gatherPx * uTexelSize, 0.001, 0.999);
                        float sDepth = texture(uDepth, sUv).r;
                        float sSigned = (uBokehStyle == 5) ? cSigned : signedCoC(sDepth);
                        float sAbsCoC = abs(sSigned);
                        float sampleRadiusPx = sAbsCoC * maxPx;
                        float tapDistPx = rNorm * gatherPx;

                        vec3 sLin = toLinear(texture(uImage, sUv).rgb);
                        float lum = luma(sLin);
                        float hi = smoothstep(uLightThreshold, 1.0, lum);
                        float hiBoost = 1.0 + hi * hi * uBloom * 8.0;

                        float radialW = 1.0;
                        if (uBokehStyle == 3) {
                            float ring = smoothstep(0.62, 0.95, rNorm);
                            radialW = mix(0.28, 2.7, ring * (0.35 + 0.65 * uEffectAmount));
                            hiBoost *= (1.0 + ring * hi * uEffectAmount * 2.2);
                        } else if (uBokehStyle == 0) {
                            radialW = mix(1.0, 0.68 + 0.32 * (1.0 - rNorm), uEffectAmount * 0.5);
                        }

                        // Case A: Sample is CLOSER foreground that is blurred -> softly overlaps sharp subject behind it!
                        if (uBokehStyle != 5 && sSigned > 0.05 && sDepth > centerDepth + 0.04) {
                            if (sampleRadiusPx >= tapDistPx * 0.92) {
                                float wFg = bW * radialW * hiBoost * sSigned;
                                fgAccum += sLin * wFg;
                                fgWeight += wFg;
                            }
                            continue;
                        }

                        // If current pixel itself is razor sharp (in focus), only foreground bleed can affect it!
                        if (centerAbsCoC < 0.01) continue;

                        // Case B: Sample is closer & sharper than our blurred background pixel -> STRICT REJECT (Zero Halo!)
                        if (uBokehStyle != 5 && sDepth > centerDepth + 0.045 && sAbsCoC < centerAbsCoC * 0.72) {
                            continue;
                        }

                        // Case C: Normal background/foreground optical contribution
                        float radiusMatch = smoothstep(tapDistPx * 0.70, tapDistPx * 1.05 + 1.0, max(sampleRadiusPx, effectiveRadius * 0.85));
                        float w = bW * radialW * hiBoost * max(radiusMatch, 0.15);
                        accum += sLin * w;
                        totalWeight += w;
                    }
                }

                vec3 baseLin = accum / totalWeight;
                float outCoC = centerAbsCoC;

                // Blend soft foreground optical bokeh over sharp subject edge naturally
                if (fgWeight > 0.01) {
                    vec3 fgLin = fgAccum / fgWeight;
                    float fgAlpha = clamp(fgWeight / (float(SAMPLES) * 0.42), 0.0, 0.88);
                    baseLin = mix(baseLin, fgLin, fgAlpha);
                    outCoC = max(outCoC, fgAlpha * 0.85);
                }

                vec3 outSrgb = toSrgb(baseLin);

                // Style 2: Subtle Horizontal Anamorphic Flare Streak
                if (uBokehStyle == 2 && uEffectAmount > 0.1 && outCoC > 0.12) {
                    vec3 streak = vec3(0.0);
                    for (int k = -4; k <= 4; k++) {
                        vec2 fUv = clamp(vUv + vec2(float(k) * effectiveRadius * 0.42 * uTexelSize.x, 0.0), 0.001, 0.999);
                        float fDepth = texture(uDepth, fUv).r;
                        if (abs(signedCoC(fDepth)) < 0.10) continue;
                        vec3 fc = texture(uImage, fUv).rgb;
                        float fh = smoothstep(max(0.75, uLightThreshold + 0.1), 1.0, luma(fc));
                        streak += fc * fh;
                    }
                    outSrgb = clamp(outSrgb + streak * vec3(0.55, 0.85, 1.15) * 0.042 * uEffectAmount * uBloom, 0.0, 1.0);
                }

                fragColor = vec4(clamp(outSrgb, 0.0, 1.0), clamp(outCoC, 0.0, 1.0));
            }
        """

        private const val PASS2_SMOOTH_GRADE_SHADER = """#version 300 es
            precision highp float;

            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uBokehTex;
            uniform sampler2D uOrigImage;
            uniform sampler2D uDepth;
            uniform vec2 uTexelSize;
            uniform float uFocusDepth;
            uniform float uDofRange;
            uniform int uBokehStyle;
            uniform float uEffectAmount;
            uniform float uSplitPos;
            uniform vec4 uFgGrade;
            uniform vec4 uBgGrade;
            uniform vec4 uFilm;
            uniform int uShowDepth;
            uniform int uShowBrushOverlay;

            float luma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }

            vec3 applyGrade(vec3 c, vec4 g) {
                c *= exp2(g.x * 1.2);
                c = (c - 0.5) * (1.0 + g.y) + 0.5;
                c.r += g.z * 0.14;
                c.b -= g.z * 0.14;
                float l = luma(c);
                c = mix(vec3(l), c, 1.0 + g.w);
                return clamp(c, 0.0, 1.0);
            }

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            vec3 depthHeatmap(float d) {
                // Far BG (Deep Navy/Blue) -> Mid (Teal) -> Focus Plane (Bright Gold) -> Near FG (Burgundy/Magenta)
                float distFocus = d - uFocusDepth;
                float halfDof = uDofRange * 0.5;
                if (abs(distFocus) <= halfDof) {
                    return mix(vec3(0.85, 0.70, 0.22), vec3(1.0, 0.90, 0.50), 1.0 - abs(distFocus) / max(halfDof, 0.01));
                }
                if (distFocus > 0.0) {
                    float t = clamp((distFocus - halfDof) / max(0.08, 1.0 - uFocusDepth), 0.0, 1.0);
                    return mix(vec3(0.65, 0.12, 0.28), vec3(1.0, 0.24, 0.45), t);
                } else {
                    float t = clamp((-distFocus - halfDof) / max(0.08, uFocusDepth), 0.0, 1.0);
                    return mix(vec3(0.14, 0.45, 0.65), vec3(0.04, 0.07, 0.16), t);
                }
            }

            void main() {
                vec3 orig = texture(uOrigImage, vUv).rgb;
                if (uSplitPos >= 0.0 && vUv.x < uSplitPos) {
                    fragColor = vec4(orig, 1.0);
                    return;
                }

                float depth = texture(uDepth, vUv).r;
                if (uShowDepth == 1) {
                    fragColor = vec4(depthHeatmap(depth), 1.0);
                    return;
                }

                vec4 bCenter = texture(uBokehTex, vUv);
                vec3 color = bCenter.rgb;
                float coc = bCenter.a;

                // Pass 2 Anti-Grain Creamy Optical Smooth (ONLY on blurred regions; in-focus subject stays 100% crisp!)
                if (coc > 0.06) {
                    float stepScale = mix(1.0, 3.2, coc);
                    vec3 sum = color * 2.0;
                    float wSum = 2.0;
                    for (int dy = -2; dy <= 2; dy++) {
                        for (int dx = -2; dx <= 2; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            vec2 oUv = clamp(vUv + vec2(float(dx), float(dy)) * uTexelSize * stepScale, 0.001, 0.999);
                            vec4 nb = texture(uBokehTex, oUv);
                            // Only smooth neighbors with similar blur level (never smudges sharp subject edge!)
                            float cocDiff = abs(nb.a - coc);
                            float w = exp(-float(dx * dx + dy * dy) * 0.22) * smoothstep(0.28, 0.02, cocDiff);
                            sum += nb.rgb * w;
                            wSum += w;
                        }
                    }
                    color = mix(color, sum / wSum, smoothstep(0.06, 0.25, coc));
                }

                // Style 6: Dreamy Orton Luminous Glow
                if (uBokehStyle == 6 && uEffectAmount > 0.05 && coc > 0.08) {
                    float glowMask = smoothstep(0.45, 1.0, luma(color));
                    color = mix(color, clamp(color * 1.18 + vec3(0.08, 0.06, 0.04), 0.0, 1.0), glowMask * 0.45 * uEffectAmount * coc);
                }

                // Crisp Subject Clarity strictly on in-focus focal plane
                if (uFilm.w > 0.01 && coc < 0.15) {
                    vec3 localAvg = (
                        texture(uOrigImage, vUv + vec2(uTexelSize.x, 0.0)).rgb +
                        texture(uOrigImage, vUv - vec2(uTexelSize.x, 0.0)).rgb +
                        texture(uOrigImage, vUv + vec2(0.0, uTexelSize.y)).rgb +
                        texture(uOrigImage, vUv - vec2(0.0, uTexelSize.y)).rgb
                    ) * 0.25;
                    float sharpMask = 1.0 - smoothstep(0.0, 0.15, coc);
                    color = clamp(color + (color - localAvg) * uFilm.w * 0.85 * sharpMask, 0.0, 1.0);
                }

                // Separate In-Focus Subject vs Out-of-Focus Background Zone Grading
                float bgZone = smoothstep(0.03, 0.28, coc);
                vec3 fgGraded = applyGrade(color, uFgGrade);
                vec3 bgGraded = applyGrade(color, uBgGrade);
                color = mix(fgGraded, bgGraded, bgZone);

                // Warm Halation
                if (uFilm.z > 0.01) {
                    float hMask = smoothstep(0.74, 1.0, luma(color));
                    color += vec3(0.18, 0.07, 0.02) * hMask * uFilm.z;
                }

                // Optical Vignette
                if (uFilm.y > 0.01) {
                    float d = length(vUv - 0.5);
                    float vig = smoothstep(0.88, 0.24, d);
                    color *= mix(1.0, vig, uFilm.y * 0.78);
                }

                // 35mm Organic Film Grain
                if (uFilm.x > 0.01) {
                    float n = (hash12(gl_FragCoord.xy) - 0.5) * uFilm.x * 0.15;
                    color += vec3(n);
                }

                color = clamp(color, 0.0, 1.0);

                // Live 3D Depth Brush Overlay (Gold = Focus Plane, Blue = Far BG, Burgundy = Near FG)
                if (uShowBrushOverlay == 1) {
                    color = mix(color, depthHeatmap(depth), 0.42);
                }

                // Gold Split Compare Divider
                if (uSplitPos >= 0.0 && abs(vUv.x - uSplitPos) < uTexelSize.x * 2.2) {
                    color = vec3(0.83, 0.69, 0.22);
                }

                fragColor = vec4(color, 1.0);
            }
        """
    }
}
