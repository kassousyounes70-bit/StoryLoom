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
 * StoryLoom — Karagoz Paper Puppets v2.0 Native Offline Renderer (Android 7.0+ / minSdk 24)
 * Reads a single story_v2.json with 6 modular sections:
 * meta, backgrounds, characters, props, effects, scenes.
 */
object KaragozRenderer {

    data class RenderResult(
        val uri: Uri,
        val fileName: String,
        val width: Int,
        val height: Int,
        val durationSec: Double
    )

    private val CREAM_EDGE = Color.rgb(242, 232, 212)
    private val GOLD_BRAD = Color.rgb(212, 162, 68)
    private val GOLD_BRIGHT = Color.rgb(255, 226, 146)

    private fun parseColor(raw: String?, fallback: Int): Int {
        if (raw.isNullOrBlank()) return fallback
        return try {
            Color.parseColor(if (raw.startsWith("#")) raw else "#$raw")
        } catch (_: Exception) {
            fallback
        }
    }

    private fun computeSize(orientation: String, quality: String): Pair<Int, Int> {
        val bh = when (quality.lowercase()) {
            "480p" -> 480
            "1080p" -> 1080
            else -> 720
        }
        var (w, h) = when (orientation) {
            "9:16" -> Pair(bh, (bh * 16f / 9f).roundToInt())
            "1:1" -> Pair(bh, bh)
            else -> Pair((bh * 16f / 9f).roundToInt(), bh)
        }
        if (w % 2 != 0) w += 1
        if (h % 2 != 0) h += 1
        return Pair(w, h)
    }

    private fun clamp01(x: Float) = max(0f, min(1f, x))
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

    private fun drawBrad(c: Canvas, p: Paint, x: Float, y: Float, r: Float) {
        p.style = Paint.Style.FILL
        p.color = GOLD_BRAD
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(1f, r * 0.25f)
        p.color = Color.rgb(110, 76, 22)
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.FILL
        p.color = GOLD_BRIGHT
        c.drawCircle(x - r * 0.25f, y - r * 0.25f, r * 0.25f, p)
    }

