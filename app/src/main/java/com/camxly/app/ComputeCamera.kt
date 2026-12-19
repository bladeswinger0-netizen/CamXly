package com.camxly.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.MediaStore
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.exifinterface.media.ExifInterface
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lens routing from the Edge70Cam blueprint. Camera IDs "0", "1" and "2" are opened directly,
 * including the ID that getCameraIdList() does not report.
 */
enum class Lens(val label: String, val id: String, val crop: Float, val floorNs: Long, val front: Boolean = false) {
    WIDE("0.5×", "2", 1f, 10_000_000L),
    MACRO("Macro", "2", 1f, 6_250_000L),
    MAIN("1×", "0", 1f, 10_000_000L),
    ZOOM2("2×", "0", 2f, 6_250_000L),
    SELFIE("Selfie", "1", 1f, 10_000_000L, true),
}

/** Direct Camera2 capture engine: preview + RAW_SENSOR burst handed to the native merge. */
class ComputeCamera(private val context: Context) {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camxly-cam2").also { it.start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = Any()

    // UI state
    var status by mutableStateOf("Starting…")
    var busy by mutableStateOf(false)
    var lens by mutableStateOf(Lens.MAIN)
    var available by mutableStateOf<Map<Lens, Boolean>>(emptyMap())
    var notes by mutableStateOf<List<String>>(emptyList())
    var minFocus by mutableStateOf(0f)
    var sensorOrientation by mutableStateOf(90)
    var previewW by mutableStateOf(1440)
    var previewH by mutableStateOf(1080)
    var evUser by mutableStateOf(0f)
    var focus by mutableStateOf<Float?>(null)
    var mirrorSelfie = true
    var onSaved: (() -> Unit)? = null

    private val charCache = HashMap<String, CameraCharacteristics>()
    /** Lens -> the camera ID that actually worked on this phone (the blueprint ID unless it failed). */
    private val resolved = HashMap<Lens, String>()
    private fun idOf(l: Lens) = resolved[l] ?: l.id
    private var chars: CameraCharacteristics? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var openGen = 0

    @Volatile private var lastExp: Long? = null
    @Volatile private var lastIso: Int? = null
    @Volatile private var lastFocus: Float? = null

    private val pendingImages = ArrayList<Image>()
    private val pendingResults = ArrayList<TotalCaptureResult>()
    private var expected = 0

    var peaking = false
    var zebra = false

    private fun characteristicsOf(id: String): CameraCharacteristics =
        charCache.getOrPut(id) { manager.getCameraCharacteristics(id) }

