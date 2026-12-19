package com.storyloom.studio

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.*
import kotlin.random.Random

/**
 * StoryLoom — Storybook Pencil & Watercolour Native Offline Renderer (Android 7.0+ / minSdk 24)
 * Reads the exact same 6-section story_v2.json contract as Windows Desktop & Karagoz v2.
 * Supports Arabic RTL natively via Android Canvas, RigEngine hierarchical bones,
 * cold-press textured paper, translucent pigment washes, wobbly pencil lines, and line boil.
 */
object StorybookPencilRenderer {

    private fun parseColor(raw: String?, fallback: Int): Int {
        if (raw.isNullOrBlank()) return fallback
        return try {
            Color.parseColor(if (raw.startsWith("#")) raw else "#$raw")
        } catch (_: Exception) {
            fallback
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun computeSize(orientation: String, quality: String): Pair<Int, Int> {
        val h = when (quality.lowercase()) {
            "480p" -> 480
            "1080p" -> 1080
            else -> 720
        }
        return if (orientation == "9:16") {
            val w = ((h * 9f / 16f) / 2f).roundToInt() * 2
            w to h
        } else {
            val w = ((h * 16f / 9f) / 2f).roundToInt() * 2
            w to h
        }
    }

    private fun clamp01(x: Float) = x.coerceIn(0f, 1f)
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = clamp01((x - a) / max(1e-5f, b - a))
        return t * t * (3f - 2f * t)
    }

    private fun buildPaperBitmap(w: Int, h: Int, paperColor: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(paperColor)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val rng = Random(42)
        // Subtle cold-press paper tooth specks
        val speckCount = (w * h / 650).coerceIn(800, 3200)
        for (i in 0 until speckCount) {
            val x = rng.nextFloat() * w
            val y = rng.nextFloat() * h
            val dark = rng.nextBoolean()
            p.color = if (dark) Color.argb(14, 95, 82, 66) else Color.argb(18, 255, 252, 244)
            c.drawCircle(x, y, rng.nextFloat() * 1.4f + 0.4f, p)
        }
        // Soft storybook edge vignette
        val vig = RadialGradient(
            w * 0.5f, h * 0.5f, max(w, h) * 0.68f,
            intArrayOf(Color.TRANSPARENT, Color.argb(56, 72, 58, 44)),
            floatArrayOf(0.58f, 1.0f),
            Shader.TileMode.CLAMP
        )
        p.shader = vig
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        return bmp
    }

    private fun drawWobblePath(
        c: Canvas,
        p: Paint,
        pts: List<Pair<Float, Float>>,
        seed: Int,
        inkColor: Int,
        alpha: Int,
        strokeW: Float,
        amp: Float,
        closed: Boolean,
        doublePass: Boolean = true
    ) {
        if (pts.size < 2) return
        fun makePath(s: Int, a: Float): Path {
            val rng = Random(s)
            val path = Path()
            val n = pts.size
            val limit = if (closed) n else n - 1
            path.moveTo(pts[0].first, pts[0].second)
            for (i in 0 until limit) {
                val p0 = pts[i]
                val p1 = pts[(i + 1) % n]
                val mx = (p0.first + p1.first) * 0.5f + (rng.nextFloat() * 2f - 1f) * a
                val my = (p0.second + p1.second) * 0.5f + (rng.nextFloat() * 2f - 1f) * a
                path.quadTo(mx, my, p1.first, p1.second)
            }
            if (closed) path.close()
            return path
        }
        p.style = Paint.Style.STROKE
        p.strokeWidth = strokeW
        p.strokeCap = Paint.Cap.ROUND
        p.strokeJoin = Paint.Join.ROUND
        p.color = withAlpha(inkColor, alpha)
        c.drawPath(makePath(seed, amp), p)
        if (doublePass) {
            p.strokeWidth = max(1f, strokeW * 0.7f)
            p.color = withAlpha(inkColor, (alpha * 0.36f).toInt())
            c.drawPath(makePath(seed + 7919, amp * 1.2f), p)
        }
    }

    private fun shapeToPoly(
        sh: JSONObject,
        wRef: Float,
        hRef: Float,
        scale: Float,
        normalized: Boolean
    ): Pair<List<Pair<Float, Float>>, Boolean> {
        val st = sh.optString("type", "rect")
        val sx: (Double) -> Float = { if (normalized) (it * wRef).toFloat() else (it * scale).toFloat() }
        val sy: (Double) -> Float = { if (normalized) (it * hRef).toFloat() else (it * scale).toFloat() }
        val sr: (Double) -> Float = { if (normalized) (it * min(wRef, hRef)).toFloat() else (it * scale).toFloat() }
        return when (st) {
            "rect" -> {
                val x0 = sx(sh.optDouble("x", 0.0))
                val y0 = sy(sh.optDouble("y", 0.0))
                val x1 = x0 + sx(sh.optDouble("w", 30.0))
                val y1 = y0 + sy(sh.optDouble("h", 30.0))
                listOf(x0 to y0, x1 to y0, x1 to y1, x0 to y1) to true
            }
            "polygon" -> {
                val arr = sh.optJSONArray("points") ?: JSONArray()
                val out = ArrayList<Pair<Float, Float>>()
                for (i in 0 until arr.length()) {
                    val pt = arr.optJSONArray(i) ?: continue
                    if (pt.length() >= 2) out.add(sx(pt.optDouble(0)) to sy(pt.optDouble(1)))
                }
                out to true
            }
            "circle" -> {
                val cx = sx(sh.optDouble("cx", 0.0))
                val cy = sy(sh.optDouble("cy", 0.0))
                val r = sr(sh.optDouble("r", 15.0))
                val out = (0 until 14).map { i ->
                    val a = 2.0 * PI * i / 14.0
                    (cx + r * cos(a).toFloat()) to (cy + r * sin(a).toFloat())
                }
                out to true
            }
            "ellipse" -> {
                val cx = sx(sh.optDouble("cx", 0.0))
                val cy = sy(sh.optDouble("cy", 0.0))
                val rx = sx(sh.optDouble("rx", 20.0))
                val ry = sy(sh.optDouble("ry", 15.0))
                val out = (0 until 16).map { i ->
                    val a = 2.0 * PI * i / 16.0
                    (cx + rx * cos(a).toFloat()) to (cy + ry * sin(a).toFloat())
                }
                out to true
            }
            "line" -> {
                listOf(
                    sx(sh.optDouble("x1", 0.0)) to sy(sh.optDouble("y1", 0.0)),
                    sx(sh.optDouble("x2", 20.0)) to sy(sh.optDouble("y2", 0.0))
                ) to false
            }
            else -> emptyList<Pair<Float, Float>>() to false
        }
    }

    private fun drawShapesStorybook(
        c: Canvas,
        p: Paint,
        shapes: JSONArray?,
        ox: Float,
        oy: Float,
        scale: Float,
        inkColor: Int,
        boilSeed: Int,
        wRef: Float = 1f,
        hRef: Float = 1f,
        normalized: Boolean = false,
        defaultColor: Int = Color.rgb(152, 168, 128),
        alphaMul: Float = 1f,
        angleDeg: Float = 0f,
        flipX: Boolean = false
    ) {
        if (shapes == null) return
        c.save()
        c.translate(ox, oy)
        if (!normalized && flipX) c.scale(-1f, 1f)
        if (!normalized && abs(angleDeg) > 0.05f) c.rotate(angleDeg)

        for (i in 0 until shapes.length()) {
            val sh = shapes.optJSONObject(i) ?: continue
            val col = parseColor(sh.optString("color", ""), defaultColor)
            val (pts, closed) = shapeToPoly(sh, wRef, hRef, scale, normalized)
            if (pts.size < 2) continue
            if (closed) {
                val path = Path().apply {
                    moveTo(pts[0].first, pts[0].second)
                    for (j in 1 until pts.size) lineTo(pts[j].first, pts[j].second)
                    close()
                }
                val fillA = ((if (sh.optBoolean("opaque", false)) 235 else 165) * alphaMul).toInt().coerceIn(0, 255)
                p.style = Paint.Style.FILL
                p.shader = null
                p.color = withAlpha(col, fillA)
                c.drawPath(path, p)

                if (sh.optBoolean("glow", false)) {
                    var cx = 0f; var cy = 0f
                    for (pt in pts) { cx += pt.first; cy += pt.second }
                    cx /= pts.size; cy /= pts.size
                    val r = 52f * scale
                    p.shader = RadialGradient(cx, cy, r, intArrayOf(withAlpha(col, 145), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
                    c.drawCircle(cx, cy, r, p)
                    p.shader = null
                }

                if (!sh.optBoolean("no_outline", false)) {
                    drawWobblePath(c, p, pts, boilSeed + i * 31, inkColor, 205, max(1.4f, 2f * scale), 1.5f, true, !normalized)
                }
            } else {
                val lw = max(1.4f, sh.optDouble("width", 2.0).toFloat() * scale)
                drawWobblePath(c, p, pts, boilSeed + i * 31, col, 220, lw, 1.1f, false, false)
            }
        }
        c.restore()
    }

    fun render(
        context: Context,
        storyJson: String,
        onProgress: (percent: Int, label: String) -> Unit
    ): KaragozRenderer.RenderResult {
        val root = JSONObject(storyJson)
        val meta = root.optJSONObject("meta") ?: root
        val duration = meta.optDouble("duration", 20.0).coerceIn(3.0, 120.0).toFloat()
        val orientation = meta.optString("orientation", "16:9")
        val quality = meta.optString("quality", "720p")
        val fps = meta.optInt("fps", 30).coerceIn(15, 30)
        val useBoil = meta.optBoolean("line_boil", true)
        val paperColor = parseColor(meta.optString("paper_color", "#F6EFE0"), Color.rgb(246, 239, 224))
        val inkColor = parseColor(meta.optString("ink_color", "#342D2A"), Color.rgb(52, 45, 42))

        val (width, height) = computeSize(orientation, quality)
        val totalFrames = (duration * fps).roundToInt()
        val ui = min(width, height) / 720f

        val backgrounds = root.optJSONObject("backgrounds") ?: JSONObject()
        val characters = root.optJSONObject("characters") ?: JSONObject()
        val propsDef = root.optJSONObject("props") ?: JSONObject()
        val effectsDef = root.optJSONObject("effects") ?: JSONObject()
        val scenes = root.optJSONArray("scenes") ?: JSONArray()
        if (scenes.length() == 0) throw IllegalArgumentException("ملف story_v2.json يجب أن يحتوي على قسم scenes.")

        val paperBmp = buildPaperBitmap(width, height, paperColor)
        val titleSlug = meta.optString("title", "storybook").replace(Regex("[^a-zA-Z0-9_-]"), "_").take(28).ifBlank { "storybook" }
        val fileName = "storybook_${titleSlug}_${System.currentTimeMillis()}.mp4"
        val tempFile = File(context.cacheDir, fileName)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (height >= 1080) 5_500_000 else if (height >= 720) 3_200_000 else 1_800_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface: Surface = codec.createInputSurface()
        codec.start()

        val muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()

        fun drain(endOfStream: Boolean) {
            if (endOfStream) codec.signalEndOfInputStream()
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream) break
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("تغيّر تنسيق الفيديو بعد بدء الحفظ")
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val buf = codec.getOutputBuffer(outIdx) ?: continue
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bufferInfo.size = 0
                        if (bufferInfo.size > 0 && muxerStarted) {
                            buf.position(bufferInfo.offset)
                            buf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, buf, bufferInfo)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rngFx = Random(19)
        val motes = Array(24) { floatArrayOf(rngFx.nextFloat() * width, height * (0.15f + rngFx.nextFloat() * 0.7f), rngFx.nextFloat() * 6.28f, 1.8f + rngFx.nextFloat() * 2.2f) }
        val rain = Array(70) { floatArrayOf(rngFx.nextFloat() * width, rngFx.nextFloat() * height, 14f + rngFx.nextFloat() * 16f) }

        try {
            for (fi in 0 until totalFrames) {
                val t = fi.toFloat() / fps
                val sc = findScene(scenes, t)
                val s0 = sc.optDouble("start", 0.0).toFloat()
                val s1 = sc.optDouble("end", duration.toDouble()).toFloat()
                val localT = max(0f, t - s0)
                val frac = clamp01(localT / max(0.1f, s1 - s0))
                val boilSeed = if (useBoil) (fi / 4) * 97 else 100

                val canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) surface.lockHardwareCanvas() else surface.lockCanvas(null)
                try {
                    // 1. Paper base
                    canvas.drawBitmap(paperBmp, 0f, 0f, null)

                    // 2. Watercolor sky gradient
                    val bg = backgrounds.optJSONObject(sc.optString("background", "")) ?: JSONObject()
                    val skyTop = parseColor(bg.optString("sky_top", "#94B2C4"), Color.rgb(148, 178, 196))
                    val skyBot = parseColor(bg.optString("sky_bottom", "#F4CE94"), Color.rgb(244, 206, 148))
                    paint.style = Paint.Style.FILL
                    paint.shader = LinearGradient(0f, 0f, 0f, height * 0.74f, withAlpha(skyTop, 150), withAlpha(skyBot, 140), Shader.TileMode.CLAMP)
                    canvas.drawRect(0f, 0f, width.toFloat(), height * 0.74f, paint)
                    paint.shader = null

                    // 3. Parallax background layers
                    val scrollSpd = sc.optDouble("scroll_speed", 0.0).toFloat()
                    val layers = bg.optJSONArray("layers")
                    if (layers != null) {
                        for (li in 0 until layers.length()) {
                            val lyr = layers.optJSONObject(li) ?: continue
                            val par = lyr.optDouble("parallax", 0.3).toFloat()
                            val ox = -((localT * scrollSpd * par) % width)
                            val col = parseColor(lyr.optString("color", "#98A880"), Color.rgb(152, 168, 128))
                            val alp = lyr.optDouble("alpha", 0.58).toFloat()
                            val shapes = lyr.optJSONArray("shapes")
                            val wraps = if (scrollSpd > 0.1f) listOf(0f, width.toFloat()) else listOf(0f)
                            for (wOff in wraps) {
                                drawShapesStorybook(canvas, paint, shapes, ox + wOff, 0f, ui, inkColor, boilSeed + li * 53, width.toFloat(), height.toFloat(), true, col, alp)
                            }
                        }
                    }

                    // 4. Effects (sunbeam behind props)
                    val fxArr = sc.optJSONArray("effects")
                    if (fxArr != null) {
                        for (i in 0 until fxArr.length()) {
                            val fx = effectsDef.optJSONObject(fxArr.optString(i)) ?: continue
                            if (fx.optString("type") == "sunbeam") {
                                val fc = parseColor(fx.optString("color", "#FCE098"), Color.rgb(252, 224, 152))
                                val fiInt = fx.optDouble("intensity", 0.6).toFloat()
                                paint.shader = RadialGradient(width * 0.7f, height * 0.4f, width * 0.28f, intArrayOf(withAlpha(fc, (115 * fiInt).toInt()), Color.TRANSPARENT), null, Shader.TileMode.CLAMP)
                                canvas.drawCircle(width * 0.7f, height * 0.4f, width * 0.28f, paint)
                                paint.shader = null
                            }
                        }
                    }

                    // 5. Props
                    val props = sc.optJSONArray("props")
                    if (props != null) {
                        for (pi in 0 until props.length()) {
                            val pr = props.optJSONObject(pi) ?: continue
                            val pdef = propsDef.optJSONObject(pr.optString("id", "")) ?: continue
                            val px = pr.optDouble("x", 0.5).toFloat() * width
                            var py = pr.optDouble("y", 0.65).toFloat() * height
                            if (pr.optBoolean("bob", false)) py += sin(t * 2.2f + pi) * 7f * ui
                            val ps = pr.optDouble("scale", 1.0).toFloat() * ui
                            drawShapesStorybook(canvas, paint, pdef.optJSONArray("shapes"), px, py, ps, inkColor, boilSeed + 300 + pi * 41, defaultColor = Color.rgb(168, 138, 110))
                        }
                    }

                    // 6. Characters via shared RigEngine (supports unlimited bones, alien limbs, fall/jump/sit, keyframes)
                    val chars = sc.optJSONArray("characters")
                    if (chars != null) {
                        for (ci in 0 until chars.length()) {
                            val ch = chars.optJSONObject(ci) ?: continue
                            val cdef = characters.optJSONObject(ch.optString("id", "")) ?: continue
                            val x0 = ch.optDouble("x", 0.3).toFloat() * width
                            val y0 = ch.optDouble("y", 0.68).toFloat() * height
                            val x1 = ch.optDouble("move_to_x", ch.optDouble("x", 0.3)).toFloat() * width
                            val y1 = ch.optDouble("move_to_y", ch.optDouble("y", 0.68)).toFloat() * height
                            val cx = lerp(x0, x1, smoothstep(0.05f, 0.95f, frac))
                            val cy = lerp(y0, y1, smoothstep(0.05f, 0.95f, frac))
                            val cs = ch.optDouble("scale", 1.0).toFloat() * cdef.optDouble("scale", 1.0).toFloat() * ui
                            val flipX = ch.optString("facing", "right").equals("left", true)
                            val pose = RigEngine.resolveCharacterPose(cdef, ch, frac, t, phase = ci * 1.1f)

                            for (b in pose.bones) {
                                val box = cx + (if (flipX) -b.offsetX else b.offsetX) * cs
                                val boy = cy + b.offsetY * cs
                                drawShapesStorybook(canvas, paint, b.shapes, box, boy, cs, inkColor, boilSeed + 800 + ci * 29 + b.name.hashCode().and(0xFF), defaultColor = Color.rgb(214, 152, 82), angleDeg = b.angleDeg, flipX = flipX)
                            }
                            val apId = ch.optString("attached_prop", "")
                            if (apId.isNotBlank() && propsDef.has(apId)) {
                                val dirS = if (flipX) -1f else 1f
                                val hx = cx + dirS * 32f * cs
                                val hy = cy + 6f * cs + pose.rootDy * cs
                                drawShapesStorybook(canvas, paint, propsDef.optJSONObject(apId)?.optJSONArray("shapes"), hx, hy, cs * 0.95f, inkColor, boilSeed + 880 + ci, defaultColor = Color.rgb(255, 218, 118))
                            }
                        }
                    }

                    // 7. Foreground effects (fireflies, rain, fog, waves)
                    if (fxArr != null) {
                        for (i in 0 until fxArr.length()) {
                            val fx = effectsDef.optJSONObject(fxArr.optString(i)) ?: continue
                            val ft = fx.optString("type")
                            val fc = parseColor(fx.optString("color", "#FFEEB2"), Color.rgb(255, 238, 178))
                            val fiInt = fx.optDouble("intensity", 0.6).toFloat()
                            when (ft) {
                                "fireflies" -> {
                                    paint.style = Paint.Style.FILL
                                    for (m in motes) {
                                        val mx = (m[0] + sin(t * 0.7f + m[2]) * 20f) % width
                                        val my = m[1] - cos(t * 0.55f + m[2]) * 14f
                                        paint.color = withAlpha(fc, ((100 + 80 * sin(t * 2.6f + m[2])) * fiInt).toInt())
                                        canvas.drawCircle(mx, my, m[3] * ui, paint)
                                    }
                                }
                                "rain" -> {
                                    paint.style = Paint.Style.STROKE
                                    paint.strokeWidth = max(1f, 1.4f * ui)
                                    paint.color = withAlpha(fc, (110 * fiInt).toInt())
                                    for (d in rain) {
                                        val ry = (d[1] + t * 520f * ui) % height
                                        val rx = (d[0] - t * 90f * ui + width) % width
                                        canvas.drawLine(rx, ry, rx - 6f * ui, ry + d[2] * ui, paint)
                                    }
                                }
                                "fog" -> {
                                    paint.style = Paint.Style.FILL
                                    paint.shader = LinearGradient(0f, height * 0.55f, 0f, height.toFloat(), Color.TRANSPARENT, withAlpha(fc, (110 * fiInt).toInt()), Shader.TileMode.CLAMP)
                                    canvas.drawRect(0f, height * 0.55f, width.toFloat(), height.toFloat(), paint)
                                    paint.shader = null
                                }
                                "waves" -> {
                                    paint.style = Paint.Style.STROKE
                                    paint.strokeWidth = max(1.5f, 2f * ui)
                                    paint.color = withAlpha(fc, (150 * fiInt).toInt())
                                    for (wo in 0 until 3) {
                                        val wy = height * (0.72f + wo * 0.08f)
                                        val wp = Path()
                                        var x = 0f
                                        var first = true
                                        while (x <= width + 40f) {
                                            val y = wy + sin(x * 0.02f + t * 2.4f + wo) * 7f * ui
                                            if (first) { wp.moveTo(x, y); first = false } else wp.lineTo(x, y)
                                            x += 40f
                                        }
                                        canvas.drawPath(wp, paint)
                                    }
                                }
                            }
                        }
                    }

                    // 8. Inner storybook page margin border
                    drawWobblePath(
                        canvas, paint,
                        listOf(28f * ui to 24f * ui, width - 28f * ui to 24f * ui, width - 28f * ui to height - 24f * ui, 28f * ui to height - 24f * ui),
                        boilSeed + 960, inkColor, 88, max(1f, 1.2f * ui), 1.0f, true, false
                    )

                    // 9. Native Arabic / English narration caption
                    val nar = sc.optString("narration", "").trim()
                    if (nar.isNotEmpty()) {
                        paint.style = Paint.Style.FILL
                        paint.shader = LinearGradient(0f, height * 0.82f, 0f, height.toFloat(), Color.TRANSPARENT, withAlpha(paperColor, 200), Shader.TileMode.CLAMP)
                        canvas.drawRect(0f, height * 0.82f, width.toFloat(), height.toFloat(), paint)
                        paint.shader = null
                        paint.color = withAlpha(inkColor, 240)
                        paint.textAlign = Paint.Align.CENTER
                        paint.textSize = 24f * ui
                        paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
                        canvas.drawText(nar, width * 0.5f, height * 0.92f, paint)
                    }
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }

                drain(false)
                if (fi % max(1, totalFrames / 50) == 0 || fi == totalFrames - 1) {
                    val pct = 5 + ((fi + 1).toFloat() / max(1, totalFrames) * 93f).toInt()
                    onProgress(pct, "جارٍ رسم الإطار ${fi + 1} / $totalFrames...")
                }
            }
            drain(true)
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            surface.release()
            if (muxerStarted) try { muxer.stop() } catch (_: Exception) {}
            muxer.release()
        }

        val uri = saveToMovies(context, tempFile, fileName)
        onProgress(100, "تم إنشاء الفيديو بنجاح!")
        return KaragozRenderer.RenderResult(uri, fileName, width, height, duration.toDouble())
    }

    private fun findScene(scenes: JSONArray, t: Float): JSONObject {
        for (i in 0 until scenes.length()) {
            val sc = scenes.optJSONObject(i) ?: continue
            if (t >= sc.optDouble("start", 0.0).toFloat() && t < sc.optDouble("end", 999.0).toFloat()) {
                return sc
            }
        }
        return scenes.optJSONObject(scenes.length() - 1) ?: JSONObject()
    }

    private fun saveToMovies(context: Context, tempFile: File, fileName: String): Uri {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/StoryLoom")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("تعذّر حفظ الفيديو")
            resolver.openOutputStream(uri)?.use { out -> tempFile.inputStream().use { it.copyTo(out) } }
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            tempFile.delete()
            uri
        } else {
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: context.filesDir
            if (!dir.exists()) dir.mkdirs()
            val target = File(dir, fileName)
            tempFile.copyTo(target, overwrite = true)
            tempFile.delete()
            Uri.fromFile(target)
        }
    }
}
