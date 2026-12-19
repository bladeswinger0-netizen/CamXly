package com.camxly.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Lut(val title: String, val m: FloatArray) {
    ORIGINAL("Original", floatArrayOf(1f,0f,0f,0f,0f, 0f,1f,0f,0f,0f, 0f,0f,1f,0f,0f, 0f,0f,0f,1f,0f)),
    MAHARAJA("Maharaja", floatArrayOf(1.15f,0.05f,0f,0f,12f, 0.03f,1.04f,0f,0f,5f, 0f,0f,0.82f,0f,-8f, 0f,0f,0f,1f,0f)),
    SAPPHIRE("Sapphire", floatArrayOf(0.9f,0f,0f,0f,-5f, 0f,1f,0.05f,0f,0f, 0f,0.08f,1.2f,0f,14f, 0f,0f,0f,1f,0f)),
    PEACOCK("Peacock", floatArrayOf(1.12f,0f,0f,0f,5f, 0f,1.06f,0.08f,0f,0f, 0f,0.15f,1.02f,0f,8f, 0f,0f,0f,1f,0f)),
    NOIR("Noir", floatArrayOf(.33f,.59f,.11f,0f,-8f, .33f,.59f,.11f,0f,-8f, .33f,.59f,.11f,0f,-8f, 0f,0f,0f,1f,0f)),
    HERITAGE("Heritage", floatArrayOf(.39f,.77f,.19f,0f,0f, .35f,.69f,.17f,0f,0f, .27f,.53f,.13f,0f,0f, 0f,0f,0f,1f,0f)),
}

private fun grade(lut: Lut, light: Float, contrast: Float, saturation: Float): FloatArray {
    val out = android.graphics.ColorMatrix(lut.m)
    out.postConcat(android.graphics.ColorMatrix().apply { setSaturation(saturation) })
    val t = 128f * (1f - contrast) + light
    out.postConcat(
        android.graphics.ColorMatrix(
            floatArrayOf(contrast,0f,0f,0f,t, 0f,contrast,0f,0f,t, 0f,0f,contrast,0f,t, 0f,0f,0f,1f,0f)
        )
    )
    return out.array.copyOf()
}

private fun load(ctx: Context, uri: Uri): Bitmap =
    ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(info.size.width, info.size.height)
        if (longest > 4096) decoder.setTargetSampleSize((longest + 4095) / 4096)
    }

private fun save(ctx: Context, src: Bitmap, matrix: FloatArray) {
    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    val paint = Paint().apply {
        colorFilter = android.graphics.ColorMatrixColorFilter(matrix)
    }
    Canvas(out).drawBitmap(src, 0f, 0f, paint)
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, "CamXly_Studio_${System.currentTimeMillis()}.jpg")
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/CamXly")
    }
    val r = ctx.contentResolver
    val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("Could not create file")
    try {
        r.openOutputStream(uri)!!.use {
            check(out.compress(Bitmap.CompressFormat.JPEG, 95, it)) { "Could not encode image" }
        }
    } catch (t: Throwable) {
        r.delete(uri, null, null)
        throw t
    } finally {
        out.recycle()
    }
}

@Composable
fun Studio(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var bitmap by remember { mutableStateOf<Bitmap?>(null) }
    var lut by remember { mutableStateOf(Lut.ORIGINAL) }
    var light by remember { mutableFloatStateOf(0f) }
    var contrast by remember { mutableFloatStateOf(1f) }
    var saturation by remember { mutableFloatStateOf(1f) }
    var saving by remember { mutableStateOf(false) }
    BackHandler(onBack = onBack)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            bitmap = withContext(Dispatchers.IO) { runCatching { load(ctx, uri) }.getOrNull() }
            if (bitmap == null) Toast.makeText(ctx, "Couldn't open that photo", Toast.LENGTH_SHORT).show()
        }
    }
    val matrix = grade(lut, light, contrast, saturation)

    Column(
        Modifier.fillMaxSize().background(Ink).systemBarsPadding().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Chip("← Back", false, onBack)
            Text("Studio", color = Gold, fontSize = 24.sp, fontFamily = FontFamily.Serif)
            Chip("Open", bitmap == null) {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp), Alignment.Center) {
            val b = bitmap
            if (b == null) Text("Open a photo to begin", color = Ivory)
            else Image(
                b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                colorFilter = ColorFilter.colorMatrix(ColorMatrix(matrix))
            )
        }
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            Arrangement.spacedBy(8.dp)
        ) {
            Lut.entries.forEach { l -> Chip(l.title, l == lut) { lut = l } }
        }
        Dial("Light", light, -80f..80f) { light = it }
        Dial("Contrast", contrast, 0.5f..1.8f) { contrast = it }
        Dial("Color", saturation, 0f..2f) { saturation = it }
        Chip(if (saving) "Saving…" else "Save copy", bitmap != null) {
            val b = bitmap
            if (b != null && !saving) scope.launch {
                saving = true
                val result = withContext(Dispatchers.IO) { runCatching { save(ctx, b, matrix) } }
                saving = false
                Toast.makeText(
                    ctx,
                    if (result.isSuccess) "Saved to Pictures/CamXly" else "Save failed: ${result.exceptionOrNull()?.message}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}
