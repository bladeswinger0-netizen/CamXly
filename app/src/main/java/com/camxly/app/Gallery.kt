package com.camxly.app

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.widget.VideoView
import androidx.compose.ui.viewinterop.AndroidView
import android.net.Uri
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Gallery {
    data class Item(val uri: Uri, val video: Boolean, val name: String, val added: Long)

    /** Everything CamXly saved (photos, RAW, videos, scans), newest first. */
    fun query(ctx: Context, limit: Int = 1000): List<Item> {
        val out = mutableListOf<Item>()
        fun scan(base: Uri, video: Boolean) {
            val proj = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_ADDED,
            )
            val sel = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("DCIM/CamXly%", "Pictures/CamXly%")
            ctx.contentResolver.query(base, proj, sel, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
                while (c.moveToNext() && out.size < limit * 2) {
                    out += Item(ContentUris.withAppendedId(base, c.getLong(0)), video, c.getString(1) ?: "", c.getLong(2))
                }
            }
        }
        scan(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false)
        scan(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
        return out.sortedByDescending { it.added }.take(limit)
    }
}

@Composable
fun Thumb(uri: Uri, px: Int) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { ctx.contentResolver.loadThumbnail(uri, android.util.Size(px, px), null) }.getOrNull()
        }
    }
    bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
}

@Composable
fun GalleryScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var list by remember { mutableStateOf(listOf<Gallery.Item>()) }
    var loaded by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf<Int?>(null) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var speed by remember { mutableFloatStateOf(1f) }
    LaunchedEffect(player, speed) {
        player?.let { runCatching { it.playbackParams = PlaybackParams().setSpeed(speed) } }
    }
    LaunchedEffect(Unit) {
        list = withContext(Dispatchers.IO) { Gallery.query(ctx) }
        loaded = true
    }
    val back = { if (open != null) open = null else onBack() }
    BackHandler(onBack = back)

    Column(Modifier.fillMaxSize().background(Ink).systemBarsPadding().padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Chip("← Back", false, back)
            Text("GALLERY", color = Ivory, fontSize = 18.sp, fontFamily = FontFamily.Serif, letterSpacing = 2.sp)
            Text("${list.size}", color = Ivory, fontSize = 13.sp, modifier = Modifier.width(48.dp))
        }
        Spacer(Modifier.height(10.dp))
        val idx = open
        val item = idx?.let { list.getOrNull(it) }
        if (item == null) {
            if (loaded && list.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) {
                Text("Nothing captured yet", color = Ivory.copy(alpha = 0.6f))
            } else LazyVerticalGrid(
                GridCells.Fixed(3),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                itemsIndexed(list) { i, it ->
                    Box(
                        Modifier.aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(Glass)
                            .clickable { open = i }
                    ) {
                        Thumb(it.uri, 320)
                        if (it.video) Text(
                            "▶", color = Gold, fontSize = 22.sp, modifier = Modifier.align(Alignment.Center)
                        )
                    }
                }
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth(), Alignment.Center) {
                if (item.video) {
                    key(item.uri) {
                        AndroidView(
                            factory = { c ->
                                VideoView(c).apply {
                                    setVideoURI(item.uri)
                                    setOnPreparedListener { m ->
                                        m.isLooping = true
                                        player = m
                                        start()
                                    }
                                }
                            },
                            onRelease = { it.stopPlayback(); player = null },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                } else {
                    val full by produceState<Bitmap?>(null, item.uri) {
                        value = withContext(Dispatchers.IO) {
                            runCatching {
                                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, item.uri)) { d, info, _ ->
                                    d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                                    val longest = maxOf(info.size.width, info.size.height)
                                    if (longest > 2600) d.setTargetSampleSize((longest + 2599) / 2600)
                                }
                            }.getOrNull()
                        }
                    }
                    full?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
                        ?: Text("Opening…", color = Ivory)
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(item.name, color = Ivory.copy(alpha = 0.6f), fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
            if (item.video) {
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                    listOf(0.25f, 0.5f, 1f, 2f).forEach { sp ->
                        Chip("${if (sp < 1f) sp.toString().trimStart('0') else sp.toInt().toString()}×", speed == sp) { speed = sp }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceEvenly) {
                Chip("‹ Prev", false) { if (idx!! > 0) open = idx - 1 }
                Chip("Share", false) {
                    val send = Intent(Intent.ACTION_SEND).setType(if (item.video) "video/*" else "image/*")
                        .putExtra(Intent.EXTRA_STREAM, item.uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    runCatching { ctx.startActivity(Intent.createChooser(send, "Share")) }
                }
                Chip("Delete", false) {
                    val gone = runCatching { ctx.contentResolver.delete(item.uri, null, null) }.getOrDefault(0)
                    if (gone > 0) {
                        val next = list.toMutableList().also { it.removeAt(idx!!) }
                        list = next
                        open = if (next.isEmpty()) null else idx!!.coerceAtMost(next.size - 1)
                    } else Toast.makeText(ctx, "Can't delete this file from here", Toast.LENGTH_SHORT).show()
                }
                Chip("Next ›", false) { if (idx!! < list.size - 1) open = idx + 1 }
            }
        }
    }
}
