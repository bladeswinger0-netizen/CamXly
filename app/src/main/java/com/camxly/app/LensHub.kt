package com.camxly.app

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.util.Size
import kotlin.math.atan
import kotlin.math.roundToInt
import kotlin.math.sqrt

enum class Role { ULTRAWIDE, MAIN, TELE, MACRO, FRONT, OTHER }

/** One physical or logical camera found on the phone, listed by Android or not. */
data class LensInfo(
    val id: String,
    val front: Boolean,
    val listed: Boolean,            // reported by getCameraIdList()
    val logicalParent: String?,     // set when this ID is a physical member of a logical camera
    val eqFocal: Float,             // 35 mm equivalent focal length, 0 when unknown
    val zoomX: Float,               // eqFocal relative to the main lens (0.5 = ultrawide)
    val role: Role,
    val minFocusD: Float,
    val rawCapable: Boolean,
    val maxJpeg: Size?,
    val label: String,
) {
    /** Short tag used in file names. */
    val tag: String
        get() = when (role) {
            Role.ULTRAWIDE -> "UW"
            Role.MAIN -> "MAIN"
            Role.TELE -> "TELE"
            Role.MACRO -> "MACRO"
            Role.FRONT -> "FRONT"
            Role.OTHER -> "ID$id"
        }
}

/**
 * Looks at every camera ID the phone will answer for, not only the ones getCameraIdList()
 * reports. Some phones (Motorola among them) hide the ultrawide from apps' ID list but still
 * answer getCameraCharacteristics()/openCamera() for it, or expose it as a physical member of a
 * logical camera.
 */
object LensHub {
    class Scan(
        val lenses: List<LensInfo>,
        val notes: List<String>,
        /** logical camera ID -> its physical camera IDs */
        val logicals: Map<String, List<String>>,
        /** a back logical camera whose zoom range goes below 1x (ID, lowest ratio), API 30+ */
        val zoomLogical: Pair<String, Float>?,
        val concurrent: List<Set<String>>,
    ) {
        fun byId(id: String) = lenses.firstOrNull { it.id == id }
        fun backs() = lenses.filter { !it.front }

        /** A logical camera that has both IDs as physical members, if one exists. */
        fun logicalFor(a: String, b: String): String? =
            logicals.entries.firstOrNull { it.value.contains(a) && it.value.contains(b) }?.key

        fun concurrentOk(a: String, b: String) = concurrent.any { it.contains(a) && it.contains(b) }
    }

    fun scan(context: Context): Scan {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val notes = ArrayList<String>()
        val listed = runCatching { mgr.cameraIdList.toList() }.getOrDefault(emptyList())
        notes += "Camera IDs reported by Android: ${if (listed.isEmpty()) "none" else listed.joinToString(", ")}"

        val chars = LinkedHashMap<String, CameraCharacteristics>()
        fun load(id: String): Boolean {
            if (chars.containsKey(id)) return true
            return try {
                chars[id] = mgr.getCameraCharacteristics(id)
                true
            } catch (t: Throwable) {
                false
            }
        }

        val hiddenHits = ArrayList<String>()
        val candidates = (listed + (0..9).map { it.toString() }).distinct()
        for (id in candidates) {
            if (load(id) && id !in listed) hiddenHits += id
        }
        if (hiddenHits.isNotEmpty()) notes += "Hidden IDs that still answered: ${hiddenHits.joinToString(", ")}"

        // Physical members of logical cameras (some are not in the ID list at all).
        val logicals = LinkedHashMap<String, List<String>>()
        val parent = HashMap<String, String>()
        for ((id, c) in chars.toMap()) {
            val phys = runCatching { c.physicalCameraIds.toList() }.getOrDefault(emptyList())
            if (phys.isNotEmpty()) {
                logicals[id] = phys
                for (p in phys) {
                    if (p != id) {
                        if (!load(p)) notes += "Physical ID $p of logical camera $id could not be queried"
                        if (!parent.containsKey(p)) parent[p] = id
                    }
                }
            }
        }
        if (logicals.isNotEmpty()) {
            notes += "Logical cameras: " + logicals.entries.joinToString("; ") { "${it.key} = ${it.value.joinToString("+")}" }
        }

        fun front(c: CameraCharacteristics) = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        fun usable(c: CameraCharacteristics): Boolean {
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
            return caps.isEmpty() || caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)
        }
        fun eq(c: CameraCharacteristics): Float {
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
            val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
            val diag = sqrt(s.width * s.width + s.height * s.height)
            return if (diag <= 0f) 0f else f * 43.27f / diag
        }

