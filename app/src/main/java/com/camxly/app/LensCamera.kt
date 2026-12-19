package com.camxly.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.math.abs

/** How a lens is reached. */
private enum class Kind { DIRECT, ZOOM, PHYSICAL }

private data class Route(
    val kind: Kind,
    val openId: String,            // camera ID that is opened
    val physId: String? = null,    // physical stream ID (PHYSICAL)
    val zoom: Float = 1f,          // zoom ratio on a logical camera (ZOOM)
    val physPreview: Boolean = true,
) {
    fun text() = when (kind) {
        Kind.DIRECT -> "direct ID $openId"
        Kind.ZOOM -> "logical ID $openId at ${"%.2f".format(zoom)}×"
        Kind.PHYSICAL -> "physical $physId inside logical $openId" + if (physPreview) "" else " (preview from default lens)"
    }
}

private class Rig(val lens: LensInfo, val route: Route, val chars: CameraCharacteristics) {
    var device: CameraDevice? = null
    var session: CameraCaptureSession? = null
    var reader: ImageReader? = null
    var reader2: ImageReader? = null          // logical dual only: second physical stream
    var preview: Surface? = null
    var dummy: ImageReader? = null            // stand-in preview for the second concurrent camera
    var yuv = false
    var yuv2 = false
    fun close() {
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        runCatching { reader2?.close() }
        runCatching { dummy?.close() }
        runCatching { preview?.release() }
        preview = null
        session = null; device = null; reader = null; reader2 = null; dummy = null
    }
}

/**
 * Camera2 engine that can reach lenses CameraX does not show, by ID, by zoom on a logical
 * camera, or as a physical stream; and that can photograph two lenses at the same instant.
 */
