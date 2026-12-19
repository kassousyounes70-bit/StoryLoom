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
import org.json.JSONObject
import java.io.File
import kotlin.math.*
import kotlin.random.Random

object KaragozRenderer {

    data class RenderResult(val uri: Uri, val fileName: String, val width: Int, val height: Int, val durationSec: Double)

    private val CREAM_EDGE = Color.rgb(246, 237, 218)
    private val CREAM_PAPER = Color.rgb(239, 228, 206)
    private val GOLD_BRIGHT = Color.rgb(255, 226, 146)
    private val GOLD_BRAD = Color.rgb(212, 162, 68)
    private val BRAD_DARK = Color.rgb(120, 82, 24)

    private data class PuppetConfig(
        val type: String,
        val xRel: Float,
        val yRel: Float,
        val phase: Float,
        val prop: String?
    )

    private data class ConfettiPiece(
        val x: Float,
        val y: Float,
        val vx: Float,
        val vy: Float,
        val size: Float,
        val color: Int,
        val phase: Float
    )

    private fun parseColorOrDefault(raw: String?, default: Int): Int {
        if (raw.isNullOrBlank()) return default
        return try {
            Color.parseColor(if (raw.startsWith("#")) raw else "#$raw")
        } catch (_: Exception) {
            default
        }
    }

    private fun computeSize(orientation: String, quality: String): Pair<Int, Int> {
        val baseH = when (quality.lowercase()) {
            "480p" -> 480
            "1080p" -> 1080
            else -> 720
        }
        var (w, h) = when (orientation) {
            "9:16" -> Pair(baseH, (baseH * 16f / 9f).roundToInt())
            "1:1" -> Pair(baseH, baseH)
            else -> Pair((baseH * 16f / 9f).roundToInt(), baseH)
        }
        if (w % 2 != 0) w += 1
        if (h % 2 != 0) h += 1
        return Pair(w, h)
    }

    private fun clamp01(x: Float) = max(0f, min(1f, x))
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun easeInOutCubic(t: Float): Float {
        val x = clamp01(t)
        return if (x < 0.5f) 4f * x * x * x else 1f - (-2f * x + 2f).pow(3) / 2f
    }
    private fun easeOutBack(t: Float): Float {
        val x = clamp01(t)
        val c1 = 1.70158f
        val c3 = c1 + 1f
        return 1f + c3 * (x - 1f).pow(3) + c1 * (x - 1f).pow(2)
    }

