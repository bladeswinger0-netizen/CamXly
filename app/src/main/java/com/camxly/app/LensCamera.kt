package com.camxly.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.graphics.YuvImage
import android.hardware.camera2.*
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
import java.io.ByteArrayOutputStream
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

    private fun applyBase(b: CaptureRequest.Builder, ch: CameraCharacteristics, route: Route?) {
        val af = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        if (af.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        if (route != null && route.kind == Kind.ZOOM && Build.VERSION.SDK_INT >= 30) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, route.zoom)
        }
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
        val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        val bytes = try {
            if (yuv) yuvToJpeg(img) else {
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            }
        } catch (t: Throwable) { null } finally { runCatching { img.close() } }
        if (bytes == null) { finishOne("Could not read the $tag frame"); return }
        // A frame arriving with no shot pending is a stray; drop it.
        if (saving <= 0) return
        worker.execute {
            val msg = runCatching { saveBytes(bytes, tag, if (yuv) orientation else -1) }.exceptionOrNull()?.message
            finishOne(msg?.let { "Save failed: $it" })
        }
    }

    private fun finishOne(error: String?) {
        var done = false
        synchronized(this) { saving -= 1; if (saving <= 0) { saving = 0; done = true } }
        if (error != null) addLog(error)
        if (!done) return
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

    private fun saveBytes(bytes: ByteArray, tag: String, exifOrientation: Int) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_${tag}_${stamp()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
        }
        val r = context.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("could not create file")
        try {
            r.openOutputStream(uri)!!.use { it.write(bytes) }
            if (exifOrientation >= 0) {
                val o = when (exifOrientation) {
                    90 -> ExifInterface.ORIENTATION_ROTATE_90
                    180 -> ExifInterface.ORIENTATION_ROTATE_180
                    270 -> ExifInterface.ORIENTATION_ROTATE_270
                    else -> ExifInterface.ORIENTATION_NORMAL
                }
                r.openFileDescriptor(uri, "rw")?.use { fd ->
                    val ex = ExifInterface(fd.fileDescriptor)
                    ex.setAttribute(ExifInterface.TAG_ORIENTATION, o.toString())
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

    private fun armShot(count: Int) {
        synchronized(this) { saving = count }
        val token = ++shotToken
        main.postDelayed({
            if (token == shotToken && busy) {
                synchronized(this) { saving = 0 }
                afterSingle = null
                busy = false
                status = "The capture timed out. See the report."
                addLog("Capture timed out")
            }
        }, 15000)
    }

    private fun abortShot(msg: String) {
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
        val dev = r.device ?: return
        val s = r.session ?: return
        val rd = r.reader ?: return
        busy = true
        status = "Capturing ${r.lens.label}…"
        armShot(1)
        handler.post {
            try {
                val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(rd.surface)
                applyBase(b, r.chars, r.route)
                b.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation(r.chars))
                s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureFailed(se: CameraCaptureSession, rq: CaptureRequest, f: CaptureFailure) {
                        abortShot("Capture failed (reason ${f.reason})")
                    }
                }, handler)
            } catch (t: Throwable) {
                abortShot("Capture error: ${t.javaClass.simpleName} ${t.message}")
            }
        }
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
