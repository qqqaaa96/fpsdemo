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

    /** 拉线原点距顶部的高度占比 */
    @Volatile var originTopRatio: Float = 0.055f

    /** 拉线原点水平位置（屏幕宽度比例） */
    @Volatile var originXRatio: Float = 0.5f

    fun toShapes(tracks: List<Track>, srcW: Int, srcH: Int, screenW: Int, screenH: Int): List<OverlayShape> {
        if (screenW <= 0 || screenH <= 0 || srcW <= 0 || srcH <= 0) return emptyList()
        val sx = screenW.toFloat() / srcW
        val sy = screenH.toFloat() / srcH
        val origin = PointF(screenW * originXRatio, screenH * originTopRatio)
        val out = ArrayList<OverlayShape>(tracks.size)
        for (t in tracks) {
            val r = t.rect
            val box = Rect(
                (r.left * sx).toInt().coerceIn(0, screenW - 1),
                (r.top * sy).toInt().coerceIn(0, screenH - 1),
                (r.right * sx).toInt().coerceIn(1, screenW),
                (r.bottom * sy).toInt().coerceIn(1, screenH)
            )
            if (box.width() < 6 || box.height() < 6) continue
            val fresh = t.hitCount <= 3
            out.add(OverlayShape(t.id, box, PointF(origin.x, origin.y), PointF(box.centerX().toFloat(), box.centerY().toFloat()), fresh))
        }
        return out
    }
}
