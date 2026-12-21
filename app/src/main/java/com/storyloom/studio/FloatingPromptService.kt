package com.storyloom.studio

import android.annotation.SuppressLint
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import kotlin.math.abs

/**
 * Draggable floating overlay card that stays above the Gemini app (or any image generator)
 * so the user can step through numbered image prompts (1.png, 2.png...) and copy them
 * with one tap without switching back and forth between apps.
 */
class FloatingPromptService : Service() {

    companion object {
        const val EXTRA_IMAGES_JSON = "images_json"

        fun start(context: Context, images: List<ImagePromptItem>) {
            val arr = JSONArray()
            for (img in images) {
                arr.put(
                    org.json.JSONObject().apply {
                        put("file", img.file)
                        put("shot", img.shot)
                        put("ref_note", img.refNote)
                        put("prompt", img.prompt)
                    }
                )
            }
            val intent = Intent(context, FloatingPromptService::class.java).apply {
                putExtra(EXTRA_IMAGES_JSON, arr.toString())
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, FloatingPromptService::class.java))
        }
    }

    private var windowManager: WindowManager? = null
    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null

    private var items: List<ImagePromptItem> = emptyList()
    private var index = 0
    private var minimized = false

    private var titleTv: TextView? = null
    private var refTv: TextView? = null
    private var bodyContainer: LinearLayout? = null
    private var promptPreviewTv: TextView? = null
    private var prevBtn: Button? = null
    private var nextBtn: Button? = null
    private var minBtn: Button? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val raw = intent?.getStringExtra(EXTRA_IMAGES_JSON)
        if (!raw.isNullOrBlank()) {
            val parsed = mutableListOf<ImagePromptItem>()
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    parsed.add(
                        ImagePromptItem(
                            file = o.optString("file", "${i + 1}.png"),
                            shot = o.optString("shot", ""),
                            refNote = o.optString("ref_note", ""),
                            prompt = o.optString("prompt", "")
                        )
                    )
                }
            } catch (_: Exception) {}
            if (parsed.isNotEmpty()) {
                items = parsed
                index = 0
                if (rootView == null) {
                    buildAndShowOverlay()
                }
                updateContent()
            }
        }
        return START_NOT_STICKY
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String? = null, radiusDp: Int = 14): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(fillHex))
            if (strokeHex != null) setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun makeSmallBtn(label: String, bgHex: String, textHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.parseColor(textHex))
            background = roundedBg(bgHex, null, 10)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            minHeight = dp(32)
            minimumHeight = dp(32)
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { onClick() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndShowOverlay() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            dp(290),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(72)
        }
        params = lp

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#EE1D152E", "#E5983E", 16)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }

        // Top drag handle bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            setTextColor(Color.parseColor("#EECE78"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleTv = title

        val minimizeButton = makeSmallBtn("—", "#33294A", "#F6EDDA") {
            minimized = !minimized
            bodyContainer?.visibility = if (minimized) View.GONE else View.VISIBLE
            minBtn?.text = if (minimized) "▢" else "—"
            lp.width = if (minimized) dp(168) else dp(290)
            try { wm.updateViewLayout(card, lp) } catch (_: Exception) {}
        }
        minBtn = minimizeButton

        val closeButton = makeSmallBtn("✕", "#591B28", "#FFFFFF") {
            stopSelf()
        }

        val btnLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(6)
        }
        header.addView(title)
        header.addView(minimizeButton, btnLp)
        header.addView(closeButton, btnLp)
        card.addView(header)

        // Dragging support on header
        var initX = 0; var initY = 0
        var touchX = 0f; var touchY = 0f
        header.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x; initY = lp.y
                    touchX = ev.rawX; touchY = ev.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) {
                        lp.x = initX + dx
                        lp.y = initY + dy
                        try { wm.updateViewLayout(card, lp) } catch (_: Exception) {}
                    }
                    true
                }
                else -> false
            }
        }

        // Body container (hidden when minimized)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        bodyContainer = body

        val ref = TextView(this).apply {
            setTextColor(Color.parseColor("#76E0F0"))
            textSize = 11f
            setPadding(0, 0, 0, dp(4))
        }
        refTv = ref
        body.addView(ref)

        val preview = TextView(this).apply {
            setTextColor(Color.parseColor("#F6EDDA"))
            textSize = 11f
            maxLines = 3
            setPadding(0, 0, 0, dp(8))
        }
        promptPreviewTv = preview
        body.addView(preview)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val copyBtn = makeSmallBtn("نسخ البرومت", "#E5983E", "#110D1E") {
            val item = items.getOrNull(index) ?: return@makeSmallBtn
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(item.file, item.prompt))
            Toast.makeText(this, "تم نسخ برومت ${item.file}", Toast.LENGTH_SHORT).show()
        }
        val pBtn = makeSmallBtn("السابق", "#2D2345", "#F6EDDA") {
            if (index > 0) {
                index--
                updateContent()
            }
        }
        val nBtn = makeSmallBtn("التالي", "#2D2345", "#F6EDDA") {
            if (index < items.lastIndex) {
                index++
                updateContent()
            }
        }
        prevBtn = pBtn; nextBtn = nBtn

        actions.addView(copyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f))
        actions.addView(pBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginStart = dp(6) })
        actions.addView(nBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.85f).apply { marginStart = dp(6) })
        body.addView(actions)

        card.addView(body)
        rootView = card
        wm.addView(card, lp)
    }

    private fun updateContent() {
        val item = items.getOrNull(index) ?: return
        titleTv?.text = "${index + 1}/${items.size} · ${item.file}"
        val refParts = listOfNotNull(
            item.shot.takeIf { it.isNotBlank() },
            item.refNote.takeIf { it.isNotBlank() }?.let { "المرجع: $it" }
        )
        if (refParts.isNotEmpty()) {
            refTv?.text = refParts.joinToString(" · ")
            refTv?.visibility = View.VISIBLE
        } else {
            refTv?.visibility = View.GONE
        }
        promptPreviewTv?.text = item.prompt
        prevBtn?.isEnabled = index > 0
        prevBtn?.alpha = if (index > 0) 1f else 0.45f
        nextBtn?.isEnabled = index < items.lastIndex
        nextBtn?.alpha = if (index < items.lastIndex) 1f else 0.45f
    }

    override fun onDestroy() {
        super.onDestroy()
        val v = rootView
        if (v != null) {
            try { windowManager?.removeView(v) } catch (_: Exception) {}
        }
        rootView = null
    }
}
