package com.litecam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

class CameraController(
    context: Context,
    private val onCameraConfigured: (width: Int, height: Int, sensorOrientation: Int, isFront: Boolean) -> Unit,
    private val onError: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val cameraThread = HandlerThread("LiteCam-Camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)

    private val generation = AtomicInteger(0)
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null

    @Volatile
    var isOpen: Boolean = false
        private set

    fun openCamera(
        useFront: Boolean,
        maxWidth: Int,
        targetSurface: Surface,
        surfaceTexture: SurfaceTexture
    ) {
        val gen = generation.incrementAndGet()
        cameraHandler.post {
            if (gen != generation.get()) return@post
            closeInternal()
            openInternal(gen, useFront, maxWidth, targetSurface, surfaceTexture)
        }
    }

    fun closeCamera() {
        generation.incrementAndGet()
        cameraHandler.post {
            closeInternal()
        }
    }

    private fun closeInternal() {
        isOpen = false
        try {
            captureSession?.close()
        } catch (_: Throwable) {
        }
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Throwable) {
        }
        cameraDevice = null
    }

    @SuppressLint("MissingPermission")
    private fun openInternal(
        gen: Int,
        useFront: Boolean,
        maxWidth: Int,
        targetSurface: Surface,
        surfaceTexture: SurfaceTexture
    ) {
        try {
            val targetFacing = if (useFront) {
                CameraMetadata.LENS_FACING_FRONT
            } else {
                CameraMetadata.LENS_FACING_BACK
            }
            val cameraId = findCameraId(targetFacing)
            if (cameraId == null) {
                onError("Requested ${if (useFront) "front" else "back"} camera not found")
                return
            }

            val characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val sensorOrientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION)
                ?: if (useFront) 270 else 90
            val streamMap = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = streamMap?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()
            val chosenSize = choose16By9Size(sizes, maxWidth)

            surfaceTexture.setDefaultBufferSize(chosenSize.width, chosenSize.height)
            onCameraConfigured(chosenSize.width, chosenSize.height, sensorOrientation, useFront)

            val fpsRange = pickFpsRange(characteristics)

            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (gen != generation.get()) {
                        try {
                            device.close()
                        } catch (_: Throwable) {
                        }
                        return
                    }
                    cameraDevice = device
                    createSession(gen, device, targetSurface, fpsRange)
                }

                override fun onDisconnected(device: CameraDevice) {
                    if (gen != generation.get()) {
                        try {
                            device.close()
                        } catch (_: Throwable) {
                        }
                        return
                    }
                    closeInternal()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    if (gen != generation.get()) {
                        try {
                            device.close()
                        } catch (_: Throwable) {
                        }
                        return
                    }
                    closeInternal()
                    onError("Camera2 device error ($error)")
                }
            }, cameraHandler)
        } catch (t: Throwable) {
            onError("Failed to open camera: ${t.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(
        gen: Int,
        device: CameraDevice,
        targetSurface: Surface,
        fpsRange: Range<Int>?
    ) {
        try {
            device.createCaptureSession(
                listOf(targetSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (gen != generation.get()) {
                            try {
                                session.close()
                            } catch (_: Throwable) {
                            }
                            return
                        }
                        captureSession = session
                        try {
                            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(targetSurface)
                                set(
                                    CaptureRequest.CONTROL_AF_MODE,
                                    CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                                )
                                set(
                                    CaptureRequest.CONTROL_MODE,
                                    CameraMetadata.CONTROL_MODE_AUTO
                                )
                                if (fpsRange != null) {
                                    set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                                }
                            }
                            session.setRepeatingRequest(builder.build(), null, cameraHandler)
                            isOpen = true
                        } catch (t: Throwable) {
                            onError("Camera repeating request failed: ${t.message}")
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (gen == generation.get()) {
                            onError("Camera capture session configuration failed")
                        }
                    }
                },
                cameraHandler
            )
        } catch (t: Throwable) {
            onError("Failed to create capture session: ${t.message}")
        }
    }

    private fun findCameraId(targetFacing: Int): String? {
        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing == targetFacing) return id
        }
        return cameraManager.cameraIdList.firstOrNull()
    }

    private fun choose16By9Size(sizes: Array<Size>, maxWidth: Int): Size {
        if (sizes.isEmpty()) return Size(1280, 720)
        val sixteenByNine = sizes.filter {
            it.width > it.height && abs(it.width.toDouble() / it.height - 16.0 / 9.0) < 0.025
        }
        val capped = sixteenByNine.filter { it.width <= maxWidth }
        if (capped.isNotEmpty()) {
            return capped.maxBy { it.width * it.height }
        }
        if (sixteenByNine.isNotEmpty()) {
            return sixteenByNine.minBy { abs(it.width - maxWidth) }
        }
        val cappedAny = sizes.filter { it.width <= maxWidth }
        if (cappedAny.isNotEmpty()) {
            return cappedAny.maxBy { it.width * it.height }
        }
        return sizes.maxBy { it.width * it.height }
    }

    private fun pickFpsRange(chars: CameraCharacteristics): Range<Int>? {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges
            .filter { it.upper == 30 }
            .maxByOrNull { it.lower }
            ?: ranges.filter { it.upper >= 30 }.minByOrNull { it.upper }
    }

    fun release() {
        closeCamera()
        cameraThread.quitSafely()
    }
}
