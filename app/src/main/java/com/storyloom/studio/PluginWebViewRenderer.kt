package com.storyloom.studio

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import android.util.Base64
import android.util.Log
import android.view.Surface
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * StoryLoom Universal Offline Plugin Renderer (Android 7.0+ / minSdk 24).
 * Runs ANY downloaded style pack's engine.js inside a local offline WebView HTML5 Canvas
 * and encodes the rendered frames straight to H.264 MP4 via MediaCodec + MediaMuxer.
 *
 * - Stages resized JPEGs to disk (cacheDir/sl_render_imgs/) to avoid OOM on 100+ scene stories.
 * - Serves images via both file:// URLs and @JavascriptInterface Base64 bridge (StoryLoomBridge).
 * - Writes MP4 output to filesDir/sl_renders/ and finalizes muxer.stop() BEFORE copying to MediaStore.
 * - Uses H.264 VBR bitrate scaled by resolution + KEY_I_FRAME_INTERVAL = 5 for smaller, compatible files.
 */
object PluginWebViewRenderer {

    private const val TAG = "StoryLoomPluginRender"

    private class ImageBridge(private val filesByKey: Map<String, File>) {
        @JavascriptInterface
        fun getImageDataUrl(name: String?): String {
            if (name.isNullOrBlank()) return ""
            val trimmed = name.trim()
            val file = filesByKey[trimmed] ?: filesByKey[trimmed.lowercase()] ?: return ""
            if (!file.exists() || file.length() <= 0L) return ""
            return try {
                val bytes = file.readBytes()
                "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP)
            } catch (e: Exception) {
                Log.w(TAG, "Bridge failed reading $trimmed", e)
                ""
            }
        }
    }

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

    private fun calculateInSampleSize(rawW: Int, rawH: Int, reqMaxSide: Int): Int {
        var inSampleSize = 1
        val maxRaw = max(rawW, rawH)
        while ((maxRaw / (inSampleSize * 2)) >= reqMaxSide) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    /**
     * Writes resized JPEG copies of scene images into stageDir and returns:
     * - first: map of image keys -> staged File (for StoryLoomBridge on-demand Base64 reads)
     * - second: JSON string mapping image keys -> file:// URLs (for direct WebView loading)
     */
    private fun stageImagesToDisk(
        context: Context,
        stageDir: File,
        imageFilesByName: Map<String, Uri>,
        maxSide: Int
    ): Pair<Map<String, File>, String> {
        if (imageFilesByName.isEmpty()) return emptyMap<String, File>() to "{}"
        val fileMap = HashMap<String, File>(imageFilesByName.size * 2)
        val urlObj = JSONObject()
        var idx = 0

        for ((name, uri) in imageFilesByName) {
            try {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, boundsOpts)
                }
                val rawW = boundsOpts.outWidth
                val rawH = boundsOpts.outHeight
                if (rawW <= 0 || rawH <= 0) continue

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = calculateInSampleSize(rawW, rawH, maxSide)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val orig = context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, decodeOpts)
                } ?: continue

                val scale = minOf(1f, maxSide.toFloat() / maxOf(orig.width, orig.height).toFloat())
                val bmp = if (scale < 0.99f) {
                    val nw = max(1, (orig.width * scale).roundToInt())
                    val nh = max(1, (orig.height * scale).roundToInt())
                    Bitmap.createScaledBitmap(orig, nw, nh, true).also {
                        if (it !== orig) orig.recycle()
                    }
                } else {
                    orig
                }

