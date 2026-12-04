package com.framecheck.app.core

import android.graphics.Rect

/** 一个被追踪的目标。坐标单位为“输入帧像素”。 */
class Track(
    val id: Int,
    var rect: Rect,
    var lastSeenFrame: Int,
    var lastMoveFrame: Int,
    var age: Int,
    var hitCount: Int,
    /** 真实时间戳（毫秒），用于精确判定静止/遗忘 */
    var lastSeenAt: Long = 0L,
    var lastMoveAt: Long = 0L,
    /** 上一帧的真实中心（不经过平滑），用于判定是否真的在动 */
    var rawCx: Float = 0f,
    var rawCy: Float = 0f
) {
    override fun toString(): String = "Track#$id ${rect.toShortString()}"
}

/** 检测强度预设 */
enum class Profile(
    val label: String,
    /** 帧差阈值：0-255，越小越敏感 */
    val diffThreshold: Int,
    /** 二值化后最小连通面积占整帧的比例 */
    val minAreaRatio: Float,
    /** 目标静止多少毫秒后不再画线画框 */
    val holdMs: Long,
    /** 目标丢失多少毫秒后彻底移除 */
    val forgetMs: Long,
    /** 最大同时追踪目标数 */
    val maxTargets: Int
) {
    // 参数调整：阈值上调、最小面积上调，减少碎框和误报
    HIGH("高精度", 52, 0.0018f, 500L, 2000L, 24),
    BALANCED("均衡", 70, 0.0035f, 320L, 1200L, 16),
    LOW("省电", 90, 0.0065f, 200L, 700L, 8)
}