    fun render(
        context: Context,
        storyJson: String,
        onProgress: (percent: Int, label: String) -> Unit
    ): RenderResult {
        val cfg = JSONObject(storyJson)
        val orientation = cfg.optString("orientation", "16:9")
        val quality = cfg.optString("quality", "720p")
        val duration = cfg.optDouble("duration", 15.0).coerceIn(3.0, 120.0).toFloat()
        val fps = cfg.optInt("fps", 30).coerceIn(15, 30)
        val (width, height) = computeSize(orientation, quality)
        val totalFrames = (duration * fps).roundToInt()

        val pal = cfg.optJSONObject("palette")
        val bgColor = parseColorOrDefault(pal?.optString("bg"), Color.rgb(17, 13, 30))
        val curtainColor = parseColorOrDefault(pal?.optString("curtain"), Color.rgb(68, 28, 56))
        val curtainDark = Color.rgb(
            (Color.red(curtainColor) * 0.68f).toInt(),
            (Color.green(curtainColor) * 0.68f).toInt(),
            (Color.blue(curtainColor) * 0.68f).toInt()
        )
        val goldColor = parseColorOrDefault(pal?.optString("accent"), Color.rgb(238, 192, 98))
        val goldDim = Color.rgb(
            (Color.red(goldColor) * 0.68f).toInt(),
            (Color.green(goldColor) * 0.68f).toInt(),
            (Color.blue(goldColor) * 0.68f).toInt()
        )
        val glowColor = parseColorOrDefault(pal?.optString("glow"), Color.rgb(118, 224, 240))
        val floorColor = parseColorOrDefault(pal?.optString("floor"), Color.rgb(56, 36, 52))

        val titleText = cfg.optString("title", "THE BIRTHDAY SPECTACULAR")
        val subtitleText = cfg.optString("subtitle", "PAPER PUPPET THEATER")
        val bannerText = cfg.optString("banner_text", "HAPPY BIRTHDAY")
        val finaleText = cfg.optString("finale_text", "MAKE A WISH")

        val puppetsList = mutableListOf<PuppetConfig>()
        val pArr = cfg.optJSONArray("puppets")
        if (pArr != null && pArr.length() > 0) {
            for (i in 0 until pArr.length()) {
                val o = pArr.getJSONObject(i)
                puppetsList.add(
                    PuppetConfig(
                        type = o.optString("type", "bear"),
                        xRel = o.optDouble("x", 0.0).toFloat(),
                        yRel = o.optDouble("y", 0.62).toFloat(),
                        phase = o.optDouble("phase", i * 1.15).toFloat(),
                        prop = if (o.has("prop") && !o.isNull("prop")) o.optString("prop") else null
                    )
                )
            }
        } else {
            puppetsList.add(PuppetConfig("fox", -0.25f, 0.62f, 1.1f, null))
            puppetsList.add(PuppetConfig("bear", 0.0f, 0.60f, 0.0f, "cupcake"))
            puppetsList.add(PuppetConfig("rabbit", 0.25f, 0.62f, 2.2f, null))
        }

        val uiScale = min(width, height) / 720f
        val puppetScale = uiScale * when (orientation) {
            "9:16" -> 0.78f
            "1:1" -> 0.85f
            else -> 0.98f
        }

        val rng = Random(101)
        val confetti = List(46) {
            ConfettiPiece(
                x = rng.nextFloat(),
                y = rng.nextFloat(),
                vx = (rng.nextFloat() - 0.5f) * 0.03f,
                vy = 0.06f + rng.nextFloat() * 0.10f,
                size = max(5f, (8f + rng.nextFloat() * 6f) * uiScale),
                color = listOf(GOLD_BRIGHT, goldColor, CREAM_PAPER, glowColor, Color.rgb(228, 158, 168))[rng.nextInt(5)],
                phase = rng.nextFloat() * 6.283f
            )
        }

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
                val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!endOfStream || ++tries > 20) break
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IllegalStateException("Format changed twice")
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val outBuf = encoder.getOutputBuffer(outIdx) ?: continue
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            bufferInfo.size = 0
                        }
                        if (bufferInfo.size != 0 && muxerStarted) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, outBuf, bufferInfo)
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }
        }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val tCurtainStart = duration * 0.04f
        val tCurtainDur = max(1.2f, duration * 0.10f)
        val tSkyStart = duration * 0.08f
        val tPuppetStart = duration * 0.13f
        val tDanceStart = duration * 0.19f
        val tBannerStart = duration * 0.28f
        val tConfStart = duration * 0.34f
        val tBowStart = duration * 0.80f
        val tFinaleStart = duration * 0.76f
        val tFadeStart = duration * 0.93f

        try {
            for (fi in 0 until totalFrames) {
                val t = fi.toFloat() / fps.toFloat()
                val canvas = inputSurface.lockCanvas(null)
                try {
                    drawFrame(
                        canvas = canvas,
                        w = width.toFloat(),
                        h = height.toFloat(),
                        t = t,
                        duration = duration,
                        uiScale = uiScale,
                        puppetScale = puppetScale,
                        bgColor = bgColor,
                        curtainColor = curtainColor,
                        curtainDark = curtainDark,
                        goldColor = goldColor,
                        goldDim = goldDim,
                        glowColor = glowColor,
                        floorColor = floorColor,
                        titleText = titleText,
                        subtitleText = subtitleText,
                        bannerText = bannerText,
                        finaleText = finaleText,
                        puppets = puppetsList,
                        confetti = confetti,
                        paint = paint,
                        tCurtainStart = tCurtainStart,
                        tCurtainDur = tCurtainDur,
                        tSkyStart = tSkyStart,
                        tPuppetStart = tPuppetStart,
                        tDanceStart = tDanceStart,
                        tBannerStart = tBannerStart,
                        tConfStart = tConfStart,
                        tBowStart = tBowStart,
                        tFinaleStart = tFinaleStart,
                        tFadeStart = tFadeStart
                    )
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                drainEncoder(false)
                if (fi % 5 == 0 || fi == totalFrames - 1) {
                    val pct = (((fi + 1).toFloat() / totalFrames) * 100f).toInt().coerceIn(0, 100)
                    onProgress(pct, "جارٍ التصيير: ${fi + 1} / $totalFrames إطار")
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

        val finalUri = saveToMovies(context, tempOut, fileName)
        return RenderResult(finalUri, fileName, width, height, duration.toDouble())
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
                ?: throw IllegalStateException("تعذّر حفظ الفيديو في المعرض")
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input -> input.copyTo(out) }
            }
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

    private fun drawBrad(c: Canvas, p: Paint, x: Float, y: Float, r: Float) {
        p.style = Paint.Style.FILL
        p.color = GOLD_BRAD
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(1f, r * 0.25f)
        p.color = BRAD_DARK
        c.drawCircle(x, y, r, p)
        p.style = Paint.Style.FILL
        p.color = GOLD_BRIGHT
        c.drawCircle(x - r * 0.28f, y - r * 0.28f, r * 0.28f, p)
    }

    private fun drawLimb(c: Canvas, p: Paint, cx: Float, cy: Float, w: Float, h: Float, angle: Float, fillCol: Int, stripeCol: Int?) {
        c.save()
        c.translate(cx, cy)
        c.rotate(angle)
        val rad = min(w, h) * 0.5f
        // Drop shadow
        p.style = Paint.Style.FILL
        p.color = Color.argb(110, 8, 4, 14)
        c.drawRoundRect(-w / 2f + 4f, -h / 2f + 6f, w / 2f + 4f, h / 2f + 6f, rad, rad, p)
        // Cream border
        p.color = CREAM_EDGE
        c.drawRoundRect(-w / 2f - 4f, -h / 2f - 4f, w / 2f + 4f, h / 2f + 4f, rad + 3f, rad + 3f, p)
        // Paper body
        p.color = fillCol
        c.drawRoundRect(-w / 2f, -h / 2f, w / 2f, h / 2f, rad, rad, p)
        if (stripeCol != null) {
            p.color = stripeCol
            p.strokeWidth = max(2f, min(w, h) * 0.14f)
            c.drawLine(-w * 0.3f, 0f, w * 0.3f, 0f, p)
        }
        c.restore()
    }

    private fun drawStar(c: Canvas, p: Paint, cx: Float, cy: Float, rOut: Float, color: Int, rotDeg: Float) {
        c.save()
        c.translate(cx, cy)
        c.rotate(rotDeg)
        val pathBorder = Path()
        val pathFill = Path()
        val rIn = rOut * 0.45f
        for (k in 0 until 10) {
            val ang = k * PI / 5.0 - PI / 2.0
            val rb = if (k % 2 == 0) rOut * 1.15f else rIn * 1.15f
            val rf = if (k % 2 == 0) rOut * 0.92f else rIn * 0.92f
            val xb = (cos(ang) * rb).toFloat()
            val yb = (sin(ang) * rb).toFloat()
            val xf = (cos(ang) * rf).toFloat()
            val yf = (sin(ang) * rf).toFloat()
            if (k == 0) {
                pathBorder.moveTo(xb, yb)
                pathFill.moveTo(xf, yf)
            } else {
                pathBorder.lineTo(xb, yb)
                pathFill.lineTo(xf, yf)
            }
        }
        pathBorder.close()
        pathFill.close()
        p.style = Paint.Style.FILL
        p.color = CREAM_EDGE
        c.drawPath(pathBorder, p)
        p.color = color
        c.drawPath(pathFill, p)
        c.restore()
    }

    private fun drawCupcake(c: Canvas, p: Paint, cx: Float, cy: Float, s: Float, goldCol: Int, glowCol: Int, rot: Float) {
        c.save()
        c.translate(cx, cy)
        c.rotate(rot)
        p.style = Paint.Style.FILL
        val base = Path().apply {
            moveTo(-18f * s, 2f * s); lineTo(18f * s, 2f * s); lineTo(13f * s, 30f * s); lineTo(-13f * s, 30f * s); close()
        }
        p.color = CREAM_EDGE
        c.drawPath(base, p)
        val inner = Path().apply {
            moveTo(-14f * s, 4f * s); lineTo(14f * s, 4f * s); lineTo(10f * s, 26f * s); lineTo(-10f * s, 26f * s); close()
        }
        p.color = goldCol
        c.drawPath(inner, p)
        p.color = CREAM_EDGE
        c.drawOval(-24f * s, -16f * s, 24f * s, 12f * s, p)
        p.color = Color.rgb(240, 148, 178)
        c.drawOval(-20f * s, -12f * s, 20f * s, 8f * s, p)
        p.color = glowCol
        c.drawRect(-3f * s, -30f * s, 3f * s, -8f * s, p)
        val flame = Path().apply {
            moveTo(0f, -44f * s); lineTo(7f * s, -32f * s); lineTo(0f, -26f * s); lineTo(-7f * s, -32f * s); close()
        }
        p.color = GOLD_BRIGHT
        c.drawPath(flame, p)
        c.restore()
    }

    private fun drawPuppet(
        c: Canvas,
        p: Paint,
        cfg: PuppetConfig,
        cx: Float,
        cy: Float,
        t: Float,
        s: Float,
        dancing: Float,
        bowing: Float,
        goldCol: Int,
        glowCol: Int
    ) {
        val bp = t * (PI.toFloat() * 2f) + cfg.phase
        val bob = (-abs(sin(bp)) * 22f * dancing + bowing * 14f) * s
        val sway = sin(bp * 0.5f) * 7f * dancing * s
        val px = cx + sway
        val py = cy + bob

        val (primary, secondary) = when (cfg.type) {
            "fox" -> Pair(Color.rgb(206, 102, 58), Color.rgb(158, 70, 38))
            "rabbit" -> Pair(Color.rgb(216, 206, 226), Color.rgb(228, 158, 168))
            "cat" -> Pair(Color.rgb(64, 62, 86), Color.rgb(116, 108, 148))
            else -> Pair(Color.rgb(146, 98, 66), Color.rgb(108, 70, 46))
        }

        // Hanging marionette wire
        p.style = Paint.Style.STROKE
        p.strokeWidth = max(1f, 1.3f * s)
        p.color = Color.argb(135, Color.red(goldCol), Color.green(goldCol), Color.blue(goldCol))
        c.drawLine(px, 0f, px, py - 120f * s, p)

        // Tail (for fox / cat)
        if (cfg.type == "fox" || cfg.type == "cat") {
            drawLimb(c, p, px - 52f * s, py + 24f * s, 66f * s, 22f * s, -30f + sin(bp) * 24f * dancing, primary, CREAM_PAPER)
        }

        // Legs
        drawLimb(c, p, px - 24f * s, py + 68f * s, 28f * s, 54f * s, sin(bp) * 22f * dancing, secondary, primary)
        drawLimb(c, p, px + 24f * s, py + 68f * s, 28f * s, 54f * s, -sin(bp) * 22f * dancing, secondary, primary)

        // Torso
        c.save()
        c.translate(px, py)
        c.rotate(sin(bp * 0.5f) * 7f * dancing + bowing * 14f)
        p.style = Paint.Style.FILL
        p.color = Color.argb(120, 8, 4, 14)
        c.drawOval(-50f * s + 5f, -56f * s + 8f, 50f * s + 5f, 56f * s + 8f, p)
        p.color = CREAM_EDGE
        c.drawOval(-54f * s, -60f * s, 54f * s, 60f * s, p)
        p.color = primary
        c.drawOval(-48f * s, -54f * s, 48f * s, 54f * s, p)
        p.color = if (cfg.type == "bear") Color.rgb(224, 194, 158) else CREAM_PAPER
        c.drawOval(-28f * s, -22f * s, 28f * s, 40f * s, p)
        // Gold bowtie
        val bow = Path().apply {
            moveTo(0f, -38f * s); lineTo(-18f * s, -47f * s); lineTo(-18f * s, -29f * s); close()
            moveTo(0f, -38f * s); lineTo(18f * s, -47f * s); lineTo(18f * s, -29f * s); close()
        }
        p.color = goldCol
        c.drawPath(bow, p)
        p.color = glowCol
        c.drawCircle(0f, -38f * s, 5f * s, p)
        // Brass brads on joints
        drawBrad(c, p, -36f * s, -22f * s, 4.8f * s)
        drawBrad(c, p, 36f * s, -22f * s, 4.8f * s)
        drawBrad(c, p, -22f * s, 42f * s, 4.8f * s)
        drawBrad(c, p, 22f * s, 42f * s, 4.8f * s)
        c.restore()

        // Arms
        val lAng = -24f + sin(bp) * 34f * dancing
        val rAng = 24f - sin(bp) * 34f * dancing - bowing * 32f
        drawLimb(c, p, px - 58f * s, py - 20f * s, 60f * s, 22f * s, lAng, primary, secondary)
        drawLimb(c, p, px + 58f * s, py - 20f * s, 60f * s, 22f * s, rAng, primary, secondary)

        if (cfg.prop == "cupcake") {
            drawCupcake(c, p, px + 92f * s, py - 52f * s - sin(bp) * 18f * dancing * s, s, goldCol, glowCol, sin(bp) * 8f)
        }

        // Head
        c.save()
        c.translate(px, py - 92f * s)
        c.rotate(sin(bp * 0.5f + 0.4f) * 10f * dancing + bowing * 16f)
        p.style = Paint.Style.FILL
        if (cfg.type == "rabbit") {
            val flop = sin(bp) * 20f * dancing
            drawLimb(c, p, -18f * s, -54f * s, 22f * s, 68f * s, -12f + flop, primary, secondary)
            drawLimb(c, p, 18f * s, -54f * s, 22f * s, 68f * s, 12f - flop, primary, secondary)
        } else if (cfg.type == "bear") {
            for (ex in listOf(-38f * s, 38f * s)) {
                p.color = CREAM_EDGE
                c.drawCircle(ex, -34f * s, 22f * s, p)
                p.color = primary
                c.drawCircle(ex, -34f * s, 17f * s, p)
                p.color = Color.rgb(224, 194, 158)
                c.drawCircle(ex, -34f * s, 9f * s, p)
            }
        } else {
            val ears = Path().apply {
                moveTo(-36f * s, -12f * s); lineTo(-40f * s, -58f * s); lineTo(-10f * s, -30f * s); close()
                moveTo(36f * s, -12f * s); lineTo(40f * s, -58f * s); lineTo(10f * s, -30f * s); close()
            }
            p.color = CREAM_EDGE
            c.drawPath(ears, p)
            p.color = primary
            val earsIn = Path().apply {
                moveTo(-32f * s, -14f * s); lineTo(-36f * s, -50f * s); lineTo(-12f * s, -28f * s); close()
                moveTo(32f * s, -14f * s); lineTo(36f * s, -50f * s); lineTo(12f * s, -28f * s); close()
            }
            c.drawPath(earsIn, p)
        }
        p.color = CREAM_EDGE
        c.drawOval(-48f * s, -42f * s, 48f * s, 42f * s, p)
        p.color = primary
        c.drawOval(-42f * s, -36f * s, 42f * s, 36f * s, p)

        // Party hat on bear
        if (cfg.type == "bear") {
            val hat = Path().apply {
                moveTo(-22f * s, -32f * s); lineTo(22f * s, -32f * s); lineTo(0f, -74f * s); close()
            }
            p.color = CREAM_EDGE
            c.drawPath(hat, p)
            val hatIn = Path().apply {
                moveTo(-18f * s, -34f * s); lineTo(18f * s, -34f * s); lineTo(0f, -68f * s); close()
            }
            p.color = goldCol
            c.drawPath(hatIn, p)
            p.color = glowCol
            c.drawCircle(0f, -74f * s, 6f * s, p)
        }

        // Face features
        if (cfg.type == "bear") {
            p.color = Color.rgb(224, 194, 158)
            c.drawOval(-22f * s, -4f * s, 22f * s, 26f * s, p)
        }
        p.color = Color.rgb(26, 18, 28)
        for (ex in listOf(-17f * s, 17f * s)) {
            c.drawCircle(ex, -10f * s, 5.5f * s, p)
            p.color = Color.WHITE
            c.drawCircle(ex - 2f * s, -12f * s, 2f * s, p)
            p.color = Color.rgb(26, 18, 28)
        }
        c.drawCircle(0f, 6f * s, 5f * s, p)
        p.color = Color.rgb(228, 130, 128)
        c.drawCircle(-28f * s, 8f * s, 6f * s, p)
        c.drawCircle(28f * s, 8f * s, 6f * s, p)
        c.restore()
    }

    private fun drawFrame(
        canvas: Canvas,
        w: Float,
        h: Float,
        t: Float,
        duration: Float,
        uiScale: Float,
        puppetScale: Float,
        bgColor: Int,
        curtainColor: Int,
        curtainDark: Int,
        goldColor: Int,
        goldDim: Int,
        glowColor: Int,
        floorColor: Int,
        titleText: String,
        subtitleText: String,
        bannerText: String,
        finaleText: String,
        puppets: List<PuppetConfig>,
        confetti: List<ConfettiPiece>,
        paint: Paint,
        tCurtainStart: Float,
        tCurtainDur: Float,
        tSkyStart: Float,
        tPuppetStart: Float,
        tDanceStart: Float,
        tBannerStart: Float,
        tConfStart: Float,
        tBowStart: Float,
        tFinaleStart: Float,
        tFadeStart: Float
    ) {
        // 1. Night sky backdrop with soft center glow
        paint.style = Paint.Style.FILL
        paint.color = bgColor
        canvas.drawRect(0f, 0f, w, h, paint)

        paint.shader = RadialGradient(
            w * 0.5f, h * 0.45f, max(w, h) * 0.55f,
            Color.rgb(66, 44, 96), bgColor, Shader.TileMode.CLAMP
        )
        canvas.drawRect(0f, 0f, w, h, paint)
        paint.shader = null

        val floorY = h * 0.80f

        // 2. Layered futuristic skyline
        val buildings = listOf(
            Triple(0.12f, 0.06f, 0.24f),
            Triple(0.20f, 0.05f, 0.30f),
            Triple(0.76f, 0.06f, 0.23f),
            Triple(0.85f, 0.055f, 0.31f)
        )
        for ((fx, bwf, bhf) in buildings) {
            val bx = w * fx
            val bw = w * bwf
            val by = floorY - h * bhf
            paint.color = Color.argb(40, 246, 237, 218)
            canvas.drawRect(bx - 3f, by - 3f, bx + bw + 3f, floorY, paint)
            paint.color = Color.rgb(29, 22, 46)
            canvas.drawRect(bx, by, bx + bw, floorY, paint)
            paint.color = Color.argb(120, Color.red(goldColor), Color.green(goldColor), Color.blue(goldColor))
            var wy = by + h * 0.025f
            while (wy < floorY - h * 0.03f) {
                var wx = bx + bw * 0.18f
                while (wx < bx + bw * 0.80f) {
                    canvas.drawRect(wx, wy, wx + bw * 0.14f, wy + h * 0.018f, paint)
                    wx += bw * 0.28f
                }
                wy += h * 0.042f
            }
        }

        // Layered hills
        paint.color = Color.rgb(42, 28, 60)
        canvas.drawOval(w * -0.05f, floorY - h * 0.12f, w * 0.45f, floorY + h * 0.14f, paint)
        canvas.drawOval(w * 0.55f, floorY - h * 0.13f, w * 1.05f, floorY + h * 0.14f, paint)
        canvas.drawOval(w * 0.15f, floorY - h * 0.11f, w * 0.85f, floorY + h * 0.12f, paint)

        // Stage floor
        paint.color = floorColor
        canvas.drawRect(0f, floorY, w, h, paint)
        paint.color = goldColor
        canvas.drawRect(0f, floorY - 3f, w, floorY + 4f, paint)
        paint.strokeWidth = max(1f, 2f * uiScale)
        paint.color = Color.argb(120, 96, 66, 88)
        for (i in -8..8) {
            canvas.drawLine(w * 0.5f + i * w * 0.04f, floorY + 4f, w * 0.5f + i * w * 0.11f, h, paint)
        }

        val curtainOpen = easeInOutCubic((t - tCurtainStart) / tCurtainDur)
        val skyDrop = easeOutBack((t - tSkyStart) / 1.8f)
        val puppetDrop = easeOutBack((t - tPuppetStart) / 2.0f)
        val bannerDrop = easeOutBack((t - tBannerStart) / 1.8f)
        val dancing = if (t >= tDanceStart && t < tBowStart) 1f else if (t >= tBowStart) 0.35f else 0f
        val bowLen = max(1.2f, duration * 0.10f)
        val bowing = if (t > tBowStart && t < tBowStart + bowLen) sin(PI.toFloat() * clamp01((t - tBowStart) / bowLen)) else 0f

        // 3. Hanging crescent moon & stars
        if (t >= tSkyStart) {
            val mx = w * 0.18f
            val my = lerp(-h * 0.12f, h * 0.18f, skyDrop) + sin(t * 1.1f) * 6f * uiScale
            paint.style = Paint.Style.STROKE
            paint.color = Color.argb(135, Color.red(goldColor), Color.green(goldColor), Color.blue(goldColor))
            paint.strokeWidth = max(1f, uiScale)
            canvas.drawLine(mx, 0f, mx, my - 20f * uiScale, paint)
            paint.style = Paint.Style.FILL
            paint.color = GOLD_BRIGHT
            canvas.drawCircle(mx, my, 32f * uiScale, paint)
            paint.color = Color.rgb(38, 28, 62)
            canvas.drawCircle(mx + 14f * uiScale, my - 8f * uiScale, 28f * uiScale, paint)

            drawStar(canvas, paint, w * 0.31f, lerp(-h * 0.08f, h * 0.24f, skyDrop) + sin(t * 1.5f) * 7f * uiScale, 18f * uiScale, glowColor, sin(t * 1.5f) * 14f)
            drawStar(canvas, paint, w * 0.74f, lerp(-h * 0.08f, h * 0.21f, skyDrop) + sin(t * 1.2f) * 8f * uiScale, 25f * uiScale, GOLD_BRIGHT, sin(t * 1.2f) * 14f)
            drawStar(canvas, paint, w * 0.85f, lerp(-h * 0.08f, h * 0.28f, skyDrop) + sin(t * 1.7f) * 7f * uiScale, 16f * uiScale, glowColor, sin(t * 1.7f) * 14f)
        }

        // 4. Jointed Karagoz animal puppets
        if (t >= tPuppetStart) {
            for (pu in puppets) {
                val px = w * 0.5f + pu.xRel * w
                val py = lerp(-h * 0.26f, h * pu.yRel, puppetDrop)
                drawPuppet(canvas, paint, pu, px, py, t, puppetScale, dancing, bowing, goldColor, glowColor)
            }
        }

        // 5. Hanging banner
        if (t >= tBannerStart) {
            val by = lerp(-h * 0.16f, h * 0.16f, bannerDrop)
            val bw = min(w * 0.78f, 560f * uiScale)
            val bh = 88f * uiScale
            paint.style = Paint.Style.STROKE
            paint.color = Color.argb(135, Color.red(goldColor), Color.green(goldColor), Color.blue(goldColor))
            paint.strokeWidth = max(1f, uiScale)
            canvas.drawLine(w * 0.5f - bw * 0.42f, 0f, w * 0.5f - bw * 0.42f, by - bh * 0.25f, paint)
            canvas.drawLine(w * 0.5f + bw * 0.42f, 0f, w * 0.5f + bw * 0.42f, by - bh * 0.25f, paint)

            canvas.save()
            canvas.translate(w * 0.5f, by)
            canvas.rotate(sin(t * 1.4f) * 2.8f)
            paint.style = Paint.Style.FILL
            paint.color = CREAM_EDGE
            canvas.drawRoundRect(-bw / 2f, -bh / 2f, bw / 2f, bh / 2f, 14f * uiScale, 14f * uiScale, paint)
            paint.color = Color.rgb(28, 19, 42)
            canvas.drawRoundRect(-bw / 2f + 5f, -bh / 2f + 5f, bw / 2f - 5f, bh / 2f - 5f, 10f * uiScale, 10f * uiScale, paint)
            paint.style = Paint.Style.STROKE
            paint.color = goldColor
            paint.strokeWidth = max(1f, 2f * uiScale)
            canvas.drawRoundRect(-bw / 2f + 10f, -bh / 2f + 10f, bw / 2f - 10f, bh / 2f - 10f, 8f * uiScale, 8f * uiScale, paint)

            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            paint.textSize = max(10f, 13f * uiScale)
            paint.color = glowColor
            canvas.drawText(titleText, 0f, -bh * 0.12f, paint)

            paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            paint.textSize = max(16f, 28f * uiScale)
            paint.color = GOLD_BRIGHT
            canvas.drawText(bannerText, 0f, bh * 0.24f, paint)
            drawBrad(canvas, paint, -bw / 2f + 22f * uiScale, -bh / 2f + 20f * uiScale, 4f * uiScale)
            drawBrad(canvas, paint, bw / 2f - 22f * uiScale, -bh / 2f + 20f * uiScale, 4f * uiScale)
            canvas.restore()
        }

        // 6. Confetti
        if (t >= tConfStart) {
            val ca = (clamp01((t - tConfStart) / 1.4f) * 215f).toInt()
            paint.style = Paint.Style.FILL
            for (cf in confetti) {
                val cx = (((cf.x + cf.vx * t) % 1f + 1f) % 1f) * w + sin(t * 2f + cf.phase) * 10f * uiScale
                val cy = (((cf.y + cf.vy * t) % 1f + 1f) % 1f) * h
                paint.color = Color.argb(ca, Color.red(cf.color), Color.green(cf.color), Color.blue(cf.color))
                canvas.drawRect(cx - cf.size / 2f, cy - cf.size / 3f, cx + cf.size / 2f, cy + cf.size / 3f, paint)
            }
        }

        // 7. Finale ribbon
        if (t >= tFinaleStart) {
            val fa = easeInOutCubic((t - tFinaleStart) / 1.0f)
            val ry = lerp(h + 40f, h - 52f * uiScale, fa)
            val rw = min(w * 0.72f, 400f * uiScale)
            val rh = 22f * uiScale
            paint.style = Paint.Style.FILL
            paint.color = CREAM_EDGE
            canvas.drawRoundRect(w / 2f - rw / 2f, ry - rh, w / 2f + rw / 2f, ry + rh, 12f * uiScale, 12f * uiScale, paint)
            paint.color = curtainDark
            canvas.drawRoundRect(w / 2f - rw / 2f + 4f, ry - rh + 4f, w / 2f + rw / 2f - 4f, ry + rh - 4f, 9f * uiScale, 9f * uiScale, paint)
            paint.style = Paint.Style.STROKE
            paint.color = goldColor
            paint.strokeWidth = max(1f, 2f * uiScale)
            canvas.drawRoundRect(w / 2f - rw / 2f + 4f, ry - rh + 4f, w / 2f + rw / 2f - 4f, ry + rh - 4f, 9f * uiScale, 9f * uiScale, paint)
            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            paint.textSize = max(12f, 18f * uiScale)
            paint.color = GOLD_BRIGHT
            canvas.drawText(finaleText, w / 2f, ry + 6f * uiScale, paint)
        }

        // 8. Parting scalloped theater curtains
        val cw = lerp(w * 0.54f, w * 0.085f, curtainOpen)
        paint.style = Paint.Style.FILL
        paint.color = goldDim
        canvas.drawRect(0f, 0f, cw + 4f, h, paint)
        canvas.drawRect(w - cw - 4f, 0f, w, h, paint)
        paint.color = curtainColor
        canvas.drawRect(0f, 0f, cw, h, paint)
        canvas.drawRect(w - cw, 0f, w, h, paint)
        paint.color = curtainDark
        paint.strokeWidth = max(2f, 4f * uiScale)
        val fold = max(18f, 36f * uiScale)
        var fx = fold * 0.5f
        while (fx < cw) {
            canvas.drawLine(fx, 0f, fx, h, paint)
            canvas.drawLine(w - cw + fx, 0f, w - cw + fx, h, paint)
            fx += fold
        }
        val valH = max(22f, 34f * uiScale)
        canvas.drawRect(0f, 0f, w, valH, paint)
        val scW = max(44f, 70f * uiScale)
        var sx = 0f
        while (sx <= w + scW) {
            paint.color = goldColor
            canvas.drawArc(sx - scW / 2f, 4f, sx + scW / 2f, valH * 1.6f, 0f, 180f, true, paint)
            paint.color = curtainColor
            canvas.drawArc(sx - scW / 2f + 4f, 0f, sx + scW / 2f - 4f, valH * 1.44f, 0f, 180f, true, paint)
            sx += scW
        }

        // 9. Intro marquee plaque
        if (t < tCurtainStart + tCurtainDur * 0.65f) {
            val ta = clamp01(t / 0.5f) * if (t > tCurtainStart + 0.5f) 1f - easeInOutCubic((t - (tCurtainStart + 0.5f)) / 0.7f) else 1f
            val alpha = (ta * 255f).toInt().coerceIn(0, 255)
            val pw = min(w * 0.86f, 580f * uiScale)
            val ph = 128f * uiScale
            paint.color = Color.argb(alpha, Color.red(CREAM_EDGE), Color.green(CREAM_EDGE), Color.blue(CREAM_EDGE))
            canvas.drawRoundRect(w / 2f - pw / 2f, h / 2f - ph / 2f, w / 2f + pw / 2f, h / 2f + ph / 2f, 16f * uiScale, 16f * uiScale, paint)
            paint.color = Color.argb(alpha, 28, 19, 42)
            canvas.drawRoundRect(w / 2f - pw / 2f + 8f, h / 2f - ph / 2f + 8f, w / 2f + pw / 2f - 8f, h / 2f + ph / 2f - 8f, 12f * uiScale, 12f * uiScale, paint)
            paint.style = Paint.Style.FILL
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            paint.textSize = max(14f, 26f * uiScale)
            paint.color = Color.argb(alpha, Color.red(GOLD_BRIGHT), Color.green(GOLD_BRIGHT), Color.blue(GOLD_BRIGHT))
            canvas.drawText(titleText, w / 2f, h / 2f - 8f * uiScale, paint)
            paint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            paint.textSize = max(10f, 13f * uiScale)
            paint.color = Color.argb(alpha, Color.red(glowColor), Color.green(glowColor), Color.blue(glowColor))
            canvas.drawText(subtitleText, w / 2f, h / 2f + 26f * uiScale, paint)
        }

        // 10. Fade out
        if (t > tFadeStart) {
            val dim = easeInOutCubic((t - tFadeStart) / max(0.4f, duration - tFadeStart))
            paint.style = Paint.Style.FILL
            paint.color = Color.argb((dim * 255f).toInt(), 8, 5, 14)
            canvas.drawRect(0f, 0f, w, h, paint)
        }
    }
}