    private fun rawCapable(ch: CameraCharacteristics): Boolean {
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
        if (!caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) return false
        val sizes = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)
        return sizes != null && sizes.isNotEmpty()
    }

    /** Finds which blueprint lenses can really be opened for RAW on this phone, and why not. */
    fun probe() {
        val av = LinkedHashMap<Lens, Boolean>()
        val n = ArrayList<String>()
        val scan = runCatching { LensHub.scan(context) }.getOrNull()
        n += "Camera IDs reported by Android: ${runCatching { manager.cameraIdList.joinToString(", ") }.getOrDefault("?")}"
        if (scan != null) n += scan.notes
        fun alternatives(l: Lens): List<String> {
            val ls = scan?.lenses.orEmpty()
            return when (l) {
                Lens.WIDE, Lens.MACRO -> ls.filter { !it.front && it.role == Role.ULTRAWIDE }
                Lens.MAIN, Lens.ZOOM2 -> ls.filter { it.role == Role.MAIN }
                Lens.SELFIE -> ls.filter { it.front }
            }.map { it.id }
        }
        resolved.clear()
        for (l in Lens.entries) {
            val tried = (listOf(l.id) + alternatives(l)).distinct()
            var ok = false
            for (id in tried) {
                val r = runCatching { rawCapable(characteristicsOf(id)) }
                if (r.getOrDefault(false)) {
                    ok = true
                    resolved[l] = id
                    if (id != l.id) n += "${l.label}: blueprint ID ${l.id} failed, using ID $id instead"
                    break
                }
                val e = r.exceptionOrNull()
                n += "${l.label} (ID $id): " + if (e != null) "${e.javaClass.simpleName}: ${e.message}" else "no RAW_SENSOR output"
            }
            av[l] = ok
        }
        available = av
        notes = n
        val firstOk = Lens.entries.firstOrNull { av[it] == true }
        status = if (firstOk == null) "No RAW-capable camera could be opened. See the lens report." else "Ready"
        if (av[lens] != true && firstOk != null) lens = firstOk
    }

    @SuppressLint("MissingPermission")
    fun open(target: Lens, texture: SurfaceTexture, attempt: Int = 0) {
        val gen = ++openGen
        closeInternal()
        lens = target
        val ch = runCatching { characteristicsOf(idOf(target)) }.getOrNull()
        if (ch == null || !rawCapable(ch)) { status = "${target.label}: RAW camera not available"; return }
        chars = ch
        sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        focus = null
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val raw = map.getOutputSizes(ImageFormat.RAW_SENSOR).maxByOrNull { it.width.toLong() * it.height }!!
        val ar = raw.width.toFloat() / raw.height
        val prev = map.getOutputSizes(SurfaceTexture::class.java)
            .filter { abs(it.width.toFloat() / it.height - ar) < 0.02f && it.width <= 1920 }
            .maxByOrNull { it.width.toLong() * it.height }
            ?: map.getOutputSizes(SurfaceTexture::class.java).first()
        previewW = prev.width
        previewH = prev.height
        texture.setDefaultBufferSize(prev.width, prev.height)
        previewSurface?.release()
        previewSurface = Surface(texture)
        reader = ImageReader.newInstance(raw.width, raw.height, ImageFormat.RAW_SENSOR, 8).also {
            it.setOnImageAvailableListener({ r -> onImage(r) }, handler)
        }
        status = "Opening ${target.label}…"
        try {
            manager.openCamera(idOf(target), object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (gen != openGen) { camera.close(); return }
                    device = camera
                    createSession(camera, gen)
                }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); if (device === camera) device = null }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (device === camera) device = null
                    if (error == CameraDevice.StateCallback.ERROR_CAMERA_IN_USE && attempt < 4 && gen == openGen) {
                        main.postDelayed({ if (gen == openGen) open(target, texture, attempt + 1) }, 400)
                    } else main.post { status = "Camera error $error on ID ${idOf(target)}" }
                }
            }, handler)
        } catch (t: Throwable) {
            status = "Could not open ID ${idOf(target)}: ${t.javaClass.simpleName} ${t.message}"
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(cam: CameraDevice, gen: Int) {
        val ps = previewSurface ?: return
        val rd = reader ?: return
        try {
            cam.createCaptureSession(listOf(ps, rd.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (gen != openGen) { s.close(); return }
                    session = s
                    startPreview()
                    main.post { status = "Ready" }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    main.post { status = "Session failed for ID ${idOf(lens)}" }
                }
            }, handler)
        } catch (t: Throwable) {
            main.post { status = "Session error: ${t.message}" }
        }
    }

    private fun evIndex(ch: CameraCharacteristics): Int {
        val step = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: return 0
        val range = ch.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return 0
        // blueprint: bias metering about -0.4 EV so highlights keep texture
        return ((-0.4f + evUser) / step).roundToInt().coerceIn(range.lower, range.upper)
    }

    private fun applyCommon(b: CaptureRequest.Builder, ch: CameraCharacteristics) {
        val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
        val f = focus
        if (f != null && minFocus > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, f.coerceIn(0f, minFocus))
        } else if (afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evIndex(ch))
        val shade = ch.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.toList().orEmpty()
        if (shade.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            lastExp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            lastIso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            lastFocus = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        }
    }

    fun startPreview() {
        val cam = device ?: return
        val s = session ?: return
        val ch = chars ?: return
        val ps = previewSurface ?: return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            applyCommon(b, ch)
            s.setRepeatingRequest(b.build(), previewCallback, handler)
        } catch (t: Throwable) {
            main.post { status = "Preview error: ${t.message}" }
        }
    }

    fun refreshPreview() { handler.post { startPreview() } }

    fun setEv(stops: Float) { evUser = stops; refreshPreview() }
    fun updateFocus(diopters: Float?) { focus = diopters; refreshPreview() }

    /** nx, ny are 0..1 positions on the upright (portrait) preview, origin top-left. */
    fun tapFocus(nx: Float, ny: Float) {
        handler.post {
            val cam = device ?: return@post
            val s = session ?: return@post
            val ch = chars ?: return@post
            val ps = previewSurface ?: return@post
            val active: Rect = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post
            val maxRegions = ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
            if (maxRegions < 1) return@post
            var u = nx
            val v = ny
            if (lens.front && true) u = 1f - u   // preview is mirrored for the front camera
            val (sx, sy) = when (sensorOrientation) {
                90 -> v to (1f - u)
                270 -> (1f - v) to u
                180 -> (1f - u) to (1f - v)
                else -> u to v
            }
            val half = (active.width() * 0.06f).toInt()
            val cx = active.left + (sx * active.width()).toInt()
            val cy = active.top + (sy * active.height()).toInt()
            val region = MeteringRectangle(
                (cx - half).coerceIn(active.left, active.right - 2 * half),
                (cy - half).coerceIn(active.top, active.bottom - 2 * half),
                2 * half, 2 * half, MeteringRectangle.METERING_WEIGHT_MAX - 1
            )
            try {
                focus = null
                val trigger = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                trigger.addTarget(ps)
                applyCommon(trigger, ch)
                trigger.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                trigger.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                trigger.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                s.capture(trigger.build(), previewCallback, handler)
                val hold = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                hold.addTarget(ps)
                applyCommon(hold, ch)
                hold.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region))
                s.setRepeatingRequest(hold.build(), previewCallback, handler)
            } catch (_: Throwable) {
            }
        }
    }

    // ---------------------------------------------------------------- burst
    private fun onImage(r: ImageReader) {
        val img = try { r.acquireNextImage() } catch (_: Throwable) { null } ?: return
        synchronized(lock) {
            if (expected > 0) pendingImages += img else img.close()
        }
        checkDone()
    }

    private var burstParams: Triple<Boolean, Float, Int>? = null  // dng, sharpen, count

    fun shoot(count: Int, saveDng: Boolean, sharpen: Float) {
        if (busy) return
        val dev = device ?: return
        val sess = session ?: return
        val rd = reader ?: return
        val ch = chars ?: return
        val exp0 = lastExp
        val iso0 = lastIso
        if (exp0 == null || iso0 == null) { status = "Waiting for exposure reading…"; return }
        if (!NativeRaw.loaded) { status = "Native engine failed to load"; return }
        busy = true
        status = "Hold still… $count frames"
        handler.post {
            try {
                val expRange = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
                val isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
                // anti-shake shutter floor with ISO compensation, as in the blueprint
                val safeExp = minOf(exp0, lens.floorNs).coerceIn(expRange.lower, expRange.upper)
                val iso = (iso0 * (exp0.toDouble() / safeExp)).toInt().coerceIn(isoRange.lower, isoRange.upper)
                val ois = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.toList().orEmpty()
                val shade = ch.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)?.toList().orEmpty()
                val lockedFocus = focus ?: lastFocus
                val reqs = List(count) {
                    dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rd.surface)
                        set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                        set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeExp)
                        set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                        set(CaptureRequest.CONTROL_AWB_LOCK, true)
                        set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF)
                        if (ois.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)) {
                            set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
                        }
                        if (shade.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)) {
                            set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                        }
                        if (minFocus > 0f && lockedFocus != null) {
                            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocus)
                        }
                    }.build()
                }
                synchronized(lock) {
                    pendingImages.forEach { it.close() }
                    pendingImages.clear(); pendingResults.clear()
                    expected = count
                    burstParams = Triple(saveDng, sharpen, count)
                }
                sess.stopRepeating()
                sess.captureBurst(reqs, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                        synchronized(lock) { if (expected > 0) pendingResults += result }
                        checkDone()
                    }
                    override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                        abort("Capture failed (reason ${failure.reason})")
                    }
                }, handler)
            } catch (t: Throwable) {
                abort("Capture error: ${t.javaClass.simpleName} ${t.message}")
            }
        }
    }

    private fun abort(msg: String) {
        synchronized(lock) {
            expected = 0
            pendingImages.forEach { it.close() }
            pendingImages.clear(); pendingResults.clear()
        }
        main.post { busy = false; status = msg }
        startPreview()
    }

    private fun checkDone() {
        var imgs: List<Image>? = null
        var res: List<TotalCaptureResult>? = null
        var params: Triple<Boolean, Float, Int>? = null
        synchronized(lock) {
            if (expected > 0 && pendingImages.size >= expected && pendingResults.size >= expected) {
                imgs = ArrayList(pendingImages); res = ArrayList(pendingResults)
                params = burstParams
                pendingImages.clear(); pendingResults.clear()
                expected = 0
            }
        }
        val i = imgs ?: return
        val r = res ?: return
        val p = params ?: return
        startPreview()
        main.post { status = "Merging ${i.size} RAW frames…" }
        worker.execute { develop(i, r, p.first, p.second) }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun develop(images0: List<Image>, results: List<TotalCaptureResult>, saveDng: Boolean, sharpen: Float) {
        val ch = chars
        val images = images0.sortedBy { it.timestamp }
        var message = ""
        try {
            if (ch == null) throw IllegalStateException("camera closed")
            val w = images[0].width
            val h = images[0].height
            val cfa = ch.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
            if (cfa > 3) throw IllegalStateException("unsupported colour filter layout")
            val bp = ch.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
            val black = if (bp != null) intArrayOf(
                bp.getOffsetForIndex(0, 0), bp.getOffsetForIndex(1, 0), bp.getOffsetForIndex(0, 1), bp.getOffsetForIndex(1, 1)
            ) else intArrayOf(64, 64, 64, 64)
            val white = ch.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
            val crop = lens.crop
            val scale = if (crop >= 2f) 2 else 1
            val cw = ((w / scale) and 1.inv())
            val chh = ((h / scale) and 1.inv())
            val x0 = (((w - cw) / 2) and 1.inv())
            val y0 = (((h - chh) / 2) and 1.inv())
            val ow = cw * scale
            val oh = chh * scale

            // forward matrix: prefer the D65 one
            val ill2 = ch.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)
            val fmM = (if (ill2?.toInt() == 21) ch.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2) else null)
                ?: ch.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)
                ?: ch.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)
            val fm = fmM?.let { m ->
                val r = Array(9) { android.util.Rational(0, 1) }
                m.copyElements(r, 0)
                FloatArray(9) { r[it].toFloat() }
            }
            // per-frame metadata from the first (it is replaced by the reference frame's own after merging)
            val byTs = results.associateBy { it.get(CaptureResult.SENSOR_TIMESTAMP) }
            fun resultOf(img: Image) = byTs[img.timestamp] ?: results.first()
            val r0 = resultOf(images[0])
            val neutralR = r0.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
            val neutral = if (neutralR != null) FloatArray(3) { neutralR[it].toFloat() } else floatArrayOf(1f, 1f, 1f)
            val shadeMap = r0.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
            var shade: FloatArray? = null
            var sgw = 0
            var sgh = 0
            if (shadeMap != null) {
                sgw = shadeMap.columnCount; sgh = shadeMap.rowCount
                shade = FloatArray(sgw * sgh * 4)
                shadeMap.copyGainFactors(shade, 0)
            }

            val bufs = Array<ByteBuffer>(images.size) { images[it].planes[0].buffer }
            val rowStride = images[0].planes[0].rowStride
            val out = ByteBuffer.allocateDirect(ow * oh * 4)
            val refOut = IntArray(1)
            val used = NativeRaw.process(
                bufs, images.size, w, h, rowStride, cfa, black, white, neutral,
                if (neutralR != null) fm else null, shade, sgw, sgh,
                x0, y0, cw, chh, scale, 0f, sharpen, 1, 3, out, refOut
            )
            if (used < 0) {
                throw IllegalStateException(if (used == -10) "not enough memory, try fewer frames" else "native error $used")
            }
            val refImg = images[refOut[0].coerceIn(0, images.size - 1)]
            val refRes = resultOf(refImg)

            out.rewind()
            val bmp = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(out)
            val m = Matrix()
            m.postRotate(sensorOrientation.toFloat())
            if (lens.front && mirrorSelfie) m.postScale(-1f, 1f)
            val upright = Bitmap.createBitmap(bmp, 0, 0, ow, oh, m, true)
            if (upright !== bmp) bmp.recycle()

            val name = "CamXly_RAW_${stamp()}"
            saveJpeg(upright, name)
            upright.recycle()
            if (saveDng) {
                val orient = when (sensorOrientation) {
                    90 -> ExifInterface.ORIENTATION_ROTATE_90
                    180 -> ExifInterface.ORIENTATION_ROTATE_180
                    270 -> ExifInterface.ORIENTATION_ROTATE_270
                    else -> ExifInterface.ORIENTATION_NORMAL
                }
                saveDng(ch, refRes, refImg, name, orient)
            }
            message = "Saved ✓ merged $used of ${images.size} frames"
        } catch (t: Throwable) {
            message = "Processing failed: ${t.message ?: t.javaClass.simpleName}"
        } finally {
            images.forEach { runCatching { it.close() } }
        }
        main.post {
            busy = false
            status = message
            onSaved?.invoke()
        }
    }

    private fun saveJpeg(bmp: Bitmap, name: String) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
        }
        val r = context.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("could not create file")
        try {
            r.openOutputStream(uri)!!.use { check(bmp.compress(Bitmap.CompressFormat.JPEG, 96, it)) { "JPEG encode failed" } }
        } catch (t: Throwable) {
            r.delete(uri, null, null)
            throw t
        }
    }

    private fun saveDng(ch: CameraCharacteristics, result: TotalCaptureResult, image: Image, name: String, orientation: Int) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.dng")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
        }
        val r = context.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return
        try {
            DngCreator(ch, result).use { dng ->
                dng.setOrientation(orientation)
                r.openOutputStream(uri)!!.use { dng.writeImage(it, image) }
            }
        } catch (t: Throwable) {
            r.delete(uri, null, null)
        }
    }

    // ---------------------------------------------------------------- lifecycle
    private fun closeInternal() {
        synchronized(lock) {
            expected = 0
            pendingImages.forEach { runCatching { it.close() } }
            pendingImages.clear(); pendingResults.clear()
        }
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { reader?.close() }
        session = null; device = null; reader = null
        lastExp = null; lastIso = null; lastFocus = null
    }

    fun close() {
        openGen++
        closeInternal()
        previewSurface?.release()
        previewSurface = null
    }

    fun destroy() {
        close()
        thread.quitSafely()
        worker.shutdown()
    }
}