        fun fov(c: CameraCharacteristics): Float {
            val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return 0f
            val s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return 0f
            return if (f <= 0f) 0f else Math.toDegrees(2.0 * atan((s.width / (2f * f)).toDouble())).toFloat()
        }

        val usableIds = chars.filter { usable(it.value) }.keys.toList()
        val backIds = usableIds.filter { !front(chars.getValue(it)) }
        val mainId = backIds.firstOrNull { it == "0" } ?: backIds.firstOrNull { it in listed } ?: backIds.firstOrNull()
        val eqMain = mainId?.let { eq(chars.getValue(it)) } ?: 0f

        val out = ArrayList<LensInfo>()
        for (id in usableIds) {
            val c = chars.getValue(id)
            val isFront = front(c)
            val e = eq(c)
            val ratio = if (e > 0f && eqMain > 0f) e / eqMain else 1f
            val minD = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            val role = when {
                isFront -> Role.FRONT
                id == mainId -> Role.MAIN
                ratio < 0.75f || fov(c) > 100f -> Role.ULTRAWIDE
                ratio > 1.6f -> Role.TELE
                minD >= 12f -> Role.MACRO
                else -> Role.OTHER
            }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList().orEmpty()
            val raw = caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) &&
                c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.RAW_SENSOR)?.isNotEmpty() == true
            val maxJpeg = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
            val x = (ratio * 10f).roundToInt() / 10f
            val nice = when (role) {
                Role.FRONT -> "Selfie"
                Role.MAIN -> "1×"
                Role.ULTRAWIDE -> if (minD >= 10f) "${trim(x)}× / Macro" else "${trim(x)}×"
                Role.TELE -> "${trim(x)}×"
                Role.MACRO -> "Macro"
                Role.OTHER -> "${trim(x)}× alt"
            }
            val mp = maxJpeg?.let { (it.width.toLong() * it.height / 1_000_000.0).roundToInt() } ?: 0
            val label = "$nice · ID $id" + if (mp > 0) " · ${mp}MP" else ""
            out += LensInfo(id, isFront, id in listed, parent[id], e, x, role, minD, raw, maxJpeg, label)
        }
        val order = listOf(Role.ULTRAWIDE, Role.MACRO, Role.MAIN, Role.OTHER, Role.TELE, Role.FRONT)
        val sorted = out.sortedWith(compareBy({ order.indexOf(it.role) }, { it.id }))
        for (l in sorted) {
            notes += "${l.label}: " + (if (l.listed) "listed" else "HIDDEN") +
                (if (l.logicalParent != null) ", member of logical ${l.logicalParent}" else "") +
                (if (l.rawCapable) ", RAW" else "")
        }
        if (sorted.count { !it.front } < 2) notes += "Only one back camera could be found by any route."

        var zoomLogical: Pair<String, Float>? = null
        if (Build.VERSION.SDK_INT >= 30) {
            for (id in backIds) {
                val r = chars.getValue(id).get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) ?: continue
                if (r.lower < 0.95f && (zoomLogical == null || r.lower < zoomLogical.second)) zoomLogical = id to r.lower
            }
            if (zoomLogical != null) notes += "Camera ${zoomLogical.first} zooms down to ${"%.2f".format(zoomLogical.second)}×"
        }
        val conc = if (Build.VERSION.SDK_INT >= 30) {
            runCatching { mgr.concurrentCameraIds.map { it.toSet() } }.getOrDefault(emptyList())
        } else emptyList()
        notes += "Concurrent camera sets: " + if (conc.isEmpty()) "none" else conc.joinToString(" | ") { it.joinToString("+") }
        return Scan(sorted, notes, logicals, zoomLogical, conc)
    }

    private fun trim(x: Float) = if (x == x.toInt().toFloat()) x.toInt().toString() else "%.1f".format(x)
}
