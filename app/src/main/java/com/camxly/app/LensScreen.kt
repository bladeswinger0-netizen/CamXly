package com.camxly.app

import android.graphics.SurfaceTexture
import android.opengl.GLSurfaceView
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

/**
 * Every lens the phone will answer for (listed or hidden), single shot from any of them, and
 * "Dual" which photographs two lenses at the same instant where the phone allows it.
 */
@Composable
fun LensScreen(startDual: Boolean, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val cam = remember { LensCamera(ctx) }
    var texture by remember { mutableStateOf<SurfaceTexture?>(null) }
    val renderer = remember { PreviewRenderer { st -> texture = st } }
    var glView by remember { mutableStateOf<GLSurfaceView?>(null) }
    var want by remember { mutableStateOf<String?>(null) }
    var second by remember { mutableStateOf<String?>(null) }
    var dual by remember { mutableStateOf(startDual) }
    var report by remember { mutableStateOf(false) }
    var peak by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(true) }
    BackHandler(onBack = onBack)

    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { cam.scanLenses() } }
    LaunchedEffect(cam.scan) {
        val sc = cam.scan ?: return@LaunchedEffect
        val backs = sc.backs()
        if (want == null) want = (backs.firstOrNull { it.role == Role.MAIN } ?: sc.lenses.firstOrNull())?.id
        val a = want?.let { sc.byId(it) }
        if (second == null && a != null) {
            second = (backs.firstOrNull { it.id != a.id && it.role == Role.ULTRAWIDE }
                ?: backs.firstOrNull { it.id != a.id })?.id
        }
        if (dual && second == null) dual = false
    }
    LaunchedEffect(texture, want, second, dual, resumed, cam.scan) {
        val t = texture ?: return@LaunchedEffect
        val sc = cam.scan ?: return@LaunchedEffect
        if (!resumed) return@LaunchedEffect
        val a = want?.let { sc.byId(it) } ?: return@LaunchedEffect
        val b = second?.let { sc.byId(it) }
        if (dual && b != null && b.id != a.id && b.front == a.front) cam.enterDual(a, b, t) else cam.open(a, t)
    }
    SideEffect {
        renderer.peaking = peak
        renderer.zebra = false
        renderer.zoom = if (dual) 1f else cam.cropX
        renderer.rotation = cam.sensorOrientation
        renderer.mirror = cam.current?.front == true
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

    val lenses = cam.scan?.lenses.orEmpty()
    val aLens = lenses.firstOrNull { it.id == want }
    val others = lenses.filter { aLens != null && it.id != aLens.id && it.front == aLens.front }
    val dualPossible = others.isNotEmpty()

    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Navy, Ink, Ink))).systemBarsPadding()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
            Arrangement.SpaceBetween, Alignment.CenterVertically
        ) {
            Chip("← Back", false, onBack)
            Text(if (dual) "Dual lens" else "All lenses", color = Gold, fontSize = 20.sp, fontFamily = FontFamily.Serif)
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
                Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { o -> cam.tapFocus(o.x / size.width, o.y / size.height) } })
                Text(
                    cam.status, color = Ivory, fontSize = 12.sp,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)
                        .clip(CircleShape).background(Glass).padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }

        val backMain = lenses.firstOrNull { !it.front && it.role == Role.MAIN }
        val backUw = lenses.firstOrNull { !it.front && it.role == Role.ULTRAWIDE }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (backUw != null) Chip("0.5×", !dual && want == backUw.id && cam.frames < 5 && cam.cropX == 1f) {
                dual = false; cam.cropX = 1f; cam.frames = 1; want = backUw.id
            }
            if (backMain != null) {
                Chip("1×", !dual && want == backMain.id && cam.cropX == 1f) {
                    dual = false; cam.cropX = 1f; cam.frames = 1; want = backMain.id
                }
                Chip("2× true crop", !dual && want == backMain.id && cam.cropX > 1f) {
                    dual = false; cam.cropX = 2f; want = backMain.id
                }
            }
            if (backUw != null) Chip("Macro", !dual && want == backUw.id && cam.frames >= 5) {
                dual = false; cam.cropX = 1f; cam.frames = 5; peak = true; want = backUw.id
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (lenses.isEmpty()) Text("Scanning…", color = Ivory, fontSize = 12.sp)
            lenses.forEach { l ->
                Chip(l.label, want == l.id) {
                    cam.cropX = 1f
                    if (second == l.id) second = want
                    want = l.id
                    if (dual && lenses.firstOrNull { it.id == second }?.front != l.front) second = null
                    if (second == null) second = lenses.firstOrNull { it.id != l.id && it.front == l.front }?.id
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (dualPossible) {
                Chip(if (dual) "Dual: ON" else "Dual: OFF", dual) { dual = !dual }
                if (dual) {
                    val sec = others.firstOrNull { it.id == second } ?: others.first()
                    Chip("With ${sec.label}", false) {
                        val i = others.indexOfFirst { it.id == sec.id }
                        second = others[(i + 1) % others.size].id
                    }
                }
            } else {
                Text("Only one lens found by any route; dual shot is not possible.", color = Ivory.copy(alpha = 0.7f), fontSize = 11.sp)
            }
        }
        if (!dual) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Chip(if (cam.frames == 1) "Single shot" else "Sharpest of ${cam.frames}", cam.frames > 1) {
                    cam.frames = when (cam.frames) { 1 -> 3; 3 -> 5; 5 -> 8; else -> 1 }
                }
                Chip("Focus peaking", peak) { peak = !peak }
                Chip("Light", cam.torch) { cam.toggleTorch() }
            }
            if (cam.minFocus > 0f) {
                val f = cam.focusD
                Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (f == null) {
                        Text("Focus: auto · tap the picture to focus", color = Gold, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        Chip("Manual focus", false) { cam.setManualFocus(cam.minFocus / 2f) }
                    } else {
                        Box(Modifier.weight(1f)) {
                            Dial("%.1f D".format(f), f, 0f..cam.minFocus) { cam.setManualFocus(it) }
                        }
                        Chip("AF", false) { cam.setManualFocus(null) }
                    }
                }
            }
        }
        val info = buildString {
            if (dual && cam.dualMethod.isNotEmpty()) append("Dual: ${cam.dualMethod}")
            else if (cam.routeText.isNotEmpty()) append("Route: ${cam.routeText}")
        }
        if (info.isNotEmpty()) {
            Text(info, color = Gold, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))
        }
        Box(Modifier.fillMaxWidth().padding(vertical = 10.dp), Alignment.Center) {
            val on = !cam.busy
            Box(
                Modifier.size(84.dp).clip(CircleShape)
                    .border(2.dp, Gold, CircleShape)
                    .background(if (on) Brush.radialGradient(listOf(Ivory, Gold, GoldDeep)) else Brush.radialGradient(listOf(Glass, Glass)))
                    .pointerInput(dual) {
                        detectTapGestures(onPress = {
                            val released = tryAwaitRelease()
                            if (released && !cam.busy) {
                                if (dual && cam.dualMode) cam.shootDual() else cam.shootSingle()
                            }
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
                cam.log.forEach { Text(it, fontSize = 12.sp, modifier = Modifier.padding(bottom = 6.dp)) }
            }
        }
    )
}
