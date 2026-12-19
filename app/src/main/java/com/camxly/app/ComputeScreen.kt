package com.camxly.app

import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

@Composable
fun ComputeScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val cam = remember { ComputeCamera(ctx) }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    val renderer = remember { PreviewRenderer { st -> texture = st } }
    var glView by remember { mutableStateOf<GLSurfaceView?>(null) }
    var want by remember { mutableStateOf(Lens.MAIN) }
    var frames by remember { mutableIntStateOf(6) }
    var dng by remember { mutableStateOf(false) }
    var wide by remember { mutableStateOf(true) }
    var night by remember { mutableStateOf(true) }
    var hdr by remember { mutableStateOf(true) }
    var ultra by remember { mutableStateOf(true) }
    var look by remember { mutableIntStateOf(0) }
    var denoise by remember { mutableFloatStateOf(1f) }
    var detail by remember { mutableFloatStateOf(0.45f) }
    var peak by remember { mutableStateOf(false) }
    var zeb by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(true) }
    BackHandler(onBack = onBack)

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { cam.probe() } }
    LaunchedEffect(cam.available) {
        if (cam.available.isNotEmpty() && cam.available[want] != true) {
            cam.available.entries.firstOrNull { it.value }?.let { want = it.key }
        }
    }
    LaunchedEffect(texture, want, resumed, cam.available) {
        val t = texture
        if (t != null && resumed && cam.available[want] == true) cam.open(want, t)
    }
    SideEffect {
        renderer.peaking = peak
        renderer.zebra = zeb
        renderer.zoom = cam.lens.crop
        renderer.rotation = cam.sensorOrientation
        renderer.mirror = cam.lens.front
        renderer.texelX = 1.5f / cam.previewW
        renderer.texelY = 1.5f / cam.previewH
        glView?.requestRender()
    }
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_PAUSE -> { resumed = false; cam.close(); glView?.onPause() }
                Lifecycle.Event.ON_RESUME -> { glView?.onResume(); resumed = true }
                else -> {}
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose {
            owner.lifecycle.removeObserver(obs)
            cam.destroy()
        }
    }

    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Navy, Ink, Ink))).systemBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            Arrangement.SpaceBetween, Alignment.CenterVertically
        ) {
            Chip("← Back", false, onBack)
            Text("RAW+ Compute", color = Gold, fontSize = 20.sp, fontFamily = FontFamily.Serif)
            Chip("Lens report", false) { report = true }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
            Box(
                Modifier.fillMaxHeight().aspectRatio(3f / 4f, matchHeightConstraintsFirst = true)
                    .clip(RoundedCornerShape(22.dp)).background(androidx.compose.ui.graphics.Color.Black)
            ) {
                AndroidView(
                    factory = { c ->
                        GLSurfaceView(c).apply {
                            setEGLContextClientVersion(3)
                            setRenderer(renderer)
                            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                            renderer.view = this
                            glView = this
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    Modifier.fillMaxSize().pointerInput(Unit) {
                        detectTapGestures { o -> cam.tapFocus(o.x / size.width, o.y / size.height) }
                    }
                )
                Text(
                    cam.status, color = Ivory, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)
                        .clip(CircleShape).background(Glass).padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Lens.entries.forEach { l ->
                val ok = cam.available[l] == true
                Chip(if (ok || cam.available.isEmpty()) l.label else "${l.label} ✕", want == l) {
                    if (ok) want = l
                    else Toast.makeText(ctx, "${l.label}: not available. Open Lens report.", Toast.LENGTH_SHORT).show()
                }
            }
        }
        Column(Modifier.padding(horizontal = 18.dp)) {
            Dial("EV ${"%+.1f".format(cam.evUser)}", cam.evUser, -2f..2f) { cam.setEv((it * 5).roundToInt() / 5f) }
            if (cam.minFocus > 0f) {
                val f = cam.focus
                if (f == null) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Focus: auto", color = Gold, fontSize = 12.sp, modifier = Modifier.width(96.dp))
                    Chip("Manual focus", false) { cam.updateFocus(cam.minFocus / 2f) }
                } else Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        Dial("%.1f D".format(f), f, 0f..cam.minFocus) { cam.updateFocus(it) }
                    }
                    Chip("AF", false) { cam.updateFocus(null) }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Chip("Peaking", peak) { peak = !peak }
            Chip("Zebra", zeb) { zeb = !zeb }
            Chip("$frames frames", false) { frames = when (frames) { 4 -> 6; 6 -> 8; else -> 4 } }
            Chip("Save DNG", dng) { dng = !dng }
            Chip("Wide colour P3", wide) { wide = !wide }
            Chip("Night+", night) { night = !night }
            Chip("HDR+", hdr) { hdr = !hdr }
            Chip("Look: " + listOf("Natural", "Rich", "Film")[look], look != 0) { look = (look + 1) % 3 }
            if (android.os.Build.VERSION.SDK_INT >= 34) Chip("Ultra HDR", ultra) { ultra = !ultra }
            Chip("Denoise " + when { denoise <= 0f -> "off"; denoise < 1f -> "soft"; denoise < 1.4f -> "std"; else -> "max" }, denoise > 0f) {
                denoise = when { denoise <= 0f -> 0.6f; denoise < 1f -> 1f; denoise < 1.4f -> 1.6f; else -> 0f }
            }
            Chip("Detail " + when { detail < 0.4f -> "soft"; detail < 0.6f -> "std"; else -> "crisp" }, false) {
                detail = when { detail < 0.4f -> 0.45f; detail < 0.6f -> 0.75f; else -> 0.3f }
            }
        }
        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), Alignment.Center) {
            val on = !cam.busy
            Box(
                Modifier.size(84.dp).clip(CircleShape)
                    .border(2.dp, Gold, CircleShape)
                    .background(if (on) Brush.radialGradient(listOf(Ivory, Gold, GoldDeep)) else Brush.radialGradient(listOf(Glass, Glass)))
                    .pointerInput(frames, dng, wide, night, hdr, ultra, look, denoise, detail) {
                        // fires on finger lift so the tap itself can't shake the phone
                        detectTapGestures(onPress = {
                            val released = tryAwaitRelease()
                            if (released && !cam.busy) cam.shoot(frames, ComputeCamera.Opts(dng, detail, denoise, wide, night, hdr, ultra, look))
                        })
                    }
            )
        }
    }

    if (report) AlertDialog(
        onDismissRequest = { report = false },
        confirmButton = { TextButton(onClick = { report = false }) { Text("Close", color = Gold) } },
        title = { Text("Lens report") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (cam.shotLog.isNotEmpty()) {
                    Text("Recent shots (full log: Android/data/com.camxly.app/files/camxly_capture_log.csv)", fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp))
                    cam.shotLog.forEach { Text("• $it", fontSize = 12.sp, modifier = Modifier.padding(bottom = 4.dp)) }
                    Text("Camera report", fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                }
                cam.notes.forEach { Text(it, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp)) }
            }
        }
    )
}
