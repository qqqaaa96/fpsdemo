package com.framecheck.app.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import com.framecheck.app.MainActivity
import com.framecheck.app.core.DetectionBus
import com.framecheck.app.core.MotionDetector
import com.framecheck.app.core.Profile
import kotlin.math.min

/**
 * 前台服务：持有 MediaProjection，持续拉取屏幕帧并送入检测器。
 *
 * 注意：Android 14+ 必须在 startForeground 时声明 mediaProjection 类型，
 * 且授权的 Intent 只能用一次，不能保存复用。
 */
class FrameCaptureService : Service() {

    companion object {
        private const val CHANNEL_ID = "framecheck_capture"
        private const val NOTIF_ID = 1001
        private const val ACTION_START = "com.framecheck.app.START"
        private const val ACTION_STOP = "com.framecheck.app.STOP"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"

        const val TARGET_W = 320
        const val TARGET_H = 180

        @Volatile var isRunning = false
            private set

        var lastProfile: Profile? = null

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, FrameCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            val i = Intent(ctx, FrameCaptureService::class.java).apply { action = ACTION_STOP }
            // 后台状态下 startService 在 Android 8+ 会抛异常，统一用 startForegroundService
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private lateinit var workerThread: HandlerThread
    private lateinit var worker: Handler
    private val main = Handler(Looper.getMainLooper())

    private val detector = MotionDetector()

    private var processing = false
    private var frameSeq = 0L
    private var lastFrameAt = 0L
    private var screenW = 0
    private var screenH = 0

    // 灰度缓冲复用
    private var lumBuf = ByteArray(0)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cleanup()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("frame-worker").also { it.start() }
        worker = Handler(workerThread.looper)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                // 若以 startForegroundService 启动，必须先提升前台再退出
                if (Build.VERSION.SDK_INT >= 26) {
                    runCatching { goForeground() }
                }
                cleanup()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val data = intent.getParcelableExtra(EXTRA_RESULT_DATA) as? Intent
                if (code < 0 || data == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                goForeground()
                begin(code, data)
            }
        }
        return START_STICKY
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "屏幕检测", NotificationManager.IMPORTANCE_LOW)
                ch.setShowBadge(false)
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            else PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return b.setContentTitle("帧查兵正在检测画面")
            .setContentText("纯画面帧差分析运行中")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun goForeground() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun begin(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            null
        }
        val proj = projection
        if (proj == null) {
            DetectionBus.message = "录屏授权失败，请重新开始"
            stopSelf()
            return
        }
        proj.registerCallback(projectionCallback, main)

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        screenW = metrics.widthPixels
        screenH = metrics.heightPixels
        DetectionBus.screenWidth = screenW
        DetectionBus.screenHeight = screenH

        reader = ImageReader.newInstance(TARGET_W, TARGET_H, android.graphics.PixelFormat.RGBA_8888, 3)

        val density = resources.displayMetrics.densityDpi
        virtualDisplay = proj.createVirtualDisplay(
            "framecheck", TARGET_W, TARGET_H, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader!!.surface, null, worker
        )

        detectionBusReset()
        isRunning = true
        DetectionBus.running = true
        DetectionBus.message = ""
        lastProfile?.let { detector.profile = it }

        reader!!.setOnImageAvailableListener({ r -> onImage(r) }, worker)
    }

    private fun detectionBusReset() {
        frameSeq = 0
        detector.reset()
        DetectionBus.post(0, 0, 0, emptyList())
    }

    private fun onImage(r: ImageReader) {
        val image = try {
            r.acquireLatestImage()
        } catch (t: Throwable) {
            null
        } ?: return

        if (processing) {
            image.close()
            return
        }
        processing = true

        try {
            val now = System.currentTimeMillis()
            // 限制处理频率，避免逐帧吃满 CPU
            if (now - lastFrameAt < 16) {
                return
            }
            lastFrameAt = now

            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val fmt = image.format
            val width = image.width
            val height = image.height
            val n = width * height
            if (lumBuf.size != n) lumBuf = ByteArray(n)

            buffer.rewind()
            val tmp = ByteArray(rowStride)
            for (y in 0 until height) {
                val len = min(rowStride, buffer.remaining())
                if (len <= 0) break
                buffer.get(tmp, 0, len)
                val rowBase = y * width
                for (x in 0 until width) {
                    val off = x * pixelStride
                    if (off + 2 >= len) break
                    val r0 = tmp[off].toInt() and 0xFF
                    val g0 = tmp[off + 1].toInt() and 0xFF
                    val b0 = tmp[off + 2].toInt() and 0xFF
                    // RGBA_8888 字节序为 R,G,B,A
                    lumBuf[rowBase + x] = ((r0 * 77 + g0 * 150 + b0 * 29) shr 8).toByte()
                }
            }

            // 同步 UI 调参
            val wantProfile = DetectionBus.requestedProfile
            if (detector.profile != wantProfile) {
                detector.profile = wantProfile
            }
            detector.sensitivity = DetectionBus.requestedSensitivity

            val t0 = System.nanoTime()
            val tracks = detector.process(lumBuf, width, height, now)
            val cost = (System.nanoTime() - t0) / 1_000_000L
            frameSeq++

            val shapes = DetectionBusBridge.toShapes(tracks, width, height, screenW, screenH)
            DetectionBus.post(frameSeq, tracks.size, cost, shapes)
        } catch (t: Throwable) {
            DetectionBus.message = "帧处理异常: ${t.javaClass.simpleName}"
        } finally {
            processing = false
            runCatching { image.close() }
        }
    }

    private fun cleanup() {
        isRunning = false
        DetectionBus.running = false
        DetectionBus.shapes = emptyList()
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        runCatching { reader?.close() }
        runCatching { projection?.unregisterCallback(projectionCallback) }
        runCatching { projection?.stop() }
        virtualDisplay = null
        reader = null
        projection = null
        runCatching {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(Service.STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    override fun onDestroy() {
        worker.removeCallbacksAndMessages(null)
        runCatching { workerThread.quitSafely() }
        super.onDestroy()
    }
}
