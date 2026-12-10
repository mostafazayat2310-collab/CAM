package com.litecam

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Surface
import android.widget.Toast
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

object LiteCamEngine {
    interface Listener {
        fun onStateChanged()
        fun onTimerTick(elapsedSec: Long)
        fun onToast(message: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val photoExecutor = Executors.newSingleThreadExecutor()
    private var appContext: Context? = null
    private var listener: Listener? = null

    private var segmenter: PortraitSegmenter? = null
    private var glPipeline: GlPipeline? = null
    private var cameraController: CameraController? = null
    private var videoRecorder: VideoRecorder? = null

    @Volatile
    var isInitialized = false
        private set

    @Volatile
    var isRecording = false
        private set

    @Volatile
    var isFrontCamera = false
        private set

    @Volatile
    var selectedFormat = VideoFormatOption.MP4_H264
        private set

    @Volatile
    var selectedQuality = VideoQuality.FHD_1080P
        private set

    private var portraitBack = false
    private var portraitFront = false

    @Volatile
    var blurLevel = BlurLevel.MEDIUM
        private set

    @Volatile
    var cinematicEnabled = false
        private set

    @Volatile
    var proMicEnabled = true
        private set

    @Volatile
    var reverbEnabled = false
        private set

    @Volatile
    private var currentPortraitW = 1080
    @Volatile
    private var currentPortraitH = 1920
    @Volatile
    private var recordingStartTimeNs = 0L

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (isRecording) {
                val sec = ((System.nanoTime() - recordingStartTimeNs) / 1_000_000_000L).coerceAtLeast(0L)
                listener?.onTimerTick(sec)
                mainHandler.postDelayed(this, 500L)
            }
        }
    }

    fun init(context: Context) {
        if (isInitialized) return
        val app = context.applicationContext
        appContext = app

        val seg = PortraitSegmenter { msg -> postToast(msg) }
        val gl = GlPipeline(seg) { msg -> postToast(msg) }
        val cam = CameraController(
            context = app,
            onCameraConfigured = { w, h, orientation, front ->
                if (orientation == 90 || orientation == 270) {
                    currentPortraitW = h
                    currentPortraitH = w
                } else {
                    currentPortraitW = w
                    currentPortraitH = h
                }
                gl.updateCameraConfig(w, h, orientation, front)
            },
            onError = { msg -> postToast(msg) }
        )

        segmenter = seg
        glPipeline = gl
        cameraController = cam
        isInitialized = true
        syncEffectsToGl()
    }

    fun setListener(l: Listener?) {
        listener = l
    }

    fun isPortraitEnabled(): Boolean = if (isFrontCamera) portraitFront else portraitBack

    fun attachPreviewSurface(surface: Surface, width: Int, height: Int) {
        glPipeline?.attachPreviewSurface(surface, width, height)
    }

    fun resizePreview(width: Int, height: Int) {
        glPipeline?.resizePreview(width, height)
    }

    fun detachPreviewSurfaceSync() {
        glPipeline?.detachPreviewSurfaceSync()
    }

    fun openCameraIfNeeded() {
        val gl = glPipeline ?: return
        val cam = cameraController ?: return
        val surface = gl.cameraInputSurface ?: return
        val st = gl.surfaceTexture ?: return
        if (!cam.isOpen) {
            val maxW = effectiveMaxCameraWidth()
            cam.openCamera(isFrontCamera, maxW, surface, st)
        }
    }

    fun onActivityStop() {
        if (!isRecording) {
            cameraController?.closeCamera()
        }
    }

    fun flipCamera() {
        val gl = glPipeline ?: return
        val cam = cameraController ?: return
        val surface = gl.cameraInputSurface ?: return
        val st = gl.surfaceTexture ?: return

        isFrontCamera = !isFrontCamera
        segmenter?.resetTemporalState()

        if (isPortraitEnabled() && selectedQuality == VideoQuality.UHD_4K) {
            selectedQuality = VideoQuality.FHD_1080P
            postToast("Portrait mode capped at 1080p")
        }
        syncEffectsToGl()

        val maxW = effectiveMaxCameraWidth()
        cam.openCamera(isFrontCamera, maxW, surface, st)
        notifyStateChanged()
    }

    fun setFormat(format: VideoFormatOption) {
        if (isRecording) return
        selectedFormat = format
        notifyStateChanged()
    }

    fun cycleQuality() {
        if (isRecording) return
        var next = selectedQuality.next()
        if (isPortraitEnabled() && next == VideoQuality.UHD_4K) {
            next = VideoQuality.FHD_1080P
            postToast("Portrait mode capped at 1080p")
        }
        selectedQuality = next
        reopenCameraForQuality()
        notifyStateChanged()
    }

    fun togglePortrait() {
        val newState = !isPortraitEnabled()
        if (isFrontCamera) portraitFront = newState else portraitBack = newState

        if (newState && selectedQuality == VideoQuality.UHD_4K) {
            selectedQuality = VideoQuality.FHD_1080P
            postToast("Portrait mode limited to 1080p: switched from 4K to 1080p")
            if (!isRecording) reopenCameraForQuality()
        }
        syncEffectsToGl()
        notifyStateChanged()
    }

