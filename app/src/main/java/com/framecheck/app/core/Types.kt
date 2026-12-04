package com.framecheck.app.core

import android.graphics.Rect

/** 一个被追踪的目标。坐标单位为“输入帧像素”。 */
class Track(
    val id: Int,
    var rect: Rect,
    var lastSeenFrame: Int,
    var lastMoveFrame: Int,
    var age: Int,
    var hitCount: Int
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
    HIGH("高精度", 14, 0.00035f, 900L, 2600L, 24),
    BALANCED("均衡", 22, 0.0008f, 500L, 1400L, 16),
    LOW("省电", 34, 0.0016f, 300L, 900L, 8)
}
