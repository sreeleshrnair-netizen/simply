package dev.simply.companion

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size

/**
 * Take one still photo with the back camera (framework Camera2, no deps).
 * Caller must hold the CAMERA runtime permission. Result is JPEG bytes.
 */
object CameraPhoto {

    fun capture(ctx: Context, onDone: (jpeg: ByteArray?) -> Unit) {
        val manager = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = pickBackCamera(manager)
        if (cameraId == null) { onDone(null); return }

        val thread = HandlerThread("simply-camera").apply { start() }
        val handler = Handler(thread.looper)
        var reader: ImageReader? = null
        var device: CameraDevice? = null
        var finished = false

        fun finish(bytes: ByteArray?) {
            if (finished) return
            finished = true
            try { device?.close() } catch (_: Exception) {}
            try { reader?.close() } catch (_: Exception) {}
            try { thread.quitSafely() } catch (_: Exception) {}
            onDone(bytes)
        }

        try {
            val chars = manager.getCameraCharacteristics(cameraId)
            @Suppress("UNCHECKED_CAST")
            val sizes = (chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList())
            val size: Size = sizes.maxByOrNull { it.width * it.height }
                ?: Size(1280, 960)

            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            reader = r
            r.setOnImageAvailableListener({ reader ->
                val image = reader.acquireLatestImage()
                if (image == null) { finish(null); return@setOnImageAvailableListener }
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    image.close()
                    finish(bytes)
                } catch (e: Exception) {
                    try { image.close() } catch (_: Exception) {}
                    finish(null)
                }
            }, handler)

            manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    device = camera
                    try {
                        @Suppress("DEPRECATION")
                        camera.createCaptureSession(
                            listOf(r.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(session: CameraCaptureSession) {
                                    try {
                                        val req = camera.createCaptureRequest(
                                            CameraDevice.TEMPLATE_STILL_CAPTURE
                                        ).apply {
                                            addTarget(r.surface)
                                            set(CaptureRequest.CONTROL_AF_MODE,
                                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                            set(CaptureRequest.JPEG_ORIENTATION, 0)
                                        }
                                        session.capture(req.build(), null, handler)
                                        // Failsafe if no frame ever arrives.
                                        handler.postDelayed({ finish(null) }, 8000)
                                    } catch (e: Exception) { finish(null) }
                                }
                                override fun onConfigureFailed(session: CameraCaptureSession) {
                                    finish(null)
                                }
                            }, handler)
                    } catch (e: Exception) { finish(null) }
                }
                override fun onDisconnected(camera: CameraDevice) { finish(null) }
                override fun onError(camera: CameraDevice, error: Int) { finish(null) }
            }, handler)
        } catch (e: Exception) {
            finish(null)
        }
    }

    private fun pickBackCamera(manager: CameraManager): String? {
        var first: String? = null
        for (id in manager.cameraIdList) {
            if (first == null) first = id
            val chars = manager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK) return id
        }
        return first
    }
}
