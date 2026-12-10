package com.litecam

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

class GlPipeline(
    private val segmenter: PortraitSegmenter,
    private val onError: (String) -> Unit
) {
    private val glThread = HandlerThread("LiteCam-GL").apply { start() }
    private val glHandler = Handler(glThread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var previewEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewWidth = 0
    private var previewHeight = 0

    private var encoderEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var encoderWidth = 0
    private var encoderHeight = 0
    private var recordingBaseTimeNs = 0L

    private var oesTexId = 0
    var surfaceTexture: SurfaceTexture? = null
        private set
    var cameraInputSurface: Surface? = null
        private set

    private val stMatrix = FloatArray(16)

    @Volatile
    private var sensorOrientation = 90
    @Volatile
    private var isFrontCamera = false
    @Volatile
    private var portraitCamWidth = 1080
    @Volatile
    private var portraitCamHeight = 1920
    @Volatile
    private var portraitEnabled = false
    @Volatile
    private var blurRadiusMultiplier = 1.25f
    @Volatile
    private var cinematicEnabled = false

    private var directProgram = 0
    private var blurProgram = 0
    private var compositeProgram = 0

    private val quadPosBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    private val quadTexBuffer: FloatBuffer = createFloatBuffer(
        floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
    )

    private val camFbo = FboTarget()
    private val segFbo = FboTarget()
    private val blurDownFbo = FboTarget()
    private val blurTempFbo = FboTarget()
    private val blurOutFbo = FboTarget()
    private val photoFbo = FboTarget()

    private var segReadBuffer: ByteBuffer? = null
    private val segWidth = 144
    private val segHeight = 256

    private var maskTexId = 0
    private var uploadedMaskVersion = 0L
    private var hasValidMask = false

    private var frameCounter = 0L

    @Volatile
    private var pendingPhotoCallback: ((ByteBuffer, Int, Int) -> Unit)? = null

    init {
        val latch = CountDownLatch(1)
        glHandler.post {
            try {
                initEgl()
                initGlResources()
            } catch (t: Throwable) {
                onError("GL init error: ${t.message}")
            } finally {
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (eglDisplay == EGL14.EGL_NO_DISPLAY) throw RuntimeException("eglGetDisplay failed")
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }

        val attribList = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw RuntimeException("eglChooseConfig failed")
        }
        eglConfig = configs[0]

        val contextAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (eglContext == EGL14.EGL_NO_CONTEXT) throw RuntimeException("eglCreateContext failed")

        val pbufferAttribs = intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE)
        pbufferSurface = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, pbufferAttribs, 0)
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent(pbuffer) failed")
        }
    }

    private fun initGlResources() {
        val texIds = IntArray(2)
        GLES20.glGenTextures(2, texIds, 0)
        oesTexId = texIds[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        maskTexId = texIds[1]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        directProgram = buildProgram(VERTEX_SHADER, FRAGMENT_DIRECT_OES)
        blurProgram = buildProgram(VERTEX_SHADER, FRAGMENT_SEPARABLE_BLUR)
        compositeProgram = buildProgram(VERTEX_SHADER, FRAGMENT_COMPOSITE)

        segReadBuffer = ByteBuffer.allocateDirect(segWidth * segHeight * 4)
            .order(ByteOrder.nativeOrder())

        val st = SurfaceTexture(oesTexId)
        st.setOnFrameAvailableListener({ onFrameAvailable() }, glHandler)
        surfaceTexture = st
        cameraInputSurface = Surface(st)
    }

    fun updateCameraConfig(camWidth: Int, camHeight: Int, orientation: Int, front: Boolean) {
        glHandler.post {
            sensorOrientation = orientation
            isFrontCamera = front
            if (orientation == 90 || orientation == 270) {
                portraitCamWidth = camHeight
                portraitCamHeight = camWidth
            } else {
                portraitCamWidth = camWidth
                portraitCamHeight = camHeight
            }
            uploadedMaskVersion = 0L
            hasValidMask = false
        }
    }

    fun updateEffects(portrait: Boolean, blurLevel: BlurLevel, cinematic: Boolean) {
        portraitEnabled = portrait
        blurRadiusMultiplier = blurLevel.radiusMultiplier
        cinematicEnabled = cinematic
    }

    fun requestPhotoCapture(onRgbaCaptured: (ByteBuffer, Int, Int) -> Unit) {
        pendingPhotoCallback = onRgbaCaptured
    }

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        glHandler.post {
            destroyPreviewSurfaceInternal()
            val cfg = eglConfig ?: return@post
            val surf = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (surf != EGL14.EGL_NO_SURFACE) {
                previewEglSurface = surf
                previewWidth = width
                previewHeight = height
                EGL14.eglMakeCurrent(eglDisplay, surf, surf, eglContext)
                EGL14.eglSwapInterval(eglDisplay, 0)
                EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            }
        }
    }

    fun resizePreview(width: Int, height: Int) {
        glHandler.post {
            previewWidth = width
            previewHeight = height
        }
    }

    fun detachPreviewSurfaceSync() {
        val latch = CountDownLatch(1)
        glHandler.post {
            destroyPreviewSurfaceInternal()
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    private fun destroyPreviewSurfaceInternal() {
        if (previewEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, previewEglSurface)
            previewEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    fun attachEncoderSurface(surface: Surface, width: Int, height: Int, baseTimeNs: Long) {
        val latch = CountDownLatch(1)
        glHandler.post {
            destroyEncoderSurfaceInternal()
            val cfg = eglConfig
            if (cfg != null) {
                val surf = EGL14.eglCreateWindowSurface(eglDisplay, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
                if (surf != EGL14.EGL_NO_SURFACE) {
                    encoderEglSurface = surf
                    encoderWidth = width
                    encoderHeight = height
                    recordingBaseTimeNs = baseTimeNs
                }
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    fun detachEncoderSurfaceSync() {
        val latch = CountDownLatch(1)
        glHandler.post {
            destroyEncoderSurfaceInternal()
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
    }

    private fun destroyEncoderSurfaceInternal() {
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
            EGL14.eglDestroySurface(eglDisplay, encoderEglSurface)
            encoderEglSurface = EGL14.EGL_NO_SURFACE
        }
    }

    private fun onFrameAvailable() {
        val st = surfaceTexture ?: return
        if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) return
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
        } catch (_: Throwable) {
            return
        }

        frameCounter++
        val timeSec = (frameCounter % 10000L) * 0.033f
        val usePortrait = portraitEnabled

        if (usePortrait) {
            renderPortraitIntermediate()
        }

        // Handle pending photo capture (upright, un-mirrored, with active effects)
        val photoCb = pendingPhotoCallback
        if (photoCb != null) {
            pendingPhotoCallback = null
            capturePhotoToBuffer(usePortrait, timeSec, photoCb)
        }

        // Preview Surface
        if (previewEglSurface != EGL14.EGL_NO_SURFACE && previewWidth > 0 && previewHeight > 0) {
            if (EGL14.eglMakeCurrent(eglDisplay, previewEglSurface, previewEglSurface, eglContext)) {
                GLES20.glViewport(0, 0, previewWidth, previewHeight)
                GLES20.glClearColor(0f, 0f, 0f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                setLetterboxViewport(previewWidth, previewHeight, portraitCamWidth, portraitCamHeight)

                if (usePortrait && hasValidMask) {
                    drawComposite(mirrorX = isFrontCamera, timeSec = timeSec)
                } else {
                    drawDirectOes(mirrorX = isFrontCamera, flipY = false, applyCinematic = cinematicEnabled, timeSec = timeSec)
                }
                EGL14.eglSwapBuffers(eglDisplay, previewEglSurface)
            }
        }

        // Encoder Surface
        if (encoderEglSurface != EGL14.EGL_NO_SURFACE && encoderWidth > 0 && encoderHeight > 0) {
            if (EGL14.eglMakeCurrent(eglDisplay, encoderEglSurface, encoderEglSurface, eglContext)) {
                GLES20.glViewport(0, 0, encoderWidth, encoderHeight)
                if (usePortrait && hasValidMask) {
                    drawComposite(mirrorX = false, timeSec = timeSec)
                } else {
                    drawDirectOes(mirrorX = false, flipY = false, applyCinematic = cinematicEnabled, timeSec = timeSec)
                }
                val ptsNs = (System.nanoTime() - recordingBaseTimeNs).coerceAtLeast(0L)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, encoderEglSurface, ptsNs)
                EGL14.eglSwapBuffers(eglDisplay, encoderEglSurface)
            }
        }

        EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
    }

    private fun capturePhotoToBuffer(
        usePortrait: Boolean,
        timeSec: Float,
        callback: (ByteBuffer, Int, Int) -> Unit
    ) {
        val pw = portraitCamWidth.coerceIn(360, 3840)
        val ph = portraitCamHeight.coerceIn(640, 3840)
        photoFbo.ensureSize(pw, ph)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, photoFbo.fboId)
        GLES20.glViewport(0, 0, pw, ph)
        if (usePortrait && hasValidMask) {
            drawComposite(mirrorX = false, timeSec = timeSec)
        } else {
            drawDirectOes(mirrorX = false, flipY = false, applyCinematic = cinematicEnabled, timeSec = timeSec)
        }
        val rgba = ByteBuffer.allocateDirect(pw * ph * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, pw, ph, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgba)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        rgba.rewind()
        callback(rgba, pw, ph)
    }

    private fun renderPortraitIntermediate() {
        val w = portraitCamWidth.coerceIn(360, 1080)
        val h = portraitCamHeight.coerceIn(640, 1920)
        camFbo.ensureSize(w, h)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, camFbo.fboId)
        GLES20.glViewport(0, 0, w, h)
        drawDirectOes(mirrorX = false, flipY = false, applyCinematic = false, timeSec = 0f)

        if (segmenter.isReadyForFrame()) {
            segFbo.ensureSize(segWidth, segHeight)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, segFbo.fboId)
            GLES20.glViewport(0, 0, segWidth, segHeight)
            drawDirectOes(mirrorX = false, flipY = true, applyCinematic = false, timeSec = 0f)
            val buf = segReadBuffer
            if (buf != null) {
                buf.rewind()
                GLES20.glReadPixels(0, 0, segWidth, segHeight, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                segmenter.submitRgbaFrame(buf, segWidth, segHeight)
            }
        }

        uploadedMaskVersion = segmenter.readLatestMaskIfNewer(uploadedMaskVersion) { buf, mw, mh ->
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            GLES20.glTexImage2D(
                GLES20.GL_TEXTURE_2D,
                0,
                GLES20.GL_LUMINANCE,
                mw,
                mh,
                0,
                GLES20.GL_LUMINANCE,
                GLES20.GL_UNSIGNED_BYTE,
                buf
            )
            hasValidMask = true
        }

        if (hasValidMask) {
            val bw = (w / 4).coerceAtLeast(135)
            val bh = (h / 4).coerceAtLeast(240)
            blurDownFbo.ensureSize(bw, bh)
            blurTempFbo.ensureSize(bw, bh)
            blurOutFbo.ensureSize(bw, bh)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurDownFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            drawBlurPass(camFbo.texId, 0f, 0f)

            val stepX = (1.5f * blurRadiusMultiplier) / bw.toFloat()
            val stepY = (1.5f * blurRadiusMultiplier) / bh.toFloat()
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurTempFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            drawBlurPass(blurDownFbo.texId, stepX, 0f)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurOutFbo.fboId)
            GLES20.glViewport(0, 0, bw, bh)
            drawBlurPass(blurTempFbo.texId, 0f, stepY)
        }

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun drawDirectOes(mirrorX: Boolean, flipY: Boolean, applyCinematic: Boolean, timeSec: Float) {
        GLES20.glUseProgram(directProgram)
        bindQuadAttributes(directProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(directProgram, "uOesTex"), 0)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(directProgram, "uStMatrix"), 1, false, stMatrix, 0)
        val stAlreadyRotated = abs(stMatrix[0]) < 0.01f && abs(stMatrix[5]) < 0.01f
        val effectiveOrientation = if (stAlreadyRotated) 0 else sensorOrientation
        GLES20.glUniform1i(GLES20.glGetUniformLocation(directProgram, "uOrientation"), effectiveOrientation)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(directProgram, "uMirrorX"), if (mirrorX) 1 else 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(directProgram, "uFlipY"), if (flipY) 1 else 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(directProgram, "uCinematic"), if (applyCinematic) 1 else 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(directProgram, "uTime"), timeSec)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawBlurPass(inputTexId: Int, dirX: Float, dirY: Float) {
        GLES20.glUseProgram(blurProgram)
        bindQuadAttributes(blurProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, inputTexId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(blurProgram, "uTex"), 0)
        GLES20.glUniform2f(GLES20.glGetUniformLocation(blurProgram, "uStep"), dirX, dirY)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawComposite(mirrorX: Boolean, timeSec: Float) {
        GLES20.glUseProgram(compositeProgram)
        bindQuadAttributes(compositeProgram)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, camFbo.texId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(compositeProgram, "uSharpTex"), 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, blurOutFbo.texId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(compositeProgram, "uBlurTex"), 1)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTexId)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(compositeProgram, "uMaskTex"), 2)

        GLES20.glUniform1i(GLES20.glGetUniformLocation(compositeProgram, "uMirrorX"), if (mirrorX) 1 else 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(compositeProgram, "uCinematic"), if (cinematicEnabled) 1 else 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(compositeProgram, "uTime"), timeSec)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun bindQuadAttributes(program: Int) {
        val posLoc = GLES20.glGetAttribLocation(program, "aPos")
        val texLoc = GLES20.glGetAttribLocation(program, "aTex")
        quadPosBuffer.position(0)
        GLES20.glEnableVertexAttribArray(posLoc)
        GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadPosBuffer)
        quadTexBuffer.position(0)
        GLES20.glEnableVertexAttribArray(texLoc)
        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, quadTexBuffer)
    }

    private fun setLetterboxViewport(viewW: Int, viewH: Int, contentW: Int, contentH: Int) {
        val viewAspect = viewW.toFloat() / viewH.toFloat()
        val contentAspect = contentW.toFloat() / contentH.toFloat()
        val vpW: Int
        val vpH: Int
        if (viewAspect > contentAspect) {
            vpH = viewH
            vpW = (viewH * contentAspect).toInt()
        } else {
            vpW = viewW
            vpH = (viewW / contentAspect).toInt()
        }
        val vpX = (viewW - vpW) / 2
        val vpY = (viewH - vpH) / 2
        GLES20.glViewport(vpX, vpY, vpW, vpH)
    }

    fun release() {
        val latch = CountDownLatch(1)
        glHandler.post {
            destroyPreviewSurfaceInternal()
            destroyEncoderSurfaceInternal()
            camFbo.release()
            segFbo.release()
            blurDownFbo.release()
            blurTempFbo.release()
            blurOutFbo.release()
            photoFbo.release()
            try {
                cameraInputSurface?.release()
            } catch (_: Throwable) {
            }
            try {
                surfaceTexture?.release()
            } catch (_: Throwable) {
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (pbufferSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
                if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
            latch.countDown()
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        glThread.quitSafely()
    }

    private class FboTarget {
        var fboId = 0
        var texId = 0
        private var width = 0
        private var height = 0

        fun ensureSize(w: Int, h: Int) {
            if (fboId != 0 && width == w && height == h) return
            release()
            width = w
            height = h
            val fbos = IntArray(1)
            val texs = IntArray(1)
            GLES20.glGenFramebuffers(1, fbos, 0)
            GLES20.glGenTextures(1, texs, 0)
            fboId = fbos[0]
            texId = texs[0]

            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboId)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texId, 0)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }

        fun release() {
            if (fboId != 0) {
                GLES20.glDeleteFramebuffers(1, intArrayOf(fboId), 0)
                fboId = 0
            }
            if (texId != 0) {
                GLES20.glDeleteTextures(1, intArrayOf(texId), 0)
                texId = 0
            }
        }
    }

    companion object {
        private fun createFloatBuffer(data: FloatArray): FloatBuffer {
            return ByteBuffer.allocateDirect(data.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(data)
                    position(0)
                }
        }

        private fun compileShader(type: Int, src: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, src)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            if (status[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(shader)
                GLES20.glDeleteShader(shader)
                throw RuntimeException("Shader compile error: $log")
            }
            return shader
        }

        private fun buildProgram(vs: String, fs: String): Int {
            val v = compileShader(GLES20.GL_VERTEX_SHADER, vs)
            val f = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, v)
            GLES20.glAttachShader(prog, f)
            GLES20.glLinkProgram(prog)
            GLES20.glDeleteShader(v)
            GLES20.glDeleteShader(f)
            return prog
        }

        private const val VERTEX_SHADER = """
            attribute vec2 aPos;
            attribute vec2 aTex;
            varying vec2 vUv;
            void main() {
                gl_Position = vec4(aPos, 0.0, 1.0);
                vUv = aTex;
            }
        """

        private const val CINEMATIC_GLSL = """
            vec3 applyCinematic(vec3 col, vec2 uv, float timeSec) {
                col = clamp(col, 0.0, 1.0);
                col = mix(col, col * col * (3.0 - 2.0 * col), 0.35);
                float luma = dot(col, vec3(0.299, 0.587, 0.114));
                vec3 tealShadow = vec3(-0.04, 0.03, 0.07);
                vec3 orangeHighlight = vec3(0.07, 0.02, -0.05);
                col += mix(tealShadow, orangeHighlight, smoothstep(0.15, 0.85, luma));
                vec2 centered = uv - 0.5;
                float vig = 1.0 - dot(centered, centered) * 0.65;
                col *= clamp(vig, 0.55, 1.0);
                float noise = fract(sin(dot(uv + fract(timeSec), vec2(12.9898, 78.233))) * 43758.5453);
                col += (noise - 0.5) * 0.03;
                if (uv.y < 0.07 || uv.y > 0.93) {
                    col *= 0.0;
                }
                return clamp(col, 0.0, 1.0);
            }
        """

        private const val FRAGMENT_DIRECT_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vUv;
            uniform samplerExternalOES uOesTex;
            uniform mat4 uStMatrix;
            uniform int uOrientation;
            uniform int uMirrorX;
            uniform int uFlipY;
            uniform int uCinematic;
            uniform float uTime;
            $CINEMATIC_GLSL
            void main() {
                vec2 uv = vUv;
                if (uMirrorX == 1) uv.x = 1.0 - uv.x;
                if (uFlipY == 1) uv.y = 1.0 - uv.y;
                vec2 rotUv;
                if (uOrientation == 90) {
                    rotUv = vec2(1.0 - uv.y, uv.x);
                } else if (uOrientation == 270) {
                    rotUv = vec2(uv.y, 1.0 - uv.x);
                } else if (uOrientation == 180) {
                    rotUv = vec2(1.0 - uv.x, 1.0 - uv.y);
                } else {
                    rotUv = uv;
                }
                vec2 camUv = (uStMatrix * vec4(rotUv, 0.0, 1.0)).xy;
                vec3 col = texture2D(uOesTex, camUv).rgb;
                if (uCinematic == 1) {
                    col = applyCinematic(col, vUv, uTime);
                }
                gl_FragColor = vec4(col, 1.0);
            }
        """

        private const val FRAGMENT_SEPARABLE_BLUR = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uTex;
            uniform vec2 uStep;
            void main() {
                if (uStep.x == 0.0 && uStep.y == 0.0) {
                    gl_FragColor = texture2D(uTex, vUv);
                    return;
                }
                vec3 sum = texture2D(uTex, vUv).rgb * 0.227027;
                sum += texture2D(uTex, vUv + uStep * 1.384615).rgb * 0.316216;
                sum += texture2D(uTex, vUv - uStep * 1.384615).rgb * 0.316216;
                sum += texture2D(uTex, vUv + uStep * 3.230769).rgb * 0.070270;
                sum += texture2D(uTex, vUv - uStep * 3.230769).rgb * 0.070270;
                gl_FragColor = vec4(sum, 1.0);
            }
        """

        private const val FRAGMENT_COMPOSITE = """
            precision mediump float;
            varying vec2 vUv;
            uniform sampler2D uSharpTex;
            uniform sampler2D uBlurTex;
            uniform sampler2D uMaskTex;
            uniform int uMirrorX;
            uniform int uCinematic;
            uniform float uTime;
            $CINEMATIC_GLSL
            void main() {
                vec2 uv = vUv;
                if (uMirrorX == 1) uv.x = 1.0 - uv.x;
                vec3 sharp = texture2D(uSharpTex, uv).rgb;
                vec3 blurred = texture2D(uBlurTex, uv).rgb;
                float maskVal = texture2D(uMaskTex, vec2(uv.x, 1.0 - uv.y)).r;
                float alpha = smoothstep(0.32, 0.72, maskVal);
                vec3 col = mix(blurred, sharp, alpha);
                if (uCinematic == 1) {
                    col = applyCinematic(col, vUv, uTime);
                }
                gl_FragColor = vec4(col, 1.0);
            }
        """
    }
}
