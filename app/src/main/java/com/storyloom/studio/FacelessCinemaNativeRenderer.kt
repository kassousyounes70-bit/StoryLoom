package com.storyloom.studio

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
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
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Native Android Canvas renderer for `faceless-cinema` (API 24+).
 * Eliminates WebView, Base64, file:// URLs, and async img.onload races:
 * - Decodes only the active + next scene Bitmap directly from Android URIs (low RAM, 100+ scenes safe).
 * - Draws directly onto MediaCodec's Input Surface (much faster than WebView software draw).
 * - Keeps H.264 VBR + KEY_I_FRAME_INTERVAL = 5 + proper muxer.stop() BEFORE copying to MediaStore.
 */
object FacelessCinemaNativeRenderer {

    private const val TAG = "FacelessNative"

    private data class MoodStyle(val tintColor: Int, val bg1: Int, val bg2: Int)

    private val MOODS = mapOf(
        "cold"   to MoodStyle(Color.argb(61, 38, 60, 92),   Color.rgb(24, 33, 46),  Color.rgb(57, 72, 92)),
        "storm"  to MoodStyle(Color.argb(68, 28, 42, 62),   Color.rgb(18, 25, 36),  Color.rgb(45, 58, 76)),
        "warm"   to MoodStyle(Color.argb(41, 180, 118, 52), Color.rgb(42, 27, 18),  Color.rgb(107, 67, 38)),
        "night"  to MoodStyle(Color.argb(87, 12, 18, 36),   Color.rgb(9, 13, 24),   Color.rgb(27, 40, 66)),
        "alarm"  to MoodStyle(Color.argb(56, 160, 28, 34),  Color.rgb(22, 9, 12),   Color.rgb(74, 21, 27)),
        "dawn"   to MoodStyle(Color.argb(41, 142, 112, 148),Color.rgb(37, 32, 56),  Color.rgb(109, 86, 104)),
        "golden" to MoodStyle(Color.argb(46, 235, 168, 58), Color.rgb(61, 43, 31),  Color.rgb(216, 154, 60)),
        "sepia"  to MoodStyle(Color.argb(66, 124, 92, 54),  Color.rgb(36, 27, 18),  Color.rgb(110, 84, 56)),
        "noir"   to MoodStyle(Color.argb(82, 0, 0, 0),      Color.rgb(11, 11, 13),  Color.rgb(44, 45, 51))
    )

    private fun clamp(v: Float, a: Float, b: Float): Float = if (v < a) a else if (v > b) b else v
    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
    private fun easeInOut(tRaw: Float): Float {
        val t = clamp(tRaw, 0f, 1f)
        return if (t < 0.5f) 2f * t * t else 1f - ((-2f * t + 2f) * (-2f * t + 2f)) / 2f
    }

