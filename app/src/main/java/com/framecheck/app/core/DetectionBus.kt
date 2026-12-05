package com.framecheck.app.core

import android.content.Context
import android.graphics.Rect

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

    /** 实际采集尺寸（与屏幕同比例） */
    @Volatile var captureWidth: Int = 0
    @Volatile var captureHeight: Int = 0

    /** 视觉模型是否加载成功 */
    @Volatile var visionReady: Boolean = false
    /** 单次推理耗时 ms */
    @Volatile var visionCostMs: Long = 0
    /** 模型加载失败的具体原因，用于界面诊断 */
    @Volatile var visionError: String = ""

    /** 副模型（专属训练）是否加载 */
    @Volatile var vision2Ready: Boolean = false
    @Volatile var vision2Error: String = ""
    /** 副模型单次推理耗时 */
    @Volatile var vision2CostMs: Long = 0
    /** 实际推理后端：GPU / NNAPI / CPU */
    @Volatile var visionBackend: String = ""
    /** 输入布局：NCHW / NHWC */
    @Volatile var visionLayout: String = ""
    /** 推理异常信息 */
    @Volatile var visionInferError: String = ""
    /** 本帧最高置信度 */
    @Volatile var visionMaxScore: Float = 0f
    /** NMS 前候选数 */
    @Volatile var visionRawCount: Int = 0

    /**
     * 识别模式：
     * 0 = 全部变化：纯帧差，所有在动的东西都框
     * 1 = 智能整体：帧差出框 + AI 吞掉内部碎框，框任意整体物体
     * 2 = 人物模式：只框被识别为人物的目标，其余一律不画
     */
    @Volatile var detectMode: Int = 1

    /** 当前需要绘制的形状。整体替换引用，读端无锁 */
    @Volatile var shapes: List<OverlayShape> = emptyList()

    fun post(frame: Long, targets: Int, cost: Long, newShapes: List<OverlayShape>) {
        frameCount = frame
        activeTargets = targets
        costMs = cost
        shapes = newShapes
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
