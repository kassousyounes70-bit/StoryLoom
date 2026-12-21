package com.storyloom.studio

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Surface
import android.view.View
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * StoryLoom Universal Offline Plugin Renderer (Android 7.0+ / minSdk 24).
 * Runs ANY downloaded style pack's engine.js inside a local offline WebView HTML5 Canvas
 * and encodes the rendered frames straight to H.264 MP4 via MediaCodec + MediaMuxer.
 *
 * NO APK rebuild is needed when adding new animation styles to GitHub/Vercel!
 */
object PluginWebViewRenderer {

    private fun runOnMainSync(timeoutMs: Long = 15_000L, block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun evalJsSync(webView: WebView, script: String, timeoutMs: Long = 5_000L): String {
        var result = ""
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            webView.evaluateJavascript(script) { value ->
                result = value ?: ""
                latch.countDown()
            }
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        return result
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildImagesJson(context: Context, imageFilesByName: Map<String, Uri>, maxSide: Int): String {
        if (imageFilesByName.isEmpty()) return "{}"
        val obj = JSONObject()
        for ((name, uri) in imageFilesByName) {
            try {
                val orig = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: continue
                val scale = minOf(1f, maxSide.toFloat() / maxOf(orig.width, orig.height).toFloat())
                val bmp = if (scale < 0.99f) {
                    val nw = max(1, (orig.width * scale).roundToInt())
                    val nh = max(1, (orig.height * scale).roundToInt())
                    Bitmap.createScaledBitmap(orig, nw, nh, true).also { if (it !== orig) orig.recycle() }
                } else orig
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, 86, baos)
                bmp.recycle()
                val dataUrl = "data:image/jpeg;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
                obj.put(name, dataUrl)
                obj.put(name.trim().lowercase(), dataUrl)
            } catch (_: Exception) {}
        }
        return obj.toString()
    }

    fun render(
        context: Context,
        plugin: PluginManager.PluginInfo,
        storyJson: String,
        onProgress: (percent: Int, label: String) -> Unit,
        imageFilesByName: Map<String, Uri> = emptyMap()
    ): KaragozRenderer.RenderResult {
        val root = JSONObject(storyJson)
        val meta = root.optJSONObject("meta") ?: root
        val w = meta.optInt("width", 1280)
        val h = meta.optInt("height", 720)
        val fps = meta.optInt("fps", 24)

        val imagesJs = if (imageFilesByName.isNotEmpty()) {
            onProgress(2, "جارٍ تجهيز صور المشاهد (${imageFilesByName.size})...")
            buildImagesJson(context, imageFilesByName, max(w, h) * 115 / 100)
        } else "{}"
        val engineJs = plugin.jsEngineFile.readText(Charsets.UTF_8)
        val html = """
            <!DOCTYPE html>
            <html dir="rtl" lang="ar">
            <head><meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
              <style>
              html, body { margin:0; padding:0; width:100%; height:100%; overflow:hidden; background:#000000; }
              canvas { display:block; width:100vw; height:100vh; }
            </style></head>
            <body><canvas id="c" width="${w}" height="${h}"></canvas>
            <script>window.__STORYLOOM_IMAGES__ = $imagesJs;</script>
            <script>$engineJs</script>
            <script>
              window.__slCanvas = document.getElementById('c');
              window.__slCtx = window.__slCanvas.getContext('2d');
              window.__slRenderAt = function(t) {
                window.StoryLoomPlugin.renderFrame(window.__slCtx, t);
                return 'ok';
              };
            </script></body></html>
        """.trimIndent()

        var webViewRef: WebView? = null
        val readyLatch = CountDownLatch(1)
        runOnMainSync {
            val wv = WebView(context).apply {
                settings.javaScriptEnabled = true
                settings.allowFileAccess = true
                settings.useWideViewPort = false
                settings.loadWithOverviewMode = false
                settings.textZoom = 100
                setInitialScale(100)
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        readyLatch.countDown()
                    }
                }
                measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                )
                layout(0, 0, w, h)
                loadDataWithBaseURL("file://${plugin.dir.absolutePath}/", html, "text/html", "UTF-8", null)
            }
            webViewRef = wv
        }
        readyLatch.await(10, TimeUnit.SECONDS)
        val wv = webViewRef ?: throw IllegalStateException("Failed to initialize WebView plugin host")

        val escapedJson = JSONObject.quote(storyJson)
        val initRes = evalJsSync(wv, "JSON.stringify(window.StoryLoomPlugin.init($escapedJson, $w, $h));")
        val duration = try {
            val clean = initRes.trim('"').replace("\\\"", "\"")
            JSONObject(clean).optDouble("duration", 10.0)
        } catch (_: Exception) {
            10.0
        }
        if (imageFilesByName.isNotEmpty()) {
            val deadline = System.currentTimeMillis() + 6_000L
            while (System.currentTimeMillis() < deadline) {
                val ready = evalJsSync(wv, "String(window.__SL_IMAGES_READY__ !== false);")
                if (ready.contains("true")) break
                Thread.sleep(60)
            }
        }
        val totalFrames = max(1, (duration * fps).roundToInt())

        val outFile = File(context.cacheDir, "plugin_${plugin.id}_${System.currentTimeMillis()}.mp4")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 2_200_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface: Surface = encoder.createInputSurface()
        encoder.start()
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIdx = -1
        var started = false
        var outFrameIdx = 0L
        val info = MediaCodec.BufferInfo()

        fun drain(eos: Boolean) {
            if (eos) encoder.signalEndOfInputStream()
            while (true) {
                val outIdx = encoder.dequeueOutputBuffer(info, if (eos) 10_000L else 0L)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!eos) return
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        trackIdx = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        started = true
                    }
                    outIdx >= 0 -> {
                        val buf = encoder.getOutputBuffer(outIdx) ?: break
                        if (info.size > 0 && started) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            // فرض طابع زمني دقيق مطابق لـ fps لضمان مطابقة مدة الفيديو بالكامل
                            info.presentationTimeUs = outFrameIdx * 1_000_000L / fps
                            outFrameIdx++
                            muxer.writeSampleData(trackIdx, buf, info)
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
                    }
                }
            }
        }

        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val bCanvas = Canvas(bitmap)

        for (fi in 0 until totalFrames) {
            val t = fi.toDouble() / fps
            evalJsSync(wv, "window.__slRenderAt($t);")
            runOnMainSync {
                wv.scrollTo(0, 0)
                wv.invalidate()
                wv.draw(bCanvas)
            }
            val sc = surface.lockCanvas(null)
            sc.drawBitmap(bitmap, 0f, 0f, null)
            surface.unlockCanvasAndPost(sc)
            drain(false)
            if (fi % max(1, totalFrames / 25) == 0 || fi == totalFrames - 1) {
                onProgress(((fi + 1) * 100) / totalFrames, "${plugin.name} ${fi + 1}/$totalFrames")
            }
        }

        drain(true)
        encoder.stop(); encoder.release()
        if (started) muxer.stop()
        muxer.release()
        bitmap.recycle()
        runOnMainSync { wv.destroy() }

        val savedUri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "StoryLoom_${plugin.id}_${System.currentTimeMillis()}.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/StoryLoom")
            }
            val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)!!
            context.contentResolver.openOutputStream(uri)?.use { out -> outFile.inputStream().copyTo(out) }
            uri
        } else Uri.fromFile(outFile)

        return KaragozRenderer.RenderResult(savedUri, outFile.name, w, h, duration)
    }
}