    private fun calculateInSampleSize(rawW: Int, rawH: Int, reqMaxSide: Int): Int {
        var inSampleSize = 1
        val maxRaw = max(rawW, rawH)
        while ((maxRaw / (inSampleSize * 2)) >= reqMaxSide) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    private fun lookupUri(name: String, imageFilesByName: Map<String, Uri>): Uri? {
        if (name.isBlank()) return null
        val t = name.trim()
        imageFilesByName[t]?.let { return it }
        val lower = t.lowercase()
        imageFilesByName.entries.firstOrNull { it.key.trim().lowercase() == lower }?.let { return it.value }
        // Fallback: match by numeric base name (e.g. "16.png" matches "16.jpg" or "16.jpeg" or "16.webp")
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
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val opts = BitmapFactory.Options().apply {
                inSampleSize = calculateInSampleSize(bounds.outWidth, bounds.outHeight, maxSide)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val orig = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, opts)
            } ?: return null

            val scale = minOf(1f, maxSide.toFloat() / maxOf(orig.width, orig.height).toFloat())
            if (scale < 0.99f) {
                val nw = max(1, (orig.width * scale).roundToInt())
                val nh = max(1, (orig.height * scale).roundToInt())
                Bitmap.createScaledBitmap(orig, nw, nh, true).also {
                    if (it !== orig) orig.recycle()
                }
            } else orig
        } catch (e: Exception) {
            Log.w(TAG, "decodeBitmap failed for $uri: ${e.message}")
            null
        }
    }

    private class SlidingBitmapCache(
        private val context: Context,
        private val imageFilesByName: Map<String, Uri>,
        private val maxSide: Int
    ) {
        private val cache = HashMap<String, Bitmap>()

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
        }

        fun get(name: String): Bitmap? {
            if (name.isBlank()) return null
            val key = name.trim().lowercase()
            cache[key]?.let { if (!it.isRecycled) return it }
            val uri = lookupUri(name, imageFilesByName) ?: return null
            val bmp = decodeBitmap(context, uri, maxSide) ?: return null
            cache[key] = bmp
            return bmp
        }

        fun clear() {
            for (b in cache.values) {
                try { b.recycle() } catch (_: Exception) {}
            }
            cache.clear()
        }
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
            val d = max(0.5, s.optDouble("duration", 5.0))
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
                maxDim <= 860 -> 750_000     // 480p
                maxDim <= 1300 -> 1_200_000  // 720p
                else -> 2_200_000            // 1080p+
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

            fun drawScene(canvas: Canvas, scene: JSONObject, localT: Double, dur: Double, alpha: Int = 255) {
                val saveLayer = if (alpha < 255) canvas.saveLayerAlpha(0f, 0f, w.toFloat(), h.toFloat(), alpha) else -1
                val moodKey = scene.optString("mood", "cold").trim().lowercase()
                val mood = MOODS[moodKey] ?: MOODS["cold"]!!
                val imgName = scene.optString("image", "")
                val img = bmpCache.get(imgName)

                val u = easeInOut((localT / max(0.01, dur)).toFloat())
                val z0 = scene.optDouble("zoom_start", 1.0).toFloat()
                val z1 = scene.optDouble("zoom_end", 1.08).toFloat()
                val zoom = lerp(z0, z1, u)

                var panX = lerp(scene.optDouble("pan_x_start", 0.0).toFloat(), scene.optDouble("pan_x_end", 0.0).toFloat(), u)
                var panY = lerp(scene.optDouble("pan_y_start", 0.0).toFloat(), scene.optDouble("pan_y_end", 0.0).toFloat(), u)
                if (scene.has("pan_x") && !scene.has("pan_x_start")) {
                    val px = scene.optDouble("pan_x", 0.0).toFloat() * w
                    panX = lerp(-px * 0.5f, px * 0.5f, u)
                }
                if (scene.has("pan_y") && !scene.has("pan_y_start")) {
                    val py = scene.optDouble("pan_y", 0.0).toFloat() * h
                    panY = lerp(-py * 0.5f, py * 0.5f, u)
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

                if (img != null && !img.isRecycled && img.width > 0 && img.height > 0) {
                    val imgAR = img.width.toFloat() / img.height.toFloat()
                    val cvsAR = w.toFloat() / h.toFloat()
                    var dw = w.toFloat()
                    var dh = h.toFloat()
                    if (imgAR > cvsAR) {
                        dh = h.toFloat()
                        dw = h * imgAR
                    } else {
                        dw = w.toFloat()
                        dh = w / imgAR
                    }
                    val safeZoom = maxOf(
                        zoom,
                        1.05f + (abs(panX) + 12f) / (w * 0.5f),
                        1.05f + (abs(panY) + 12f) / (h * 0.5f)
                    )
                    dw *= safeZoom
                    dh *= safeZoom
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

                // Effects
                val efArr = scene.optJSONArray("effects")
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
                                    if (dx < 0) dx += w
                                    if (dy < 0) dy += h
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
                    if (scene.optString("transition_out", "dissolve").lowercase() == "fade_black" && dur - localT < 1.2) {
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
                val nextScene = if (currentIdx + 1 < scenes.size) scenes[currentIdx + 1] else null

                // Keep only current + next scene Bitmap in memory
                val keepSet = HashSet<String>(2)
                scene.optString("image", "").takeIf { it.isNotBlank() }?.let { keepSet.add(it) }
                nextScene?.optString("image", "")?.takeIf { it.isNotBlank() }?.let { keepSet.add(it) }
                bmpCache.retainOnly(keepSet)

                val sc = surface.lockCanvas(null)
                sc.drawColor(Color.BLACK)
                drawScene(sc, scene, localT, dur)

                // Transitions
                val trans = scene.optString("transition_out", "dissolve").trim().lowercase()
                val transDur = scene.optDouble("transition_duration", if (trans == "fade_black") 1.1 else 0.75)
                val rem = dur - localT
                if (rem <= transDur && trans != "cut") {
                    val u = easeInOut((1.0 - rem / max(0.05, transDur)).toFloat())
                    when (trans) {
                        "fade_black" -> sc.drawColor(Color.argb((u * 255).toInt(), 0, 0, 0))
                        "flash" -> {
                            val fa = (sin(u * PI) * 0.92 * 255).toInt().coerceIn(0, 255)
                            sc.drawColor(Color.argb(fa, 255, 255, 255))
                        }
                        "dissolve" -> if (nextScene != null) {
                            drawScene(sc, nextScene, 0.0, sceneDurs[currentIdx + 1], (u * 255).toInt().coerceIn(0, 255))
                        }
                    }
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