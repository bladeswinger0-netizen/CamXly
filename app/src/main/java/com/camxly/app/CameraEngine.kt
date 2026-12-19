@file:androidx.annotation.OptIn(
    androidx.camera.camera2.interop.ExperimentalCamera2Interop::class,
)

package com.camxly.app

import android.Manifest
import android.annotation.SuppressLint
import android.graphics.ImageDecoder
import android.net.Uri
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Range
import android.widget.Toast
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.core.*
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class Mode(val title: String) { PHOTO("PHOTO"), MACRO("MACRO"), PRO("PRO"), VIDEO("CINEMA"), AI("AI") }

enum class AiLook(val title: String, val ext: Int) {
    VISION("Vision", ExtensionMode.NONE),
    AUTO("Auto", ExtensionMode.AUTO),
    NIGHT("Night", ExtensionMode.NIGHT),
    HDR("HDR", ExtensionMode.HDR),
    PORTRAIT("Portrait", ExtensionMode.BOKEH),
    RETOUCH("Retouch", ExtensionMode.FACE_RETOUCH),
}

class Overlay(val gw: Int, val gh: Int, val peak: BooleanArray, val zebra: BooleanArray, val aspect: Float)

class CameraEngine(private val context: Context, private val owner: LifecycleOwner) {
    private val prefs = context.getSharedPreferences("camxly", Context.MODE_PRIVATE)
    val previewView = PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FIT_CENTER
    }

    var mode by mutableStateOf(Mode.PHOTO)
    var look by mutableStateOf(AiLook.VISION)
    var front by mutableStateOf(false)
    var flash by mutableStateOf(ImageCapture.FLASH_MODE_OFF)
    var torch by mutableStateOf(false)
    var raw by mutableStateOf(false)
    var rawSupported by mutableStateOf(false)
    var quality by mutableStateOf("FHD")
    var fps by mutableStateOf(30)
    var stabilize by mutableStateOf(true)
    var recording by mutableStateOf(false)
    var paused by mutableStateOf(false)
    var seconds by mutableStateOf(0L)
    var audioLevel by mutableStateOf(0f)
    var histogram by mutableStateOf(FloatArray(64))
    var labels by mutableStateOf(listOf<String>())
    var code by mutableStateOf<String?>(null)
    var zoom by mutableStateOf(1f)
    var minZoom by mutableStateOf(1f)
    var maxZoom by mutableStateOf(1f)
    var busy by mutableStateOf(false)
    var aspect by mutableStateOf(prefs.getInt("aspect", 0))
    var tone by mutableStateOf(prefs.getInt("tone", 0)) // 0 Natural, 1 Punchy (iPhone-style contrast)
    var fullRes by mutableStateOf(prefs.getBoolean("fullres", true))
    var fullResActive by mutableStateOf(false)
    var lastMp by mutableStateOf(0.0)
    var geotag by mutableStateOf(prefs.getBoolean("geotag", false))
    var mirror by mutableStateOf(prefs.getBoolean("mirror", true))
    var tilt by mutableStateOf(0f)
    var latest by mutableStateOf<Gallery.Item?>(null)
    private var burstLeft = 0
    var macroShots by mutableStateOf(prefs.getInt("macroshots", 5))
    var useMacroLens by mutableStateOf(prefs.getBoolean("macrolens", true))
    var macroLensId by mutableStateOf<String?>(null)
    var secondRearId by mutableStateOf<String?>(null)
    var useUltra by mutableStateOf(false)
    private var dualStage = 0
    private var macroRun = false
    private val macroUris = mutableListOf<Uri>()
    var peaking by mutableStateOf(false)
    var zebra by mutableStateOf(false)
    var overlay by mutableStateOf<Overlay?>(null)
    var hdrVideo by mutableStateOf(prefs.getBoolean("hdr", false))
    var hdrSupported by mutableStateOf(false)
    var fpsOptions by mutableStateOf(listOf(30))
    @Volatile private var overlayOn = false
    @Volatile private var lastOv = 0L

    fun updateMacroShots(n: Int) { macroShots = n; prefs.edit().putInt("macroshots", n).apply() }
    fun toggleMacroLens() { useMacroLens = !useMacroLens; prefs.edit().putBoolean("macrolens", useMacroLens).apply(); bind() }
    fun toggleTorch() {
        torch = !torch
        camera?.let { it.cameraControl.enableTorch(torch && it.cameraInfo.hasFlashUnit()) }
    }

    /** Finds a back camera that can focus noticeably closer than the main one (a macro or close-focus lens). */
    private fun detectMacro(p: ProcessCameraProvider) {
        macroLensId = runCatching {
            val backs = p.availableCameraInfos.mapNotNull { info ->
                runCatching {
                    val c2 = Camera2CameraInfo.from(info)
                    val facing = c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
                    val diopters = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                    if (facing == CameraCharacteristics.LENS_FACING_BACK) c2.cameraId to diopters else null
                }.getOrNull()
            }
            val mainId = CameraSelector.DEFAULT_BACK_CAMERA.filter(p.availableCameraInfos)
                .firstOrNull()?.let { Camera2CameraInfo.from(it).cameraId }
            val mainD = backs.firstOrNull { it.first == mainId }?.second ?: 0f
            secondRearId = backs.firstOrNull { it.first != mainId }?.first
            backs.maxByOrNull { it.second }
                ?.takeIf { it.first != mainId && it.second > mainD * 1.4f && it.second > 0f }?.first
        }.getOrNull()
    }

    fun macroShot(n: Int) {
        if (busy) return
        macroUris.clear()
        macroRun = n > 1
        burst(n)
    }

    private fun sharpness(u: Uri): Double = runCatching {
        val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, u)) { d, _, _ ->
            d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            d.setTargetSampleSize(4)
        }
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
        for (y in h / 5 until h * 4 / 5) for (x in w / 5 until w * 4 / 5) {
            val lap = 4 * l(x, y) - l(x - 1, y) - l(x + 1, y) - l(x, y - 1) - l(x, y + 1)
            sum += lap.toDouble() * lap
            n++
        }
        if (n == 0) 0.0 else sum / n
    }.getOrDefault(0.0)

    private fun pickSharpest() {
        val uris = macroUris.toList()
        macroUris.clear()
        if (uris.size < 2) { toast("Saved to DCIM/CamXly"); return }
        toast("Choosing the sharpest shot…")
        worker.execute {
            var best: Uri? = null
            var bestScore = -1.0
            for (u in uris) {
                val sc = sharpness(u)
                if (sc > bestScore) { bestScore = sc; best = u }
            }
            for (u in uris) if (u != best) runCatching { context.contentResolver.delete(u, null, null) }
            main.execute {
                refreshLatest()
                toast("Kept the sharpest of ${uris.size}")
            }
        }
    }

    fun toggleHdr() { hdrVideo = !hdrVideo; prefs.edit().putBoolean("hdr", hdrVideo).apply(); bind() }
    fun togglePeaking() {
        if (raw && mode == Mode.PRO) { toast("Turn RAW off to use peaking and zebra"); return }
        peaking = !peaking; bind()
    }
    fun toggleZebra() {
        if (raw && mode == Mode.PRO) { toast("Turn RAW off to use peaking and zebra"); return }
        zebra = !zebra; bind()
    }

    private fun makeAnalysis(rs: ResolutionSelector): ImageAnalysis {
        val a = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(rs)
            .build()
        a.setAnalyzer(worker, ::analyze)
        return a
    }

    private fun computeOverlay(proxy: ImageProxy) {
        val plane = proxy.planes[0]
        val buf = plane.buffer.duplicate()
        val w = proxy.width
        val h = proxy.height
        val rowStride = plane.rowStride
        val pixStride = plane.pixelStride
        val rot = proxy.imageInfo.rotationDegrees
        val uw = if (rot == 90 || rot == 270) h else w
        val uh = if (rot == 90 || rot == 270) w else h
        val gw = 64
        val gh = (gw * uh / uw.toFloat()).roundToInt().coerceIn(16, 160)
        val peak = BooleanArray(gw * gh)
        val zeb = BooleanArray(gw * gh)
        fun luma(x: Int, y: Int): Int =
            buf.get(y.coerceIn(0, h - 1) * rowStride + x.coerceIn(0, w - 1) * pixStride).toInt() and 0xFF
        for (j in 0 until gh) for (i in 0 until gw) {
            var u = ((i + 0.5f) / gw * uw).toInt().coerceIn(0, uw - 1)
            val v = ((j + 0.5f) / gh * uh).toInt().coerceIn(0, uh - 1)
            if (front) u = uw - 1 - u
            val x: Int
            val y: Int
            when (rot) {
                90 -> { x = v; y = h - 1 - u }
                180 -> { x = w - 1 - u; y = h - 1 - v }
                270 -> { x = w - 1 - v; y = u }
                else -> { x = u; y = v }
            }
            val c = luma(x, y)
            val c2 = luma(x + 4, y + 4)
            val g1 = kotlin.math.abs(luma(x + 2, y) - c) + kotlin.math.abs(luma(x, y + 2) - c)
            val g2 = kotlin.math.abs(luma(x + 6, y + 4) - c2) + kotlin.math.abs(luma(x + 4, y + 6) - c2)
            val k = j * gw + i
            peak[k] = maxOf(g1, g2) > 26
            zeb[k] = (c + c2) / 2 >= 240
        }
        val ov = Overlay(gw, gh, if (peaking) peak else BooleanArray(gw * gh), if (zebra) zeb else BooleanArray(gw * gh), uw.toFloat() / uh)
        main.execute { overlay = ov }
    }

    private val sensors = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(ev: SensorEvent) {
            val roll = Math.toDegrees(Math.atan2(-ev.values[0].toDouble(), ev.values[1].toDouble())).toFloat()
            tilt = tilt * 0.85f + roll * 0.15f
        }
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    fun toggleUltra() { useUltra = !useUltra; zoom = 1f; bind() }

    /** Takes one photo on the main 50 MP camera, then one on the second 50 MP rear camera. */
    fun dualShot() {
        if (busy || front || secondRearId == null) { toast("Needs a back camera and a second rear lens"); return }
        dualStage = 1
        useUltra = false
        bind()
        uiHandler.postDelayed({ takePhoto() }, 400)
    }
    fun cycleTone() { tone = (tone + 1) % 2; prefs.edit().putInt("tone", tone).apply(); bind() }
    fun toggleFullRes() { fullRes = !fullRes; prefs.edit().putBoolean("fullres", fullRes).apply(); bind() }
    fun updateAspect(v: Int) { aspect = v; prefs.edit().putInt("aspect", v).apply(); bind() }
    fun updateGeotag(v: Boolean) { geotag = v; prefs.edit().putBoolean("geotag", v).apply() }
    fun updateMirror(v: Boolean) { mirror = v; prefs.edit().putBoolean("mirror", v).apply() }
    fun refreshLatest() { latest = runCatching { Gallery.query(context, 1).firstOrNull() }.getOrNull() }

    @SuppressLint("MissingPermission")
    private fun lastLocation(): Location? {
        if (!geotag) return null
        val ok = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
        if (!ok) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        return lm.getProviders(true)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    // Pro controls. null = automatic.
    var iso by mutableStateOf<Int?>(null)
    var shutterNs by mutableStateOf<Long?>(null)
    var focus by mutableStateOf<Float?>(null)
    var wb by mutableStateOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)
    var ev by mutableStateOf(0)
    var isoRange by mutableStateOf<Range<Int>?>(null)
    var shutterRange by mutableStateOf<Range<Long>?>(null)
    var maxFocus by mutableStateOf(0f)
    var evRange by mutableStateOf(Range(0, 0))
    var wbModes by mutableStateOf(listOf<Int>())

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var active: Recording? = null
    private var closed = false
    private val main = ContextCompat.getMainExecutor(context)
    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val scanner = BarcodeScanning.getClient()
    private val labeler = ImageLabeling.getClient(ImageLabelerOptions.DEFAULT_OPTIONS)
    @Volatile private var lastVision = 0L
    @Volatile private var visionOn = false

    fun toast(msg: String) {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }

    fun start() {
        refreshLatest()
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let {
            sensors.registerListener(tiltListener, it, SensorManager.SENSOR_DELAY_UI)
        }
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (closed) return@addListener
            val p = future.get()
            provider = p
            detectMacro(p)
            val ef = ExtensionsManager.getInstanceAsync(context, p)
            ef.addListener({
                if (closed) return@addListener
                extensions = runCatching { ef.get() }.getOrNull()
                bind()
            }, main)
        }, main)
    }

    fun bind() {
        val p = provider ?: return
        stopRecording()
        p.unbindAll()
        var selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!p.hasCamera(selector)) {
            front = !front
            selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        }
        if (mode == Mode.AI && look != AiLook.VISION) {
            val e = extensions
            if (e != null && e.isExtensionAvailable(selector, look.ext)) {
                selector = e.getExtensionEnabledCameraSelector(selector, look.ext)
            } else {
                toast("${look.title} is not offered by this phone's camera")
                look = AiLook.VISION
            }
        }
        val ultraWanted = useUltra && !front && (mode == Mode.PHOTO || mode == Mode.PRO)
        if ((mode == Mode.MACRO && useMacroLens && !front) || ultraWanted) {
            val id = if (ultraWanted) (secondRearId ?: macroLensId) else macroLensId
            if (id != null) {
                val ms = CameraSelector.Builder().addCameraFilter(CameraFilter { infos ->
                    infos.filter { runCatching { Camera2CameraInfo.from(it).cameraId == id }.getOrDefault(false) }
                }).build()
                if (runCatching { p.hasCamera(ms) }.getOrDefault(false)) selector = ms
            }
        }
        visionOn = mode == Mode.AI && look == AiLook.VISION
        labels = emptyList()
        code = null
        imageCapture = null
        videoCapture = null

        val info = runCatching { p.getCameraInfo(selector) }.getOrNull()
        rawSupported = info != null && ImageCapture.getImageCaptureCapabilities(info)
            .supportedOutputFormats.contains(ImageCapture.OUTPUT_FORMAT_RAW)
        if (!rawSupported) raw = false
        hdrSupported = info != null && runCatching {
            Recorder.getVideoCapabilities(info, Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES)
                .supportedDynamicRanges.contains(DynamicRange.HLG_10_BIT)
        }.getOrDefault(false)
        if (!hdrSupported) hdrVideo = false
        val hdr = hdrVideo && mode == Mode.VIDEO
        previewView.implementationMode =
            if (hdr) PreviewView.ImplementationMode.PERFORMANCE else PreviewView.ImplementationMode.COMPATIBLE
        val rates = info?.supportedFrameRateRanges.orEmpty()
        fpsOptions = listOf(24, 30, 60, 120, 240).filter { f -> rates.any { it.upper == f } }.ifEmpty { listOf(30) }
        if (fps !in fpsOptions) fps = if (30 in fpsOptions) 30 else fpsOptions.first()
        overlay = null
        overlayOn = (mode == Mode.PRO || mode == Mode.VIDEO || mode == Mode.MACRO) && (peaking || zebra) && !(mode == Mode.PRO && raw)

        val cases = mutableListOf<UseCase>()
        val rs = ResolutionSelector.Builder().setAspectRatioStrategy(
            if (aspect == 0) AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
            else AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        ).build()
        val previewBuilder = Preview.Builder()
        if (mode != Mode.VIDEO) previewBuilder.setResolutionSelector(rs)
        if (mode == Mode.VIDEO) {
            if (stabilize && info != null && Preview.getPreviewCapabilities(info).isStabilizationSupported) {
                previewBuilder.setPreviewStabilizationEnabled(true)
            }
            val q = when (quality) {
                "4K" -> Quality.UHD
                "HD" -> Quality.HD
                else -> Quality.FHD
            }
            if (hdr) previewBuilder.setDynamicRange(DynamicRange.HLG_10_BIT)
            val rb = Recorder.Builder().setQualitySelector(
                QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q))
            )
            if (hdr) rb.setVideoCapabilitiesSource(Recorder.VIDEO_CAPABILITIES_SOURCE_CODEC_CAPABILITIES)
            val vb = VideoCapture.Builder(rb.build())
            if (hdr) vb.setDynamicRange(DynamicRange.HLG_10_BIT)
            rates.filter { it.upper == fps }.maxByOrNull { it.lower }
                ?.let { vb.setTargetFrameRate(it) }
            videoCapture = vb.build().also { cases += it }
            if (overlayOn) cases += makeAnalysis(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY).build()
            )
        } else {
            // Full sensor resolution (e.g. 50 MP) when the phone exposes it to apps.
            // Only for 4:3 JPEG; RAW and 16:9 keep the normal binned stream.
            val wantFull = fullRes && aspect == 0 && !(raw && mode == Mode.PRO)
            val captureRs = if (wantFull) ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .setAllowedResolutionMode(ResolutionSelector.PREFER_HIGHER_RESOLUTION_OVER_CAPTURE_RATE)
                .build() else rs
            val ib = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(captureRs)
                .setFlashMode(flash)
            if (raw && mode == Mode.PRO) ib.setOutputFormat(ImageCapture.OUTPUT_FORMAT_RAW)
            // Ask the camera HAL for its best processing on every still.
            if (!(raw && mode == Mode.PRO)) {
                val ex = androidx.camera.camera2.interop.Camera2Interop.Extender(ib)
                ex.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
                ex.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                ex.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                ex.setCaptureRequestOption(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                ex.setCaptureRequestOption(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                ex.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                if (tone == 1) {
                    // Gentle S-curve, applied by the ISP (ignored by phones that don't support it).
                    val curve = floatArrayOf(0f,0f, 0.10f,0.065f, 0.25f,0.20f, 0.50f,0.50f, 0.75f,0.80f, 0.90f,0.935f, 1f,1f)
                    ex.setCaptureRequestOption(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                    val tc = android.hardware.camera2.params.TonemapCurve(curve, curve, curve)
                    ex.setCaptureRequestOption(CaptureRequest.TONEMAP_CURVE, tc)
                }
            }
            ib.setJpegQuality(100)
            imageCapture = ib.build().also { cases += it }
            fullResActive = false
            if ((mode == Mode.PRO && !raw) || visionOn || overlayOn) cases += makeAnalysis(rs)
        }
        val preview = previewBuilder.build()
        preview.surfaceProvider = previewView.surfaceProvider
        cases.add(0, preview)

        try {
            val cam = p.bindToLifecycle(owner, selector, *cases.toTypedArray())
            camera = cam
            readCapabilities(cam)
            cam.cameraControl.enableTorch(torch && cam.cameraInfo.hasFlashUnit())
            applyManual()
        } catch (t: Throwable) {
            camera = null
            if (hdrVideo && mode == Mode.VIDEO) {
                hdrVideo = false
                toast("HDR video isn't available with these settings")
                bind()
                return
            }
            toast("This combination isn't supported: ${t.message}")
        }
    }

    private fun readCapabilities(cam: Camera) {
        val c2 = Camera2CameraInfo.from(cam.cameraInfo)
        val caps = c2.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val manual = caps?.contains(
            CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
        ) == true
        isoRange = if (manual) c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) else null
        shutterRange = if (manual) c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) else null
        maxFocus = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        wbModes = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.toList().orEmpty()
        evRange = cam.cameraInfo.exposureState.exposureCompensationRange
        val z = cam.cameraInfo.zoomState.value
        minZoom = z?.minZoomRatio ?: 1f
        maxZoom = z?.maxZoomRatio ?: 1f
        zoom = z?.zoomRatio ?: 1f
    }

    fun applyManual() {
        val cam = camera ?: return
        if (mode == Mode.AI && look != AiLook.VISION) return
        val b = CaptureRequestOptions.Builder()
        if (mode == Mode.MACRO) {
            val c2 = Camera2CameraInfo.from(cam.cameraInfo)
            val af = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.toList().orEmpty()
            if (CameraMetadata.CONTROL_AF_MODE_MACRO in af) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_MACRO)
            }
            val edge = c2.getCameraCharacteristic(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)?.toList().orEmpty()
            if (CameraMetadata.EDGE_MODE_HIGH_QUALITY in edge) {
                b.setCaptureRequestOption(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            }
            val nr = c2.getCameraCharacteristic(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toList().orEmpty()
            if (CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nr) {
                b.setCaptureRequestOption(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            }
        }
        if (mode == Mode.PRO) {
            val i = iso
            val s = shutterNs
            if ((i != null || s != null) && isoRange != null && shutterRange != null) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, isoRange!!.clamp(i ?: 400))
                b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, shutterRange!!.clamp(s ?: 10_000_000L))
            }
            focus?.let {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, it)
            }
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, wb)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(b.build())
        val e = if (mode == Mode.PRO) ev else 0
        if (evRange.contains(e)) cam.cameraControl.setExposureCompensationIndex(e)
    }

    fun resetManual() {
        iso = null; shutterNs = null; focus = null; ev = 0
        wb = CameraMetadata.CONTROL_AWB_MODE_AUTO
        applyManual()
    }

    fun zoomTo(value: Float) {
        zoom = value.coerceIn(minZoom, maxZoom)
        camera?.cameraControl?.setZoomRatio(zoom)
    }

    fun focusAt(x: Float, y: Float) {
        val point = previewView.meteringPointFactory.createPoint(x, y)
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
    }

    fun cycleFlash() {
        if (mode == Mode.VIDEO) {
            torch = !torch
            camera?.let { it.cameraControl.enableTorch(torch && it.cameraInfo.hasFlashUnit()) }
        } else {
            flash = when (flash) {
                ImageCapture.FLASH_MODE_OFF -> ImageCapture.FLASH_MODE_AUTO
                ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
                else -> ImageCapture.FLASH_MODE_OFF
            }
            imageCapture?.flashMode = flash
        }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())

    fun burst(n: Int) {
        if (busy) return
        burstLeft = n - 1
        takePhoto()
    }

    fun takePhoto() {
        val ic = imageCapture ?: return
        if (busy) return
        busy = true
        val dng = raw && mode == Mode.PRO
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_${stamp()}" + if (dng) ".dng" else ".jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, if (dng) "image/x-adobe-dng" else "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
        }
        val md = ImageCapture.Metadata()
        md.setReversedHorizontal(front && mirror)
        lastLocation()?.let { md.setLocation(it) }
        val opts = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ).setMetadata(md).build()
        ic.takePicture(opts, main, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                busy = false
                refreshLatest()
                if (fullRes && aspect == 0) output.savedUri?.let { u -> worker.execute {
                    val mp = runCatching {
                        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        context.contentResolver.openInputStream(u)?.use { android.graphics.BitmapFactory.decodeStream(it, null, o) }
                        o.outWidth.toLong() * o.outHeight / 1_000_000.0
                    }.getOrDefault(0.0)
                    main.execute { fullResActive = mp > 20.0; lastMp = mp }
                } }
                if (macroRun) output.savedUri?.let { macroUris += it }
                if (dualStage == 1) {
                    dualStage = 2
                    useUltra = true
                    bind()
                    uiHandler.postDelayed({ takePhoto() }, 1200)
                    return
                } else if (dualStage == 2) {
                    dualStage = 0
                    useUltra = false
                    bind()
                    toast("Saved main + ultra-wide")
                    return
                }
                if (burstLeft > 0) {
                    burstLeft--
                    takePhoto()
                } else if (macroRun) {
                    macroRun = false
                    pickSharpest()
                } else toast("Saved to DCIM/CamXly")
            }
            override fun onError(exception: ImageCaptureException) {
                busy = false
                if (dualStage != 0) { dualStage = 0; useUltra = false; bind() }
                burstLeft = 0
                macroRun = false
                macroUris.clear()
                toast("Capture failed: ${exception.message}")
            }
        })
    }

    @SuppressLint("MissingPermission")
    fun toggleRecording() {
        if (active != null) { stopRecording(); return }
        val vc = videoCapture ?: return
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_${stamp()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/CamXly")
        }
        val opts = MediaStoreOutputOptions.Builder(
            context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(values).build()
        var pending = vc.output.prepareRecording(context, opts)
        if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) pending = pending.withAudioEnabled()
        // Safety checks before a long recording (blueprint: only record when storage and thermal limits allow)
        val thermal = currentThermal()
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) { toast("Phone is too hot to record. Let it cool first."); return }
        if (freeBytes() < MIN_FREE_START) { toast("Not enough free storage to record (need about 300 MB)"); return }
        if (thermal == PowerManager.THERMAL_STATUS_MODERATE && (quality == "4K" || fps >= 60)) {
            toast("Phone is warm. 4K or high-fps recording may be stopped to protect it.")
        }
        recording = true
        paused = false
        seconds = 0
        var lastCheck = 0L
        active = pending.start(main) { event ->
            when (event) {
                is VideoRecordEvent.Status -> {
                    seconds = event.recordingStats.recordedDurationNanos / 1_000_000_000L
                    if (seconds - lastCheck >= 5) {
                        lastCheck = seconds
                        if (currentThermal() >= PowerManager.THERMAL_STATUS_SEVERE) {
                            toast("Stopped: phone too hot. Your video is saved.")
                            stopRecording()
                        } else if (freeBytes() < MIN_FREE_STOP) {
                            toast("Stopped: storage almost full. Your video is saved.")
                            stopRecording()
                        }
                    }
                    val a = event.recordingStats.audioStats.audioAmplitude
                    audioLevel = a.toFloat().coerceIn(0f, 1f)
                }
                is VideoRecordEvent.Finalize -> {
                    active = null
                    recording = false
                    paused = false
                    audioLevel = 0f
                    refreshLatest()
                    toast(
                        if (!event.hasError()) "Video saved to DCIM/CamXly"
                        else when (event.error) {
                            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "Storage full. Video saved up to that point."
                            VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "Recording too short, nothing saved"
                            VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "Encoder failed. This size/fps/HDR mix may not be supported."
                            VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "Camera stopped (app in background?). Video saved up to that point."
                            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED, VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> "Limit reached. Video saved."
                            else -> "Recording ended (code ${event.error})"
                        }
                    )
                }
                else -> {}
            }
        }
    }

    private fun currentThermal(): Int =
        runCatching { (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus }.getOrDefault(0)

    private fun freeBytes(): Long =
        runCatching { StatFs(Environment.getExternalStorageDirectory().path).availableBytes }.getOrDefault(Long.MAX_VALUE)

    private companion object {
        const val MIN_FREE_START = 300L * 1024 * 1024
        const val MIN_FREE_STOP = 120L * 1024 * 1024
    }

    fun togglePause() {
        val r = active ?: return
        if (paused) r.resume() else r.pause()
        paused = !paused
    }

    fun stopRecording() {
        active?.stop()
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        if (overlayOn) {
            val t = System.currentTimeMillis()
            if (t - lastOv > 120) {
                lastOv = t
                runCatching { computeOverlay(proxy) }
            }
        }
        val plane = proxy.planes[0]
        val buf = plane.buffer.duplicate()
        val bins = FloatArray(64)
        var i = 0
        val n = buf.limit()
        while (i < n) {
            bins[(buf.get(i).toInt() and 0xFF) shr 2] += 1f
            i += 17
        }
        val peak = bins.maxOrNull()?.takeIf { it > 0f } ?: 1f
        for (k in bins.indices) bins[k] /= peak
        main.execute { histogram = bins }

        val now = System.currentTimeMillis()
        val media = proxy.image
        if (!visionOn || media == null || now - lastVision < 800) {
            proxy.close()
            return
        }
        lastVision = now
        val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        val labelTask = labeler.process(input).addOnSuccessListener { found ->
            if (visionOn) labels = found.take(3).map { "${it.text} ${(it.confidence * 100).toInt()}%" }
        }
        val codeTask = scanner.process(input).addOnSuccessListener { found ->
            val v = found.firstOrNull()?.rawValue
            if (visionOn && v != null) code = v
        }
        com.google.android.gms.tasks.Tasks.whenAllComplete(labelTask, codeTask)
            .addOnCompleteListener { proxy.close() }
    }

    fun close() {
        closed = true
        stopRecording()
        sensors.unregisterListener(tiltListener)
        provider?.unbindAll()
        worker.shutdown()
        scanner.close()
        labeler.close()
    }
}
