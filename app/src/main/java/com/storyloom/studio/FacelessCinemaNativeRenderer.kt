package com.storyloom.studio

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Log
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Native Android Canvas renderer for `faceless-cinema` (API 24+).
 *
 * v2 Upgrades:
 * - Compact `story_v2.json` keys (`img`, `d`, `m`, `tr`, `fx`, `z`, `p`, `layers`) with full backward compatibility.
 * - Cross-boundary cinematic transitions spanning tail of Scene A + head of Scene B:
 *   cut, dissolve, fade_black, flash, ink_bloom, paper_rip, glitch_slice,
 *   iris_focus, whip_pan, flash_negative, smoke_curtain, blinds_shatter.
 * - 16 atmospheric effects (vignette, dust, snow, rain, alarm_glow, sunrise_rays, breath, fog,
 *   heartbeat, embers, lightning, film_burn, film_grain, speed_lines, crt_scanlines, rain_drops).
 * - Layered cutout character mode (`layers[]`):
 *   - `fade_step`: single-image fade-out -> relocate -> fade-in with manual or auto `steps` and `move_dur`.
 *   - `pose_swap`: multi-pose crossfade every `swap_every` seconds along path.
 *   - `glide`: smooth continuous path glide with optional `sway`.
 *   - Soft white-background keying (`key_white: true`) cached per pose to avoid per-frame pixel loops.
 */
object FacelessCinemaNativeRenderer {

    private const val TAG = "FacelessNative"

    private data class MoodStyle(val tintColor: Int, val bg1: Int, val bg2: Int)

    private val MOODS = mapOf(
        "cold"   to MoodStyle(Color.argb(61, 38, 60, 92),    Color.rgb(24, 33, 46),  Color.rgb(57, 72, 92)),
        "storm"  to MoodStyle(Color.argb(68, 28, 42, 62),    Color.rgb(18, 25, 36),  Color.rgb(45, 58, 76)),
        "warm"   to MoodStyle(Color.argb(41, 180, 118, 52),  Color.rgb(42, 27, 18),  Color.rgb(107, 67, 38)),
        "night"  to MoodStyle(Color.argb(87, 12, 18, 36),    Color.rgb(9, 13, 24),   Color.rgb(27, 40, 66)),
        "alarm"  to MoodStyle(Color.argb(56, 160, 28, 34),   Color.rgb(22, 9, 12),   Color.rgb(74, 21, 27)),
        "dawn"   to MoodStyle(Color.argb(41, 142, 112, 148), Color.rgb(37, 32, 56),  Color.rgb(109, 86, 104)),
        "golden" to MoodStyle(Color.argb(46, 235, 168, 58),  Color.rgb(61, 43, 31),  Color.rgb(216, 154, 60)),
        "sepia"  to MoodStyle(Color.argb(66, 124, 92, 54),   Color.rgb(36, 27, 18),  Color.rgb(110, 84, 56)),
        "noir"   to MoodStyle(Color.argb(82, 0, 0, 0),       Color.rgb(11, 11, 13),  Color.rgb(44, 45, 51))
    )