class LensCamera(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camxly-lens").also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val exec = Executor { r -> handler.post(r) }
    private val chCache = java.util.concurrent.ConcurrentHashMap<String, CameraCharacteristics>()

    var status by mutableStateOf("Scanning lenses…")
    var busy by mutableStateOf(false)
    var scan by mutableStateOf<LensHub.Scan?>(null)
    var current by mutableStateOf<LensInfo?>(null)
    var secondLens by mutableStateOf<LensInfo?>(null)
    var dualMode by mutableStateOf(false)
    /** "" until decided, then a plain-words description of how the two lenses are captured. */
    var dualMethod by mutableStateOf("")
    var routeText by mutableStateOf("")
    var previewW by mutableStateOf(1440)
    var previewH by mutableStateOf(1080)
    var sensorOrientation by mutableStateOf(90)
    var log by mutableStateOf<List<String>>(emptyList())
    var onSaved: (() -> Unit)? = null
    /** Close-up controls. */
    var minFocus by mutableStateOf(0f)           // diopters; 0 = fixed focus
    var focusD by mutableStateOf<Float?>(null)   // manual focus in diopters, null = autofocus
    var frames by mutableStateOf(1)              // 1 = single, otherwise keep the sharpest of N
    var cropX by mutableStateOf(1f)              // 2 = true-pixel centre crop of the full-resolution frame
    var torch by mutableStateOf(false)
    @Volatile private var afRegion: MeteringRectangle? = null
    @Volatile private var focusLocked = false

    private class Burst(val n: Int, val crop: Float) { val frames = ArrayList<ByteArray>() }
    @Volatile private var burst: Burst? = null

    private enum class Method { NONE, LOGICAL, CONCURRENT, SEQUENTIAL }
    private var method = Method.NONE

    private var rig: Rig? = null
    private var rig2: Rig? = null
    private val devices = CopyOnWriteArrayList<CameraDevice>()
    @Volatile private var openGen = 0
    private var lastTexture: SurfaceTexture? = null
    @Volatile private var saving = 0
    @Volatile private var shotToken = 0
    private var afterSingle: (() -> Unit)? = null

    private fun addLog(s: String) { main.post { log = log + s } }

    private fun chars(id: String): CameraCharacteristics? =
        chCache[id] ?: runCatching { manager.getCameraCharacteristics(id) }.getOrNull()?.also { chCache[id] = it }

    fun scanLenses() {
        val s = LensHub.scan(context)
        main.post {
            scan = s
            log = s.notes
            status = if (s.lenses.isEmpty()) "No camera could be read. See the report." else "Ready"
        }
    }

    // ------------------------------------------------------------------ helpers
    private fun area(s: Size) = s.width.toLong() * s.height

    private fun pickSize(ch: CameraCharacteristics, fmt: Int, maxPx: Long): Size? =
        ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(fmt)
            ?.filter { area(it) <= maxPx }?.maxByOrNull { area(it) }

    private fun previewSizeFor(ch: CameraCharacteristics, ar: Float): Size? {
        val all = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(SurfaceTexture::class.java) ?: return null
        return all.filter { abs(it.width.toFloat() / it.height - ar) < 0.02f && it.width <= 1920 }
            .maxByOrNull { area(it) } ?: all.filter { it.width <= 1920 }.maxByOrNull { area(it) } ?: all.firstOrNull()
    }

    private fun routesFor(l: LensInfo, sc: LensHub.Scan): List<Route> {
        val r = ArrayList<Route>()
        r += Route(Kind.DIRECT, l.id)
        l.logicalParent?.let {
            r += Route(Kind.PHYSICAL, it, l.id, 1f, true)
            r += Route(Kind.PHYSICAL, it, l.id, 1f, false)
        }
        val z = sc.zoomLogical
        if (l.role == Role.ULTRAWIDE && !l.front && z != null) {
            r += Route(Kind.ZOOM, z.first, null, maxOf(z.second, l.zoomX.coerceAtLeast(0.1f)))
        }
        return r
    }

    private fun lockMode(ch: CameraCharacteristics): Int? {
        val af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        val minD = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        return when {
            minD >= 10f && af.contains(CameraMetadata.CONTROL_AF_MODE_MACRO) -> CameraMetadata.CONTROL_AF_MODE_MACRO
            af.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) -> CameraMetadata.CONTROL_AF_MODE_AUTO
            else -> null
        }
    }

    private fun applyBase(b: CaptureRequest.Builder, ch: CameraCharacteristics, route: Route?, still: Boolean = false) {
        val minD = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        val f = focusD
        val lock = lockMode(ch)
        if (f != null && minD > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, f.coerceIn(0f, minD))
        } else if (still && focusLocked && lock != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, lock)
            afRegion?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
        } else if (af.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            afRegion?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        if (torch && ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        }
        if (route != null && route.kind == Kind.ZOOM && Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, route.zoom)
        }
    }

    /** The camera's own best processing for stills, each only where the lens says it supports it. */
    private fun applyQuality(b: CaptureRequest.Builder, ch: CameraCharacteristics) {
        fun IntArray?.has(v: Int) = this?.contains(v) == true
        if (ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES).has(CameraMetadata.EDGE_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
        if (ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES).has(CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        if (ch.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES).has(CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
        if (ch.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES).has(CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY)
        if (ch.get(CameraCharacteristics.SHADING_AVAILABLE_MODES).has(CameraMetadata.SHADING_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY)
        // Straightens the stretched edges of the 0.5x ultrawide.
        if (ch.get(CameraCharacteristics.DISTORTION_CORRECTION_AVAILABLE_MODES).has(CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY))
            b.set(CaptureRequest.DISTORTION_CORRECTION_MODE, CameraMetadata.DISTORTION_CORRECTION_MODE_HIGH_QUALITY)
        if (ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION).has(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    // ------------------------------------------------------------------ single lens
    fun open(l: LensInfo, texture: SurfaceTexture, ready: (() -> Unit)? = null, keepDual: Boolean = false) {
        val gen = ++openGen
        closeInternal(resetBusy = !keepDual)
        current = l
        if (!keepDual) {
            dualMode = false
            method = Method.NONE
            dualMethod = ""
        }
        lastTexture = texture
        val sc = scan ?: run { status = "Lens scan not finished"; return }
        status = "Opening ${l.label}…"
        openRoute(l, texture, routesFor(l, sc), 0, gen, ready, "")
    }

    private fun nextRoute(l: LensInfo, texture: SurfaceTexture, routes: List<Route>, idx: Int, gen: Int, ready: (() -> Unit)?, why: String) {
        if (gen != openGen) return
        addLog("${l.label} via ${routes[idx].text()}: failed ($why)")
        rig?.close(); rig = null
        if (idx + 1 < routes.size) openRoute(l, texture, routes, idx + 1, gen, ready, why)
        else main.post { status = "${l.label}: cannot be opened by any route. $why. See the report." }
    }

    private fun openRoute(l: LensInfo, texture: SurfaceTexture, routes: List<Route>, idx: Int, gen: Int, ready: (() -> Unit)?, prevWhy: String) {
        if (gen != openGen) return
        val route = routes[idx]
        main.post { status = "Opening ${l.label} (${route.text()})…" }
        val openCh = chars(route.openId)
        val capCh = chars(route.physId ?: route.openId)
        if (openCh == null || capCh == null) { nextRoute(l, texture, routes, idx, gen, ready, "no characteristics"); return }
        val jpeg = pickSize(capCh, ImageFormat.JPEG, Long.MAX_VALUE)
        if (jpeg == null) { nextRoute(l, texture, routes, idx, gen, ready, "no JPEG output"); return }
        val prevCh = if (route.kind == Kind.PHYSICAL && route.physPreview) capCh else openCh
        val prev = previewSizeFor(prevCh, jpeg.width.toFloat() / jpeg.height)
        if (prev == null) { nextRoute(l, texture, routes, idx, gen, ready, "no preview size"); return }
        val r = Rig(l, route, capCh)
        rig = r
        sensorOrientation = capCh.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        previewW = prev.width; previewH = prev.height
        routeText = route.text()
        minFocus = capCh.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        afRegion = null; focusLocked = false
        if (minFocus <= 0f) focusD = null
        texture.setDefaultBufferSize(prev.width, prev.height)
        val ps = Surface(texture)
        r.preview = ps
        val rd = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2)
        rd.setOnImageAvailableListener({ x -> onImage(x, l.tag, false, sensorOrientation) }, handler)
        r.reader = rd
        try {
            manager.openCamera(route.openId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != openGen) { camera.close(); return }
                    r.device = camera; devices += camera
                    val po = OutputConfiguration(ps)
                    val ro = OutputConfiguration(rd.surface)
                    if (route.kind == Kind.PHYSICAL) {
                        if (route.physPreview) po.setPhysicalCameraId(route.physId)
                        ro.setPhysicalCameraId(route.physId)
                    }
                    val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(po, ro), exec,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (gen != openGen) { s.close(); return }
                                r.session = s
                                startPreview(r)
                                main.post { status = "Ready · ${l.label}"; }
                                ready?.let { cb -> main.post { cb() } }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                runCatching { camera.close() }
                                nextRoute(l, texture, routes, idx, gen, ready, "session configuration refused")
                            }
                        })
                    try { camera.createCaptureSession(cfg) }
                    catch (t: Throwable) {
                        runCatching { camera.close() }
                        nextRoute(l, texture, routes, idx, gen, ready, "${t.javaClass.simpleName}: ${t.message}")
                    }
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); devices.remove(camera) }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close(); devices.remove(camera)
                    nextRoute(l, texture, routes, idx, gen, ready, "camera error $error")
                }
            }, handler)
        } catch (t: Throwable) {
            nextRoute(l, texture, routes, idx, gen, ready, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun startPreview(r: Rig) {
        val dev = r.device ?: return
        val s = r.session ?: return
        val ps = if (r.dummy != null) r.dummy!!.surface else r.preview ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applyBase(b, r.chars, r.route)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (t: Throwable) {
            main.post { status = "Preview error: ${t.message}" }
        }
    }

    // ------------------------------------------------------------------ saving
    private fun onImage(reader: ImageReader, tag: String, yuv: Boolean, orientation: Int) {
        while (true) {
            val img = try { reader.acquireNextImage() } catch (_: Throwable) { null } ?: return
            val bytes = try {
                if (yuv) yuvToJpeg(img) else {
                    val buf = img.planes[0].buffer
                    ByteArray(buf.remaining()).also { buf.get(it) }
                }
            } catch (t: Throwable) { null } finally { runCatching { img.close() } }
            if (bytes == null) { finishOne("Could not read the $tag frame"); continue }
            // A frame arriving with no shot pending is a stray; drop it.
            if (saving <= 0) continue
            val bu = burst
            if (bu != null) {
                var ready = false
                synchronized(bu) { bu.frames += bytes; ready = bu.frames.size >= bu.n }
                if (ready) {
                    burst = null
                    worker.execute { develop(bu, tag, orientation, yuv) }
                }
            } else {
                worker.execute {
                    val msg = runCatching { saveBytes(bytes, tag, orientation, yuv) }.exceptionOrNull()?.message
                    finishOne(msg?.let { "Save failed: $it" })
                }
            }
        }
    }

    /** Burst finished: keep the sharpest frame, crop it if 2x was asked for, and save it. */
    private fun develop(bu: Burst, tag: String, orientation: Int, yuv: Boolean) {
        val err = runCatching {
            var best = 0
            if (bu.frames.size > 1) {
                var bestScore = -1.0
                bu.frames.forEachIndexed { i, fr ->
                    val sc = sharpness(fr)
                    if (sc > bestScore) { bestScore = sc; best = i }
                }
            }
            var bytes = bu.frames[best]
            var deg = orientation
            var force = yuv
            if (bu.crop > 1f) {
                val tagged = exifDegrees(bytes)
                bytes = cropCenter(bytes, bu.crop)
                if (tagged >= 0) deg = tagged
                force = true
            }
            val name = tag + (if (bu.crop > 1f) "_2x" else "") + (if (bu.n > 1) "_best${bu.n}" else "")
            saveBytes(bytes, name, deg, force)
        }.exceptionOrNull()
        bu.frames.clear()
        finishOne(err?.let { "Save failed: ${it.message ?: it.javaClass.simpleName}" })
    }

    private fun exifDegrees(bytes: ByteArray): Int = runCatching {
        when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            ExifInterface.ORIENTATION_NORMAL -> 0
            else -> -1
        }
    }.getOrDefault(-1)

    /** True-pixel centre crop of the full-resolution frame: real sensor detail, no upscaling. */
    private fun cropCenter(bytes: ByteArray, factor: Float): ByteArray {
        val dec = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false)
        try {
            val w = dec.width
            val h = dec.height
            val cw = (w / factor).toInt() and 1.inv()
            val chh = (h / factor).toInt() and 1.inv()
            val x0 = (w - cw) / 2
            val y0 = (h - chh) / 2
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val bmp = dec.decodeRegion(Rect(x0, y0, x0 + cw, y0 + chh), opts)
            val out = ByteArrayOutputStream(cw * chh / 4)
            bmp.compress(Bitmap.CompressFormat.JPEG, 98, out)
            bmp.recycle()
            return out.toByteArray()
        } finally {
            dec.recycle()
        }
    }

    /** Laplacian energy of the centre of a downsampled frame; higher is sharper. */
    private fun sharpness(bytes: ByteArray): Double {
        val o = BitmapFactory.Options().apply { inSampleSize = 4 }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o) ?: return 0.0
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        fun l(x: Int, y: Int): Int {
            val c = px[y * w + x]
            return ((c shr 16 and 255) * 3 + (c shr 8 and 255) * 6 + (c and 255)) / 10
        }
        var sum = 0.0
        var n = 0
        for (y in maxOf(1, h / 5) until minOf(h - 1, h * 4 / 5)) for (x in maxOf(1, w / 5) until minOf(w - 1, w * 4 / 5)) {
            val lap = 4 * l(x, y) - l(x - 1, y) - l(x + 1, y) - l(x, y - 1) - l(x, y + 1)
            sum += lap.toDouble() * lap
            n++
        }
        return if (n == 0) 0.0 else sum / n
    }

    private fun finishOne(error: String?) {
        var done = false
        synchronized(this) { saving -= 1; if (saving <= 0) { saving = 0; done = true } }
        if (error != null) addLog(error)
        if (!done) return
        burst = null
        shotToken++
        val hook = afterSingle
        afterSingle = null
        main.post {
            if (hook != null && error == null) {
                hook()
            } else {
                busy = false
                status = error ?: if (dualMode) "Saved both lenses ✓ ($dualMethod)" else "Saved ✓"
                onSaved?.invoke()
            }
        }
    }

    private fun saveBytes(bytes: ByteArray, tag: String, sensorDeg: Int, yuv: Boolean) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_${tag}_${stamp()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
        }
        // Physical streams often ignore JPEG_ORIENTATION, so the pixels come out sideways with no
        // rotation tag. Detect that (landscape pixels, no usable tag) and write the tag ourselves.
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        val landscape = o.outWidth > o.outHeight
        val r = context.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("could not create file")
        try {
            r.openOutputStream(uri)!!.use { it.write(bytes) }
            r.openFileDescriptor(uri, "rw")?.use { fd ->
                val ex = ExifInterface(fd.fileDescriptor)
                val cur = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED)
                val untagged = cur == ExifInterface.ORIENTATION_UNDEFINED || cur == ExifInterface.ORIENTATION_NORMAL
                if (yuv || (untagged && landscape)) {
                    val t = when (sensorDeg) {
                        90 -> ExifInterface.ORIENTATION_ROTATE_90
                        180 -> ExifInterface.ORIENTATION_ROTATE_180
                        270 -> ExifInterface.ORIENTATION_ROTATE_270
                        else -> ExifInterface.ORIENTATION_NORMAL
                    }
                    ex.setAttribute(ExifInterface.TAG_ORIENTATION, t.toString())
                    ex.saveAttributes()
                }
            }
        } catch (t: Throwable) {
            r.delete(uri, null, null)
            throw t
        }
    }

    private fun yuvToJpeg(img: Image): ByteArray {
        val w = img.width
        val h = img.height
        val nv = ByteArray(w * h * 3 / 2)
        val yp = img.planes[0]
        val yb = yp.buffer
        var pos = 0
        for (row in 0 until h) {
            val base = row * yp.rowStride
            for (col in 0 until w) nv[pos++] = yb.get(base + col * yp.pixelStride)
        }
        val up = img.planes[1]
        val vp = img.planes[2]
        val ub = up.buffer
        val vb = vp.buffer
        for (row in 0 until h / 2) for (col in 0 until w / 2) {
            nv[pos++] = vb.get(row * vp.rowStride + col * vp.pixelStride)
            nv[pos++] = ub.get(row * up.rowStride + col * up.pixelStride)
        }
        val out = ByteArrayOutputStream(w * h / 3)
        YuvImage(nv, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), 97, out)
        return out.toByteArray()
    }

    private fun jpegOrientation(ch: CameraCharacteristics) = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90

    private fun armShot(count: Int, timeoutMs: Long = 15000L) {
        synchronized(this) { saving = count }
        val token = ++shotToken
        main.postDelayed({
            if (token == shotToken && busy) {
                synchronized(this) { saving = 0 }
                burst = null
                afterSingle = null
                busy = false
                status = "The capture timed out. See the report."
                addLog("Capture timed out")
            }
        }, timeoutMs)
    }

    private fun abortShot(msg: String) {
        burst = null
        focusLocked = false
        synchronized(this) { saving = 0 }
        shotToken++
        afterSingle = null
        addLog(msg)
        main.post { busy = false; status = msg }
    }

    // ------------------------------------------------------------------ single shot
    fun shootSingle(force: Boolean = false) {
        if (busy && !force) return
        val r = rig ?: return
        val n = if (dualMode) 1 else frames.coerceIn(1, 8)
        val crop = if (dualMode) 1f else cropX
        busy = true
        status = "Focusing…"
        armShot(1, 15000L + n * 4000L)
        burst = if (n > 1 || crop > 1f) Burst(n, crop) else null
        lockFocus(r) { fireStills(r, n) }
    }

    private fun fireStills(r: Rig, n: Int) {
        val dev = r.device ?: return abortShot("Camera closed")
        val s = r.session ?: return abortShot("Camera closed")
        val rd = r.reader ?: return abortShot("Camera closed")
        main.post { status = if (n > 1) "Capturing $n frames, hold still…" else "Capturing ${r.lens.label}…" }
        try {
            val reqs = List(n) {
                dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rd.surface)
                    applyBase(this, r.chars, r.route, true)
                    applyQuality(this, r.chars)
                    set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(r.chars))
                }.build()
            }
            val cb = object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(se: CameraCaptureSession, rq: CaptureRequest, f: CaptureFailure) {
                    abortShot("Capture failed (reason ${f.reason})")
                }
                override fun onCaptureSequenceCompleted(se: CameraCaptureSession, id: Int, frame: Long) {
                    focusLocked = false
                    startPreview(r)
                }
            }
            if (n == 1) s.capture(reqs[0], cb, handler) else s.captureBurst(reqs, cb, handler)
        } catch (t: Throwable) {
            abortShot("Capture error: ${t.javaClass.simpleName} ${t.message}")
        }
    }

    /** Runs a real autofocus pass (macro mode on the close-focus lens) and waits for it to lock. */
    private fun lockFocus(r: Rig, done: () -> Unit) {
        if (focusD != null) { handler.post(done); return }
        val dev = r.device
        val s = r.session
        val ps = if (r.dummy != null) r.dummy!!.surface else r.preview
        val mode = lockMode(r.chars)
        if (dev == null || s == null || ps == null || mode == null) { handler.post(done); return }
        val fired = AtomicBoolean(false)
        fun finish() {
            if (fired.compareAndSet(false, true)) { focusLocked = true; done() }
        }
        val watcher = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(se: CameraCaptureSession, rq: CaptureRequest, result: TotalCaptureResult) {
                val st = result.get(CaptureResult.CONTROL_AF_STATE)
                if (st == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || st == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) finish()
            }
        }
        try {
            fun req(trigger: Boolean): CaptureRequest {
                val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.addTarget(ps)
                applyBase(b, r.chars, r.route)
                b.set(CaptureRequest.CONTROL_AF_MODE, mode)
                afRegion?.let { b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(it)) }
                if (trigger) b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                return b.build()
            }
            s.capture(req(true), watcher, handler)
            s.setRepeatingRequest(req(false), watcher, handler)
        } catch (t: Throwable) {
            finish()
            return
        }
        handler.postDelayed({ finish() }, 2500)
    }

    /** nx, ny: 0..1 on the visible (upright) preview. */
    fun tapFocus(nx: Float, ny: Float) {
        val r = rig ?: return
        if (dualMode || busy) return
        val ch = r.chars
        if ((ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) < 1 || r.route.kind == Kind.ZOOM) return
        val active: Rect = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        focusD = null
        val z = cropX.coerceAtLeast(1f)
        var u = 0.5f + (nx - 0.5f) / z
        val v = 0.5f + (ny - 0.5f) / z
        if (r.lens.front) u = 1f - u
        val (sx, sy) = when (sensorOrientation) {
            90 -> v to (1f - u)
            270 -> (1f - v) to u
            180 -> (1f - u) to (1f - v)
            else -> u to v
        }
        val half = (active.width() * 0.06f).toInt()
        val cx = active.left + (sx.coerceIn(0f, 1f) * active.width()).toInt()
        val cy = active.top + (sy.coerceIn(0f, 1f) * active.height()).toInt()
        afRegion = MeteringRectangle(
            (cx - half).coerceIn(active.left, active.right - 2 * half),
            (cy - half).coerceIn(active.top, active.bottom - 2 * half),
            2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1
        )
        status = "Focusing…"
        handler.post {
            lockFocus(r) { focusLocked = false; startPreview(r); main.post { status = "Focused · ${r.lens.label}" } }
        }
    }

    fun setManualFocus(d: Float?) {
        focusD = d
        rig?.let { r -> handler.post { startPreview(r) } }
    }

    fun toggleTorch() {
        torch = !torch
        rig?.let { r -> handler.post { startPreview(r) } }
    }

    // ------------------------------------------------------------------ dual: enter
    /**
     * Prepares two-lens capture. Order of attempts:
     * 1) one logical camera with the two lenses as physical streams (really the same instant),
     * 2) two cameras opened together through Android's concurrent-camera list (within a few ms),
     * 3) one lens after the other.
     */
    fun enterDual(a: LensInfo, b: LensInfo, texture: SurfaceTexture) {
        val gen = ++openGen
        closeInternal()
        current = a
        secondLens = b
        dualMode = true
        method = Method.NONE
        dualMethod = ""
        lastTexture = texture
        val sc = scan ?: run { status = "Lens scan not finished"; return }
        status = "Testing simultaneous capture…"
        val lg = sc.logicalFor(a.id, b.id)
        // The blueprint opens logical ID 0 and binds both lenses by ID even when the physical
        // list does not name them, so try that too before giving up on Tier 1.
        val guess = lg ?: sc.logicals.keys.firstOrNull() ?: sc.backs().firstOrNull { it.id == "0" }?.id
        if (guess == null) {
            addLog("Dual: no logical camera to bind both lenses to")
            tryConcurrent(a, b, texture, gen)
        } else {
            if (lg == null) addLog("Dual: no logical camera lists ${a.id} and ${b.id}; trying logical $guess anyway")
            openLogical(a, b, guess, texture, gen)
        }
    }

    private class Att(val fmt: Int, val maxPx: Long, val text: String)
    private val attempts = listOf(
        Att(ImageFormat.JPEG, Long.MAX_VALUE, "JPEG full size"),
        Att(ImageFormat.JPEG, 12_000_000L, "JPEG 12 MP"),
        Att(ImageFormat.YUV_420_888, 12_000_000L, "YUV 12 MP"),
        Att(ImageFormat.YUV_420_888, 4_000_000L, "YUV 4 MP"),
    )

    @SuppressLint("MissingPermission")
    private fun openLogical(a: LensInfo, b: LensInfo, lg: String, texture: SurfaceTexture, gen: Int) {
        val chL = chars(lg)
        if (chL == null) { addLog("Dual: logical $lg unreadable"); tryConcurrent(a, b, texture, gen); return }
        val r = Rig(a, Route(Kind.DIRECT, lg), chL)
        rig = r
        try {
            manager.openCamera(lg, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != openGen) { camera.close(); return }
                    r.device = camera; devices += camera
                    attemptLogical(camera, r, a, b, lg, texture, gen, 0)
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); devices.remove(camera) }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close(); devices.remove(camera)
                    addLog("Dual: logical $lg error $error")
                    if (gen == openGen) { rig = null; tryConcurrent(a, b, texture, gen) }
                }
            }, handler)
        } catch (t: Throwable) {
            addLog("Dual: logical $lg open failed: ${t.message}")
            rig = null
            tryConcurrent(a, b, texture, gen)
        }
    }

    private fun attemptLogical(dev: CameraDevice, r: Rig, a: LensInfo, b: LensInfo, lg: String, texture: SurfaceTexture, gen: Int, idx: Int) {
        if (gen != openGen) return
        if (idx >= attempts.size) {
            addLog("Dual: the logical camera refused every two-stream combination")
            runCatching { dev.close() }; devices.remove(dev); rig = null
            tryConcurrent(a, b, texture, gen)
            return
        }
        val at = attempts[idx]
        val chA = chars(a.id)
        val chB = chars(b.id)
        if (chA == null || chB == null) { attemptLogical(dev, r, a, b, lg, texture, gen, idx + 1); return }
        val sa = pickSize(chA, at.fmt, at.maxPx)
        val sb = pickSize(chB, at.fmt, at.maxPx)
        val prev = previewSizeFor(r.chars, 4f / 3f)
        if (sa == null || sb == null || prev == null) { attemptLogical(dev, r, a, b, lg, texture, gen, idx + 1); return }
        val yuv = at.fmt == ImageFormat.YUV_420_888
        val ra = ImageReader.newInstance(sa.width, sa.height, at.fmt, 1)
        val rb = ImageReader.newInstance(sb.width, sb.height, at.fmt, 1)
        val oa = jpegOrientation(chA)
        val ob = jpegOrientation(chB)
        ra.setOnImageAvailableListener({ x -> onImage(x, a.tag, yuv, oa) }, handler)
        rb.setOnImageAvailableListener({ x -> onImage(x, b.tag, yuv, ob) }, handler)
        texture.setDefaultBufferSize(prev.width, prev.height)
        previewW = prev.width; previewH = prev.height
        sensorOrientation = r.chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val ps = r.preview ?: Surface(texture).also { r.preview = it }
        val po = OutputConfiguration(ps)
        val oca = OutputConfiguration(ra.surface).also { it.setPhysicalCameraId(a.id) }
        val ocb = OutputConfiguration(rb.surface).also { it.setPhysicalCameraId(b.id) }
        val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(po, oca, ocb), exec,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != openGen) { s.close(); ra.close(); rb.close(); return }
                    r.session = s; r.reader = ra; r.reader2 = rb; r.yuv = yuv
                    method = Method.LOGICAL
                    startPreview(r)
                    dualMethod = "Tier 1 · same instant, one logical camera, ${at.text}"
                    routeText = "logical $lg → ${a.id} + ${b.id}"
                    addLog("Dual: simultaneous via logical $lg (${at.text}: ${sa.width}x${sa.height} + ${sb.width}x${sb.height})")
                    main.post { status = "Ready · both lenses at once · preview shows the phone's default lens" }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    addLog("Dual: logical $lg refused ${at.text}")
                    runCatching { ra.close(); rb.close() }
                    attemptLogical(dev, r, a, b, lg, texture, gen, idx + 1)
                }
            })
        val supported = try { dev.isSessionConfigurationSupported(cfg) } catch (_: Throwable) { true }
        if (!supported) {
            addLog("Dual: logical $lg does not support ${at.text}")
            runCatching { ra.close(); rb.close() }
            attemptLogical(dev, r, a, b, lg, texture, gen, idx + 1)
            return
        }
        try { dev.createCaptureSession(cfg) }
        catch (t: Throwable) {
            addLog("Dual: ${at.text} threw ${t.javaClass.simpleName}: ${t.message}")
            runCatching { ra.close(); rb.close() }
            attemptLogical(dev, r, a, b, lg, texture, gen, idx + 1)
        }
    }

    // ------------------------------------------------------------------ dual: concurrent cameras
    private fun tryConcurrent(a: LensInfo, b: LensInfo, texture: SurfaceTexture, gen: Int) {
        if (gen != openGen) return
        val sc = scan
        val ok = Build.VERSION.SDK_INT >= 30 && sc != null && sc.concurrentOk(a.id, b.id)
        if (!ok) {
            addLog("Dual: Android does not list ${a.id} + ${b.id} as a concurrent pair")
            fallbackSequential(a, b, texture, gen)
            return
        }
        val cap = 3_700_000L // concurrent streams are only guaranteed up to about 1440p
        openConcurrentRig(a, texture, null, cap, gen, { ra ->
            if (gen != openGen) { ra.close(); return@openConcurrentRig }
            rig = ra
            openConcurrentRig(b, null, ra, cap, gen, { rb ->
                if (gen != openGen) { rb.close(); return@openConcurrentRig }
                rig2 = rb
                method = Method.CONCURRENT
                dualMethod = "Tier 2 · two cameras together, a few ms apart, up to 1440p"
                routeText = "concurrent ${a.id} + ${b.id}"
                addLog("Dual: concurrent cameras ${a.id} + ${b.id} are open")
                startPreview(ra); startPreview(rb)
                main.post { status = "Ready · both lenses together (up to 1440p each)" }
            }, { why -> concurrentFailed(a, b, texture, gen, why) })
        }, { why -> concurrentFailed(a, b, texture, gen, why) })
    }

    private fun concurrentFailed(a: LensInfo, b: LensInfo, texture: SurfaceTexture, gen: Int, why: String) {
        if (gen != openGen) return
        addLog("Dual: concurrent open failed ($why)")
        rig?.close(); rig = null
        rig2?.close(); rig2 = null
        fallbackSequential(a, b, texture, gen)
    }

    @SuppressLint("MissingPermission")
    private fun openConcurrentRig(
        l: LensInfo, texture: SurfaceTexture?, owner: Rig?, capPx: Long, gen: Int,
        onOk: (Rig) -> Unit, onFail: (String) -> Unit,
    ) {
        val ch = chars(l.id) ?: run { onFail("no characteristics for ${l.id}"); return }
        val jpeg = pickSize(ch, ImageFormat.JPEG, capPx) ?: run { onFail("no JPEG size for ${l.id}"); return }
        val r = Rig(l, Route(Kind.DIRECT, l.id), ch)
        val rd = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2)
        val orient = jpegOrientation(ch)
        rd.setOnImageAvailableListener({ x -> onImage(x, l.tag, false, orient) }, handler)
        r.reader = rd
        if (texture != null) {
            val prev = previewSizeFor(ch, jpeg.width.toFloat() / jpeg.height)
            if (prev == null) { rd.close(); onFail("no preview size for ${l.id}"); return }
            texture.setDefaultBufferSize(prev.width, prev.height)
            previewW = prev.width; previewH = prev.height
            sensorOrientation = orient
            r.preview = Surface(texture)
        } else {
            val ys = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width <= 1280 }?.maxByOrNull { area(it) }
            if (ys == null) { rd.close(); onFail("no YUV size for ${l.id}"); return }
            val d = ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 2)
            d.setOnImageAvailableListener({ x -> runCatching { x.acquireLatestImage()?.close() } }, handler)
            r.dummy = d
        }
        try {
            manager.openCamera(l.id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != openGen) { camera.close(); r.close(); return }
                    r.device = camera; devices += camera
                    val ps = r.preview ?: r.dummy!!.surface
                    val cfg = SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                        listOf(OutputConfiguration(ps), OutputConfiguration(rd.surface)), exec,
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                if (gen != openGen) { s.close(); return }
                                r.session = s
                                onOk(r)
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) { r.close(); onFail("session refused on ${l.id}") }
                        })
                    try { camera.createCaptureSession(cfg) }
                    catch (t: Throwable) { r.close(); onFail("${t.javaClass.simpleName}: ${t.message}") }
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); devices.remove(camera) }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close(); devices.remove(camera); r.close()
                    onFail("camera ${l.id} error $error")
                }
            }, handler)
        } catch (t: Throwable) {
            r.close()
            onFail("${t.javaClass.simpleName}: ${t.message}")
        }
    }

    // ------------------------------------------------------------------ dual: one after the other
    private fun fallbackSequential(a: LensInfo, b: LensInfo, texture: SurfaceTexture, gen: Int) {
        if (gen != openGen) return
        addLog("Dual: falling back to one lens after the other")
        method = Method.SEQUENTIAL
        dualMode = true
        secondLens = b
        dualMethod = "Tier 3 · one lens after the other (this phone does not allow both at once)"
        open(a, texture, null, keepDual = true)
    }

    // ------------------------------------------------------------------ dual: shoot
    fun shootDual() {
        if (busy) return
        val a = current ?: return
        val b = secondLens ?: return
        when (method) {
            Method.LOGICAL -> shootLogical(a, b)
            Method.CONCURRENT -> shootConcurrent()
            Method.SEQUENTIAL -> shootSequential(a, b)
            Method.NONE -> status = "Dual mode is still starting"
        }
    }

    private fun shootLogical(a: LensInfo, b: LensInfo) {
        val r = rig ?: return
        val dev = r.device ?: return
        val s = r.session ?: return
        val ra = r.reader ?: return
        val rb = r.reader2 ?: return
        busy = true
        status = "Capturing both lenses…"
        armShot(2)
        handler.post {
            try {
                val bld = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                bld.addTarget(ra.surface)
                bld.addTarget(rb.surface)
                applyBase(bld, r.chars, null)
                applyQuality(bld, chars(a.id) ?: r.chars)
                bld.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                bld.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(chars(a.id) ?: r.chars))
                s.capture(bld.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(se: CameraCaptureSession, rq: CaptureRequest, f: CaptureFailure) {
                        abortShot("Dual capture failed (reason ${f.reason})")
                    }
                }, handler)
            } catch (t: Throwable) {
                abortShot("Dual capture error: ${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    private fun shootConcurrent() {
        val ra = rig ?: return
        val rb = rig2 ?: return
        busy = true
        status = "Capturing both lenses…"
        armShot(2)
        handler.post {
            try {
                fun req(r: Rig): CaptureRequest {
                    val bld = r.device!!.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                    bld.addTarget(r.reader!!.surface)
                    applyBase(bld, r.chars, r.route)
                    applyQuality(bld, r.chars)
                    bld.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                    bld.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(r.chars))
                    return bld.build()
                }
                // Build both first so the two capture() calls go out back to back.
                val qa = req(ra)
                val qb = req(rb)
                val cb = object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(se: CameraCaptureSession, rq: CaptureRequest, f: CaptureFailure) {
                        abortShot("Dual capture failed (reason ${f.reason})")
                    }
                }
                ra.session!!.capture(qa, cb, handler)
                rb.session!!.capture(qb, cb, handler)
            } catch (t: Throwable) {
                abortShot("Dual capture error: ${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    private fun shootSequential(a: LensInfo, b: LensInfo) {
        val tex = lastTexture ?: return
        if (busy) return
        // Shot 1 on lens A; then switch to lens B, let it focus, shoot again, and go back to A.
        afterSingle = {
            status = "Switching to ${b.label}…"
            open(b, tex, {
                main.postDelayed({
                    afterSingle = {
                        status = "Returning to ${a.label}…"
                        open(a, tex, {
                            busy = false
                            status = "Saved both lenses ✓ (one after the other)"
                            onSaved?.invoke()
                        }, keepDual = true)
                    }
                    shootSingle(force = true)
                }, 900)
            }, keepDual = true)
        }
        shootSingle()
    }

    // ------------------------------------------------------------------ lifecycle
    private fun closeInternal(resetBusy: Boolean = true) {
        runCatching { rig?.close() }
        runCatching { rig2?.close() }
        rig = null; rig2 = null
        devices.forEach { runCatching { it.close() } }
        devices.clear()
        synchronized(this) { saving = 0 }
        shotToken++
        if (resetBusy) busy = false
    }

    fun close() {
        openGen++
        afterSingle = null
        closeInternal()
    }

    fun destroy() {
        close()
        thread.quitSafely()
        worker.shutdown()
    }
}
