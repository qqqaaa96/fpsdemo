package com.framecheck.app.core

import android.content.Context
import android.graphics.Rect
import java.util.concurrent.CopyOnWriteArrayList

/** 一条叠加层渲染所需的线框数据（屏幕像素坐标） */
class OverlayShape(
    val id: Int,
    val box: Rect,
    val lineFrom: android.graphics.PointF,
    val lineTo: android.graphics.PointF,
    val fresh: Boolean
)

/**
 * 全局检测状态：录屏服务写入，悬浮窗读取。
 * 单例，避免跨进程（本 Demo 全部在同一进程）。
 */
object DetectionBus {

    @Volatile var running: Boolean = false
    @Volatile var frameCount: Long = 0
    @Volatile var activeTargets: Int = 0
    @Volatile var costMs: Long = 0
    @Volatile var message: String = ""

    /** UI 写入，录屏服务在下一帧应用 */
    @Volatile var requestedProfile: Profile = Profile.BALANCED
    @Volatile var requestedSensitivity: Float = 1f
    @Volatile var screenWidth: Int = 0
    @Volatile var screenHeight: Int = 0

    /** 当前需要绘制的形状，后期换成不可变列表整体替换以保证线程安全 */
    @Volatile var shapes: List<OverlayShape> = emptyList()

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun post(frame: Long, targets: Int, cost: Long, newShapes: List<OverlayShape>) {
        frameCount = frame
        activeTargets = targets
        costMs = cost
        shapes = newShapes
        for (l in listeners) {
            runCatching { l() }
        }
    }

    fun resetAll() {
        running = false
        frameCount = 0
        activeTargets = 0
        costMs = 0
        shapes = emptyList()
        message = ""
    }

    fun requestOverlayPermissionHint(ctx: Context): Boolean =
        android.provider.Settings.canDrawOverlays(ctx)
}
