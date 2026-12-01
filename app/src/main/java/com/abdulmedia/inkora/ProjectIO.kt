package com.abdulmedia.inkora

import kotlin.math.min
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * .inkora project file = a zip containing document.json + one PNG per layer.
 */
object ProjectIO {

    /** Immutable copy of a document, safe to write on a background thread. */
    class Snapshot(
        val width: Int,
        val height: Int,
        val background: Int,
        val backgroundVisible: Boolean,
        val active: Int,
        val layers: List<LayerSnap>,
        val guide: JSONObject,
        val groups: List<LayerGroup> = emptyList()
    ) {
        /** a document with these layers and groups (the snapshot's bitmaps are used as they are) */
        fun toDocument(): Document {
            val d = Document(width, height)
            d.backgroundColor = background
            d.backgroundVisible = backgroundVisible
            for (g in groups) d.groups[g.id] = g.copy()
            for (l in layers) d.layers.add(Layer(l.bitmap, l.name).apply {
                visible = l.visible; opacity = l.opacity; alphaLock = l.alphaLock; isClippingMask = l.clipping
                blend = runCatching { LayerBlend.valueOf(l.blend) }.getOrDefault(LayerBlend.NORMAL)
                groupId = l.group
                shadow = l.shadow
                reference = l.reference
                isLayerMask = l.mask
                adjust = l.adjust?.let { runCatching { AdjustSettings.fromJson(JSONObject(it)) }.getOrNull() }
                scene = l.scene?.let { runCatching { Scene3D.fromJson(JSONObject(it)) }.getOrNull() }
            })
            d.activeIndex = active
            d.clampActive()
            return d
        }
    }

    fun guideToJson(g: GuideSettings) = JSONObject().apply {
        put("type", g.type.name)
        put("size", g.size.toDouble())
        put("thickness", g.thicknessDp.toDouble())
        put("opacity", g.opacity.toDouble())
        put("color", g.color)
        put("assisted", g.assisted)
        put("vps", JSONArray().apply { g.vps.forEach { put(it.toDouble()) } })
    }

    fun guideFromJson(o: JSONObject?, g: GuideSettings) {
        if (o == null) return
        g.type = runCatching { GuideType.valueOf(o.optString("type", "OFF")) }.getOrDefault(GuideType.OFF)
        g.size = o.optDouble("size", 100.0).toFloat()
        g.thicknessDp = o.optDouble("thickness", 1.2).toFloat()
        g.opacity = o.optDouble("opacity", 0.55).toFloat()
        g.color = o.optInt("color", g.color)
        g.assisted = o.optBoolean("assisted", false)
        val arr = o.optJSONArray("vps")
        if (arr != null && arr.length() >= 2) {
            // older projects have fewer points: the rest keep their defaults
            for (i in 0 until min(arr.length(), g.vps.size)) g.vps[i] = arr.getDouble(i).toFloat()
            g.version++
        }
    }

    class LayerSnap(
        val name: String, val visible: Boolean, val opacity: Float,
        val blend: String, val alphaLock: Boolean, val bitmap: Bitmap,
        val vector: String? = null,
        val clipping: Boolean = false,
        val group: Int? = null,
        val shadow: Boolean = false,
        val scene: String? = null,
        val reference: Boolean = false,
        val mask: Boolean = false,
        val adjust: String? = null
    )

    /**
     * [copy] false = the snapshot shares the layers' own pixels (no extra memory): only for writing
     * right away while nothing can paint, and its bitmaps must never be recycled.
     */
    fun snapshot(doc: Document, copy: Boolean = true): Snapshot {
        doc.normalizeGroups()
        val used = doc.layers.mapNotNull { it.groupId }.toSet()
        return Snapshot(
            doc.width, doc.height, doc.backgroundColor, doc.backgroundVisible, doc.activeIndex,
            doc.layers.map {
                LayerSnap(it.name, it.visible, it.opacity, it.blend.name, it.alphaLock,
                    if (copy) it.bitmap.copy(Bitmap.Config.ARGB_8888, false) else it.bitmap,
                    it.vector?.let { v -> VGeom.toJson(v).toString() }, it.isClippingMask, it.groupId,
                    it.shadow, it.scene?.toJson()?.toString(), it.reference, it.isLayerMask,
                    it.adjust?.toJson()?.toString())
            },
            guideToJson(doc.guide),
            doc.groups.values.filter { it.id in used }.map { it.copy() }
        )
    }

