package com.framecheck.app.capture

import android.graphics.PointF
import android.graphics.Rect
import com.framecheck.app.core.OverlayShape
import com.framecheck.app.core.Track

/**
 * 把小图坐标的 Track 映射为屏幕像素坐标的 OverlayShape。
 * 拉线起点固定在屏幕顶部水平居中，稍微下移一点，避开摄像头挖孔。
 */
object DetectionBusBridge {

    /** 拉线原点距顶部的高度占比（相对屏幕高度） */
    @Volatile var originTopRatio: Float = 0.08f

    /** 拉线原点水平位置（屏幕宽度比例） */
    @Volatile var originXRatio: Float = 0.5f

    /** 状态栏高度（像素），由服务写入，避免线条钻进状态栏 */
    @Volatile var statusBarHeight: Int = 0

    fun toShapes(tracks: List<Track>, srcW: Int, srcH: Int, screenW: Int, screenH: Int): List<OverlayShape> {
        if (screenW <= 0 || screenH <= 0 || srcW <= 0 || srcH <= 0) return emptyList()
        val sx = screenW.toFloat() / srcW
        val sy = screenH.toFloat() / srcH

        // 原点既要按比例，也要保证在状态栏下方
        val rawY = screenH * originTopRatio
        val originY = if (statusBarHeight > 0) maxOf(rawY, statusBarHeight + 8f) else rawY
        val origin = PointF(screenW * originXRatio, originY)

        val out = ArrayList<OverlayShape>(tracks.size)
        for (t in tracks) {
            val r = t.rect
            var l = (r.left * sx).toInt().coerceIn(0, screenW - 1)
            var tp = (r.top * sy).toInt().coerceIn(0, screenH - 1)
            var rt = (r.right * sx).toInt().coerceIn(l + 1, screenW)
            var bt = (r.bottom * sy).toInt().coerceIn(tp + 1, screenH)
            if (rt - l < 3 || bt - tp < 3) continue

            // 过于贴近屏幕边缘的框通常是采集边界伪影，丢弃
            if (l <= 1 && tp <= 1) continue

            val box = Rect(l, tp, rt, bt)
            val fresh = t.hitCount <= 3
            // 线接到框的上边中点，视觉上更像示例图（线从上方牵下来）
            val anchor = PointF(box.centerX().toFloat(), box.top.toFloat())
            out.add(OverlayShape(t.id, box, PointF(origin.x, origin.y), anchor, fresh))
        }
        return out
    }
}
