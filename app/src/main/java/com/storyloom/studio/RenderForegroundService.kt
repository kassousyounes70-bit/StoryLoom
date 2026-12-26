package com.storyloom.studio

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Foreground Service keeping video rendering alive when the user leaves the app
 * or presses Back, paired with a Messenger-style draggable floating progress bubble
 * that smoothly animates its progress ring and can be dragged to a bottom X target to dismiss.
 */
class RenderForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "storyloom_render_channel"
        const val NOTIF_ID = 4201

        const val ACTION_START = "com.storyloom.studio.render.START"
        const val ACTION_UPDATE = "com.storyloom.studio.render.UPDATE"
        const val ACTION_FINISH = "com.storyloom.studio.render.FINISH"
        const val ACTION_SHOW_BUBBLE = "com.storyloom.studio.render.SHOW_BUBBLE"
        const val ACTION_HIDE_BUBBLE = "com.storyloom.studio.render.HIDE_BUBBLE"

        const val EXTRA_TITLE = "title"
        const val EXTRA_LABEL = "label"
        const val EXTRA_PROGRESS = "progress"
        const val EXTRA_ERROR = "error"

        fun sendAction(context: Context, action: String, block: Intent.() -> Unit = {}) {
            try {
                val intent = Intent(context, RenderForegroundService::class.java).apply {
                    this.action = action
                    block()
                }
                if (action == ACTION_START && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {}
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var windowManager: WindowManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private var bubbleView: ProgressBubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var closeTargetView: CloseTargetView? = null
    private var closeParams: WindowManager.LayoutParams? = null

    private var currentTitle = "StoryLoom"
    private var currentLabel = "جارٍ التوليد..."
    private var currentProgress = 0
    private var bubbleDismissedByUser = false
    private var isForegroundActive = false
    private var isAppInBackground = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                currentTitle = intent.getStringExtra(EXTRA_TITLE) ?: "StoryLoom"
                currentLabel = intent.getStringExtra(EXTRA_LABEL) ?: "جارٍ التوليد..."
                currentProgress = intent.getIntExtra(EXTRA_PROGRESS, 0)
                bubbleDismissedByUser = false
                acquireWakeLock()
                startInForeground(buildNotification(currentTitle, currentLabel, currentProgress, false))
                if (isAppInBackground) showBubbleIfAllowed()
            }
            ACTION_UPDATE -> {
                currentLabel = intent.getStringExtra(EXTRA_LABEL) ?: currentLabel
                currentProgress = intent.getIntExtra(EXTRA_PROGRESS, currentProgress).coerceIn(0, 100)
                if (isForegroundActive) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification(currentTitle, currentLabel, currentProgress, false))
                }
                bubbleView?.setTargetProgress(currentProgress.toFloat(), false)
            }
            ACTION_SHOW_BUBBLE -> {
                isAppInBackground = true
                if (RenderJobManager.isRendering && !bubbleDismissedByUser) {
                    showBubbleIfAllowed()
                }
            }
            ACTION_HIDE_BUBBLE -> {
                isAppInBackground = false
                removeBubbleAndTarget()
            }
            ACTION_FINISH -> {
                val isErr = intent.getBooleanExtra(EXTRA_ERROR, false)
                currentLabel = intent.getStringExtra(EXTRA_LABEL) ?: if (isErr) "تعذّر التوليد" else "اكتمل توليد الفيديو"
                currentProgress = if (isErr) currentProgress else 100
                releaseWakeLock()
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(currentTitle, currentLabel, currentProgress, true))

                if (bubbleView != null && !isErr) {
                    bubbleView?.setTargetProgress(100f, true)
                    mainHandler.postDelayed({
                        removeBubbleAndTarget()
                        stopForegroundCompat()
                        stopSelf()
                    }, 1500L)
                } else {
                    removeBubbleAndTarget()
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        removeBubbleAndTarget()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startInForeground(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    0
                }
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
        isForegroundActive = true
    }

    private fun stopForegroundCompat() {
        if (isForegroundActive) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_DETACH)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(false)
            }
            isForegroundActive = false
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StoryLoom:RenderLock").apply {
                setReferenceCounted(false)
                acquire(30 * 60_000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                "توليد الفيديو",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار متابعة توليد الفيديو في الخلفية"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(title: String, label: String, progress: Int, done: Boolean): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getActivity(this, 0, openIntent, piFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText("$label${if (!done) " ($progress%)" else ""}")
            .setContentIntent(pi)
            .setOngoing(!done)
            .setAutoCancel(done)
        if (!done) {
            builder.setProgress(100, progress.coerceIn(0, 100), false)
        }
        return builder.build()
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubbleIfAllowed() {
        if (bubbleView != null) {
            bubbleView?.setTargetProgress(currentProgress.toFloat(), false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            return
        }
        val wm = windowManager ?: return
        val density = resources.displayMetrics.density
        val sizePx = (66 * density).toInt()
        val closeSizePx = (64 * density).toInt()
        val dm = resources.displayMetrics

        val cParams = WindowManager.LayoutParams(
            closeSizePx, closeSizePx,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (54 * density).toInt()
        }
        val cView = CloseTargetView(this).apply { alpha = 0f; visibility = View.GONE }

        val bParams = WindowManager.LayoutParams(
            sizePx, sizePx,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dm.widthPixels - sizePx - (14 * density).toInt()
            y = (dm.heightPixels * 0.28f).toInt()
        }
        val bView = ProgressBubbleView(this).apply {
            setTargetProgress(currentProgress.toFloat(), false)
        }

        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var overClose = false

        bView.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = bParams.x
                    startY = bParams.y
                    dragged = false
                    overClose = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragged && (abs(dx) > 10 || abs(dy) > 10)) {
                        dragged = true
                        cView.visibility = View.VISIBLE
                        cView.animate().alpha(1f).setDuration(160).start()
                    }
                    bParams.x = (startX + dx).toInt()
                    bParams.y = (startY + dy).toInt()
                    try { wm.updateViewLayout(bView, bParams) } catch (_: Exception) {}

                    if (dragged) {
                        val bCx = bParams.x + sizePx * 0.5f
                        val bCy = bParams.y + sizePx * 0.5f
                        val cCx = dm.widthPixels * 0.5f
                        val cCy = dm.heightPixels - cParams.y - closeSizePx * 0.5f
                        val dist = hypot((bCx - cCx).toDouble(), (bCy - cCy).toDouble())
                        val nowOver = dist < (84 * density)
                        if (nowOver != overClose) {
                            overClose = nowOver
                            cView.setCloseHovered(nowOver)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragged) {
                        if (overClose) {
                            bubbleDismissedByUser = true
                            removeBubbleAndTarget()
                        } else {
                            cView.animate().alpha(0f).setDuration(150).withEndAction {
                                cView.visibility = View.GONE
                            }.start()
                            cView.setCloseHovered(false)
                        }
                    } else {
                        // Tap opens StoryLoom back up
                        val open = Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                        }
                        try { startActivity(open) } catch (_: Exception) {}
                    }
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(cView, cParams)
            wm.addView(bView, bParams)
            closeTargetView = cView
            closeParams = cParams
            bubbleView = bView
            bubbleParams = bParams
        } catch (_: Exception) {}
    }

    private fun removeBubbleAndTarget() {
        val wm = windowManager
        bubbleView?.let { v ->
            try { wm?.removeView(v) } catch (_: Exception) {}
        }
        closeTargetView?.let { v ->
            try { wm?.removeView(v) } catch (_: Exception) {}
        }
        bubbleView = null
        closeTargetView = null
        bubbleParams = null
        closeParams = null
    }

    /** Circular dark glass bubble with a smoothly animated progress ring and centered %. */
    private class ProgressBubbleView(context: Context) : View(context) {
        private var displayProgress = 0f
        private var targetProgress = 0f
        private var done = false
        private var animator: ValueAnimator? = null

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(232, 22, 16, 38)
            style = Paint.Style.FILL
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(90, 255, 255, 255)
            style = Paint.Style.STROKE
        }
        private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E5983E")
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#F6EDDA")
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val rect = RectF()

        fun setTargetProgress(pct: Float, isDone: Boolean) {
            val clamped = pct.coerceIn(0f, 100f)
            done = isDone
            arcPaint.color = if (isDone) Color.parseColor("#8BE28B") else Color.parseColor("#E5983E")
            if (clamped == targetProgress && !isDone) return
            targetProgress = clamped
            animator?.cancel()
            animator = ValueAnimator.ofFloat(displayProgress, targetProgress).apply {
                duration = 280L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    displayProgress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(width, height) * 0.5f - 4f * d
            val stroke = 5f * d

            canvas.drawCircle(cx, cy, r + 1f * d, bgPaint)
            trackPaint.strokeWidth = stroke
            arcPaint.strokeWidth = stroke
            rect.set(cx - r + stroke * 0.5f, cy - r + stroke * 0.5f, cx + r - stroke * 0.5f, cy + r - stroke * 0.5f)
            canvas.drawArc(rect, 0f, 360f, false, trackPaint)
            canvas.drawArc(rect, -90f, (displayProgress / 100f) * 360f, false, arcPaint)

            textPaint.textSize = 14f * d
            val label = if (done) "✓" else "${displayProgress.toInt()}%"
            val ty = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText(label, cx, ty, textPaint)
        }
    }

    /** Messenger-style bottom-center X dismiss circle that scales up when bubble hovers over it. */
    private class CloseTargetView(context: Context) : View(context) {
        private var hovered = false
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 28, 22, 42)
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 255, 107, 107)
            style = Paint.Style.STROKE
        }
        private val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }

        fun setCloseHovered(h: Boolean) {
            hovered = h
            bgPaint.color = if (h) Color.argb(235, 220, 62, 62) else Color.argb(190, 28, 22, 42)
            animate().scaleX(if (h) 1.2f else 1f).scaleY(if (h) 1.2f else 1f).setDuration(140).start()
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val d = resources.displayMetrics.density
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(width, height) * 0.5f - 6f * d
            ringPaint.strokeWidth = 2.5f * d
            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)

            xPaint.strokeWidth = 3f * d
            val s = 9f * d
            canvas.drawLine(cx - s, cy - s, cx + s, cy + s, xPaint)
            canvas.drawLine(cx + s, cy - s, cx - s, cy + s, xPaint)
        }
    }
}