    fun write(s: Snapshot, out: OutputStream) {
        ZipOutputStream(out.buffered()).use { zip ->
            val json = JSONObject()
            json.put("app", "Inkora")
            json.put("version", 1)
            json.put("width", s.width)
            json.put("height", s.height)
            json.put("background", s.background)
            json.put("backgroundVisible", s.backgroundVisible)
            json.put("active", s.active)
            json.put("guide", s.guide)
            val arr = JSONArray()
            s.layers.forEachIndexed { i, l ->
                val file = "layer_$i.png"
                arr.put(JSONObject().apply {
                    put("name", l.name)
                    put("visible", l.visible)
                    put("opacity", l.opacity.toDouble())
                    put("blend", l.blend)
                    put("alphaLock", l.alphaLock)
                    put("clipping", l.clipping)
                    l.group?.let { put("group", it) }
                    if (l.shadow) put("shadow", true)
                    if (l.reference) put("reference", true)
                    if (l.mask) put("mask", true)
                    if (l.adjust != null) put("adjust", JSONObject(l.adjust))
                    if (l.scene != null) put("scene", JSONObject(l.scene))
                    put("file", file)
                    if (l.vector != null) put("vector", JSONArray(l.vector))
                })
                zip.putNextEntry(ZipEntry(file))
                l.bitmap.compress(Bitmap.CompressFormat.PNG, 100, zip)
                zip.closeEntry()
            }
            json.put("layers", arr)
            if (s.groups.isNotEmpty()) json.put("groups", JSONArray().apply {
                for (g in s.groups) put(JSONObject().apply {
                    put("id", g.id); put("name", g.name); put("visible", g.visible)
                    put("opacity", g.opacity.toDouble()); put("blend", g.blend.name); put("collapsed", g.collapsed)
                })
            })
            zip.putNextEntry(ZipEntry("document.json"))
            zip.write(json.toString(2).toByteArray())
            zip.closeEntry()
        }
    }

    /** a project file bigger than this (unpacked) is not opened: a broken or hostile file can't fill the memory */
    private const val MAX_PROJECT = 1_500L * 1024 * 1024

