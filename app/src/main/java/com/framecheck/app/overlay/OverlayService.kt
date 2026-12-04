package com.framecheck.app.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.framecheck.app.core.DetectionBus
import com.framecheck.app.core.OverlayShape

/**
 * 悬浮窗：全屏透明、不接触触摸，把检测结果画在游戏/应用上面。
 */
class OverlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "framecheck_overlay"
        private const val NOTIF_ID = 1002

        @Volatile var isShowing = false
            private set

        fun show(ctx: Context) {
            val i = Intent(ctx, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun hide(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }

    private var wm: WindowManager? = null
    private var view: OverlayView? = null

    /**
     * Service 不是 Activity，不会自动收到 onConfigurationChanged。
     * 必须手动注册 ComponentCallbacks 才能感知旋转。
     */
    private val configCallbacks = object : android.content.ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
            val v = view ?: return
            val w = wm ?: return
            runCatching {
                val lp = v.layoutParams as WindowManager.LayoutParams
                lp.width = WindowManager.LayoutParams.MATCH_PARENT
                lp.height = WindowManager.LayoutParams.MATCH_PARENT
                w.updateViewLayout(v, lp)
                v.requestLayout()
                v.invalidate()
            }
        }

        override fun onLowMemory() {}
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { registerComponentCallbacks(configCallbacks) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须立即提升前台，否则 5 秒内未 startForeground 会 ANR/崩溃
        goForeground()
        ensureView()
        return START_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "叠加层", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, com.framecheck.app.MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val n = b.setContentTitle("帧查兵叠加层运行中")
            .setContentText("线条与方框绘制中")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(NOTIF_ID, n)
    }

    private fun ensureView() {
        if (view != null) return
        if (!android.provider.Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val v = OverlayView(this)
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            wm?.addView(v, lp)
            view = v
            isShowing = true
        } catch (t: Throwable) {
            stopSelf()
        }
    }

    override fun onDestroy() {
        isShowing = false
        runCatching { unregisterComponentCallbacks(configCallbacks) }
        runCatching { view?.let { wm?.removeView(it) } }
        view = null
        wm = null
        runCatching {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE)
            else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        super.onDestroy()
    }
}

/** 实际绘制层 */
class OverlayView(ctx: Context) : View(ctx) {

    companion object {
        /** 改成 false 就不显示左上角调试信息 */
        const val DEBUG_HUD = true
    }

