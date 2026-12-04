package com.framecheck.app.overlay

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
        @Volatile var isShowing = false
            private set

        fun show(ctx: Context) {
            ctx.startService(Intent(ctx, OverlayService::class.java))
        }

        fun hide(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }

    private var wm: WindowManager? = null
    private var view: OverlayView? = null
    private val main = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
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
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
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
        main.removeCallbacksAndMessages(null)
        runCatching { view?.let { wm?.removeView(it) } }
        view = null
        wm = null
        super.onDestroy()
    }
}

/** 实际绘制层 */
class OverlayView(ctx: Context) : View(ctx) {

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(215, 255, 255, 255)
        strokeWidth = 1.6f * resources.displayMetrics.density
    }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(235, 255, 255, 255)
        strokeWidth = 1.8f * resources.displayMetrics.density
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.argb(55, 255, 255, 255)
        strokeWidth = 5f * resources.displayMetrics.density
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

    private val ticker = object : Runnable {
        override fun run() {
            invalidate()
            postDelayed(this, 33)
        }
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
        if (shapes.isEmpty()) return

        for (s in shapes) {
            drawOne(canvas, s)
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

        // 编号
        labelPaint.alpha = if (s.fresh) 230 else 150
        canvas.drawText("${s.id}", boxRect.left, boxRect.top - 3f * resources.displayMetrics.density, labelPaint)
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
