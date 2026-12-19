package com.camxly.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single-request simultaneous capture from two rear cameras: one logical camera, two physical JPEG streams
 * in the same session and the same capture request. Needs a phone that exposes a logical
 * multi-camera with two back physical cameras. [start] reports why if it can't.
 */
class DualCapture(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camxly-dual").also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    /** Finds (logical id, two physical ids) or null. */
    fun plan(): Triple<String, String, String>? = runCatching {
        for (id in manager.cameraIdList) {
            val ch = manager.getCameraCharacteristics(id)
            if (ch.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
            val phys = ch.physicalCameraIds.toList()
            if (phys.size >= 2) return Triple(id, phys[0], phys[1])
        }
        null
    }.getOrNull()

    @SuppressLint("MissingPermission")
    fun start(done: (String) -> Unit) {
        val p = plan() ?: return done("This phone doesn't expose two rear cameras together")
        val (logical, a, b) = p
        val ids = listOf(a, b)
        val sizes = ids.map { id ->
            manager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
        }
        if (sizes.any { it == null }) return done("No JPEG size for one of the cameras")
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val saved = BooleanArray(2)
        val count = IntArray(2)
        var finished = false
        val readers = ids.indices.map { i ->
            ImageReader.newInstance(sizes[i]!!.width, sizes[i]!!.height, ImageFormat.JPEG, 3)
        }
        var dev: CameraDevice? = null
        var sess: CameraCaptureSession? = null
        fun finish(msg: String) {
            if (finished) return
            finished = true
            runCatching { sess?.stopRepeating() }
            runCatching { sess?.close() }
            runCatching { dev?.close() }
            readers.forEach { runCatching { it.close() } }
            main.post { done(msg) }
        }
        readers.forEachIndexed { i, r ->
            r.setOnImageAvailableListener({ rd ->
                val img: Image = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    count[i]++
                    if (count[i] >= 1 && !saved[i] && !finished) {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                        val cv = ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_${stamp}_dual${i + 1}.jpg")
                            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
                        }
                        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                        val written = try {
                            uri != null && context.contentResolver.openOutputStream(uri)?.use {
                                it.write(bytes)
                                it.flush()
                                true
                            } == true
                        } catch (_: Throwable) {
                            false
                        }

                        if (!written) {
                            uri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                            finish("Could not save JPEG from rear camera ${i + 1}")
                            return@setOnImageAvailableListener
                        }

                        saved[i] = true
                        if (saved.all { it }) {
                            finish("Saved both lenses together (${sizes[0]!!.width}x${sizes[0]!!.height} + ${sizes[1]!!.width}x${sizes[1]!!.height})")
                        }
                    }
                } finally { img.close() }
            }, handler)
        }
        handler.postDelayed({ finish("Timed out waiting for both cameras") }, 12000)
        try {
            manager.openCamera(logical, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    dev = camera
                    val outs = readers.mapIndexed { i, r ->
                        OutputConfiguration(r.surface).also { it.setPhysicalCameraId(ids[i]) }
                    }
                    camera.createCaptureSession(SessionConfiguration(
                        SessionConfiguration.SESSION_REGULAR, outs, { r -> handler.post(r) },
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                sess = s
                                val rb = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                                readers.forEach { rb.addTarget(it.surface) }
                                rb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                                rb.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                                runCatching { s.capture(rb.build(), null, handler) }
                                    .onFailure { finish("Capture failed: ${it.message}") }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                finish("This phone can't stream both cameras at once (session refused)")
                            }
                        }))
                }
                override fun onDisconnected(camera: CameraDevice) { finish("Camera disconnected") }
                override fun onError(camera: CameraDevice, error: Int) { finish("Camera error $error") }
            }, handler)
        } catch (t: Throwable) { finish("Could not open: ${t.message}") }
    }

    fun destroy() { thread.quitSafely() }
}
