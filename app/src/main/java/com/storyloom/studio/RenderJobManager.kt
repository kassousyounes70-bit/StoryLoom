package com.storyloom.studio

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.concurrent.thread

/**
 * Global render job holder so leaving a plugin screen (Back button) or switching
 * to another app NEVER cancels or resets the active video render.
 */
object RenderJobManager {
    private val mainHandler = Handler(Looper.getMainLooper())

    var isRendering by mutableStateOf(false)
        private set
    var activePluginId by mutableStateOf<String?>(null)
        private set
    var progress by mutableIntStateOf(0)
        private set
    var status by mutableStateOf("جاهز لتوليد الفيديو من ملف story_v2.json")
        private set
    var lastResult by mutableStateOf<KaragozRenderer.RenderResult?>(null)
        private set

    fun startPluginRender(
        context: Context,
        plugin: PluginManager.PluginInfo,
        patchedJson: String,
        images: Map<String, Uri>,
        audioMap: Map<String, Uri>
    ) {
        if (isRendering) return
        val appCtx = context.applicationContext

        isRendering = true
        activePluginId = plugin.id
        progress = 0
        lastResult = null
        status = "جارٍ التوليد..."

        RenderForegroundService.sendAction(appCtx, RenderForegroundService.ACTION_START) {
            putExtra(RenderForegroundService.EXTRA_TITLE, plugin.name)
            putExtra(RenderForegroundService.EXTRA_LABEL, "جارٍ تجهيز المشاهد...")
            putExtra(RenderForegroundService.EXTRA_PROGRESS, 0)
        }

        thread(name = "sl-bg-render") {
            var lastNotifAt = 0L
            try {
                val progressCb: (Int, String) -> Unit = { pct, lbl ->
                    val clamped = pct.coerceIn(0, 100)
                    mainHandler.post {
                        progress = clamped
                        status = "$lbl ($clamped%)"
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastNotifAt >= 180L || clamped >= 100 || clamped == 0) {
                        lastNotifAt = now
                        RenderForegroundService.sendAction(appCtx, RenderForegroundService.ACTION_UPDATE) {
                            putExtra(RenderForegroundService.EXTRA_LABEL, lbl)
                            putExtra(RenderForegroundService.EXTRA_PROGRESS, clamped)
                        }
                    }
                }

                val rawRes = PluginWebViewRenderer.render(appCtx, plugin, patchedJson, progressCb, images)
                val finalRes = AudioMuxerHelper.muxAudioIfPresent(appCtx, rawRes, patchedJson, audioMap, progressCb)

                mainHandler.post {
                    isRendering = false
                    progress = 100
                    lastResult = finalRes
                    status = "تم حفظ الفيديو في Movies/StoryLoom: ${finalRes.fileName}"
                }
                RenderForegroundService.sendAction(appCtx, RenderForegroundService.ACTION_FINISH) {
                    putExtra(RenderForegroundService.EXTRA_LABEL, "اكتمل حفظ الفيديو")
                    putExtra(RenderForegroundService.EXTRA_ERROR, false)
                }
            } catch (e: Exception) {
                val msg = e.message ?: "خطأ"
                mainHandler.post {
                    isRendering = false
                    status = "خطأ أثناء التوليد: $msg"
                }
                RenderForegroundService.sendAction(appCtx, RenderForegroundService.ACTION_FINISH) {
                    putExtra(RenderForegroundService.EXTRA_LABEL, "خطأ أثناء التوليد")
                    putExtra(RenderForegroundService.EXTRA_ERROR, true)
                }
            }
        }
    }
}