    private val debugPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 0, 255, 140)
        isFakeBoldText = true
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(210, 255, 255, 255)
        // 线宽减半
        strokeWidth = 0.8f * resources.displayMetrics.density
    }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(235, 255, 255, 255)
        strokeWidth = 1.1f * resources.displayMetrics.density
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(45, 255, 255, 255)
        strokeWidth = 3f * resources.displayMetrics.density
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(235, 255, 255, 255)
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 255, 255, 255)
        textSize = 9f * resources.displayMetrics.scaledDensity
        isFakeBoldText = true
    }

    private val round = 4f * resources.displayMetrics.density
    private val boxRect = RectF()

    private var lastDrawnFrame = -1L
    private var lastDrawnCount = -1

    private val ticker = object : Runnable {
        override fun run() {
            // 只有帧号或目标数变化时才重绘，避免无谓耗电
            val f = DetectionBus.frameCount
            val c = DetectionBus.shapes.size
            if (f != lastDrawnFrame || c != lastDrawnCount) {
                lastDrawnFrame = f
                lastDrawnCount = c
                invalidate()
            }
            postDelayed(this, 16)
        }
    }

    /** 窗口尺寸变化（含横竖屏切换）时，强制重算并重绘 */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        lastDrawnFrame = -1L
        lastDrawnCount = -1
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        removeCallbacks(ticker)
        post(ticker)
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val shapes: List<OverlayShape> = DetectionBus.shapes

        // shapes 已经是屏幕像素坐标，只需按 View 与上报屏幕尺寸的比例做一次微调
        val vw = width.toFloat()
        val vh = height.toFloat()
        val sw = DetectionBus.screenWidth.toFloat()
        val sh = DetectionBus.screenHeight.toFloat()
        // 比例一般就是 1.0，旋转瞬间可能短暂不为 1，用来抵消窗口与实际屏幕的差
        val kx = if (sw > 0f && vw > 0f) vw / sw else 1f
        val ky = if (sh > 0f && vh > 0f) vh / sh else 1f

        for (s in shapes) {
            runCatching { drawScaled(canvas, s, kx, ky, vw) }
        }

        // 调试角标：能看到帧就在跑，看不到就是采集没起来
        if (DEBUG_HUD) {
            val dp = resources.displayMetrics.density
            debugPaint.textSize = 11f * resources.displayMetrics.scaledDensity
            val txt = "F${DetectionBus.frameCount} T${DetectionBus.activeTargets} ${DetectionBus.costMs}ms 采集${DetectionBus.captureWidth}x${DetectionBus.captureHeight}"
            val txt2 = "屏${DetectionBus.screenWidth}x${DetectionBus.screenHeight} 视图${width}x${height} k=${String.format("%.3f", kx)},${String.format("%.3f", ky)}"
            canvas.drawText(txt, 12f * dp, 46f * dp, debugPaint)
            canvas.drawText(txt2, 12f * dp, 62f * dp, debugPaint)
            if (DetectionBus.message.isNotEmpty()) {
                canvas.drawText(DetectionBus.message, 12f * dp, 78f * dp, debugPaint)
            }
        }
    }

    /**
     * 按 View 当前宽高重新映射采集坐标。
     * 横竖屏切换时 View 尺寸会自动变，这里不需要任何预处理。
     */
    private fun drawScaled(
        canvas: Canvas,
        s: OverlayShape,
        kx: Float,
        ky: Float,
        vw: Float
    ) {
        val box = s.box
        boxRect.set(
            box.left * kx,
            box.top * ky,
            box.right * kx,
            box.bottom * ky
        )
        if (boxRect.width() < 2f || boxRect.height() < 2f) return

        // 线从屏幕最顶端起
        val fromX = vw * 0.5f
        val toX = (boxRect.left + boxRect.right) * 0.5f
        val toY = boxRect.top

        canvas.drawLine(fromX, 0f, toX, toY, linePaint)
        canvas.drawCircle(fromX, 0f, 1.6f * resources.displayMetrics.density, dotPaint)

        canvas.drawRoundRect(boxRect, round, round, glowPaint)
        canvas.drawRoundRect(boxRect, round, round, boxPaint)
        drawCorners(canvas, boxRect)

        labelPaint.color = Color.argb(if (s.fresh) 235 else 160, 255, 255, 255)
        if (boxRect.top > 12f * resources.displayMetrics.density) {
            canvas.drawText(s.id.toString(), boxRect.left, boxRect.top - 4f * resources.displayMetrics.density, labelPaint)
        }
    }

    private fun drawOne(canvas: Canvas, s: OverlayShape) {
        val box: Rect = s.box
        boxRect.set(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat())

        // 拉线：从顶部中央画到框的中心，带一点极细渐变尾迹
        canvas.drawLine(s.lineFrom.x, s.lineFrom.y, s.lineTo.x, s.lineTo.y, linePaint)

        // 起点圆点
        canvas.drawCircle(s.lineFrom.x, s.lineFrom.y, 2.2f * resources.displayMetrics.density, dotPaint)

        // 外发光 + 主框
        canvas.drawRoundRect(boxRect, round, round, glowPaint)
        canvas.drawRoundRect(boxRect, round, round, boxPaint)

        // 四角加粗，模仿机械描框
        drawCorners(canvas, boxRect)

        // 编号（直接改 color 的 alpha，不要与 labelPaint.alpha 混用）
        labelPaint.color = Color.argb(if (s.fresh) 235 else 160, 255, 255, 255)
        if (boxRect.top > 12f * resources.displayMetrics.density) {
            canvas.drawText(s.id.toString(), boxRect.left, boxRect.top - 4f * resources.displayMetrics.density, labelPaint)
        }
    }

    private fun drawCorners(canvas: Canvas, r: RectF) {
        val d = 6f * resources.displayMetrics.density
        val p = boxPaint
        // 左上
        canvas.drawLine(r.left, r.top, r.left + d, r.top, p)
        canvas.drawLine(r.left, r.top, r.left, r.top + d, p)
        // 右上
        canvas.drawLine(r.right, r.top, r.right - d, r.top, p)
        canvas.drawLine(r.right, r.top, r.right, r.top + d, p)
        // 左下
        canvas.drawLine(r.left, r.bottom, r.left + d, r.bottom, p)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - d, p)
        // 右下
        canvas.drawLine(r.right, r.bottom, r.right - d, r.bottom, p)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - d, p)
    }
}