                val outImg = File(stageDir, "img_${idx++}.jpg")
                FileOutputStream(outImg).use { fos ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 86, fos)
                }
                bmp.recycle()

                val fileUrl = Uri.fromFile(outImg).toString()
                fileMap[name] = outImg
                urlObj.put(name, fileUrl)

                val lower = name.trim().lowercase()
                if (lower != name) {
                    fileMap[lower] = outImg
                    urlObj.put(lower, fileUrl)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Skipped image $name: ${e.message}")
            }
        }
        return fileMap to urlObj.toString()
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun render(
        context: Context,
        plugin: PluginManager.PluginInfo,
        storyJson: String,
        onProgress: (percent: Int, label: String) -> Unit,
        imageFilesByName: Map<String, Uri> = emptyMap()
    ): KaragozRenderer.RenderResult {
        // Use fast, 100%-reliable native Android Canvas renderer for faceless-cinema
        if (plugin.id == "faceless-cinema" && imageFilesByName.isNotEmpty()) {
            return FacelessCinemaNativeRenderer.render(context, plugin, storyJson, onProgress, imageFilesByName)
        }
        val root = JSONObject(storyJson)
        val meta = root.optJSONObject("meta") ?: root
        val w = meta.optInt("width", 1280)
        val h = meta.optInt("height", 720)
        val fps = meta.optInt("fps", 24)

        val stageDir = File(context.cacheDir, "sl_render_imgs")
        try { stageDir.deleteRecursively() } catch (_: Exception) {}
        stageDir.mkdirs()

        val rendersDir = File(context.filesDir, "sl_renders").apply { if (!exists()) mkdirs() }
        val outFile = File(rendersDir, "plugin_${plugin.id}_${System.currentTimeMillis()}.mp4")

        var webViewRef: WebView? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var bitmap: Bitmap? = null
        var started = false

        try {
            val (stagedFiles, imageUrlsJs) = if (imageFilesByName.isNotEmpty()) {
                onProgress(2, "جارٍ تجهيز صور المشاهد (${imageFilesByName.size})...")
                stageImagesToDisk(context, stageDir, imageFilesByName, max(w, h) * 115 / 100)
            } else {
                emptyMap<String, File>() to "{}"
            }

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
                <script>
                  window.__STORYLOOM_IMAGE_URLS__ = $imageUrlsJs;
                  window.__STORYLOOM_IMAGES__ = {};
                </script>
                <script>$engineJs</script>
                <script>
                  window.__slCanvas = document.getElementById('c');
                  window.__slCtx = window.__slCanvas.getContext('2d');
                  window.__slRenderAt = function(t) {
                    window.StoryLoomPlugin.renderFrame(window.__slCtx, t);
                    return (window.__SL_IMAGES_READY__ !== false) ? 'ok' : 'wait';
                  };
                </script></body></html>
            """.trimIndent()

            val htmlFile = File(stageDir, "index.html")
            htmlFile.writeText(html, Charsets.UTF_8)

            val readyLatch = CountDownLatch(1)
            runOnMainSync {
                val wv = WebView(context).apply {
                    settings.javaScriptEnabled = true
                    settings.allowFileAccess = true
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = true
                    @Suppress("DEPRECATION")
                    settings.allowUniversalAccessFromFileURLs = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    settings.useWideViewPort = false
                    settings.loadWithOverviewMode = false
                    settings.textZoom = 100
                    setInitialScale(100)
                    setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                    addJavascriptInterface(ImageBridge(stagedFiles), "StoryLoomBridge")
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
                    loadUrl(Uri.fromFile(htmlFile).toString())
                }
                webViewRef = wv
            }
            readyLatch.await(15, TimeUnit.SECONDS)
            val wv = webViewRef ?: throw IllegalStateException("Failed to initialize WebView plugin host")

            val escapedJson = JSONObject.quote(storyJson)
            val initRes = evalJsSync(wv, "JSON.stringify(window.StoryLoomPlugin.init($escapedJson, $w, $h));")
            val duration = try {
                val clean = initRes.trim('"').replace("\\\"", "\"")
                JSONObject(clean).optDouble("duration", 10.0)
            } catch (_: Exception) {
                10.0
            }

            if (stagedFiles.isNotEmpty()) {
                evalJsSync(wv, "window.__slRenderAt(0);")
                val deadline = System.currentTimeMillis() + 6_000L
                while (System.currentTimeMillis() < deadline) {
                    val ready = evalJsSync(wv, "String(window.__SL_IMAGES_READY__ !== false);")
                    if (ready.contains("true")) break
                    Thread.sleep(40)
                }
            }

            val totalFrames = max(1, (duration * fps).roundToInt())

            val maxSide = max(w, h)
            val targetBitrate = when {
                maxSide <= 860 -> 750_000     // 480p
                maxSide <= 1300 -> 1_200_000  // 720p
                else -> 2_200_000             // 1080p+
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

            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bitmap = bmp
            val bCanvas = Canvas(bmp)
            val hasLazyImages = stagedFiles.isNotEmpty()

            for (fi in 0 until totalFrames) {
                val t = fi.toDouble() / fps
                val rStatus = evalJsSync(wv, "window.__slRenderAt($t);")

                if (hasLazyImages && rStatus.contains("wait")) {
                    val deadline = System.currentTimeMillis() + 3_000L
                    while (System.currentTimeMillis() < deadline) {
                        Thread.sleep(30)
                        if (evalJsSync(wv, "String(window.__SL_IMAGES_READY__ !== false);").contains("true")) break
                    }
                    evalJsSync(wv, "window.__slRenderAt($t);")
                }

                runOnMainSync {
                    wv.scrollTo(0, 0)
                    wv.invalidate()
                    wv.draw(bCanvas)
                }
                val sc = surface.lockCanvas(null)
                sc.drawBitmap(bmp, 0f, 0f, null)
                surface.unlockCanvasAndPost(sc)
                drain(false)
                if (fi % max(1, totalFrames / 25) == 0 || fi == totalFrames - 1) {
                    onProgress(((fi + 1) * 100) / totalFrames, "${plugin.name} ${fi + 1}/$totalFrames")
                }
            }

            drain(true)

            // CRITICAL: finalize encoder & muxer BEFORE copying outFile so the MP4 moov atom is written!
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
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            try { if (started) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { bitmap?.recycle() } catch (_: Exception) {}
            webViewRef?.let { wv -> runOnMainSync(3_000L) { try { wv.destroy() } catch (_: Exception) {} } }
            try { stageDir.deleteRecursively() } catch (_: Exception) {}
        }
    }
}