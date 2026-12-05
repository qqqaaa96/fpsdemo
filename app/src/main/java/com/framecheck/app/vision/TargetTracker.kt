package com.framecheck.app.vision

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max

/** 被跟踪的目标（屏幕像素坐标） */
class VisionTrack(
    val id: Int,
    var box: RectF,
    var vx: Float = 0f,
    var vy: Float = 0f,
    var lastSeenAt: Long = 0L,
    var hits: Int = 0,
    /** 本轮未被模型命中，靠预测维持 */
    var predicted: Boolean = false
)

/**
 * 跨帧跟踪器。
 *
 * 解决两个问题：
 * 1. 模型漏检：上一帧有人、这一帧没检出，靠速度预测补上，避免框闪烁。
 * 2. 稳定 id：同一个目标多帧连续，保持编号不变。
 *
 * 用简单的匀速模型 + IoU/距离贪婪匹配，足够手机实时使用。
 */
class TargetTracker(
    /** 目标多少毫秒未再被检测到就丢弃 */
    private val forgetMs: Long = 700L,
    /** 预测补帧最多持续多久（超过就不再预测，避免框飘到天上） */
    private val maxPredictMs: Long = 320L,
    /** 匹配的最大中心距离（像素） */
    private val maxMatchDist: Float = 220f
) {

    private val tracks = ArrayList<VisionTrack>()
    private var nextId = 1

    fun reset() {
        tracks.clear()
        nextId = 1
    }

    fun active(): List<VisionTrack> = tracks

    /**
     * 用本帧检测结果更新跟踪。
     * @param dets 屏幕坐标下的检测框
     */
    fun update(dets: List<RectF>, nowMs: Long, screenW: Int, screenH: Int) {
        val n = tracks.size
        val m = dets.size
        val usedDet = BooleanArray(m)
        val matchedTrack = BooleanArray(n)

        class Pair(val ti: Int, val di: Int, val score: Float)
        val pairs = ArrayList<Pair>()

        for (ti in 0 until n) {
            val tr = tracks[ti]
            // 预测当前位置，用于与检测框比较
            val dtMs = (nowMs - tr.lastSeenAt).coerceAtLeast(0L)
            val predX = tr.box.centerX() + tr.vx * dtMs
            val predY = tr.box.centerY() + tr.vy * dtMs

            for (di in 0 until m) {
                val d = dets[di]
                val dx = d.centerX() - predX
                val dy = d.centerY() - predY
                val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                val iou = iou(tr.box, d)
                if (iou > 0.05f || dist < maxMatchDist) {
                    val score = iou * 2f + (1f - (dist / maxMatchDist)).coerceIn(0f, 1f)
                    pairs.add(Pair(ti, di, score))
                }
            }
        }
        pairs.sortByDescending { it.score }

        for (p in pairs) {
            if (matchedTrack[p.ti] || usedDet[p.di]) continue
            val tr = tracks[p.ti]
            val d = dets[p.di]

            val dt = (nowMs - tr.lastSeenAt).coerceAtLeast(1L).toFloat()
            val nvx = (d.centerX() - tr.box.centerX()) / dt
            val nvy = (d.centerY() - tr.box.centerY()) / dt
            // 速度平滑，避免抽帧
            tr.vx = tr.vx * 0.5f + nvx * 0.5f
            tr.vy = tr.vy * 0.5f + nvy * 0.5f

            tr.box = RectF(d)
            tr.lastSeenAt = nowMs
            tr.hits++
            tr.predicted = false
            matchedTrack[p.ti] = true
            usedDet[p.di] = true
        }

        // 未命中的旧目标：先靠预测维持一小段时间，再丢弃
        val it = tracks.iterator()
        while (it.hasNext()) {
            val tr = it.next()
            if (tr.lastSeenAt == nowMs) continue
            val idle = nowMs - tr.lastSeenAt
            if (idle > forgetMs) {
                it.remove()
            } else if (idle <= maxPredictMs && (tr.vx != 0f || tr.vy != 0f)) {
                // 预测推进
                val step = dtSince(tr.lastSeenAt, nowMs)
                val nx = tr.box.centerX() + tr.vx * step
                val ny = tr.box.centerY() + tr.vy * step
                val w = tr.box.width()
                val h = tr.box.height()
                tr.box = RectF(nx - w / 2, ny - h / 2, nx + w / 2, ny + h / 2)
                clampToScreen(tr.box, screenW, screenH)
                tr.lastSeenAt = nowMs
                tr.predicted = true
            }
        }

        // 新目标
        for (di in 0 until m) {
            if (usedDet[di]) continue
            val d = dets[di]
            if (d.width() < 4f || d.height() < 4f) continue
            tracks.add(
                VisionTrack(
                    id = nextId++,
                    box = RectF(d),
                    lastSeenAt = nowMs,
                    hits = 1,
                    predicted = false
                )
            )
        }

        // 防止无限增长
        if (tracks.size > 40) {
            tracks.sortByDescending { it.hits }
            while (tracks.size > 40) tracks.removeAt(tracks.size - 1)
        }
    }

    private var lastStepAt = 0L
    private fun dtSince(from: Long, now: Long): Float {
        val d = (now - from).coerceIn(1L, 100L).toFloat()
        return d
    }

    private fun clampToScreen(r: RectF, sw: Int, sh: Int) {
        if (sw <= 0 || sh <= 0) return
        val dx = when {
            r.left < 0 -> -r.left
            r.right > sw -> sw - r.right
            else -> 0f
        }
        val dy = when {
            r.top < 0 -> -r.top
            r.bottom > sh -> sh - r.bottom
            else -> 0f
        }
        if (dx != 0f || dy != 0f) r.offset(dx, dy)
    }

    private fun iou(a: RectF, b: RectF): Float {
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = minOf(a.right, b.right)
        val bo = minOf(a.bottom, b.bottom)
        if (r <= l || bo <= t) return 0f
        val inter = (r - l) * (bo - t)
        val union = a.width() * a.height() + b.width() * b.height() - inter
        return if (union <= 0f) 0f else inter / union
    }
}
