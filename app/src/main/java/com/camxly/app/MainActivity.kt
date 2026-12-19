package com.camxly.app

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.MediaStore
import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private var volumeShutter: (() -> Unit)? = null

class MainActivity : ComponentActivity() {
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) && volumeShutter != null) {
            if (event?.repeatCount == 0) volumeShutter?.invoke()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Gold, surface = Ink, background = Ink)) {
                Root()
            }
        }
    }
}

@Composable
private fun Root() {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }
    LaunchedEffect(Unit) {
        ask.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }
    var screen by remember { mutableStateOf("cam") }
    when {
        screen == "studio" -> Studio { screen = "cam" }
        screen == "gallery" -> GalleryScreen { screen = "cam" }
        screen == "compute" && granted -> ComputeScreen { screen = "cam" }
        screen == "lens" && granted -> LensScreen(false) { screen = "cam" }
        screen == "dual" && granted -> LensScreen(true) { screen = "cam" }
        granted -> CameraScreen(
            { screen = "studio" }, { screen = "gallery" }, { screen = "compute" },
            { screen = "lens" }, { screen = "dual" }
        )
        else -> Column(
            Modifier.fillMaxSize().background(Ink),
            Arrangement.Center, Alignment.CenterHorizontally
        ) {
            Text("CamXly", color = Gold, fontSize = 42.sp, fontFamily = FontFamily.Serif)
            Spacer(Modifier.height(12.dp))
            Text("Camera access is needed to begin", color = Ivory)
            Spacer(Modifier.height(24.dp))
            Chip("Grant access", true) {
                ask.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
            }
            Spacer(Modifier.height(12.dp))
            Chip("Open app settings", false) {
                ctx.startActivity(
                    android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", ctx.packageName, null)
                    )
                )
            }
        }
    }
}