    fun cycleBlurLevel() {
        blurLevel = blurLevel.next()
        syncEffectsToGl()
        notifyStateChanged()
    }

    fun toggleCinematic() {
        cinematicEnabled = !cinematicEnabled
        syncEffectsToGl()
        notifyStateChanged()
    }

    fun toggleProMic() {
        proMicEnabled = !proMicEnabled
        videoRecorder?.proMicEnabled = proMicEnabled
        notifyStateChanged()
    }

    fun toggleReverb() {
        reverbEnabled = !reverbEnabled
        videoRecorder?.reverbEnabled = reverbEnabled
        notifyStateChanged()
    }

    fun takePhoto() {
        val gl = glPipeline ?: return
        val app = appContext ?: return
        gl.requestPhotoCapture { rgba, w, h ->
            photoExecutor.execute {
                saveRgbaAsJpeg(app, rgba, w, h)
            }
        }
    }

    private fun saveRgbaAsJpeg(context: Context, rgba: ByteBuffer, w: Int, h: Int) {
        try {
            // Flip rows from bottom-up GL readPixels to top-down Bitmap
            val rowBytes = w * 4
            val flipped = ByteBuffer.allocateDirect(rowBytes * h)
            val rowBuf = ByteArray(rowBytes)
            for (y in (h - 1) downTo 0) {
                rgba.position(y * rowBytes)
                rgba.get(rowBuf, 0, rowBytes)
                flipped.put(rowBuf)
            }
            flipped.rewind()

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(flipped)

            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "IMG_$stamp.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/LiteCam")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                }
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
                postToast("Photo saved to Pictures/LiteCam")
            } else {
                postToast("Failed to save photo")
            }
            bmp.recycle()
        } catch (t: Throwable) {
            postToast("Photo error: ${t.message}")
        }
    }

    private fun effectiveMaxCameraWidth(): Int {
        return if (isPortraitEnabled() && selectedQuality.maxCameraWidth > 1920) {
            1920
        } else {
            selectedQuality.maxCameraWidth
        }
    }

    private fun reopenCameraForQuality() {
        val gl = glPipeline ?: return
        val cam = cameraController ?: return
        val surface = gl.cameraInputSurface ?: return
        val st = gl.surfaceTexture ?: return
        cam.openCamera(isFrontCamera, effectiveMaxCameraWidth(), surface, st)
    }

    private fun syncEffectsToGl() {
        glPipeline?.updateEffects(isPortraitEnabled(), blurLevel, cinematicEnabled)
    }

    fun startRecording(context: Context) {
        if (isRecording) return
        val gl = glPipeline ?: return
        val app = appContext ?: context.applicationContext

        val encW = (currentPortraitW / 2) * 2
        val encH = (currentPortraitH / 2) * 2
        val baseTimeNs = System.nanoTime()
        val recorder = VideoRecorder(app)

        try {
            recorder.start(encW, encH, selectedFormat, baseTimeNs, proMicEnabled, reverbEnabled)
            val inputSurface = recorder.inputSurface
                ?: throw IllegalStateException("Encoder input surface is null")
            gl.attachEncoderSurface(inputSurface, encW, encH, baseTimeNs)

            videoRecorder = recorder
            recordingStartTimeNs = baseTimeNs
            isRecording = true

            val svcIntent = Intent(app, RecordingService::class.java).apply {
                action = RecordingService.ACTION_START
            }
            app.startForegroundService(svcIntent)

            mainHandler.removeCallbacks(timerRunnable)
            mainHandler.post(timerRunnable)
            notifyStateChanged()
        } catch (t: Throwable) {
            try {
                recorder.stop()
            } catch (_: Throwable) {
            }
            postToast("Recording failed: ${t.message ?: t.javaClass.simpleName}")
            isRecording = false
            notifyStateChanged()
        }
    }

    fun stopRecording(context: Context? = null) {
        if (!isRecording) return
        isRecording = false
        mainHandler.removeCallbacks(timerRunnable)

        glPipeline?.detachEncoderSurfaceSync()
        val savedUri: Uri? = try {
            videoRecorder?.stop()
        } catch (t: Throwable) {
            postToast("Stop error: ${t.message}")
            null
        }
        videoRecorder = null

        val app = appContext ?: context?.applicationContext
        if (app != null) {
            app.stopService(Intent(app, RecordingService::class.java))
        }

        if (savedUri != null) {
            postToast("Saved to Movies/LiteCam")
        }
        notifyStateChanged()
    }

    fun postToast(message: String) {
        mainHandler.post {
            val ctx = appContext
            if (listener != null) {
                listener?.onToast(message)
            } else if (ctx != null) {
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun notifyStateChanged() {
        mainHandler.post {
            listener?.onStateChanged()
        }
    }
}
