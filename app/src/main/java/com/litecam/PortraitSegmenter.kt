package com.litecam

import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class PortraitSegmenter(
    private val onError: (String) -> Unit
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LiteCam-Segmenter").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val isBusy = AtomicBoolean(false)
    @Volatile
    private var isClosed = false
    @Volatile
    private var isUnavailable = false

    private var segmenter: Segmenter? = null

    private var inputBitmap: Bitmap? = null
    private var smoothedMask: FloatArray? = null
    private var dilatedMask: FloatArray? = null
    private var maskBytes: ByteBuffer? = null

    private val maskLock = Any()
    private var latestMaskBuffer: ByteBuffer? = null
    private var latestMaskWidth = 0
    private var latestMaskHeight = 0
    private var maskVersion = 0L

    private fun ensureSegmenter(): Segmenter? {
        if (isUnavailable || isClosed) return null
        segmenter?.let { return it }
        return try {
            val options = SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                .enableRawSizeMask()
                .build()
            Segmentation.getClient(options).also { segmenter = it }
        } catch (t: Throwable) {
            isUnavailable = true
            onError("Portrait segmentation unavailable: ${t.message}")
            null
        }
    }

    fun isReadyForFrame(): Boolean {
        return !isClosed && !isUnavailable && !isBusy.get()
    }

    fun submitRgbaFrame(rgbaBuffer: ByteBuffer, width: Int, height: Int) {
        if (isClosed || isUnavailable) return
        if (!isBusy.compareAndSet(false, true)) return

        executor.execute {
            try {
                val client = ensureSegmenter()
                if (client == null) {
                    isBusy.set(false)
                    return@execute
                }
                var bmp = inputBitmap
                if (bmp == null || bmp.width != width || bmp.height != height) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                    inputBitmap = bmp
                }
                rgbaBuffer.rewind()
                bmp.copyPixelsFromBuffer(rgbaBuffer)

                val inputImage = InputImage.fromBitmap(bmp, 0)
                client.process(inputImage)
                    .addOnSuccessListener(executor) { segMask ->
                        try {
                            if (!isClosed) {
                                processMask(segMask.buffer, segMask.width, segMask.height)
                            }
                        } catch (t: Throwable) {
                            onError("Mask processing error: ${t.message}")
                        } finally {
                            isBusy.set(false)
                        }
                    }
                    .addOnFailureListener(executor) { e ->
                        isUnavailable = true
                        onError("Segmentation failed: ${e.message}")
                        isBusy.set(false)
                    }
            } catch (t: Throwable) {
                onError("Segmentation submit error: ${t.message}")
                isBusy.set(false)
            }
        }
    }

    private fun processMask(rawBuffer: ByteBuffer, w: Int, h: Int) {
        val count = w * h
        if (count <= 0) return

        var smooth = smoothedMask
        if (smooth == null || smooth.size != count) {
            smooth = FloatArray(count)
            smoothedMask = smooth
        }
        var dilated = dilatedMask
        if (dilated == null || dilated.size != count) {
            dilated = FloatArray(count)
            dilatedMask = dilated
        }
        var outBytes = maskBytes
        if (outBytes == null || outBytes.capacity() != count) {
            outBytes = ByteBuffer.allocateDirect(count)
            maskBytes = outBytes
        }

        rawBuffer.rewind()
        val alpha = 0.48f
        val isFirst = maskVersion == 0L
        for (i in 0 until count) {
            val rawVal = rawBuffer.float.coerceIn(0f, 1f)
            smooth[i] = if (isFirst) rawVal else (alpha * rawVal + (1f - alpha) * smooth[i])
        }

        // Light 3x3 dilation + average blend to soften and preserve hair edges
        for (y in 0 until h) {
            val y0 = (y - 1).coerceAtLeast(0)
            val y1 = (y + 1).coerceAtMost(h - 1)
            val rowOffset = y * w
            for (x in 0 until w) {
                val x0 = (x - 1).coerceAtLeast(0)
                val x1 = (x + 1).coerceAtMost(w - 1)
                var maxV = 0f
                var sumV = 0f
                for (ny in y0..y1) {
                    val nRow = ny * w
                    for (nx in x0..x1) {
                        val v = smooth[nRow + nx]
                        if (v > maxV) maxV = v
                        sumV += v
                    }
                }
                val avgV = sumV / 9f
                // Blend dilated max and local average for smooth hair boundary
                dilated[rowOffset + x] = (0.35f * maxV + 0.65f * avgV).coerceIn(0f, 1f)
            }
        }

        outBytes.clear()
        for (i in 0 until count) {
            val byteVal = (dilated[i] * 255f).roundToInt().coerceIn(0, 255)
            outBytes.put(byteVal.toByte())
        }
        outBytes.flip()

        synchronized(maskLock) {
            latestMaskBuffer = outBytes
            latestMaskWidth = w
            latestMaskHeight = h
            maskVersion = SystemClock.elapsedRealtimeNanos()
        }
    }

    fun resetTemporalState() {
        synchronized(maskLock) {
            maskVersion = 0L
            latestMaskBuffer = null
        }
        smoothedMask = null
    }

    /**
     * Copies the latest mask into [dest] if newer than [lastUploadedVersion].
     * Returns the new version, or [lastUploadedVersion] if unchanged.
     */
    fun readLatestMaskIfNewer(
        lastUploadedVersion: Long,
        onMask: (buffer: ByteBuffer, width: Int, height: Int) -> Unit
    ): Long {
        synchronized(maskLock) {
            val buf = latestMaskBuffer ?: return lastUploadedVersion
            if (maskVersion == lastUploadedVersion || latestMaskWidth <= 0 || latestMaskHeight <= 0) {
                return lastUploadedVersion
            }
            buf.rewind()
            onMask(buf, latestMaskWidth, latestMaskHeight)
            return maskVersion
        }
    }

    fun release() {
        isClosed = true
        executor.execute {
            try {
                segmenter?.close()
            } catch (_: Throwable) {
            }
            segmenter = null
            inputBitmap?.recycle()
            inputBitmap = null
        }
        executor.shutdown()
    }
}
