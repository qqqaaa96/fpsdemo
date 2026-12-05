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

        const val TARGET_W = 320
        const val TARGET_H = 180

        @Volatile var isRunning = false
            private set

        var lastProfile: Profile? = null

        /**
         * 录屏授权参数的唯一持有者。
         *
         * 关键点：
         * 1. 不用 Intent extra 传递：Android 14+ 对内嵌 Parcelable 严格化，经常拿回 null。
         * 2. 取用后不清空：onStartCommand 可能被系统重复投递，
         *    清空会导致第二次调用报“授权失效”。
         * 3. 用 once-only 标记保证 getMediaProjection 只调一次。
         */
        @Volatile private var pendingResultCode: Int = -1
        @Volatile private var pendingData: Intent? = null
        @Volatile private var consumed: Boolean = false

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            // resultCode 合法值：RESULT_OK(-1) / RESULT_CANCELED(0)
            pendingResultCode = resultCode
            pendingData = data
            consumed = false
            com.framecheck.app.core.DetectionBus.running = false
            val i = Intent(ctx, FrameCaptureService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        /** 只读，不清空。重复调用安全。 */
        fun peekPending(): Pair<Int, Intent?> = pendingResultCode to pendingData

        /** 原子占位：只有第一次返回 true，后续重复投递都返回 false。 */
        @Synchronized
        fun markConsumed(): Boolean {
            if (consumed) return false
            consumed = true
            return true
        }

        fun clearPending() {
            pendingResultCode = -1
            pendingData = null
            consumed = false
        }

        /** 当前暂存状态，用于诊断 */
        fun pendingDebug(): String = "code=" + pendingResultCode + " data=" + (if (pendingData == null) "null" else "ok") + " consumed=" + consumed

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

    /** AI 检测结果：屏幕坐标 + 是否人物类 */
    private class AiBox(val r: android.graphics.RectF, val isPerson: Boolean)

    companion object {
        /**
         * 判断类别名是否属于“人物/目标”。
         * 兼容自训练模型常见的命名：person/player/enemy/target/human/character/敌人/人
         */
        private val PERSON_KEYS = listOf(
            "person", "people", "player", "enemy", "target", "human",
            "character", "body", "head", "人", "敌", "目标", "角色"
        )

        fun isPersonLabel(label: String): Boolean {
            val s = label.lowercase()
            return PERSON_KEYS.any { s.contains(it) }
        }
    }

    // ---- AI 视觉检测（异步，不阻塞绘制）----
    /** 主模型（原版 COCO，通用人形识别） */
    private var yolo: com.framecheck.app.vision.YoloDetector? = null
    /** 副模型（专属训练，可选；未放入 model2 时为空） */
    private var yolo2: com.framecheck.app.vision.YoloDetector? = null
    private var visionEnabled = true

    /**
     * AI 推理线程池：固定 2 个线程。
     * 两个模型可以真正并行跑，总耗时 ≈ max(A,B) 而不是 A+B。
     */
    private val aiExecutor = java.util.concurrent.Executors.newFixedThreadPool(2)
    /** 融合专用线程：避免与两个推理任务抢线程池导致死锁 */
    private val fuseExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    /** 最近一次融合后的 AI 结果（屏幕坐标 + 是否人物） */
    @Volatile private var aiBoxes: List<AiBox> = emptyList()
    /** AI 是否正在推理，避免堆积 */
    @Volatile private var aiBusy = false
    /** 上次 AI 推理完成的时间戳 */
    @Volatile private var lastAiAt = 0L
    /**
     * AI 最小间隔（毫秒）。
     * 这是“允许发起下一次推理”的最短间隔，不是实际刷新周期——
     * 实际周期 = max(该值, 单次推理耗时)。
     * 设为 50 以压低延迟。
     */
    private val AI_MIN_INTERVAL_MS = 50L
    /** 复用 bitmap 缓冲 */
    private var visionBmp: android.graphics.Bitmap? = null

    private var processing = false
    private var frameSeq = 0L
    private var lastFrameAt = 0L
    private var screenW = 0
    private var screenH = 0

    // 缓冲复用，避免每帧分配造成 GC 卡顿
    private var lumBuf = ByteArray(0)
    private var rowBuf = ByteArray(0)
    /** 同时保留一份 RGBA，供模型使用 */
    private var rgbaBuf: IntArray = IntArray(0)

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cleanup()
            stopSelf()
        }
    }

    /** 监听屏幕旋转/折叠屏尺寸变化，重建虚拟屏以适配横屏 */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != android.view.Display.DEFAULT_DISPLAY) return
            // 重建必须排在 worker 线程，与取帧串行，否则 reader 会被两边同时操作
            runCatching { worker.post { maybeResizeForRotation() } }
        }
    }

    /**
     * 取整屏物理尺寸。
     * 注意用 getRealMetrics（含系统栏），与 MediaProjection 录制范围一致，
     * 否则坐标映射会整体偏移。
     */
    private fun currentScreenSize(): IntArray {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            intArrayOf(b.width(), b.height())
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(m)
            intArrayOf(m.widthPixels, m.heightPixels)
        }
    }

    /**
     * 横竖屏切换时重建虚拟屏以适配新方向。
     * 全程在 worker 线程执行，任何异常都只记录、不崩溃。
     */
    /**
     * 横竖屏切换时调整采集尺寸。
     *
     * 关键：MediaProjection 授权只能创建一次 VirtualDisplay，
     * 旋转后重新 createVirtualDisplay 会抛 SecurityException。
     * 正确做法是对已有 VirtualDisplay 调 resize()。
     */
    private fun maybeResizeForRotation() {
        try {
            if (!isRunning) return
            val vd = virtualDisplay ?: return

            val size = currentScreenSize()
            val nw = size[0]
            val nh = size[1]
            if (nw <= 0 || nh <= 0) return
            if (nw == screenW && nh == screenH) return

            val longSide = 640
            val ratio = nw.toFloat() / nh.toFloat()
            val capW: Int
            val capH: Int
            if (nw >= nh) {
                capW = longSide
                capH = (longSide / ratio).toInt().coerceIn(64, longSide)
            } else {
                capH = longSide
                capW = (longSide * ratio).toInt().coerceIn(64, longSide)
            }

            runCatching { reader?.setOnImageAvailableListener(null, null) }

            val ir = ImageReader.newInstance(capW, capH, android.graphics.PixelFormat.RGBA_8888, 3)

            // 先换 surface 再 resize，顺序反过来部分机型会拿到旧缓冲
            runCatching { vd.surface = ir.surface }
            runCatching { vd.resize(capW, capH, 160) }

            val oldReader = reader
            reader = ir
            screenW = nw
            screenH = nh
            DetectionBus.screenWidth = nw
            DetectionBus.screenHeight = nh
            DetectionBus.captureWidth = capW
            DetectionBus.captureHeight = capH

            frameSeq = 0
            detector.reset()
            DetectionBus.post(0, 0, 0, emptyList())
            ir.setOnImageAvailableListener({ r -> onImage(r) }, worker)

            runCatching { oldReader?.close() }
        } catch (t: Throwable) {
            DetectionBus.message = "旋转适配失败: " + t.javaClass.simpleName + " " + (t.message ?: "")
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        workerThread = HandlerThread("frame-worker").also { it.start() }
        worker = Handler(workerThread.looper)
        createChannel()

        // 模型加载放后台线程，避免主线程 ANR；失败原因长期展示在界面上
        DetectionBus.visionError = "模型加载中…"
        worker.post {
            var err: String? = null
            try {
                // 先确认资产确实存在，给出明确信息
                val names = assets.list("")?.toList() ?: emptyList()
                if (names.none { it == "model.tflite" }) {
                    err = "APK 里没有 model.tflite（assets 列表：" + names.joinToString(",") + "）"
                } else {
                    val d = com.framecheck.app.vision.YoloDetector(
                        context = applicationContext,
                        modelAsset = "model.tflite",
                        labelAsset = "labels.txt"
                    )
                    if (d.load()) {
                        yolo = d
                        DetectionBus.visionReady = true
                        DetectionBus.visionError = ""
                    } else {
                        err = d.loadError ?: "load() 返回 false 但无错误信息"
                    }

                    // 副模型（可选）：存在 model2.tflite 才加载，不存在不影响主流程
                    if (names.any { it == "model2.tflite" }) {
                        val hasLabels2 = names.any { it == "labels2.txt" }
                        val d2 = com.framecheck.app.vision.YoloDetector(
                            context = applicationContext,
                            modelAsset = "model2.tflite",
                            labelAsset = if (hasLabels2) "labels2.txt" else "labels.txt"
                        )
                        // 没有专门的 labels2.txt 时，副模型不做类别过滤：
                        // 它是专属训练的，认出来的就是目标，不必校对名字。
                        if (!hasLabels2) d2.relaxedLabels = true
                        if (d2.load()) {
                            yolo2 = d2
                            DetectionBus.vision2Ready = true
                        } else {
                            DetectionBus.vision2Error = d2.loadError ?: "加载失败"
                        }
                    }
                }
            } catch (t: Throwable) {
                err = t.javaClass.simpleName + ": " + (t.message ?: "")
            }
            if (err != null) {
                DetectionBus.visionReady = false
                DetectionBus.visionError = err
            }
        }

        // 注册显示变化监听，用于横竖屏切换时重建虚拟屏
        runCatching {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.registerDisplayListener(displayListener, main)
        }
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
                // Android 14+ 必须先进入前台，才允许 getMediaProjection
                goForeground()

                // 已经在采集：这是系统重复投递，静默忽略
                if (isRunning) {
                    return START_NOT_STICKY
                }

                val (code, data) = peekPending()
                // 注意：Activity.RESULT_OK 就是 -1，不能用 code < 0 判断失败！
                // 合法值只有 RESULT_OK(-1) 或 RESULT_CANCELED(0)
                if (data == null || code != android.app.Activity.RESULT_OK) {
                    DetectionBus.message = "授权无效[" + pendingDebug() + "]"
                    stopSelf()
                    return START_NOT_STICKY
                }
                DetectionBus.message = "授权已收到[" + pendingDebug() + "]"

                // 只允许消费一次，防止重复投递重复创建虚拟屏
                if (!markConsumed()) {
                    return START_NOT_STICKY
                }

                main.post {
                    try {
                        begin(code, data)
                    } catch (t: Throwable) {
                        DetectionBus.message = "启动异常: " + t.javaClass.simpleName + " " + (t.message ?: "")
                        DetectionBus.running = false
                        isRunning = false
                        // 允许用户重新点开始
                        clearPending()
                        runCatching { cleanup() }
                    }
                }
            }
            else -> {
                // 系统重建时 intent 为 null。
                // 正在采集：保持不动；未启动：静默收尾。
                if (!isRunning) {
                    stopSelf()
                }
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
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
        DetectionBus.message = "步骤1 获取投影…"
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        var err: String? = null
        projection = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            err = t.javaClass.simpleName + ": " + (t.message ?: "")
            null
        }
        val proj = projection
        if (proj == null) {
            DetectionBus.message = "录屏启动失败：" + (err ?: "返回空投影")
            DetectionBus.running = false
            isRunning = false
            clearPending()
            stopSelf()
            return
        }
        proj.registerCallback(projectionCallback, main)
        DetectionBus.message = "步骤2 获取屏幕尺寸…"

        val real = currentScreenSize()
        screenW = real[0]
        screenH = real[1]
        if (screenW <= 0 || screenH <= 0) {
            DetectionBus.message = "无法获取屏幕尺寸"
            stopSelf()
            return
        }
        DetectionBus.screenWidth = screenW
        DetectionBus.screenHeight = screenH

        // 采集尺寸按屏幕宽高比缩放，最长边固定 640，保证比例与屏幕一致
        val longSide = 640
        val ratio = screenW.toFloat() / screenH.toFloat()
        val capW: Int
        val capH: Int
        if (screenW >= screenH) {
            capW = longSide
            capH = (longSide / ratio).toInt().coerceIn(64, longSide)
        } else {
            capH = longSide
            capW = (longSide * ratio).toInt().coerceIn(64, longSide)
        }
        DetectionBus.captureWidth = capW
        DetectionBus.captureHeight = capH
        DetectionBus.message = "步骤3 创建采集器 ${capW}x${capH}…"

        val ir = ImageReader.newInstance(capW, capH, android.graphics.PixelFormat.RGBA_8888, 3)
        reader = ir

        // 密度用 160 固定，避免超大 density 导致虚拟屏创建失败
        val vd = proj.createVirtualDisplay(
            "framecheck", capW, capH, 160,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, worker
        )
        if (vd == null) {
            DetectionBus.message = "创建虚拟屏幕失败，请重试"
            DetectionBus.running = false
            isRunning = false
            clearPending()
            cleanup()
            stopSelf()
            return
        }
        virtualDisplay = vd
        DetectionBus.message = "步骤4 监听帧…"

        detectionBusReset()
        isRunning = true
        DetectionBus.running = true
        DetectionBus.message = "已开始，等待画面变化"

        // 硬件层面已就绪，现在拉起叠加层，保证两边同时在线
        runCatching { com.framecheck.app.overlay.OverlayService.show(this) }

        lastProfile?.let { detector.profile = it }

        reader!!.setOnImageAvailableListener({ r -> onImage(r) }, worker)
    }

    private fun detectionBusReset() {
        frameSeq = 0
        detector.reset()
        aiBoxes = emptyList()
        DetectionBus.post(0, 0, 0, emptyList())
    }

    /** 把复用的 int 缓冲变成 Bitmap，供模型使用 */
    private fun toBitmap(argb: IntArray, width: Int, height: Int): android.graphics.Bitmap? {
        if (width <= 0 || height <= 0 || argb.size < width * height) return null
        return try {
            val bmp = visionBmp
            if (bmp == null || bmp.width != width || bmp.height != height) {
                bmp?.recycle()
                visionBmp = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
            }
            visionBmp!!.setPixels(argb, 0, width, 0, 0, width, height)
            visionBmp
        } catch (t: Throwable) {
            null
        }
    }

    private fun onImage(r: ImageReader) {
        val image = try {
            r.acquireLatestImage()
        } catch (t: Throwable) {
            DetectionBus.message = "取帧异常: " + t.javaClass.simpleName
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

            val planes = image.planes
            if (planes == null || planes.isEmpty()) return
            val plane = planes[0]
            val buffer = plane.buffer ?: return
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0 || rowStride <= 0 || pixelStride <= 0) return
            val n = width * height
            if (lumBuf.size != n) lumBuf = ByteArray(n)
            if (rgbaBuf.size != n) rgbaBuf = IntArray(n)

            buffer.rewind()
            val capacity = buffer.remaining()
            if (capacity < rowStride) {
                return
            }
            if (rowBuf.size != rowStride) rowBuf = ByteArray(rowStride)
            val tmp = rowBuf
            // 用绝对位置读取，避免 remaining 递减导致后面行读不到（底部变黑）
            for (y in 0 until height) {
                val base = y * rowStride
                if (base + rowStride > capacity) break
                buffer.position(base)
                buffer.get(tmp, 0, rowStride)
                val rowBase = y * width
                for (x in 0 until width) {
                    val off = x * pixelStride
                    if (off + 2 >= rowStride) break
                    val r0 = tmp[off].toInt() and 0xFF
                    val g0 = tmp[off + 1].toInt() and 0xFF
                    val b0 = tmp[off + 2].toInt() and 0xFF
                    // RGBA_8888 字节序为 R,G,B,A
                    lumBuf[rowBase + x] = ((r0 * 77 + g0 * 150 + b0 * 29) shr 8).toByte()
                    rgbaBuf[rowBase + x] = (0xFF shl 24) or (r0 shl 16) or (g0 shl 8) or b0
                }
            }

            // 同步 UI 调参
            val wantProfile = DetectionBus.requestedProfile
            if (detector.profile != wantProfile) {
                detector.profile = wantProfile
            }
            detector.sensitivity = DetectionBus.requestedSensitivity

            val t0 = System.nanoTime()
            frameSeq++

            // 1) 帧差永远先跑：保证零延迟出框
            val tracks = detector.process(lumBuf, width, height, now)
            val motionShapes = DetectionBusBridge.toShapes(tracks, width, height, screenW, screenH)

            val model = yolo
            val mode = DetectionBus.detectMode
            val aiOn = mode != 0 && visionEnabled && model != null && model.ready

            val shapes: List<com.framecheck.app.core.OverlayShape>
            var targetCount: Int

            if (!aiOn) {
                // 模式 0：所有动的都框
                shapes = motionShapes
                targetCount = motionShapes.size
            } else {
                // 智能识别开启：AI 在后台线程跑，不阻塞绘制
                val m = model!!
                val m2 = yolo2
                if (!aiBusy && (now - lastAiAt >= AI_MIN_INTERVAL_MS)) {
                    aiBusy = true
                    lastAiAt = now
                    val bmp = toBitmap(rgbaBuf, width, height)
                    if (bmp != null) {
                        // 两个模型并行推理，互不等待；各自持一份像素副本，避免共用 Bitmap 冲突
                        val hasB = m2 != null && m2.ready
                        val latch = java.util.concurrent.CountDownLatch(if (hasB) 2 else 1)
                        val groupA = ArrayList<com.framecheck.app.vision.BoxFusion.Item>()
                        val groupB = ArrayList<com.framecheck.app.vision.BoxFusion.Item>()

                        // 任务 1：主模型
                        aiExecutor.execute {
                            try {
                                val imgA = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false) ?: bmp
                                val detsA = runCatching { m.detect(imgA) }.getOrElse { emptyList() }
                                synchronized(groupA) {
                                    for (d in detsA) {
                                        groupA.add(
                                            com.framecheck.app.vision.BoxFusion.Item(
                                                android.graphics.RectF(
                                                    d.left * screenW,
                                                    d.top * screenH,
                                                    d.right * screenW,
                                                    d.bottom * screenH
                                                ),
                                                d.score,
                                                isPersonLabel(d.label),
                                                "A"
                                            )
                                        )
                                    }
                                }
                                if (imgA !== bmp) runCatching { imgA.recycle() }
                                DetectionBus.visionCostMs = m.lastCostMs
                                DetectionBus.visionBackend = m.backend
                                DetectionBus.visionLayout = m.inputLayout
                                DetectionBus.visionInferError = m.lastInferError
                                DetectionBus.visionMaxScore = m.lastMaxScore
                                DetectionBus.visionRawCount = m.lastRawCount
                            } finally {
                                latch.countDown()
                            }
                        }

                        // 任务 2：副模型（可选，与主模型同时开跑）
                        if (hasB) {
                            aiExecutor.execute {
                                try {
                                    val mm = m2!!
                                    val imgB = bmp.copy(android.graphics.Bitmap.Config.ARGB_8888, false) ?: bmp
                                    val detsB = runCatching { mm.detect(imgB) }.getOrElse { emptyList() }
                                    synchronized(groupB) {
                                        for (d in detsB) {
                                            groupB.add(
                                                com.framecheck.app.vision.BoxFusion.Item(
                                                    android.graphics.RectF(
                                                        d.left * screenW,
                                                        d.top * screenH,
                                                        d.right * screenW,
                                                        d.bottom * screenH
                                                    ),
                                                    d.score,
                                                    // 副模型是专属训练的，宽松模式下全部视为目标
                                                    if (mm.relaxedLabels) true else isPersonLabel(d.label),
                                                    "B"
                                                )
                                            )
                                        }
                                    }
                                    if (imgB !== bmp) runCatching { imgB.recycle() }
                                    DetectionBus.vision2CostMs = mm.lastCostMs
                                } finally {
                                    latch.countDown()
                                }
                            }
                        }

                        // 融合任务：独立线程，等两边都完成后统一合并（不占推理线程，避免死锁）
                        fuseExecutor.execute {
                            try {
                                latch.await()
                                val groups = ArrayList<List<com.framecheck.app.vision.BoxFusion.Item>>()
                                synchronized(groupA) { groups.add(ArrayList(groupA)) }
                                synchronized(groupB) { if (groupB.isNotEmpty()) groups.add(ArrayList(groupB)) }
                                val fused = com.framecheck.app.vision.BoxFusion.fuse(groups)
                                val out = ArrayList<AiBox>(fused.size)
                                for (f in fused) out.add(AiBox(f.rect, f.isPerson))
                                aiBoxes = out
                            } catch (_: InterruptedException) {
                            } finally {
                                aiBusy = false
                            }
                        }
                    } else {
                        aiBusy = false
                    }
                }

                // 根据模式筛选 AI 框：
                //   1 = 智能整体 → 所有 AI 框都要
                //   2 = 人物模式 → 只要 isPerson
                val ai = if (mode == 2) aiBoxes.filter { it.isPerson } else aiBoxes

                val list = ArrayList<com.framecheck.app.core.OverlayShape>()
                var idSeq = 100000

                // 先放 AI 框（本体）
                for (a in ai) {
                    val b = a.r
                    if (b.width() < 8f || b.height() < 8f) continue
                    val rect = android.graphics.Rect(
                        b.left.toInt(), b.top.toInt(), b.right.toInt(), b.bottom.toInt()
                    )
                    val anchor = android.graphics.PointF(rect.centerX().toFloat(), rect.top.toFloat())
                    val from = android.graphics.PointF(screenW * 0.5f, 0f)
                    list.add(
                        com.framecheck.app.core.OverlayShape(
                            idSeq++, rect, from, anchor, false
                        )
                    )
                }

                // 补充策略：
                //   智能整体模式：帧差框只要不在任何 AI 框内就保留（AI 漏了也算）
                //   人物模式：严格只框人，帧差框一概不要
                if (mode == 1) {
                    for (s in motionShapes) {
                        val inside = ai.any { big ->
                            val b = big.r
                            s.box.centerX() >= b.left && s.box.centerX() <= b.right &&
                                s.box.centerY() >= b.top && s.box.centerY() <= b.bottom
                        }
                        if (!inside) list.add(s)
                    }
                }

                shapes = list
                targetCount = list.size
            }

            val cost = (System.nanoTime() - t0) / 1_000_000L
            DetectionBus.post(frameSeq, targetCount, cost, shapes)
            if (frameSeq == 1L) {
                DetectionBus.message = "采集正常 ${width}x${height}"
            }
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
        runCatching { aiExecutor.shutdownNow() }
        runCatching { fuseExecutor.shutdownNow() }
        runCatching { yolo?.close() }
        yolo = null
        runCatching { yolo2?.close() }
        yolo2 = null
        runCatching { visionBmp?.recycle() }
        visionBmp = null
        runCatching {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            dm.unregisterDisplayListener(displayListener)
        }
        worker.removeCallbacksAndMessages(null)
        runCatching { workerThread.quitSafely() }
        super.onDestroy()
    }
}