    fun read(input: InputStream): Document {
        val files = HashMap<String, ByteArray>()
        var total = 0L
        ZipInputStream(input.buffered()).use { zip ->
            var e = zip.nextEntry
            while (e != null) {
                if (!e.isDirectory) {
                    val data = BrushImport.readLimited(zip, MAX_PROJECT - total)
                    total += data.size
                    files[e.name] = data
                }
                e = zip.nextEntry
            }
        }
        val jsonBytes = files["document.json"] ?: throw IllegalArgumentException("Not an Inkora project")
        val json = JSONObject(String(jsonBytes))
        val w = json.getInt("width"); val h = json.getInt("height")
        require(w in 1..16384 && h in 1..16384 && w.toLong() * h <= 64_000_000L) { "This canvas is too large" }
        val doc = Document(w, h)
        doc.backgroundColor = json.optInt("background", 0xFFFFFFFF.toInt())
        doc.backgroundVisible = json.optBoolean("backgroundVisible", true)
        guideFromJson(json.optJSONObject("guide"), doc.guide)
        // groups get new ids here, so they never clash with groups of other open artworks
        val groupIds = HashMap<Int, Int>()
        json.optJSONArray("groups")?.let { ga ->
            for (k in 0 until ga.length()) {
                val o = ga.optJSONObject(k) ?: continue
                val g = LayerGroup(o.optString("name", "Group"))
                g.visible = o.optBoolean("visible", true)
                g.opacity = o.optDouble("opacity", 1.0).toFloat().coerceIn(0f, 1f)
                g.blend = runCatching { LayerBlend.valueOf(o.optString("blend", "NORMAL")) }.getOrDefault(LayerBlend.NORMAL)
                g.collapsed = o.optBoolean("collapsed", false)
                groupIds[o.optInt("id")] = g.id
                doc.groups[g.id] = g
            }
        }
        doc.groupNameCounter = doc.groups.size + 1
        val arr = json.getJSONArray("layers")
        val opts = BitmapFactory.Options().apply {
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val bytes = files[o.getString("file")] ?: continue
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: continue
            val bmp = if (decoded.width == doc.width && decoded.height == doc.height && decoded.isMutable) decoded
            else Bitmap.createScaledBitmap(decoded, doc.width, doc.height, true).copy(Bitmap.Config.ARGB_8888, true)
            val layer = Layer(bmp, o.optString("name", "Layer ${i + 1}"))
            layer.visible = o.optBoolean("visible", true)
            layer.opacity = o.optDouble("opacity", 1.0).toFloat()
            layer.blend = runCatching { LayerBlend.valueOf(o.optString("blend", "NORMAL")) }.getOrDefault(LayerBlend.NORMAL)
            layer.alphaLock = o.optBoolean("alphaLock", false)
            layer.isClippingMask = o.optBoolean("clipping", false)
            layer.shadow = o.optBoolean("shadow", false)
            layer.reference = o.optBoolean("reference", false)
            layer.isLayerMask = o.optBoolean("mask", false)
            layer.adjust = AdjustSettings.fromJson(o.optJSONObject("adjust"))
            o.optJSONObject("scene")?.let { so -> layer.scene = runCatching { Scene3D.fromJson(so) }.getOrNull() }
            if (o.has("group")) layer.groupId = groupIds[o.optInt("group")]
            o.optJSONArray("vector")?.let { va ->
                val data = VGeom.fromJson(va)
                layer.vector = data
                data.render(layer.bitmap)
            }
            doc.layers.add(layer)
        }
        if (doc.layers.isEmpty()) doc.layers.add(doc.createLayer())
        doc.layerNameCounter = doc.layers.size + 1
        doc.normalizeGroups()
        doc.activeIndex = json.optInt("active", 0)
        doc.clampActive()
        return doc
    }

    // ---------- autosave ----------

    fun autosaveFile(ctx: Context) = File(ctx.filesDir, "autosave.inkora")

    fun writeAutosave(ctx: Context, s: Snapshot) {
        val tmp = File(ctx.filesDir, "autosave.tmp")
        tmp.outputStream().use { write(s, it) }
        val dst = autosaveFile(ctx)
        if (!tmp.renameTo(dst)) {
            tmp.copyTo(dst, overwrite = true)
            tmp.delete()
        }
    }

    fun readAutosave(ctx: Context): Document? {
        val f = autosaveFile(ctx)
        if (!f.exists()) return null
        return runCatching { f.inputStream().use { read(it) } }.getOrNull()
    }

    // ---------- export to gallery ----------

    fun exportToGallery(ctx: Context, bmp: Bitmap, jpeg: Boolean): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "Inkora_$stamp." + if (jpeg) "jpg" else "png")
            put(MediaStore.Images.Media.MIME_TYPE, if (jpeg) "image/jpeg" else "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Inkora")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            resolver.openOutputStream(uri)?.use { out ->
                if (jpeg) bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
                else bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            } ?: return null
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (t: Throwable) {
            resolver.delete(uri, null, null)
            return null
        }
    }

    /** Loads a photo, scaled down so it is not bigger than maxW x maxH. */
    fun decodeImage(ctx: Context, uri: Uri, maxW: Int, maxH: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW || bounds.outHeight / (sample * 2) >= maxH) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        // phone cameras save the picture sideways and note how to turn it: turned the right way up here
        val orient = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { android.media.ExifInterface(it).getAttributeInt(
                android.media.ExifInterface.TAG_ORIENTATION, android.media.ExifInterface.ORIENTATION_NORMAL) }
        }.getOrNull() ?: android.media.ExifInterface.ORIENTATION_NORMAL
        val m = android.graphics.Matrix()
        when (orient) {
            android.media.ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            android.media.ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            android.media.ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            android.media.ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            android.media.ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return bmp
        }
        val turned = runCatching { Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true) }.getOrNull() ?: return bmp
        if (turned !== bmp) bmp.recycle()
        return turned
    }
}