    private fun drawShape(
        c: Canvas,
        p: Paint,
        sh: JSONObject,
        ox: Float,
        oy: Float,
        scale: Float,
        wRef: Float,
        hRef: Float,
        normalized: Boolean
    ) {
        val type = sh.optString("type", "rect")
        val col = parseColor(sh.optString("color", "#888888"), Color.GRAY)
        val alpha = sh.optInt("alpha", 255).coerceIn(0, 255)
        val fill = Color.argb(alpha, Color.red(col), Color.green(col), Color.blue(col))
        val border = sh.optBoolean("border", true)
        val bw = if (normalized) 3f else max(2f, 3f * scale)
        val edge = Color.argb(alpha, Color.red(CREAM_EDGE), Color.green(CREAM_EDGE), Color.blue(CREAM_EDGE))

        when (type) {
            "rect" -> {
                val x0 = ox + sh.optDouble("x", 0.0).toFloat() * (if (normalized) wRef else scale)
                val y0 = oy + sh.optDouble("y", 0.0).toFloat() * (if (normalized) hRef else scale)
                val x1 = x0 + sh.optDouble("w", 0.1).toFloat() * (if (normalized) wRef else scale)
                val y1 = y0 + sh.optDouble("h", 0.1).toFloat() * (if (normalized) hRef else scale)
                val rad = sh.optDouble("radius", 0.0).toFloat() * (if (normalized) hRef else scale)
                p.style = Paint.Style.FILL
                if (border) {
                    p.color = edge
                    c.drawRoundRect(x0 - bw, y0 - bw, x1 + bw, y1 + bw, rad + 2f, rad + 2f, p)
                }
                p.color = fill
                c.drawRoundRect(x0, y0, x1, y1, rad, rad, p)
            }
            "circle" -> {
                val cx = ox + sh.optDouble("x", 0.0).toFloat() * (if (normalized) wRef else scale)
                val cy = oy + sh.optDouble("y", 0.0).toFloat() * (if (normalized) hRef else scale)
                val r = sh.optDouble("r", 0.05).toFloat() * (if (normalized) min(wRef, hRef) else scale)
                p.style = Paint.Style.FILL
                if (border) {
                    p.color = edge
                    c.drawCircle(cx, cy, r + bw, p)
                }
                p.color = fill
                c.drawCircle(cx, cy, r, p)
            }
            "oval" -> {
                val cx = ox + sh.optDouble("x", 0.0).toFloat() * (if (normalized) wRef else scale)
                val cy = oy + sh.optDouble("y", 0.0).toFloat() * (if (normalized) hRef else scale)
                val rx = sh.optDouble("w", 0.1).toFloat() * (if (normalized) wRef else scale) * 0.5f
                val ry = sh.optDouble("h", 0.1).toFloat() * (if (normalized) hRef else scale) * 0.5f
                p.style = Paint.Style.FILL
                if (border) {
                    p.color = edge
                    c.drawOval(cx - rx - bw, cy - ry - bw, cx + rx + bw, cy + ry + bw, p)
                }
                p.color = fill
                c.drawOval(cx - rx, cy - ry, cx + rx, cy + ry, p)
            }
            "polygon" -> {
                val pts = sh.optJSONArray("points") ?: return
                if (pts.length() < 3) return
                val path = Path()
                for (i in 0 until pts.length()) {
                    val pt = pts.getJSONArray(i)
                    val px = ox + pt.getDouble(0).toFloat() * (if (normalized) wRef else scale)
                    val py = oy + pt.getDouble(1).toFloat() * (if (normalized) hRef else scale)
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                if (border) {
                    p.style = Paint.Style.STROKE
                    p.strokeWidth = bw * 2f
                    p.color = edge
                    c.drawPath(path, p)
                }
                p.style = Paint.Style.FILL
                p.color = fill
                c.drawPath(path, p)
            }
            "line" -> {
                val x1 = ox + sh.optDouble("x1", 0.0).toFloat() * (if (normalized) wRef else scale)
                val y1 = oy + sh.optDouble("y1", 0.0).toFloat() * (if (normalized) hRef else scale)
                val x2 = ox + sh.optDouble("x2", 0.0).toFloat() * (if (normalized) wRef else scale)
                val y2 = oy + sh.optDouble("y2", 0.0).toFloat() * (if (normalized) hRef else scale)
                p.style = Paint.Style.STROKE
                p.strokeWidth = max(1f, sh.optDouble("width", 2.0).toFloat() * (if (normalized) 1f else scale))
                p.color = fill
                c.drawLine(x1, y1, x2, y2, p)
            }
        }
    }

    private fun drawShapesArray(c: Canvas, p: Paint, arr: JSONArray?, ox: Float, oy: Float, scale: Float, angle: Float = 0f) {
        if (arr == null) return
        c.save()
        c.translate(ox, oy)
        c.rotate(angle)
        for (i in 0 until arr.length()) {
            drawShape(c, p, arr.getJSONObject(i), 0f, 0f, scale, 1f, 1f, false)
        }
        c.restore()
    }

    private fun interpKeyframe(kfs: JSONArray?, frac: Float, key: String, fallback: Float): Float {
        if (kfs == null || kfs.length() == 0) return fallback
        val pts = mutableListOf<Pair<Float, Float>>()
        for (i in 0 until kfs.length()) {
            val k = kfs.getJSONObject(i)
            if (k.has(key)) pts.add(Pair(k.optDouble("at", 0.0).toFloat(), k.optDouble(key, 0.0).toFloat()))
        }
        if (pts.isEmpty()) return fallback
        pts.sortBy { it.first }
        if (frac <= pts.first().first) return pts.first().second
        if (frac >= pts.last().first) return pts.last().second
        for (i in 0 until pts.size - 1) {
            val (t0, v0) = pts[i]
            val (t1, v1) = pts[i + 1]
            if (frac in t0..t1) {
                return lerp(v0, v1, (frac - t0) / max(1e-5f, t1 - t0))
            }
        }
        return fallback
    }

    private fun poseForAction(action: String, t: Float, phase: Float): FloatArray {
        val p = t * (PI.toFloat() * 2f) + phase
        // [legL, legR, armL, armR, bob, torsoTilt, headTilt]
        return when (action) {
            "run" -> floatArrayOf(sin(p * 1.9f) * 42f, -sin(p * 1.9f) * 42f, -sin(p * 1.9f) * 46f, sin(p * 1.9f) * 46f, -abs(sin(p * 1.9f)) * 16f, 10f, 6f)
            "walk" -> floatArrayOf(sin(p * 1.1f) * 26f, -sin(p * 1.1f) * 26f, -sin(p * 1.1f) * 22f, sin(p * 1.1f) * 22f, -abs(sin(p * 1.1f)) * 7f, 3f, 2f)
            "zombie_limp" -> floatArrayOf(sin(p * 0.65f) * 18f, -sin(p * 0.65f) * 8f, -72f + sin(p * 0.9f) * 8f, -68f - sin(p * 0.9f) * 8f, -abs(sin(p * 0.65f)) * 6f, 14f + sin(p * 0.65f) * 5f, 10f)
            "drive_bounce" -> floatArrayOf(10f, 10f, -42f, -48f, sin(p * 4.5f) * 3.5f, 2f, sin(p * 4.5f) * 1.5f)
            "boat_rock" -> floatArrayOf(5f, -5f, -18f, 12f, sin(p * 0.85f) * 6f, sin(p * 0.7f) * 5f, sin(p * 0.7f) * 4f)
            "aim" -> floatArrayOf(4f, -4f, -10f, -78f, sin(p * 0.8f) * 3f, 2f, 0f)
            "fall" -> floatArrayOf(15f, -15f, -50f, -30f, 18f, 70f, 20f)
            "wave" -> floatArrayOf(4f, -4f, 10f, -135f + sin(p * 2.4f) * 28f, -abs(sin(p)) * 4f, 0f, sin(p) * 5f)
            "dance" -> floatArrayOf(sin(p) * 24f, -sin(p) * 24f, -25f + sin(p) * 36f, 25f - sin(p) * 36f, -abs(sin(p)) * 18f, sin(p * 0.5f) * 7f, sin(p * 0.5f) * 9f)
            else -> floatArrayOf(0f, 0f, -4f, 4f, sin(p * 0.7f) * 2.5f, 0f, sin(p * 0.5f) * 3f)
        }
    }

    fun render(
        context: Context,
        storyJson: String,
        onProgress: (percent: Int, label: String) -> Unit
    ): RenderResult {
        val root = JSONObject(storyJson)
        val meta = root.optJSONObject("meta") ?: root
        val duration = meta.optDouble("duration", 30.0).coerceIn(3.0, 120.0).toFloat()
        val orientation = meta.optString("orientation", "16:9")
        val quality = meta.optString("quality", "720p")
        val fps = meta.optInt("fps", 30).coerceIn(15, 30)
        val showWires = meta.optBoolean("wires", false)

        val (width, height) = computeSize(orientation, quality)
        val totalFrames = (duration * fps).roundToInt()
        val ui = min(width, height) / 720f

        val backgrounds = root.optJSONObject("backgrounds") ?: JSONObject()
        val characters = root.optJSONObject("characters") ?: JSONObject()
        val propsDef = root.optJSONObject("props") ?: JSONObject()
        val scenes = root.optJSONArray("scenes") ?: JSONArray()

        val rng = Random(2026)
        val rainDrops = List(90) { Triple(rng.nextFloat(), rng.nextFloat(), 0.55f + rng.nextFloat() * 0.45f) }
        val embers = List(50) { Triple(rng.nextFloat(), rng.nextFloat(), 0.04f + rng.nextFloat() * 0.08f) }

        val fileName = "StoryLoom_${System.currentTimeMillis()}.mp4"
        val tempOut = File(context.cacheDir, fileName)
        if (tempOut.exists()) tempOut.delete()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (width * height * 4.5).toInt().coerceIn(2_000_000, 12_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface: Surface = encoder.createInputSurface()
        encoder.start()

        val muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        val bufferInfo = MediaCodec.BufferInfo()

        fun drainEncoder(endOfStream: Boolean) {
            if (endOfStream) encoder.signalEndOfInputStream()
            var tries = 0
            while (true) {
                val idx = encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!endOfStream || ++tries > 20) break
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("Format changed twice")
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    idx >= 0 -> {
                        val buf = encoder.getOutputBuffer(idx) ?: continue
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) bufferInfo.size = 0
                        if (bufferInfo.size != 0 && muxerStarted) {
                            buf.position(bufferInfo.offset)
                            buf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, buf, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val w = width.toFloat()
        val h = height.toFloat()

        try {
            for (fi in 0 until totalFrames) {
                val t = fi.toFloat() / fps.toFloat()
                val sc = findScene(scenes, t)
                val canvas = inputSurface.lockCanvas(null)
                try {
                    drawSceneFrame(
                        canvas, paint, w, h, t, ui, orientation, showWires,
                        sc, backgrounds, characters, propsDef, rainDrops, embers
                    )
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drainEncoder(false)
                if (fi % 5 == 0 || fi == totalFrames - 1) {
                    onProgress((((fi + 1).toFloat() / totalFrames) * 100f).toInt().coerceIn(0, 100), "جارٍ التصيير: ${fi + 1} / $totalFrames إطار")
                }
            }
            drainEncoder(true)
        } finally {
            try { encoder.stop() } catch (_: Exception) {}
            try { encoder.release() } catch (_: Exception) {}
            try { inputSurface.release() } catch (_: Exception) {}
            if (muxerStarted) {
                try { muxer.stop() } catch (_: Exception) {}
            }
            try { muxer.release() } catch (_: Exception) {}
        }

        val uri = saveToMovies(context, tempOut, fileName)
        return RenderResult(uri, fileName, width, height, duration.toDouble())
    }

    private fun findScene(scenes: JSONArray, t: Float): JSONObject? {
        for (i in 0 until scenes.length()) {
            val sc = scenes.getJSONObject(i)
            if (t >= sc.optDouble("start", 0.0) && t < sc.optDouble("end", 999.0)) return sc
        }
        return if (scenes.length() > 0) scenes.getJSONObject(scenes.length() - 1) else null
    }

    private fun drawSceneFrame(
        c: Canvas, p: Paint, w: Float, h: Float, t: Float, ui: Float,
        orientation: String, showWires: Boolean,
        sc: JSONObject?, backgrounds: JSONObject, characters: JSONObject, propsDef: JSONObject,
        rainDrops: List<Triple<Float, Float, Float>>, embers: List<Triple<Float, Float, Float>>
    ) {
        if (sc == null) {
            c.drawColor(Color.rgb(12, 10, 18))
            return
        }
        val sStart = sc.optDouble("start", 0.0).toFloat()
        val sEnd = sc.optDouble("end", 10.0).toFloat()
        val sT = t - sStart
        val frac = clamp01(sT / max(0.01f, sEnd - sStart))
        val effects = mutableSetOf<String>()
        sc.optJSONArray("effects")?.let { for (i in 0 until it.length()) effects.add(it.getString(i)) }

        val bgId = sc.optString("background", "")
        val bg = backgrounds.optJSONObject(bgId)
        val skyTop = parseColor(bg?.optString("sky_top"), Color.rgb(12, 15, 22))
        val skyBot = parseColor(bg?.optString("sky_bottom"), Color.rgb(38, 25, 34))
        p.style = Paint.Style.FILL
        p.shader = LinearGradient(0f, 0f, 0f, h, skyTop, skyBot, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w, h, p)
        p.shader = null

        val groundY = (bg?.optDouble("ground_y", 0.78) ?: 0.78).toFloat() * h
        val scrollBase = sc.optDouble("scroll_speed", 0.0).toFloat()
        val shakeX = if ("shake" in effects) sin(t * 42f) * 5f * ui else 0f
        val shakeY = if ("shake" in effects) cos(t * 38f) * 4f * ui else 0f

        // Parallax background layers
        bg?.optJSONArray("layers")?.let { layers ->
            for (li in 0 until layers.length()) {
                val layer = layers.getJSONObject(li)
                val spd = layer.optDouble("scroll_speed", 0.0).toFloat() * scrollBase
                val offX = if (abs(spd) > 0.001f) -((sT * spd * 180f * ui) % w) else 0f
                val shapes = layer.optJSONArray("shapes") ?: continue
                val tiles = if (abs(spd) > 0.001f) listOf(0f, w) else listOf(0f)
                for (tile in tiles) {
                    for (si in 0 until shapes.length()) {
                        drawShape(c, p, shapes.getJSONObject(si), offX + tile + shakeX, shakeY, 1f, w, h, true)
                    }
                }
            }
        }

        // Ground or waves
        val groundCol = parseColor(bg?.optString("ground_color"), Color.rgb(30, 27, 34))
        if ("waves" in effects) {
            for (wi in 0..2) {
                val path = Path().apply { moveTo(0f, h) }
                var x = 0f
                while (x <= w + 40f) {
                    val wy = groundY + wi * 22f * ui + sin(x * 0.015f + t * (2.2f + wi * 0.5f) + wi) * 9f * ui
                    path.lineTo(x, wy)
                    x += 40f
                }
                path.lineTo(w, h); path.close()
                val mul = 0.8f + wi * 0.18f
                p.style = Paint.Style.FILL
                p.color = Color.rgb(
                    (Color.red(groundCol) * mul).toInt().coerceIn(0, 255),
                    (Color.green(groundCol) * mul).toInt().coerceIn(0, 255),
                    (Color.blue(groundCol) * mul).toInt().coerceIn(0, 255)
                )
                c.drawPath(path, p)
            }
        } else {
            p.style = Paint.Style.FILL
            p.color = groundCol
            c.drawRect(0f, groundY + shakeY, w, h, p)
            p.color = Color.argb(85, 242, 232, 212)
            p.strokeWidth = max(1f, 2f * ui)
            c.drawLine(0f, groundY + shakeY, w, groundY + shakeY, p)
        }

        // Flashlight beam
        if ("flashlight_beam" in effects) {
            val beam = Path().apply {
                moveTo(w * 0.54f, groundY - 92f * ui)
                lineTo(w + 40f, groundY - 220f * ui)
                lineTo(w + 40f, groundY + 40f * ui)
                close()
            }
            p.style = Paint.Style.FILL
            p.color = Color.argb(44, 255, 232, 158)
            c.drawPath(beam, p)
        }

        // Actors
        sc.optJSONArray("actors")?.let { actors ->
            for (i in 0 until actors.length()) {
                val act = actors.getJSONObject(i)
                val cid = act.optString("character")
                val cdef = characters.optJSONObject(cid) ?: continue
                val parts = cdef.optJSONObject("parts") ?: continue
                val ps = cdef.optDouble("scale", 1.0).toFloat() * act.optDouble("scale", 1.0).toFloat() * ui * (if (orientation == "16:9") 0.95f else 0.78f)
                val phase = act.optDouble("phase", i * 1.3).toFloat()
                val action = act.optString("action", "idle")
                if (RigEngine.hasCustomRig(cdef) || action in setOf("fall", "jump", "sit", "row")) {
                    val rx = w * 0.5f + lerp(act.optDouble("from_x", 0.0).toFloat(), act.optDouble("to_x", 0.0).toFloat(), frac) * w + shakeX
                    val ry = groundY - 76f * ps + act.optDouble("y_offset", 0.0).toFloat() * ui + shakeY
                    if (showWires) {
                        p.style = Paint.Style.STROKE; p.strokeWidth = 1f; p.color = Color.argb(120, 212, 162, 68)
                        c.drawLine(rx, 0f, rx, ry - 60f * ps, p)
                    }
                    val flipX = act.optString("facing", "right").equals("left", true)
                    val rigPose = RigEngine.resolveCharacterPose(cdef, act, frac, t, phase)
                    for (b in rigPose.bones) {
                        val bx = rx + (if (flipX) -b.offsetX else b.offsetX) * ps
                        val by = ry + b.offsetY * ps
                        drawShapesArray(c, p, b.shapes, bx, by, ps, if (flipX) -b.angleDeg else b.angleDeg)
                        if (b.hasJoint) drawBrad(c, p, bx, by, 3.4f * ps)
                    }
                    continue
                }
                val pose = poseForAction(action, t, phase)
                val kfs = act.optJSONArray("keyframes")
                val legL = interpKeyframe(kfs, frac, "leg_l", pose[0])
                val legR = interpKeyframe(kfs, frac, "leg_r", pose[1])
                val armL = interpKeyframe(kfs, frac, "arm_l", pose[2])
                val armR = interpKeyframe(kfs, frac, "arm_r", pose[3])
                val bob = pose[4]
                val tTilt = pose[5]
                val hTilt = pose[6]

                val ax = w * 0.5f + lerp(act.optDouble("from_x", 0.0).toFloat(), act.optDouble("to_x", 0.0).toFloat(), frac) * w + shakeX
                var ay = groundY - 76f * ps + act.optDouble("y_offset", 0.0).toFloat() * ui + shakeY + bob * ps
                if (action == "boat_rock") ay += sin(t * 2.1f) * 8f * ui

                if (showWires) {
                    p.style = Paint.Style.STROKE; p.strokeWidth = 1f; p.color = Color.argb(120, 212, 162, 68)
                    c.drawLine(ax, 0f, ax, ay - 60f * ps, p)
                }

                drawShapesArray(c, p, parts.optJSONArray("leg_l"), ax - 10f * ps, ay + 24f * ps, ps, legL)
                drawShapesArray(c, p, parts.optJSONArray("leg_r"), ax + 10f * ps, ay + 24f * ps, ps, legR)
                drawShapesArray(c, p, parts.optJSONArray("torso"), ax, ay, ps, -tTilt)
                drawShapesArray(c, p, parts.optJSONArray("arm_l"), ax - 18f * ps, ay - 14f * ps, ps, armL)
                drawShapesArray(c, p, parts.optJSONArray("arm_r"), ax + 18f * ps, ay - 14f * ps, ps, armR)
                val attach = act.optString("attach_prop", "")
                if (attach.isNotBlank()) {
                    val pShapes = propsDef.optJSONObject(attach)?.optJSONArray("shapes")
                    val rad = Math.toRadians((armR + 90f).toDouble())
                    drawShapesArray(c, p, pShapes, ax + 18f * ps + (cos(rad) * 34f * ps).toFloat(), ay - 14f * ps + (sin(rad) * 34f * ps).toFloat(), ps, armR + 90f)
                }
                drawShapesArray(c, p, parts.optJSONArray("head"), ax, ay - 46f * ps, ps, -hTilt)
                drawBrad(c, p, ax - 14f * ps, ay - 14f * ps, 3.6f * ps)
                drawBrad(c, p, ax + 14f * ps, ay - 14f * ps, 3.6f * ps)
                drawBrad(c, p, ax - 9f * ps, ay + 24f * ps, 3.4f * ps)
                drawBrad(c, p, ax + 9f * ps, ay + 24f * ps, 3.4f * ps)
            }
        }

        // Standalone props (cars, boats, etc.)
        sc.optJSONArray("props")?.let { props ->
            for (i in 0 until props.length()) {
                val pr = props.getJSONObject(i)
                val pShapes = propsDef.optJSONObject(pr.optString("prop"))?.optJSONArray("shapes") ?: continue
                val ps = pr.optDouble("scale", 1.0).toFloat() * ui
                val px = w * 0.5f + pr.optDouble("x", 0.0).toFloat() * w + shakeX
                var py = pr.optDouble("y", 0.74).toFloat() * h + shakeY
                var rot = 0f
                when (pr.optString("motion", "none")) {
                    "drive_bounce" -> py += sin(t * 22f) * 3.5f * ui
                    "boat_rock" -> { py += sin(t * 2.1f) * 8f * ui; rot = sin(t * 1.9f) * 4.5f }
                }
                drawShapesArray(c, p, pShapes, px, py, ps, rot)
            }
        }

        // Weather & atmosphere
        if ("fog" in effects) {
            p.style = Paint.Style.FILL
            p.color = Color.argb(32, 155, 165, 150)
            for (fi in 0..2) {
                val fx = (((fi * 0.36f - t * (0.04f + fi * 0.01f)) % 1.3f + 1.3f) % 1.3f - 0.15f) * w
                c.drawOval(fx, groundY - 90f * ui, fx + 420f * ui, groundY + 60f * ui, p)
            }
        }
        if ("rain" in effects) {
            p.style = Paint.Style.STROKE; p.strokeWidth = max(1f, 1.4f * ui); p.color = Color.argb(125, 195, 215, 235)
            for ((rx, ry, rsp) in rainDrops) {
                val px = (((rx - t * 0.12f) % 1f + 1f) % 1f) * w
                val py = (((ry + t * rsp) % 1f + 1f) % 1f) * h
                c.drawLine(px, py, px - 6f * ui, py + 20f * ui, p)
            }
        }
        if ("embers" in effects) {
            p.style = Paint.Style.FILL; p.color = Color.argb(185, 255, 162, 72)
            for ((ex, ey, esp) in embers) {
                val px = (((ex + sin(t * 1.8f + ey * 10f) * 0.015f) % 1f + 1f) % 1f) * w
                val py = (((ey - t * esp) % 1f + 1f) % 1f) * h
                c.drawCircle(px, py, 3.2f * ui, p)
            }
        }
        if ("lightning" in effects && ((t * 2.2f).toInt() % 9 == 0) && (t % 0.45f < 0.08f)) {
            p.style = Paint.Style.FILL; p.color = Color.argb(85, 235, 240, 255)
            c.drawRect(0f, 0f, w, h, p)
        }

        // Narration subtitle strip
        val narr = sc.optString("narration", "")
        if (narr.isNotBlank()) {
            p.style = Paint.Style.FILL
            p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            p.textSize = max(13f, 20f * ui)
            p.textAlign = Paint.Align.CENTER
            val tw = p.measureText(narr)
            val bw = min(w - 32f, tw + 44f * ui)
            val bh = 44f * ui
            val bx0 = w / 2f - bw / 2f
            val by0 = h - bh - 22f * ui
            p.color = Color.argb(235, Color.red(CREAM_EDGE), Color.green(CREAM_EDGE), Color.blue(CREAM_EDGE))
            c.drawRoundRect(bx0 - 3f, by0 - 3f, bx0 + bw + 3f, by0 + bh + 3f, 12f * ui, 12f * ui, p)
            p.color = Color.argb(235, 22, 17, 26)
            c.drawRoundRect(bx0, by0, bx0 + bw, by0 + bh, 10f * ui, 10f * ui, p)
            p.color = Color.rgb(246, 236, 214)
            c.drawText(narr, w / 2f, by0 + bh / 2f + 7f * ui, p)
        }

        // Scene transitions
        var fade = 0f
        if (sc.optString("transition_in") == "fade_black" && sT < 0.9f) fade = max(fade, 1f - sT / 0.9f)
        if (sc.optString("transition_out") == "fade_black" && (sEnd - t) < 0.9f) fade = max(fade, 1f - (sEnd - t) / 0.9f)
        if (fade > 0.01f) {
            p.style = Paint.Style.FILL
            p.color = Color.argb((clamp01(fade) * 255f).toInt(), 8, 6, 12)
            c.drawRect(0f, 0f, w, h, p)
        }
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