@Composable
private fun CameraScreen(
    openStudio: () -> Unit, openGallery: () -> Unit, openCompute: () -> Unit,
    openLens: () -> Unit, openDual: () -> Unit
) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val e = remember { CameraEngine(ctx, owner) }
    DisposableEffect(e) {
        e.start()
        onDispose { e.close() }
    }
    var grid by remember { mutableStateOf(false) }
    var timer by remember { mutableIntStateOf(0) }
    var countdown by remember { mutableIntStateOf(0) }
    var shot by remember { mutableIntStateOf(0) }
    var lapse by remember { mutableIntStateOf(0) }
    var lapseRunning by remember { mutableStateOf(false) }
    var burstN by remember { mutableIntStateOf(0) }
    val locPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        e.updateGeotag(r.values.any { it })
    }
    val fire: () -> Unit = {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        when {
            e.mode == Mode.VIDEO -> e.toggleRecording()
            e.mode == Mode.PHOTO && lapse > 0 -> lapseRunning = !lapseRunning
            shot == 0 -> shot = 1
        }
    }
    DisposableEffect(Unit) {
        volumeShutter = { fire() }
        onDispose { volumeShutter = null }
    }

    LaunchedEffect(shot) {
        if (shot == 0) return@LaunchedEffect
        for (s in timer downTo 1) { countdown = s; delay(1000) }
        countdown = 0
        when {
            e.mode == Mode.MACRO -> e.macroShot(e.macroShots)
            burstN > 0 && e.mode == Mode.PHOTO -> e.burst(burstN)
            else -> e.takePhoto()
        }
        shot = 0
    }
    LaunchedEffect(lapseRunning) {
        while (lapseRunning && isActive) {
            e.takePhoto()
            delay(lapse * 1000L)
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val pages = GmsDocumentScanningResult.fromActivityResultIntent(res.data)?.pages.orEmpty()
            var saved = 0
            pages.forEachIndexed { i, page ->
                runCatching {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_Scan_${System.currentTimeMillis()}_$i.jpg")
                        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/CamXly Scans")
                    }
                    val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                    ctx.contentResolver.openInputStream(page.imageUri)!!.use { input ->
                        ctx.contentResolver.openOutputStream(uri)!!.use { input.copyTo(it) }
                    }
                    saved++
                }
            }
            e.toast("$saved page(s) saved")
        }
    }

    Column(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF151719), Ink, Color(0xFF050607))))
            .systemBarsPadding()
    ) {
        // Minimal cinema top rail
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 11.dp),
            Arrangement.SpaceBetween, Alignment.CenterVertically
        ) {
            val flashText = if (e.mode == Mode.VIDEO) (if (e.torch) "TORCH ON" else "TORCH")
                else listOf("FLASH AUTO", "FLASH ON", "FLASH OFF")[e.flash]
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("CAMXLY", color = Ivory, fontSize = 18.sp, fontFamily = FontFamily.Serif, letterSpacing = 3.sp)
                Text("CINEMATIC CAMERA", color = Ivory.copy(alpha = 0.42f), fontSize = 8.sp, letterSpacing = 2.sp)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
                Chip("ϟ $flashText", false) { e.cycleFlash() }
                Chip("GRID", grid) { grid = !grid }
            }
        }

        // Cinematic viewfinder: rounded monitor frame, edge-safe overlays.
        Box(
            Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Color.Black)
        ) {
            AndroidView(factory = { e.previewView }, modifier = Modifier.fillMaxSize())
            Row(
                Modifier.align(Alignment.TopStart).padding(14.dp)
                    .clip(RoundedCornerShape(7.dp)).background(Color(0x99060708))
                    .padding(horizontal = 9.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(if (e.recording) Ruby else Gold))
                Text(if (e.recording) "REC" else "LIVE", color = Ivory, fontSize = 9.sp, letterSpacing = 1.5.sp)
                Text("/", color = Ivory.copy(alpha = 0.35f), fontSize = 9.sp)
                Text(e.mode.title.uppercase(), color = Gold, fontSize = 9.sp, letterSpacing = 1.2.sp)
            }
            Canvas(
                Modifier.fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures { e.focusAt(it.x, it.y) } }
                    .pointerInput(Unit) { detectTransformGestures { _, _, z, _ -> e.zoomTo(e.zoom * z) } }
            ) {
                if (grid) for (k in 1..2) {
                    val c = Gold.copy(alpha = 0.35f)
                    drawLine(c, Offset(size.width * k / 3, 0f), Offset(size.width * k / 3, size.height))
                    drawLine(c, Offset(0f, size.height * k / 3), Offset(size.width, size.height * k / 3))
                }
                val ov = e.overlay
                if (ov != null && (e.mode == Mode.PRO || e.mode == Mode.VIDEO || e.mode == Mode.MACRO)) {
                    val boxAr = size.width / size.height
                    val rw = if (ov.aspect > boxAr) size.width else size.height * ov.aspect
                    val rh = if (ov.aspect > boxAr) size.width / ov.aspect else size.height
                    val ox = (size.width - rw) / 2
                    val oy = (size.height - rh) / 2
                    val cw = rw / ov.gw
                    val ch = rh / ov.gh
                    for (j in 0 until ov.gh) for (i in 0 until ov.gw) {
                        val k = j * ov.gw + i
                        if (ov.peak[k]) drawRect(Color(0xCC39FF88), Offset(ox + i * cw, oy + j * ch), Size(cw, ch))
                        if (ov.zebra[k] && (i + j) % 3 == 0) {
                            drawRect(Color(0xAAFF3B5C), Offset(ox + i * cw, oy + j * ch), Size(cw, ch))
                        }
                    }
                }
                if (grid) {
                    val flat = kotlin.math.abs(e.tilt) < 1.2f
                    rotate(-e.tilt, center) {
                        val half = if (flat) size.width * 0.22f else size.width * 0.14f
                        drawLine(
                            if (flat) Peacock else Gold,
                            Offset(center.x - half, center.y), Offset(center.x + half, center.y), strokeWidth = 3f
                        )
                    }
                }
            }
            if (e.mode == Mode.PRO && !e.raw) Histogram(
                e.histogram,
                Modifier.align(Alignment.TopCenter).padding(top = 56.dp).size(150.dp, 54.dp)
            )
            if (countdown > 0) Text(
                "$countdown", color = Gold, fontSize = 140.sp, fontFamily = FontFamily.Serif,
                modifier = Modifier.align(Alignment.Center)
            )
            if (e.recording) Column(
                Modifier.align(Alignment.TopCenter).padding(top = 40.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "%s %02d:%02d".format(if (e.paused) "❚❚" else "●", e.seconds / 60, e.seconds % 60),
                    color = Ruby, fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(6.dp))
                Box(Modifier.width(130.dp).height(5.dp).clip(CircleShape).background(Glass)) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(e.audioLevel).background(Peacock))
                }
            }
            if (e.mode == Mode.AI && e.look == AiLook.VISION) Column(
                Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 60.dp)
            ) {
                e.labels.forEach {
                    Text(
                        "✦ $it", color = Ivory, fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp).clip(CircleShape).background(Glass)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
                e.code?.let { value ->
                    Spacer(Modifier.height(8.dp))
                    Chip("Copy code: ${value.take(32)}", true) {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("CamXly", value))
                        e.code = null
                    }
                }
            }
            Row(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp)
                    .clip(CircleShape).background(Glass).padding(horizontal = 6.dp)
            ) {
                listOf(0.5f, 1f, 2f, 5f, 10f)
                    .filter { it >= e.minZoom - 0.01f && it <= e.maxZoom + 0.01f }
                    .forEach { z ->
                        val on = kotlin.math.abs(e.zoom - z) < 0.15f
                        Text(
                            if (z < 1f) "%.1f".format(z) else "${z.toInt()}",
                            color = if (on) Gold else Ivory.copy(alpha = 0.7f), fontSize = 12.sp,
                            fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.clickable { e.zoomTo(z) }.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
            }
            Text(
                "%.1f×".format(e.zoom), color = Gold, fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp)
                    .clip(CircleShape).background(Glass)
                    .clickable { e.zoomTo(1f) }.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }

        // Context controls
        Box(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(top = 6.dp)) {
            when (e.mode) {
                Mode.PHOTO -> Scroller {
                    if (!e.front) Chip("Both at once", false) { e.dualTogether() }
                    if (e.secondRearId != null && !e.front) {
                        Chip(if (e.useUltra) "Lens: 2nd 50MP" else "Lens: Main 50MP", e.useUltra) { e.toggleUltra() }
                    }
                    // Always shown: these find lenses the normal camera list hides.
                    Chip("All lenses", false, openLens)
                    Chip("Dual shot", false, openDual)
                    Chip(if (e.tone == 0) "Look: Natural" else "Look: Punchy", e.tone == 1) { e.cycleTone() }
                                        Chip(if (timer == 0) "Timer off" else "Timer ${timer}s", timer > 0) {
                        timer = when (timer) { 0 -> 3; 3 -> 5; 5 -> 10; else -> 0 }
                    }
                    Chip(if (lapse == 0) "Interval off" else "Interval ${lapse}s", lapse > 0) {
                        lapseRunning = false
                        lapse = when (lapse) { 0 -> 2; 2 -> 5; 5 -> 10; 10 -> 30; else -> 0 }
                    }
                    Chip("Scan document", false) {
                        val options = GmsDocumentScannerOptions.Builder()
                            .setGalleryImportAllowed(true)
                            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG)
                            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                            .build()
                        GmsDocumentScanning.getClient(options)
                            .getStartScanIntent(ctx as Activity)
                            .addOnSuccessListener {
                                scanLauncher.launch(IntentSenderRequest.Builder(it).build())
                            }
                            .addOnFailureListener { err -> e.toast("Scanner unavailable: ${err.message}") }
                    }
                    Chip(if (burstN == 0) "Burst off" else "Burst $burstN", burstN > 0) {
                        burstN = when (burstN) { 0 -> 3; 3 -> 5; 5 -> 10; else -> 0 }
                    }
                    Chip(if (e.aspect == 0) "4:3" else "16:9", false) { e.updateAspect(1 - e.aspect) }
                    Chip(
                        if (e.lastMp > 0) "Max res ${if (e.fullRes) "ON" else "OFF"} · %.0f MP".format(e.lastMp)
                        else "Max res ${if (e.fullRes) "ON" else "OFF"}",
                        e.fullRes
                    ) { e.toggleFullRes() }
                    Chip("Geotag", e.geotag) {
                        if (e.geotag) e.updateGeotag(false)
                        else locPerm.launch(
                            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
                        )
                    }
                    Chip("Mirror selfie", e.mirror) { e.updateMirror(!e.mirror) }
                    Chip("RAW+ Compute", true, openCompute)
                    Chip("Gallery", false, openGallery)
                    Chip("Studio", false, openStudio)
                }
                Mode.MACRO -> Scroller {
                    Chip(if (e.tone == 0) "Look: Natural" else "Look: Punchy", e.tone == 1) { e.cycleTone() }
                                        Chip(
                        if (e.lastMp > 0) "Max res ${if (e.fullRes) "ON" else "OFF"} · %.0f MP".format(e.lastMp)
                        else "Max res ${if (e.fullRes) "ON" else "OFF"}",
                        e.fullRes
                    ) { e.toggleFullRes() }
                    Chip("RAW+ Compute", true, openCompute)
                    Chip("All lenses", false, openLens)
                    Chip(if (e.macroShots == 1) "Single shot" else "Best of ${e.macroShots}", true) {
                        e.updateMacroShots(when (e.macroShots) { 1 -> 3; 3 -> 5; 5 -> 8; else -> 1 })
                    }
                    if (e.macroLensId != null) Chip("Macro lens", e.useMacroLens) { e.toggleMacroLens() }
                    Chip(if (timer == 0) "Timer off" else "Timer ${timer}s", timer > 0) {
                        timer = when (timer) { 0 -> 3; 3 -> 5; 5 -> 10; else -> 0 }
                    }
                    Chip("Torch", e.torch) { e.toggleTorch() }
                    Chip("Peaking", e.peaking) { e.togglePeaking() }
                }
                Mode.PRO -> ProPanel(e)
                Mode.VIDEO -> Scroller {
                    listOf("HD", "FHD", "4K").forEach { q ->
                        Chip(q, e.quality == q) { if (!e.recording) { e.quality = q; e.bind() } }
                    }
                    e.fpsOptions.forEach { f ->
                        Chip(if (f >= 120) "$f fps slow-mo" else "$f fps", e.fps == f) {
                            if (!e.recording) { e.fps = f; e.bind() }
                        }
                    }
                    if (e.hdrSupported) Chip("HDR10", e.hdrVideo) { if (!e.recording) e.toggleHdr() }
                    Chip("Peaking", e.peaking) { if (!e.recording) e.togglePeaking() }
                    Chip("Zebra", e.zebra) { if (!e.recording) e.toggleZebra() }
                    Chip("Stabilize", e.stabilize) { if (!e.recording) { e.stabilize = !e.stabilize; e.bind() } }
                }
                Mode.AI -> Scroller {
                    AiLook.entries.forEach { l ->
                        Chip(l.title, e.look == l) { e.look = l; e.bind() }
                    }
                }
            }
        }

        // Mode rail
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp)
                .clip(RoundedCornerShape(16.dp)).background(Color(0xFF111416))
                .padding(horizontal = 3.dp, vertical = 3.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Mode.entries.forEach { m ->
                val selected = e.mode == m
                Column(
                    Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (selected) Color(0xFF29231B) else Color.Transparent)
                        .clickable(enabled = !e.recording && countdown == 0) {
                            if (!selected) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                lapseRunning = false
                                e.mode = m
                                e.bind()
                            }
                        }.padding(vertical = 9.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(m.title.uppercase(), color = if (selected) Gold else Ivory.copy(alpha = 0.48f),
                        fontSize = 10.sp, letterSpacing = 1.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                    if (selected) Box(Modifier.width(13.dp).height(2.dp).clip(CircleShape).background(Gold))
                }
            }
        }

        // Shutter row
        Row(
            Modifier.fillMaxWidth().padding(start = 28.dp, end = 28.dp, bottom = 14.dp),
            Arrangement.SpaceBetween, Alignment.CenterVertically
        ) {
            Box(Modifier.width(92.dp), Alignment.CenterStart) {
                if (e.recording) Chip(if (e.paused) "Resume" else "Pause", false) { e.togglePause() }
                else Box(
                    Modifier.size(56.dp).clip(CircleShape).border(1.5.dp, Gold, CircleShape)
                        .background(Glass).clickable(onClick = openGallery),
                    Alignment.Center
                ) {
                    val l = e.latest
                    if (l != null) Thumb(l.uri, 160) else Text("▦", color = Gold)
                }
            }
            Shutter(active = e.recording || lapseRunning, video = e.mode == Mode.VIDEO) { fire() }
            Box(Modifier.width(92.dp), Alignment.CenterEnd) {
                Chip("⟲ Flip", false) {
                    if (!e.recording) { e.front = !e.front; e.bind() }
                }
            }
        }
    }
}