    private val INVERT_FILTER = ColorMatrixColorFilter(
        ColorMatrix(floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f
        ))
    )

    private fun clamp(v: Float, a: Float, b: Float): Float = if (v < a) a else if (v > b) b else v
    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    private fun easeInOut(tRaw: Float): Float {
        val t = clamp(tRaw, 0f, 1f)
        return if (t < 0.5f) 2f * t * t else 1f - ((-2f * t + 2f) * (-2f * t + 2f)) / 2f
    }

    private fun applyEasing(tRaw: Float, easing: String): Float {
        val t = clamp(tRaw, 0f, 1f)
        return when (easing.trim().lowercase()) {
            "linear" -> t
            "ease_in" -> t * t
            "ease_out" -> 1f - (1f - t) * (1f - t)
            else -> easeInOut(t)
        }
    }

    private fun sceneImage(s: JSONObject): String =
        s.optString("img", s.optString("image", "")).trim()

    private fun sceneDuration(s: JSONObject): Double {
        if (s.has("d")) return max(0.5, s.optDouble("d", 5.0))
        if (s.has("duration")) return max(0.5, s.optDouble("duration", 5.0))
        if (s.has("start") && s.has("end")) return max(0.5, s.optDouble("end", 5.0) - s.optDouble("start", 0.0))
        return 5.0
    }

    private fun sceneMood(s: JSONObject, defaults: JSONObject?): String {
        val m = s.optString("m", s.optString("mood", "")).trim().lowercase()
        if (m.isNotEmpty() && m != "auto") return m
        val dm = defaults?.optString("m", defaults.optString("mood", "cold"))?.trim()?.lowercase() ?: "cold"
        return if (dm.isNotEmpty() && dm != "auto") dm else "cold"
    }

    private fun sceneTrans(s: JSONObject, defaults: JSONObject?): String {
        val tr = s.optString("tr", s.optString("transition_out", "")).trim().lowercase()
        if (tr.isNotEmpty() && tr != "auto") return tr
        val dt = defaults?.optString("tr", defaults.optString("transition_out", "dissolve"))?.trim()?.lowercase() ?: "dissolve"
        return if (dt.isNotEmpty() && dt != "auto") dt else "dissolve"
    }

    private fun sceneTransDur(tr: String, s: JSONObject, defaults: JSONObject?): Double {
        if (s.has("td")) return max(0.15, s.optDouble("td", 0.8))
        if (s.has("transition_duration")) return max(0.15, s.optDouble("transition_duration", 0.8))
        if (defaults != null && (defaults.has("td") || defaults.has("transition_duration"))) {
            return max(0.15, defaults.optDouble("td", defaults.optDouble("transition_duration", 0.8)))
        }
        return when (tr) {
            "fade_black" -> 1.15
            "smoke_curtain", "ink_bloom" -> 1.0
            "whip_pan", "flash_negative", "glitch_slice" -> 0.55
            "flash" -> 0.70
            "cut" -> 0.0
            else -> 0.80
        }
    }

    private fun sceneEffects(s: JSONObject, defaults: JSONObject?): JSONArray? =
        s.optJSONArray("fx") ?: s.optJSONArray("effects") ?: defaults?.optJSONArray("fx") ?: defaults?.optJSONArray("effects")

    private fun sceneLayers(s: JSONObject): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        val arr = s.optJSONArray("layers")
        if (arr != null) {
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        } else {
            s.optJSONObject("layer")?.let { out.add(it) }
        }
        return out
    }

    private fun collectNeededImages(scene: JSONObject?, out: MutableSet<String>) {
        if (scene == null) return
        sceneImage(scene).takeIf { it.isNotBlank() }?.let { out.add(it) }
        for (layer in sceneLayers(scene)) {
            val poses = layer.optJSONArray("poses")
            if (poses != null) {
                for (i in 0 until poses.length()) {
                    poses.optString(i, "").takeIf { it.isNotBlank() }?.let { out.add(it) }
                }
            }
            layer.optString("img", layer.optString("image", "")).takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
    }

    private fun calculateInSampleSize(rawW: Int, rawH: Int, reqMaxSide: Int): Int {
        var inSampleSize = 1
        val maxRaw = max(rawW, rawH)
        while ((maxRaw / (inSampleSize * 2)) >= reqMaxSide) inSampleSize *= 2
        return inSampleSize
    }

    private fun lookupUri(name: String, imageFilesByName: Map<String, Uri>): Uri? {
        if (name.isBlank()) return null
        val t = name.trim()
        imageFilesByName[t]?.let { return it }
        val lower = t.lowercase()
        imageFilesByName.entries.firstOrNull { it.key.trim().lowercase() == lower }?.let { return it.value }
        val base = lower.substringBeforeLast(".")
        if (base.isNotEmpty()) {
            imageFilesByName.entries.firstOrNull {
                it.key.trim().lowercase().substringBeforeLast(".") == base
            }?.let { return it.value }
        }
        return null
    }

    private fun decodeBitmap(context: Context, uri: Uri, maxSide: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxSide)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val orig = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val scale = minOf(1f, maxSide.toFloat() / maxOf(orig.width, orig.height).toFloat())
            if (scale < 0.99f) {
                val nw = max(1, (orig.width * scale).roundToInt())
                val nh = max(1, (orig.height * scale).roundToInt())
                Bitmap.createScaledBitmap(orig, nw, nh, true).also { if (it !== orig) orig.recycle() }
            } else orig
        } catch (e: Exception) {
            Log.w(TAG, "decodeBitmap failed for $uri: ${e.message}")
            null
        }
    }

    private val AUTO_KEY_COLOR = -2 // Sentinel: auto-detect dominant border chroma color

    private fun detectEdgeKeyColor(src: Bitmap): Int? {
        val w = src.width
        val h = src.height
        if (w <= 2 || h <= 2) return null
        val samples = ArrayList<Int>(64)
        val stepX = max(1, w / 12)
        val stepY = max(1, h / 12)
        var transparentCount = 0
        var totalSamples = 0
        fun take(x: Int, y: Int) {
            val p = src.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1))
            totalSamples++
            if (Color.alpha(p) < 40) {
                transparentCount++
                return
            }
            samples.add(p)
        }
        for (x in 0 until w step stepX) {
            take(x, 0)
            take(x, h - 1)
        }
        for (y in 0 until h step stepY) {
            take(0, y)
            take(w - 1, y)
        }
        if (totalSamples > 0 && transparentCount * 2 >= totalSamples) return null
        if (samples.isEmpty()) return null
        val buckets = HashMap<Int, Int>()
        val sums = HashMap<Int, LongArray>()
        for (c in samples) {
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            val key = ((r / 24) shl 10) or ((g / 24) shl 5) or (b / 24)
            buckets[key] = (buckets[key] ?: 0) + 1
            val acc = sums.getOrPut(key) { LongArray(3) }
            acc[0] += r.toLong()
            acc[1] += g.toLong()
            acc[2] += b.toLong()
        }
        val bestKey = buckets.maxByOrNull { it.value }?.key ?: return null
        val count = buckets[bestKey] ?: 1
        val acc = sums[bestKey] ?: return null
        val avgR = (acc[0] / count).toInt().coerceIn(0, 255)
        val avgG = (acc[1] / count).toInt().coerceIn(0, 255)
        val avgB = (acc[2] / count).toInt().coerceIn(0, 255)
        return Color.rgb(avgR, avgG, avgB)
    }

    private fun parseKeyColor(layer: JSONObject): Int? {
        val kc = layer.optString("key_color", "").trim()
        if (kc.equals("none", ignoreCase = true) || kc.equals("transparent", ignoreCase = true)) return null
        if (kc.equals("auto", ignoreCase = true)) return AUTO_KEY_COLOR
        if (kc.startsWith("#")) {
            return try {
                Color.parseColor(kc)
            } catch (_: Exception) {
                AUTO_KEY_COLOR
            }
        }
        return if (layer.has("key_white") && !layer.optBoolean("key_white", true)) null
        else if (layer.has("key_white") && layer.optBoolean("key_white", false)) Color.WHITE
        else AUTO_KEY_COLOR
    }

    /**
     * Safe edge flood-fill chroma key removal with adjustable tolerance, feather, and defringe (spill suppression).
     * Starts ONLY from image borders and stops at bold ink outlines, so pure-white heads,
     * hands, white lab coats, and enclosed interior colors are NEVER erased.
     */
    private fun createChromaKeyedBitmap(
        src: Bitmap,
        keyColor: Int,
        tolRaw: Float = 115f,
        featherRaw: Float = 0.28f,
        defringe: Boolean = true
    ): Bitmap {
        val resolvedKey = if (keyColor == AUTO_KEY_COLOR) {
            detectEdgeKeyColor(src) ?: return src
        } else {
            keyColor
        }
        val w = src.width
        val h = src.height
        val total = w * h
        val pixels = IntArray(total)
        src.getPixels(pixels, 0, w, 0, 0, w, h)

        val kr = Color.red(resolvedKey)
        val kg = Color.green(resolvedKey)
        val kb = Color.blue(resolvedKey)
        val tol = tolRaw.coerceIn(30f, 220f)
        val featherRatio = featherRaw.coerceIn(0.02f, 0.70f)
        val innerTol = tol * (1f - featherRatio)
        val featherSpan = max(1f, tol - innerTol)
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var head = 0
        var tail = 0

        fun distAt(idx: Int): Float {
            val p = pixels[idx]
            val dr = ((p ushr 16) and 0xFF) - kr
            val dg = ((p ushr 8) and 0xFF) - kg
            val db = (p and 0xFF) - kb
            return sqrt((dr * dr + dg * dg + db * db).toDouble()).toFloat()
        }

        fun enqueueIfMatch(x: Int, y: Int) {
            if (x < 0 || y < 0 || x >= w || y >= h) return
            val idx = y * w + x
            if (visited[idx]) return
            if (distAt(idx) <= tol) {
                visited[idx] = true
                queue[tail++] = idx
            }
        }

        for (x in 0 until w) {
            enqueueIfMatch(x, 0)
            enqueueIfMatch(x, h - 1)
        }
        for (y in 0 until h) {
            enqueueIfMatch(0, y)
            enqueueIfMatch(w - 1, y)
        }

        val greenDom = kg > kr + 30 && kg > kb + 30
        val blueDom = kb > kr + 30 && kb > kg + 30
        val redDom = kr > kg + 30 && kr > kb + 30

        while (head < tail) {
            val idx = queue[head++]
            val p = pixels[idx]
            val a = (p ushr 24) and 0xFF
            val d = distAt(idx)
            if (d <= innerTol) {
                pixels[idx] = 0
            } else {
                val keep = clamp((d - innerTol) / featherSpan, 0f, 1f)
                val na = (a * keep).toInt().coerceIn(0, 255)
                var r = (p ushr 16) and 0xFF
                var g = (p ushr 8) and 0xFF
                var b = p and 0xFF
                if (defringe) {
                    if (greenDom && g > (r + b) / 2) g = (r + b) / 2
                    else if (blueDom && b > (r + g) / 2) b = (r + g) / 2
                    else if (redDom && r > (g + b) / 2) r = (g + b) / 2
                }
                pixels[idx] = (na shl 24) or (r shl 16) or (g shl 8) or b
            }
            val x = idx % w
            val y = idx / w
            enqueueIfMatch(x + 1, y)
            enqueueIfMatch(x - 1, y)
            enqueueIfMatch(x, y + 1)
            enqueueIfMatch(x, y - 1)
        }

        if (defringe && (greenDom || blueDom || redDom)) {
            for (y in 1 until h - 1) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    if (visited[idx]) continue
                    val p = pixels[idx]
                    val a = (p ushr 24) and 0xFF
                    if (a < 20) continue
                    if (visited[idx - 1] || visited[idx + 1] || visited[idx - w] || visited[idx + w]) {
                        var r = (p ushr 16) and 0xFF
                        var g = (p ushr 8) and 0xFF
                        var b = p and 0xFF
                        if (greenDom && g > max(r, b)) g = max(r, b)
                        else if (blueDom && b > max(r, g)) b = max(r, g)
                        else if (redDom && r > max(g, b)) r = max(g, b)
                        pixels[idx] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private class SlidingBitmapCache(
        private val context: Context,
        private val imageFilesByName: Map<String, Uri>,
        private val maxSide: Int
    ) {
        private val cache = HashMap<String, Bitmap>()
        private val keyedCache = HashMap<String, Bitmap>()

        fun retainOnly(neededNames: Set<String>) {
            val normNeeded = neededNames.map { it.trim().lowercase() }.toSet()
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key !in normNeeded) {
                    try { e.value.recycle() } catch (_: Exception) {}
                    it.remove()
                }
            }
            val kit = keyedCache.entries.iterator()
            while (kit.hasNext()) {
                val e = kit.next()
                val baseKey = e.key.substringBefore('|')
                if (baseKey !in normNeeded) {
                    try { e.value.recycle() } catch (_: Exception) {}
                    kit.remove()
                }
            }
        }

        fun get(
            name: String,
            keyColor: Int? = null,
            tol: Float = 115f,
            feather: Float = 0.28f,
            defringe: Boolean = true
        ): Bitmap? {
            if (name.isBlank()) return null
            val key = name.trim().lowercase()
            val kKey = if (keyColor != null) "$key|$keyColor|${tol.toInt()}|${(feather * 100).toInt()}|$defringe" else ""
            if (keyColor != null) {
                keyedCache[kKey]?.let { if (!it.isRecycled) return it }
            } else {
                cache[key]?.let { if (!it.isRecycled) return it }
            }
            var base = cache[key]
            if (base == null || base.isRecycled) {
                val uri = lookupUri(name, imageFilesByName) ?: return null
                base = decodeBitmap(context, uri, maxSide) ?: return null
                cache[key] = base
            }
            if (keyColor == null) return base
            val keyed = createChromaKeyedBitmap(base, keyColor, tol, feather, defringe)
            keyedCache[kKey] = keyed
            return keyed
        }

        fun clear() {
            for (b in cache.values) try { b.recycle() } catch (_: Exception) {}
            for (b in keyedCache.values) try { b.recycle() } catch (_: Exception) {}
            cache.clear()
            keyedCache.clear()
        }
    }

    private fun polylineLength(pts: List<Pair<Float, Float>>): Float {
        var total = 0f
        for (i in 1 until pts.size) {
            val dx = pts[i].first - pts[i - 1].first
            val dy = pts[i].second - pts[i - 1].second
            total += sqrt((dx * dx + dy * dy).toDouble()).toFloat()
        }
        return total
    }

    private fun samplePolyline(pts: List<Pair<Float, Float>>, tRaw: Float): Pair<Float, Float> {
        if (pts.isEmpty()) return 0.5f to 0.58f
        if (pts.size == 1) return pts[0]
        val t = clamp(tRaw, 0f, 1f)
        val total = polylineLength(pts)
        if (total <= 0.0001f) return pts[0]
        val target = total * t
        var acc = 0f
        for (i in 1 until pts.size) {
            val dx = pts[i].first - pts[i - 1].first
            val dy = pts[i].second - pts[i - 1].second
            val seg = sqrt((dx * dx + dy * dy).toDouble()).toFloat()
            if (acc + seg >= target || i == pts.size - 1) {
                val u = if (seg <= 0.0001f) 0f else clamp((target - acc) / seg, 0f, 1f)
                return (pts[i - 1].first + dx * u) to (pts[i - 1].second + dy * u)
            }
            acc += seg
        }
        return pts.last()
    }

    private fun readLayerPath(layer: JSONObject, x0: Float, x1: Float, yNorm: Float): List<Pair<Float, Float>> {
        val pArr = layer.optJSONArray("path")
        if (pArr != null && pArr.length() >= 2) {
            val list = ArrayList<Pair<Float, Float>>(pArr.length())
            for (i in 0 until pArr.length()) {
                val pt = pArr.optJSONArray(i) ?: continue
                if (pt.length() >= 2) {
                    list.add(pt.optDouble(0, 0.5).toFloat() to pt.optDouble(1, yNorm.toDouble()).toFloat())
                }
            }
            if (list.size >= 2) return list
        }
        return listOf(x0 to yNorm, x1 to yNorm)
    }

    private fun calcAutoSteps(dist: Float, dur: Double): Int {
        val byDist = max(2, (dist / 0.16f).roundToInt())
        val maxByTime = max(2, floor(dur / 0.45).toInt())
        return max(2, min(12, min(byDist, maxByTime)))
    }

    fun render(
        context: Context,
        plugin: PluginManager.PluginInfo,
        storyJson: String,
        onProgress: (percent: Int, label: String) -> Unit,
        imageFilesByName: Map<String, Uri>
    ): KaragozRenderer.RenderResult {
        val root = JSONObject(storyJson)
        val meta = root.optJSONObject("meta") ?: root
        val defaults = meta.optJSONObject("defaults")
        val w = meta.optInt("width", 1280)
        val h = meta.optInt("height", 720)
        val fps = meta.optInt("fps", 24).coerceIn(10, 60)
        val endQuoteMeta = meta.optString("end_quote", "")
        val captionsCfg = meta.optJSONObject("captions")
        val captionsEnabled = captionsCfg?.optBoolean("enabled", true) ?: true

        val scenesArr = root.optJSONArray("scenes") ?: JSONArray()
        val scenes = ArrayList<JSONObject>(scenesArr.length())
        val sceneStarts = DoubleArray(scenesArr.length())
        val sceneDurs = DoubleArray(scenesArr.length())
        var totalDuration = 0.0
        for (i in 0 until scenesArr.length()) {
            val s = scenesArr.optJSONObject(i) ?: continue
            val d = sceneDuration(s)
            sceneStarts[scenes.size] = totalDuration
            sceneDurs[scenes.size] = d
            scenes.add(s)
            totalDuration += d
        }
        val duration = max(1.0, totalDuration)
        val totalFrames = max(1, (duration * fps).roundToInt())

        val rendersDir = File(context.filesDir, "sl_renders").apply { if (!exists()) mkdirs() }
        val outFile = File(rendersDir, "plugin_${plugin.id}_${System.currentTimeMillis()}.mp4")

        val maxSide = max(w, h) * 115 / 100
        val bmpCache = SlidingBitmapCache(context, imageFilesByName, maxSide)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val dstRect = RectF()
        val srcRect = Rect()
        val clipPath = Path()
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        val vignetteShader = RadialGradient(
            w * 0.5f, h * 0.5f, w * 0.68f,
            intArrayOf(Color.TRANSPARENT, Color.argb(148, 0, 0, 0)),
            floatArrayOf(0.41f, 1.0f),
            Shader.TileMode.CLAMP
        )

        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var started = false

        try {
            val maxDim = max(w, h)
            val targetBitrate = when {
                maxDim <= 860 -> 750_000
                maxDim <= 1300 -> 1_200_000
                else -> 2_200_000
            }
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 5)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface: Surface = enc.createInputSurface()
            enc.start()
            encoder = enc

            val mx = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            var trackIdx = -1
            var outFrameIdx = 0L
            val info = MediaCodec.BufferInfo()

            fun drain(eos: Boolean) {
                if (eos) enc.signalEndOfInputStream()
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, if (eos) 10_000L else 0L)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos) return
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            trackIdx = mx.addTrack(enc.outputFormat)
                            mx.start()
                            started = true
                        }
                        outIdx >= 0 -> {
                            val buf = enc.getOutputBuffer(outIdx) ?: break
                            if (info.size > 0 && started) {
                                buf.position(info.offset)
                                buf.limit(info.offset + info.size)
                                info.presentationTimeUs = outFrameIdx * 1_000_000L / fps
                                outFrameIdx++
                                mx.writeSampleData(trackIdx, buf, info)
                            }
                            enc.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                        }
                    }
                }
            }

            fun drawPoseBitmap(
                canvas: Canvas,
                bmp: Bitmap,
                cx: Float,
                cy: Float,
                scale: Float,
                alpha: Int,
                swayAngle: Float,
                bobY: Float,
                flip: Boolean = false
            ) {
                if (alpha <= 2 || bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
                val targetH = h * scale
                val ar = bmp.width.toFloat() / bmp.height.toFloat()
                val dh = targetH
                val dw = targetH * ar
                canvas.save()
                canvas.translate(cx, cy + bobY)
                if (abs(swayAngle) > 0.01f) canvas.rotate(swayAngle)
                if (flip) canvas.scale(-1f, 1f)
                dstRect.set(-dw * 0.5f, -dh * 0.5f, dw * 0.5f, dh * 0.5f)
                paint.shader = null
                paint.colorFilter = null
                paint.alpha = alpha.coerceIn(0, 255)
                canvas.drawBitmap(bmp, null, dstRect, paint)
                paint.alpha = 255
                canvas.restore()
            }

            fun drawLayers(canvas: Canvas, scene: JSONObject, localT: Double, dur: Double) {
                val rawLayers = sceneLayers(scene)
                if (rawLayers.isEmpty()) return
                val layers = rawLayers.withIndex().sortedWith(compareBy({ it.value.optInt("z_order", 0) }, { it.index })).map { it.value }
                for (layer in layers) {
                    val posesList = ArrayList<String>()
                    val pArr = layer.optJSONArray("poses")
                    if (pArr != null) {
                        for (i in 0 until pArr.length()) {
                            pArr.optString(i, "").takeIf { it.isNotBlank() }?.let { posesList.add(it) }
                        }
                    }
                    if (posesList.isEmpty()) {
                        layer.optString("img", layer.optString("image", "")).takeIf { it.isNotBlank() }?.let { posesList.add(it) }
                    }
                    if (posesList.isEmpty()) continue

                    val delay = layer.optDouble("delay", 0.0).coerceAtLeast(0.0)
                    if (localT < delay) continue
                    val layerT = localT - delay
                    val availDur = max(0.2, dur - delay)

                    val keyColor = parseKeyColor(layer)
                    val tol = layer.optDouble("tolerance", 115.0).toFloat().coerceIn(30f, 220f)
                    val feather = layer.optDouble("feather", 0.28).toFloat().coerceIn(0.02f, 0.70f)
                    val defringe = layer.optBoolean("defringe", true)
                    val poseKeyColors = layer.optJSONObject("pose_key_colors")
                    fun keyColorForPose(poseName: String): Int? {
                        if (poseKeyColors != null && poseKeyColors.has(poseName)) {
                            val ov = poseKeyColors.optString(poseName, "").trim()
                            if (ov.equals("none", ignoreCase = true) || ov.equals("transparent", ignoreCase = true)) return null
                            if (ov.equals("auto", ignoreCase = true)) return AUTO_KEY_COLOR
                            if (ov.startsWith("#")) return try { Color.parseColor(ov) } catch (_: Exception) { keyColor }
                        }
                        return keyColor
                    }
                    val sway = layer.optBoolean("sway", true)
                    val flip = layer.optBoolean("flip", false)
                    val shake = layer.optBoolean("shake", false)
                    val easing = layer.optString("easing", "ease_in_out")
                    val scale = layer.optDouble("scale", 0.85).toFloat().coerceIn(0.15f, 2.0f)
                    val yNorm = layer.optDouble("y", 0.58).toFloat().coerceIn(0.05f, 1.05f)
                    val xArr = layer.optJSONArray("x")
                    val x0 = (xArr?.optDouble(0, 0.2) ?: layer.optDouble("x_from", 0.2)).toFloat()
                    val x1 = (xArr?.optDouble(1, 0.7) ?: layer.optDouble("x_to", 0.7)).toFloat()
                    val moveDur = layer.optDouble("move_dur", 0.0).let { if (it > 0.05) it else availDur }
                    val mode = layer.optString("mode", if (posesList.size > 1) "pose_swap" else "fade_step").trim().lowercase()
                    val swapEvery = max(0.12, layer.optDouble("swap_every", 0.45))

                    val shakeX = if (shake) (sin(layerT * 43.0) * w * 0.005).toFloat() else 0f
                    val shakeY = if (shake) (sin(layerT * 57.0) * h * 0.004).toFloat() else 0f
                    val swayAngle = if (sway) (sin(layerT * 2.2) * 1.4).toFloat() else 0f
                    val bobY = (if (sway) (sin(layerT * 3.1) * h * 0.008).toFloat() else 0f) + shakeY
                    val pts = readLayerPath(layer, x0, x1, yNorm)
                    val totalPathDist = polylineLength(pts)

                    when (mode) {
                        "fade_step" -> {
                            val manualSteps = layer.optInt("steps", 0)
                            val steps = if (manualSteps > 0) manualSteps.coerceIn(1, 20) else calcAutoSteps(totalPathDist, moveDur)
                            if (layerT >= moveDur) {
                                val finalPose = posesList[(steps - 1) % posesList.size]
                                val bmp = bmpCache.get(finalPose, keyColorForPose(finalPose), tol, feather, defringe) ?: continue
                                val endPt = pts.last()
                                drawPoseBitmap(canvas, bmp, w * endPt.first + shakeX, h * endPt.second, scale, 255, swayAngle, bobY, flip)
                            } else {
                                val stepDur = moveDur / steps
                                val k = floor(layerT / stepDur).toInt().coerceIn(0, steps - 1)
                                val stepPose = posesList[k % posesList.size]
                                val bmp = bmpCache.get(stepPose, keyColorForPose(stepPose), tol, feather, defringe) ?: continue
                                val st = ((layerT - k * stepDur) / stepDur).toFloat().coerceIn(0f, 1f)
                                val tPos = if (steps <= 1) 1f else k.toFloat() / (steps - 1).toFloat()
                                val sp = samplePolyline(pts, tPos)
                                val alphaF = when {
                                    k == 0 && st < 0.25f -> st / 0.25f
                                    k == steps - 1 && st > 0.75f -> 1f
                                    st < 0.22f -> st / 0.22f
                                    st > 0.78f -> (1f - st) / 0.22f
                                    else -> 1f
                                }
                                drawPoseBitmap(canvas, bmp, w * sp.first + shakeX, h * sp.second, scale, (alphaF * 255).toInt(), swayAngle, bobY, flip)
                            }
                        }
                        "pose_swap" -> {
                            val uMove = applyEasing((layerT / max(0.05, moveDur)).toFloat(), easing)
                            val sp = samplePolyline(pts, uMove)
                            val px = w * sp.first + shakeX
                            val py = h * sp.second
                            val rawIdx = layerT / swapEvery
                            val curP = floor(rawIdx).toInt() % posesList.size
                            val nxtP = (curP + 1) % posesList.size
                            val frac = (rawIdx - floor(rawIdx)).toFloat()
                            val fadeBand = 0.28f
                            val bCur = bmpCache.get(posesList[curP], keyColorForPose(posesList[curP]), tol, feather, defringe)
                            val bNxt = if (posesList.size > 1) bmpCache.get(posesList[nxtP], keyColorForPose(posesList[nxtP]), tol, feather, defringe) else null
                            if (posesList.size > 1 && bNxt != null && frac > (1f - fadeBand)) {
                                val f = clamp((frac - (1f - fadeBand)) / fadeBand, 0f, 1f)
                                if (bCur != null) drawPoseBitmap(canvas, bCur, px, py, scale, ((1f - f) * 255).toInt(), swayAngle, bobY, flip)
                                drawPoseBitmap(canvas, bNxt, px, py, scale, (f * 255).toInt(), swayAngle, bobY, flip)
                            } else if (bCur != null) {
                                drawPoseBitmap(canvas, bCur, px, py, scale, 255, swayAngle, bobY, flip)
                            }
                        }
                        else -> { // "glide"
                            val bmp = bmpCache.get(posesList[0], keyColorForPose(posesList[0]), tol, feather, defringe) ?: continue
                            val uMove = applyEasing((layerT / max(0.05, moveDur)).toFloat(), easing)
                            val sp = samplePolyline(pts, uMove)
                            drawPoseBitmap(canvas, bmp, w * sp.first + shakeX, h * sp.second, scale, 255, swayAngle, bobY, flip)
                        }
                    }
                }
            }

            fun drawScene(canvas: Canvas, scene: JSONObject, localT: Double, dur: Double, alpha: Int = 255, invertColors: Boolean = false) {
                val saveLayer = if (alpha < 255) canvas.saveLayerAlpha(0f, 0f, w.toFloat(), h.toFloat(), alpha) else -1
                val moodKey = sceneMood(scene, defaults)
                val mood = MOODS[moodKey] ?: MOODS["cold"]!!
                val imgName = sceneImage(scene)
                val img = bmpCache.get(imgName)

                val u = easeInOut((localT / max(0.01, dur)).toFloat())
                val zArr = scene.optJSONArray("z")
                val z0 = (zArr?.optDouble(0, 1.0) ?: scene.optDouble("zoom_start", 1.0)).toFloat()
                val z1 = (zArr?.optDouble(1, 1.08) ?: scene.optDouble("zoom_end", 1.08)).toFloat()
                val zoom = lerp(z0, z1, u)

                var panX = lerp(scene.optDouble("pan_x_start", 0.0).toFloat(), scene.optDouble("pan_x_end", 0.0).toFloat(), u)
                var panY = lerp(scene.optDouble("pan_y_start", 0.0).toFloat(), scene.optDouble("pan_y_end", 0.0).toFloat(), u)
                val pArr = scene.optJSONArray("p")
                if (pArr != null && pArr.length() >= 2) {
                    panX = lerp(pArr.optDouble(0, 0.0).toFloat(), pArr.optDouble(1, 0.0).toFloat(), u)
                    if (pArr.length() >= 4) panY = lerp(pArr.optDouble(2, 0.0).toFloat(), pArr.optDouble(3, 0.0).toFloat(), u)
                } else {
                    if (scene.has("pan_x") && !scene.has("pan_x_start")) {
                        val px = scene.optDouble("pan_x", 0.0).toFloat() * w
                        panX = lerp(-px * 0.5f, px * 0.5f, u)
                    }
                    if (scene.has("pan_y") && !scene.has("pan_y_start")) {
                        val py = scene.optDouble("pan_y", 0.0).toFloat() * h
                        panY = lerp(-py * 0.5f, py * 0.5f, u)
                    }
                }

                var sx = 0f
                var sy = 0f
                val shakeArr = scene.optJSONArray("shake_at")
                if (shakeArr != null && shakeArr.length() >= 1) {
                    val t0 = shakeArr.optDouble(0, -1.0)
                    val t1 = if (shakeArr.length() >= 2) shakeArr.optDouble(1, t0 + 0.5) else t0 + 0.5
                    val absT = scene.optDouble("start", 0.0) + localT
                    if ((localT >= t0 && localT <= t1) || (absT >= t0 && absT <= t1)) {
                        val amp = scene.optDouble("shake_amp", 7.0).toFloat()
                        sx = (sin(localT * 47.0) * amp).toFloat()
                        sy = (cos(localT * 39.0) * amp * 0.7).toFloat()
                    }
                }

                paint.colorFilter = if (invertColors) INVERT_FILTER else null

                if (img != null && !img.isRecycled && img.width > 0 && img.height > 0) {
                    val imgAR = img.width.toFloat() / img.height.toFloat()
                    val cvsAR = w.toFloat() / h.toFloat()
                    var dw: Float
                    var dh: Float
                    if (imgAR > cvsAR) {
                        dh = h.toFloat(); dw = h * imgAR
                    } else {
                        dw = w.toFloat(); dh = w / imgAR
                    }
                    val safeZoom = maxOf(
                        zoom,
                        1.05f + (abs(panX) + 12f) / (w * 0.5f),
                        1.05f + (abs(panY) + 12f) / (h * 0.5f)
                    )
                    dw *= safeZoom; dh *= safeZoom
                    val dx = (w - dw) * 0.5f + panX + sx
                    val dy = (h - dh) * 0.5f + panY + sy
                    dstRect.set(dx, dy, dx + dw, dy + dh)
                    paint.shader = null
                    paint.alpha = 255
                    canvas.drawBitmap(img, null, dstRect, paint)
                } else {
                    paint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), mood.bg1, mood.bg2, Shader.TileMode.CLAMP)
                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                    paint.shader = null
                }
                paint.colorFilter = null

                // Draw layered cutout characters above background, below mood/effects
                drawLayers(canvas, scene, localT, dur)

                // Mood tint
                val customTint = scene.optString("tint", "")
                if (customTint.startsWith("#")) {
                    try {
                        val c = Color.parseColor(customTint)
                        val a = (clamp(scene.optDouble("tint_alpha", 0.22).toFloat(), 0f, 1f) * 255).toInt()
                        canvas.drawColor(Color.argb(a, Color.red(c), Color.green(c), Color.blue(c)))
                    } catch (_: Exception) {
                        canvas.drawColor(mood.tintColor)
                    }
                } else {
                    canvas.drawColor(mood.tintColor)
                }

                // 16 Effects
                val efArr = sceneEffects(scene, defaults)
                val tF = localT.toFloat()
                if (efArr != null) {
                    for (ei in 0 until efArr.length()) {
                        when (efArr.optString(ei, "").trim().lowercase()) {
                            "vignette" -> {
                                paint.shader = vignetteShader
                                paint.alpha = 255
                                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                paint.shader = null
                            }
                            "dust" -> {
                                paint.color = Color.argb(115, 255, 232, 180)
                                for (d in 0 until 36) {
                                    val ds = (d * 509 + 41) % 10000
                                    var dx = ((ds * 67) % w + sin(localT * 0.6 + d) * 22.0).toFloat() % w
                                    var dy = ((ds * 151) % h - tF * (10 + (d % 5) * 3)) % h
                                    if (dx < 0) dx += w; if (dy < 0) dy += h
                                    canvas.drawCircle(dx, dy, 1f + (d % 3) * 0.8f, paint)
                                }
                            }
                            "snow" -> {
                                paint.color = Color.argb(180, 240, 246, 255)
                                for (i in 0 until 60) {
                                    val seed = (i * 997 + 131) % 10000
                                    var x = ((seed * 73) % w + sin(localT * 0.9 + i) * 28.0 + localT * (14 + (i % 5) * 4)).toFloat() % w
                                    val y = ((seed * 197) % h + tF * (48 + (i % 7) * 14)) % h
                                    if (x < 0) x += w
                                    canvas.drawCircle(x, y, 1.2f + (i % 4) * 0.9f, paint)
                                }
                            }
                            "rain" -> {
                                paint.color = Color.argb(108, 205, 224, 255)
                                paint.strokeWidth = 1.6f
                                for (j in 0 until 85) {
                                    val rs = (j * 613 + 77) % 10000
                                    var rx = ((rs * 91) % w - tF * 140f) % w
                                    val ry = ((rs * 173) % h + tF * 680f) % h
                                    if (rx < 0) rx += w
                                    canvas.drawLine(rx, ry, rx - 8f, ry + 26f, paint)
                                }
                            }
                            "alarm_glow" -> {
                                val pulse = (0.08 + 0.16 * (0.5 + 0.5 * sin(localT * 5.2))).toFloat()
                                paint.shader = RadialGradient(
                                    w * 0.9f, h * 0.2f, w * 0.7f,
                                    intArrayOf(Color.argb((pulse * 255).toInt(), 255, 48, 48), Color.TRANSPARENT),
                                    null, Shader.TileMode.CLAMP
                                )
                                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                paint.shader = null
                            }
                            "sunrise_rays" -> {
                                paint.shader = RadialGradient(
                                    w * 0.78f, h * 0.45f, w * 0.72f,
                                    intArrayOf(Color.argb(86, 255, 224, 140), Color.argb(30, 255, 180, 90), Color.TRANSPARENT),
                                    floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP
                                )
                                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                paint.shader = null
                            }
                            "breath" -> {
                                val bp = ((localT * 0.45) % 1.0).toFloat()
                                val ba = (sin(bp * PI) * 0.22 * 255).toInt()
                                val bx = w * 0.48f + bp * 55f
                                val by = h * 0.42f - bp * 16f
                                paint.shader = RadialGradient(
                                    bx, by, 26f + bp * 42f,
                                    intArrayOf(Color.argb(ba, 235, 244, 255), Color.TRANSPARENT),
                                    null, Shader.TileMode.CLAMP
                                )
                                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                paint.shader = null
                            }
                            "fog" -> {
                                for (f in 0 until 3) {
                                    val fx = ((tF * (16 + f * 7) + f * 420f) % (w + 400f)) - 200f
                                    paint.shader = RadialGradient(
                                        fx, h * (0.72f + f * 0.08f), w * 0.48f,
                                        intArrayOf(Color.argb(40, 215, 225, 240), Color.TRANSPARENT),
                                        null, Shader.TileMode.CLAMP
                                    )
                                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                    paint.shader = null
                                }
                            }
                            "heartbeat" -> {
                                val cycle = (localT * 1.15) % 1.0
                                val beat = when {
                                    cycle < 0.14 -> sin(cycle / 0.14 * PI).toFloat()
                                    cycle in 0.20..0.34 -> (sin((cycle - 0.20) / 0.14 * PI) * 0.65).toFloat()
                                    else -> 0f
                                }
                                if (beat > 0.02f) {
                                    paint.shader = RadialGradient(
                                        w * 0.5f, h * 0.5f, w * 0.72f,
                                        intArrayOf(Color.TRANSPARENT, Color.argb((beat * 125).toInt(), 150, 12, 18)),
                                        floatArrayOf(0.35f, 1f), Shader.TileMode.CLAMP
                                    )
                                    canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                    paint.shader = null
                                }
                            }
                            "embers" -> {
                                for (em in 0 until 34) {
                                    val es = (em * 431 + 19) % 10000
                                    var ex = ((es * 83) % w + sin(localT * 1.9 + em) * 28.0).toFloat() % w
                                    var ey = (h - ((es * 137) % h + tF * (42 + (em % 5) * 18)) % h)
                                    if (ex < 0) ex += w
                                    val r = 1.6f + (em % 3) * 1.1f
                                    paint.color = Color.argb(190, 255, 138 + (em % 4) * 22, 32)
                                    canvas.drawCircle(ex, ey, r, paint)
                                }
                            }
                            "lightning" -> {
                                val lc = (localT + 0.6) % 3.7
                                if (lc < 0.16) {
                                    val la = ((1.0 - lc / 0.16) * 0.75 * 255).toInt().coerceIn(0, 220)
                                    canvas.drawColor(Color.argb(la, 225, 238, 255))
                                    paint.color = Color.argb(la, 255, 255, 255)
                                    paint.strokeWidth = 3f
                                    val bx0 = w * 0.62f
                                    canvas.drawLine(bx0, 0f, bx0 - 24f, h * 0.22f, paint)
                                    canvas.drawLine(bx0 - 24f, h * 0.22f, bx0 + 18f, h * 0.44f, paint)
                                    canvas.drawLine(bx0 + 18f, h * 0.44f, bx0 - 12f, h * 0.68f, paint)
                                }
                            }
                            "film_burn" -> {
                                val sweep = (sin(localT * 0.85) * 0.5 + 0.5).toFloat()
                                paint.shader = RadialGradient(
                                    w * (0.12f + sweep * 0.18f), h * 0.3f, w * 0.55f,
                                    intArrayOf(Color.argb((78 * (0.4f + 0.6f * sweep)).toInt(), 255, 128, 36), Color.TRANSPARENT),
                                    null, Shader.TileMode.CLAMP
                                )
                                canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                                paint.shader = null
                            }
                            "film_grain" -> {
                                val frameSeed = (localT * 24).toInt()
                                paint.color = Color.argb(26, 255, 255, 255)
                                for (g in 0 until 70) {
                                    val gs = (g * 977 + frameSeed * 313) and 0x7FFFFFFF
                                    val gx = (gs % w).toFloat()
                                    val gy = ((gs / 7) % h).toFloat()
                                    canvas.drawRect(gx, gy, gx + 2f, gy + 2f, paint)
                                }
                            }
                            "speed_lines" -> {
                                paint.color = Color.argb(72, 245, 248, 255)
                                paint.strokeWidth = 2f
                                val cx = w * 0.5f; val cy = h * 0.5f
                                val maxR = sqrt((w * w + h * h).toDouble()).toFloat() * 0.6f
                                for (sl in 0 until 24) {
                                    val ang = (sl * 15.0 + sin(localT * 12.0 + sl) * 3.0) * PI / 180.0
                                    val r0 = maxR * (0.58f + ((sl * 17 + (localT * 18).toInt()) % 10) * 0.02f)
                                    canvas.drawLine(
                                        cx + (cos(ang) * r0).toFloat(), cy + (sin(ang) * r0).toFloat(),
                                        cx + (cos(ang) * maxR).toFloat(), cy + (sin(ang) * maxR).toFloat(),
                                        paint
                                    )
                                }
                            }
                            "crt_scanlines" -> {
                                paint.color = Color.argb(38, 0, 0, 0)
                                paint.strokeWidth = 1f
                                var yLine = 0f
                                while (yLine < h) {
                                    canvas.drawLine(0f, yLine, w.toFloat(), yLine, paint)
                                    yLine += 4f
                                }
                            }
                            "rain_drops" -> {
                                for (rd in 0 until 14) {
                                    val rs = (rd * 727 + 53) % 10000
                                    val rx = ((rs * 59) % w).toFloat()
                                    val ry = (((rs * 131) % h) + tF * (18 + (rd % 4) * 8)) % h
                                    val rad = 5f + (rd % 4) * 3.5f
                                    paint.color = Color.argb(46, 225, 240, 255)
                                    canvas.drawCircle(rx, ry, rad, paint)
                                    paint.color = Color.argb(120, 255, 255, 255)
                                    canvas.drawCircle(rx - rad * 0.3f, ry - rad * 0.3f, rad * 0.25f, paint)
                                }
                            }
                        }
                    }
                }

                // Captions
                if (captionsEnabled) {
                    val caps = scene.optJSONArray("captions")
                    if (caps != null) {
                        for (ci in 0 until caps.length()) {
                            val c = caps.optJSONObject(ci) ?: continue
                            if (localT >= c.optDouble("t0", 0.0) && localT <= c.optDouble("t1", 999.0)) {
                                val txt = c.optString("text", "")
                                if (txt.isNotBlank()) {
                                    val fsize = (captionsCfg?.optDouble("font_size", w * 0.028) ?: (w * 0.028)).toFloat()
                                    val yPct = (captionsCfg?.optDouble("y_pct", 0.86) ?: 0.86).toFloat()
                                    textPaint.textSize = fsize
                                    textPaint.style = Paint.Style.STROKE
                                    textPaint.strokeWidth = max(4f, fsize * 0.16f)
                                    textPaint.color = Color.parseColor(captionsCfg?.optString("outline_color", "#0A090F") ?: "#0A090F")
                                    canvas.drawText(txt, w * 0.5f, h * yPct, textPaint)
                                    textPaint.style = Paint.Style.FILL
                                    textPaint.color = Color.parseColor(captionsCfg?.optString("color", "#F5EFE6") ?: "#F5EFE6")
                                    canvas.drawText(txt, w * 0.5f, h * yPct, textPaint)
                                }
                                break
                            }
                        }
                    }
                }

                // End quote card
                val quote = scene.optString("quote", "").ifBlank {
                    if (scene.optBoolean("show_end_quote", false)) endQuoteMeta else ""
                }
                if (quote.isNotBlank()) {
                    var qa = clamp((localT / 1.0).toFloat(), 0f, 1f)
                    if (sceneTrans(scene, defaults) == "fade_black" && dur - localT < 1.2) {
                        qa = minOf(qa, clamp(((dur - localT) / 1.2).toFloat(), 0f, 1f))
                    }
                    if (qa > 0.02f) {
                        val fsize = (minOf(w, h) * 0.042f)
                        textPaint.style = Paint.Style.FILL
                        textPaint.textSize = fsize
                        textPaint.color = Color.argb((qa * 255).toInt(), 250, 243, 232)
                        val maxW = (w * 0.78f).toInt()
                        @Suppress("DEPRECATION")
                        val layout = StaticLayout(quote, textPaint, maxW, Layout.Alignment.ALIGN_CENTER, 1.3f, 0f, false)
                        val boxW = maxW + 48f
                        val boxH = layout.height + 36f
                        val bx = (w - boxW) * 0.5f
                        val by = h * 0.38f - boxH * 0.5f
                        paint.color = Color.argb((qa * 188).toInt(), 18, 16, 24)
                        paint.style = Paint.Style.FILL
                        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, 16f, 16f, paint)
                        paint.color = Color.argb((qa * 115).toInt(), 229, 152, 62)
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 2f
                        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, 16f, 16f, paint)
                        paint.style = Paint.Style.FILL
                        canvas.save()
                        canvas.translate(w * 0.5f, by + 18f)
                        layout.draw(canvas)
                        canvas.restore()
                    }
                }

                if (saveLayer >= 0) canvas.restoreToCount(saveLayer)
            }

            // Cross-boundary transition renderer: phase in [0..1], where 0.5 is exact cut point.
            fun drawTransitionOverlay(canvas: Canvas, tr: String, phase: Float, otherScene: JSONObject?, otherLocalT: Double, otherDur: Double) {
                val p = clamp(phase, 0f, 1f)
                val sym = 1f - abs(p * 2f - 1f) // 0 at edges -> 1 at exact cut (0.5)
                when (tr) {
                    "fade_black" -> {
                        canvas.drawColor(Color.argb((sym * 255).toInt().coerceIn(0, 255), 0, 0, 0))
                    }
                    "flash" -> {
                        val fa = (sym * sym * 245).toInt().coerceIn(0, 255)
                        canvas.drawColor(Color.argb(fa, 255, 252, 245))
                    }
                    "flash_negative" -> {
                        if (sym > 0.35f) {
                            canvas.drawColor(Color.argb(((sym - 0.35f) / 0.65f * 185).toInt().coerceIn(0, 255), 255, 255, 255))
                        }
                    }
                    "dissolve" -> if (otherScene != null && p < 0.5f) {
                        val u = easeInOut(p * 2f)
                        drawScene(canvas, otherScene, otherLocalT, otherDur, (u * 255).toInt().coerceIn(0, 255))
                    }
                    "ink_bloom" -> {
                        val maxR = sqrt((w * w + h * h).toDouble()).toFloat() * 0.58f
                        val r = maxR * easeInOut(sym)
                        paint.shader = RadialGradient(
                            w * 0.5f, h * 0.5f, max(1f, r),
                            intArrayOf(Color.rgb(12, 10, 14), Color.argb(235, 18, 16, 22), Color.TRANSPARENT),
                            floatArrayOf(0f, 0.72f, 1f), Shader.TileMode.CLAMP
                        )
                        canvas.drawCircle(w * 0.5f, h * 0.5f, r, paint)
                        paint.shader = null
                    }
                    "iris_focus" -> {
                        val maxR = sqrt((w * w + h * h).toDouble()).toFloat() * 0.62f
                        val openR = maxR * (1f - easeInOut(sym))
                        clipPath.reset()
                        clipPath.addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW)
                        if (openR > 2f) {
                            clipPath.addCircle(w * 0.5f, h * 0.5f, openR, Path.Direction.CCW)
                        }
                        canvas.save()
                        canvas.clipPath(clipPath)
                        canvas.drawColor(Color.rgb(8, 8, 12))
                        canvas.restore()
                    }
                    "paper_rip" -> {
                        val edgeX = w * easeInOut(p)
                        clipPath.reset()
                        clipPath.moveTo(0f, 0f)
                        val steps = 14
                        for (sIdx in 0..steps) {
                            val yy = h * (sIdx.toFloat() / steps)
                            val jag = sin(sIdx * 2.7 + p * 8.0).toFloat() * 24f
                            clipPath.lineTo(edgeX + jag, yy)
                        }
                        clipPath.lineTo(0f, h.toFloat())
                        clipPath.close()
                        canvas.save()
                        canvas.clipPath(clipPath)
                        if (otherScene != null && p < 0.5f) {
                            drawScene(canvas, otherScene, otherLocalT, otherDur)
                        } else {
                            canvas.drawColor(Color.argb((sym * 180).toInt(), 238, 226, 202))
                        }
                        canvas.restore()
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 7f
                        paint.color = Color.argb((sym * 230).toInt(), 245, 232, 205)
                        canvas.drawLine(edgeX, 0f, edgeX, h.toFloat(), paint)
                        paint.style = Paint.Style.FILL
                    }
                    "glitch_slice" -> {
                        val slices = 9
                        val sh = h.toFloat() / slices
                        for (sl in 0 until slices) {
                            val off = (sin(sl * 4.3 + p * 34.0) * sym * w * 0.08).toFloat()
                            val yTop = sl * sh
                            if (sl % 3 == 0) {
                                paint.color = Color.argb((sym * 115).toInt(), 255, 45, 85)
                                canvas.drawRect(off, yTop, w + off, yTop + sh * 0.65f, paint)
                            } else if (sl % 3 == 1) {
                                paint.color = Color.argb((sym * 115).toInt(), 45, 235, 255)
                                canvas.drawRect(-off, yTop, w - off, yTop + sh * 0.65f, paint)
                            } else {
                                paint.color = Color.argb((sym * 170).toInt(), 12, 12, 18)
                                canvas.drawRect(0f, yTop, w.toFloat(), yTop + sh * 0.35f, paint)
                            }
                        }
                    }
                    "whip_pan" -> {
                        val streakAlpha = (sym * 200).toInt().coerceIn(0, 220)
                        val dir = if (p < 0.5f) -1f else 1f
                        paint.shader = LinearGradient(
                            if (dir < 0) w.toFloat() else 0f, 0f,
                            if (dir < 0) 0f else w.toFloat(), 0f,
                            intArrayOf(Color.argb(streakAlpha, 12, 14, 22), Color.argb((streakAlpha * 0.4f).toInt(), 25, 28, 38), Color.TRANSPARENT),
                            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
                        )
                        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                        paint.shader = null
                    }
                    "smoke_curtain" -> {
                        for (c in 0 until 6) {
                            val cy = h * (c.toFloat() / 5f)
                            val cx = w * (0.15f + (c % 3) * 0.35f) + (sin(p * 6.0 + c) * 60.0).toFloat()
                            paint.shader = RadialGradient(
                                cx, cy, w * (0.36f + sym * 0.25f),
                                intArrayOf(Color.argb((sym * 225).toInt(), 36, 40, 50), Color.TRANSPARENT),
                                null, Shader.TileMode.CLAMP
                            )
                            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
                            paint.shader = null
                        }
                    }
                    "blinds_shatter" -> {
                        val bars = 8
                        val bh = h.toFloat() / bars
                        paint.color = Color.argb(245, 10, 12, 18)
                        for (b in 0 until bars) {
                            val delay = b * 0.04f
                            val local = clamp((sym - delay) / (1f - delay * 0.5f), 0f, 1f)
                            val barH = bh * easeInOut(local)
                            val y0 = b * bh + (bh - barH) * 0.5f
                            canvas.drawRect(0f, y0, w.toFloat(), y0 + barH, paint)
                        }
                    }
                }
            }

            var currentIdx = 0
            for (fi in 0 until totalFrames) {
                val t = fi.toDouble() / fps
                while (currentIdx < scenes.size - 1 && t >= sceneStarts[currentIdx] + sceneDurs[currentIdx]) {
                    currentIdx++
                }

                if (scenes.isEmpty()) {
                    val sc = surface.lockCanvas(null)
                    sc.drawColor(Color.rgb(16, 18, 28))
                    surface.unlockCanvasAndPost(sc)
                    drain(false)
                    continue
                }

                val scene = scenes[currentIdx]
                val dur = sceneDurs[currentIdx]
                val localT = (t - sceneStarts[currentIdx]).coerceIn(0.0, dur)
                val prevScene = if (currentIdx > 0) scenes[currentIdx - 1] else null
                val nextScene = if (currentIdx + 1 < scenes.size) scenes[currentIdx + 1] else null

                // Keep only current + next scene (plus their character poses) in memory
                val keepSet = HashSet<String>(8)
                collectNeededImages(scene, keepSet)
                collectNeededImages(nextScene, keepSet)
                bmpCache.retainOnly(keepSet)

                val outTrans = sceneTrans(scene, defaults)
                val outTd = sceneTransDur(outTrans, scene, defaults)
                val outHalf = outTd * 0.5
                val rem = dur - localT

                val inTrans = if (prevScene != null) sceneTrans(prevScene, defaults) else "cut"
                val inTd = if (prevScene != null) sceneTransDur(inTrans, prevScene, defaults) else 0.0
                val inHalf = inTd * 0.5

                val invertNow = (outTrans == "flash_negative" && rem <= outHalf && outHalf > 0.0 && rem / outHalf < 0.32) ||
                    (inTrans == "flash_negative" && localT <= inHalf && inHalf > 0.0 && localT / inHalf < 0.32)

                val sc = surface.lockCanvas(null)
                sc.drawColor(Color.BLACK)
                drawScene(sc, scene, localT, dur, invertColors = invertNow)

                // Tail of Scene A transition (0 -> 0.5)
                if (outTrans != "cut" && outTd > 0.05 && rem <= outHalf && nextScene != null) {
                    val phase = clamp(((outHalf - rem) / outTd).toFloat(), 0f, 0.5f)
                    if (outTrans == "dissolve") {
                        // Smooth dissolve spanning full tail + head
                        val u = easeInOut(((outTd - rem) / outTd).toFloat().coerceIn(0f, 1f))
                        drawScene(sc, nextScene, 0.0, sceneDurs[currentIdx + 1], (u * 255).toInt().coerceIn(0, 255))
                    } else {
                        drawTransitionOverlay(sc, outTrans, phase, nextScene, 0.0, sceneDurs[currentIdx + 1])
                    }
                }

                // Head of Scene B transition (0.5 -> 1.0)
                if (inTrans != "cut" && inTrans != "dissolve" && inTd > 0.05 && localT < inHalf && prevScene != null) {
                    val phase = clamp((0.5 + localT / inTd).toFloat(), 0.5f, 1.0f)
                    drawTransitionOverlay(sc, inTrans, phase, null, 0.0, 1.0)
                }

                surface.unlockCanvasAndPost(sc)
                drain(false)

                if (fi % max(1, totalFrames / 25) == 0 || fi == totalFrames - 1) {
                    onProgress(((fi + 1) * 100) / totalFrames, "${plugin.name} ${fi + 1}/$totalFrames")
                }
            }

            drain(true)

            encoder?.stop()
            encoder?.release()
            encoder = null
            if (started) {
                muxer?.stop()
                started = false
            }
            muxer?.release()
            muxer = null

            if (!outFile.exists() || outFile.length() == 0L) {
                throw IllegalStateException("لم يكتمل حفظ ملف الفيديو المؤقت — تأكد من توفر مساحة فارغة كافية على الهاتف.")
            }

            val savedUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, "StoryLoom_${plugin.id}_${System.currentTimeMillis()}.mp4")
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/StoryLoom")
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)!!
                context.contentResolver.openOutputStream(uri)?.use { out -> outFile.inputStream().copyTo(out) }
                try { outFile.delete() } catch (_: Exception) {}
                uri
            } else {
                Uri.fromFile(outFile)
            }

            return KaragozRenderer.RenderResult(savedUri, outFile.name, w, h, duration)
        } finally {
            bmpCache.clear()
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
        }
    }
}