@Composable
private fun ProPanel(e: CameraEngine) {
    var tool by remember { mutableStateOf("EV") }
    Column {
        Scroller {
            listOf("EV", "ISO", "Shutter", "Focus", "WB").forEach { Chip(it, tool == it) { tool = it } }
            if (e.rawSupported) Chip("RAW", e.raw) { e.raw = !e.raw; e.bind() }
            Chip("Peaking", e.peaking) { e.togglePeaking() }
            Chip("Zebra", e.zebra) { e.toggleZebra() }
            Chip("Reset", false) { e.resetManual() }
        }
        Box(Modifier.fillMaxWidth().height(54.dp).padding(horizontal = 20.dp), Alignment.Center) {
            when (tool) {
                "EV" -> if (e.evRange.lower < e.evRange.upper) Dial(
                    "${e.ev}", e.ev.toFloat(), e.evRange.lower.toFloat()..e.evRange.upper.toFloat()
                ) { e.ev = it.roundToInt(); e.applyManual() } else Unsupported()
                "ISO" -> e.isoRange?.let { r ->
                    Dial(e.iso?.toString() ?: "Auto", (e.iso ?: r.lower).toFloat(), r.lower.toFloat()..r.upper.toFloat()) {
                        e.iso = it.roundToInt(); e.applyManual()
                    }
                } ?: Unsupported()
                "Shutter" -> e.shutterRange?.let { r ->
                    val lo = kotlin.math.ln(r.lower.toFloat())
                    val hi = kotlin.math.ln(minOf(r.upper, 1_000_000_000L).toFloat())
                    val cur = e.shutterNs
                    val label = if (cur == null) "Auto" else "1/${(1e9 / cur).roundToInt().coerceAtLeast(1)}"
                    Dial(label, kotlin.math.ln((cur ?: 10_000_000L).toFloat()).coerceIn(lo, hi), lo..hi) {
                        e.shutterNs = kotlin.math.exp(it).toLong(); e.applyManual()
                    }
                } ?: Unsupported()
                "Focus" -> if (e.maxFocus > 0f) Dial(
                    e.focus?.let { "%.1f".format(it) } ?: "Auto", e.focus ?: 0f, 0f..e.maxFocus
                ) { e.focus = it; e.applyManual() } else Unsupported()
                else -> {
                    val names = mapOf(1 to "Auto", 2 to "Bulb", 3 to "Tube", 5 to "Sun", 6 to "Cloud", 8 to "Shade")
                    Scroller {
                        e.wbModes.filter { it in names }.forEach { m ->
                            Chip(names.getValue(m), e.wb == m) { e.wb = m; e.applyManual() }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Unsupported() {
    Text("Not available on this lens", color = Ivory.copy(alpha = 0.5f), fontSize = 12.sp)
}

@Composable
fun Dial(label: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Gold, fontSize = 12.sp, modifier = Modifier.width(72.dp))
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onChange, valueRange = range,
            colors = SliderDefaults.colors(thumbColor = Gold, activeTrackColor = Gold, inactiveTrackColor = Glass)
        )
    }
}

@Composable
private fun Scroller(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), content = content
    )
}

@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text, maxLines = 1, fontSize = 10.sp, letterSpacing = 0.45.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        color = if (selected) Gold else Ivory.copy(alpha = 0.82f),
        modifier = Modifier.clip(RoundedCornerShape(9.dp))
            .background(if (selected) Color(0xFF29231B) else Glass)
            .border(1.dp, if (selected) Gold.copy(alpha = 0.62f) else Color.White.copy(alpha = 0.09f), RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    )
}

@Composable
private fun Histogram(bins: FloatArray, modifier: Modifier) {
    Canvas(modifier.clip(RoundedCornerShape(10.dp)).background(Glass)) {
        val path = Path().apply {
            moveTo(0f, size.height)
            bins.forEachIndexed { i, v -> lineTo(size.width * i / (bins.size - 1), size.height * (1f - v * 0.9f)) }
            lineTo(size.width, size.height)
            close()
        }
        drawPath(path, Brush.verticalGradient(listOf(Gold, Peacock.copy(alpha = 0.4f))))
    }
}

@Composable
private fun Shutter(active: Boolean, video: Boolean, onClick: () -> Unit) {
    val spin by rememberInfiniteTransition(label = "crown").animateFloat(
        0f, 360f, infiniteRepeatable(tween(if (active) 6000 else 40000, easing = LinearEasing)), label = "spin"
    )
    val core by animateFloatAsState(if (active) 0.42f else 0.62f, spring(dampingRatio = 0.5f), label = "core")
    Canvas(
        Modifier.size(100.dp).clip(CircleShape).clickable(onClick = onClick)
    ) {
        val r = size.minDimension / 2
        val sweep = Brush.sweepGradient(listOf(GoldDeep, Gold, Ivory, Gold, GoldDeep))
        drawCircle(sweep, r * 0.97f, style = Stroke(2.dp.toPx()))
        drawCircle(Gold.copy(alpha = 0.55f), r * 0.76f, style = Stroke(1.dp.toPx()))
        for (k in 0 until 24) {
            val a = Math.toRadians((spin + k * 15.0))
            val p = Offset(center.x + (r * 0.865f * cos(a)).toFloat(), center.y + (r * 0.865f * sin(a)).toFloat())
            drawCircle(if (k % 3 == 0) Peacock else Gold, if (k % 3 == 0) r * 0.04f else r * 0.022f, p)
        }
        val fill = if (video) listOf(Color(0xFFFF6B7D), Ruby) else listOf(Ivory, Gold, GoldDeep)
        if (active) {
            val s = r * core * 1.6f
            drawRoundRect(
                Brush.radialGradient(fill), Offset(center.x - s / 2, center.y - s / 2), Size(s, s),
                androidx.compose.ui.geometry.CornerRadius(r * 0.14f)
            )
        } else drawCircle(Brush.radialGradient(fill), r * core)
    }
}
