package com.framecheck.app.core

import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 帧差 + 背景抑制 + 连通域 + 多目标追踪。
 *
 * 输入是已缩放的小尺寸灰度帧（如 320x180），输出 Track 使用小图坐标，
 * 由上层映射回屏幕。
 *
 * 关键设计：
 * 1. 三帧差分：要求当前帧同时与上帧、上上帧都有差异，镜头缓慢平移不会整屏报。
 * 2. 全局亮度补偿：采样均值差作为偏移，抵消画面整体明暗跳变。
 * 3. 连通域用并查集 Two-Pass，兼顾多目标与合并。
 * 4. 追踪用 IoU + 中心距贪心匹配，平滑更新框位置。
 * 5. 静止判定：相邻帧位置变化小于阈值则不计“移动”，累计超时即视为静止。
 */
class MotionDetector {

    var profile: Profile = Profile.BALANCED
        set(value) {
            field = value
            reset()
        }

    /** 灵敏度 0.5f ~ 2.0f，1.0 为标准；值越大越灵敏 */
    var sensitivity: Float = 1f

    /** 检测范围（比例 0~1），用来排除状态栏、导航条、自家界面 */
    var roiLeft = 0f
    var roiTop = 0f
    var roiRight = 1f
    var roiBottom = 1f

    private var w = 0
    private var h = 0

    private var grayA: ByteArray = ByteArray(0)
    private var grayB: ByteArray = ByteArray(0)
    private var grayC: ByteArray = ByteArray(0)

    /** 0=grayA 当前，1=grayB 上一帧，2=grayC 上上帧 */
    private var head = 0
    private var frameIndex = 0
    private var initialized = false

    private var labelMap: IntArray = IntArray(0)
    private var mask: ByteArray = ByteArray(0)
    private var parent: IntArray = IntArray(0)

    private val tracks = ArrayList<Track>()
    private var nextId = 1

    private val minHitFrames = 2

    fun reset() {
        tracks.clear()
        initialized = false
        frameIndex = 0
        nextId = 1
    }

    fun trackCount(): Int = tracks.size

    fun activeTracks(nowMs: Long): List<Track> {
        val out = ArrayList<Track>(tracks.size)
        for (t in tracks) {
            if (t.hitCount >= minHitFrames && isActive(t, nowMs)) out.add(t)
        }
        return out
    }

    private fun cur(): ByteArray = when (head) {
        0 -> grayA
        1 -> grayB
        else -> grayC
    }

    private fun prev(): ByteArray = when (head) {
        0 -> grayC
        1 -> grayA
        else -> grayB
    }

    private fun prev2(): ByteArray = when (head) {
        0 -> grayB
        1 -> grayC
        else -> grayA
    }

    /**
     * 处理一帧灰度数据并返回当前活跃目标。
     * @param lum 长度应为 width*height 的灰度（Y）字节
     */
    fun process(lum: ByteArray, width: Int, height: Int, nowMs: Long): List<Track> {
        if (width != w || height != h) {
            w = width
            h = height
            val n = w * h
            grayA = ByteArray(n)
            grayB = ByteArray(n)
            grayC = ByteArray(n)
            mask = ByteArray(n)
            labelMap = IntArray(n)
            parent = IntArray(n + 1)
            head = 0
            reset()
        }
        val n = w * h
        if (lum.size < n) return emptyList()

        System.arraycopy(lum, 0, cur(), 0, n)
        frameIndex++

        if (!initialized) {
            initialized = true
            advance()
            return emptyList()
        }

        val thr = (profile.diffThreshold / sensitivity).toInt().coerceIn(4, 90)
        val minArea = max(4, (w * h * profile.minAreaRatio / sensitivity).toInt())

        buildMask(thr)
        val regions = findRegions()
        updateTracks(regions, nowMs, minArea)
        advance()

        return activeTracks(nowMs)
    }

    private fun advance() {
        head = (head + 1) % 3
    }

    /** 二值化：三帧差分 + 亮度补偿 */
    private fun buildMask(thr: Int) {
        val c = cur()
        val p = prev()
        val p2 = prev2()
        val n = w * h

        var offset = 0
        run {
            var sum = 0
            var cnt = 0
            var i = 0
            while (i < n) {
                sum += (c[i].toInt() and 0xFF) - (p[i].toInt() and 0xFF)
                cnt++
                i += 17
            }
            if (cnt > 0) offset = sum / cnt
        }

        val x0 = (w * roiLeft).toInt().coerceIn(0, w - 1)
        val x1 = (w * roiRight).toInt().coerceIn(x0 + 1, w)
        val y0 = (h * roiTop).toInt().coerceIn(0, h - 1)
        val y1 = (h * roiBottom).toInt().coerceIn(y0 + 1, h)
        val thr2 = (thr * 0.55f).toInt()

        for (y in 0 until h) {
            val row = y * w
            if (y < y0 || y >= y1) {
                java.util.Arrays.fill(mask, row, row + w, 0)
                continue
            }
            for (x in 0 until w) {
                val idx = row + x
                if (x < x0 || x >= x1) {
                    mask[idx] = 0
                    continue
                }
                val vc = (c[idx].toInt() and 0xFF) - offset
                val d1 = abs(vc - (p[idx].toInt() and 0xFF))
                if (d1 < thr) {
                    mask[idx] = 0
                } else {
                    val d2 = abs(vc - (p2[idx].toInt() and 0xFF))
                    mask[idx] = if (d2 >= thr2) 1 else 0
                }
            }
        }
    }

    private class Region(val l: Int, val t: Int, val r: Int, val b: Int, val area: Int) {
        val rect: Rect get() = Rect(l, t, r, b)
        val cx: Float get() = (l + r) * 0.5f
        val cy: Float get() = (t + b) * 0.5f
    }

    private fun find(a: Int): Int {
        var x = a
        while (parent[x] != x) {
            parent[x] = parent[parent[x]]
            x = parent[x]
        }
        return x
    }

    private fun union(a: Int, b: Int) {
        val ra = find(a)
        val rb = find(b)
        if (ra != rb) {
            if (ra < rb) parent[rb] = ra else parent[ra] = rb
        }
    }

    private fun findRegions(): List<Region> {
        val n = w * h
        java.util.Arrays.fill(labelMap, 0)

        var count = 0
        parent[0] = 0

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                if (mask[idx].toInt() == 0) continue
                val left = if (x > 0) labelMap[idx - 1] else 0
                val up = if (y > 0) labelMap[idx - w] else 0
                when {
                    left == 0 && up == 0 -> {
                        count++
                        if (count > n) return emptyList()
                        parent[count] = count
                        labelMap[idx] = count
                    }
                    left != 0 && up == 0 -> labelMap[idx] = left
                    left == 0 && up != 0 -> labelMap[idx] = up
                    else -> {
                        labelMap[idx] = min(left, up)
                        if (left != up) union(left, up)
                    }
                }
            }
        }
        if (count == 0) return emptyList()

        val minX = IntArray(count + 1) { Int.MAX_VALUE }
        val minY = IntArray(count + 1) { Int.MAX_VALUE }
        val maxX = IntArray(count + 1) { Int.MIN_VALUE }
        val maxY = IntArray(count + 1) { Int.MIN_VALUE }
        val area = IntArray(count + 1)
        val seen = BooleanArray(count + 1)

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val lv = labelMap[row + x]
                if (lv == 0) continue
                val root = find(lv)
                if (x < minX[root]) minX[root] = x
                if (x > maxX[root]) maxX[root] = x
                if (y < minY[root]) minY[root] = y
                if (y > maxY[root]) maxY[root] = y
                area[root]++
                seen[root] = true
            }
        }

        val out = ArrayList<Region>()
        val maxBoxArea = w.toLong() * h * 0.45f
        for (i in 1..count) {
            if (!seen[i] || area[i] < 2) continue
            var l = minX[i]
            var t = minY[i]
            var r = maxX[i] + 1
            var b = maxY[i] + 1
            val bw = (r - l).toLong()
            val bh = (b - t).toLong()
            if (bw * bh > maxBoxArea) continue
            if (bw < 2 && bh < 2) continue
            l = max(0, l - 1)
            t = max(0, t - 1)
            r = min(w, r + 1)
            b = min(h, b + 1)
            out.add(Region(l, t, r, b, area[i]))
        }
        out.sortByDescending { it.area }
        return out
    }

    private class Match(val ti: Int, val ri: Int, val score: Float)

    private fun updateTracks(regions: List<Region>, nowMs: Long, minArea: Int) {
        val p = profile
        val used = BooleanArray(regions.size)
        val matched = BooleanArray(tracks.size)
        val maxDist = max(12f, w * 0.35f)
        val pairs = ArrayList<Match>()

        for (ti in tracks.indices) {
            val tr = tracks[ti]
            for (ri in regions.indices) {
                if (regions[ri].area < minArea) continue
                val rg = regions[ri]
                val iou = iou(tr.rect, rg.rect)
                val dx = tr.rect.centerX() - rg.cx
                val dy = tr.rect.centerY() - rg.cy
                val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                if (iou > 0.04f || dist < maxDist) {
                    val score = iou * 2f + (1f - (dist / maxDist)).coerceIn(0f, 1f)
                    pairs.add(Match(ti, ri, score))
                }
            }
        }
        pairs.sortByDescending { it.score }

        val smooth = 0.55f
        val moveThreshold = max(1.5f, w * 0.005f)

        for (m in pairs) {
            if (matched[m.ti] || used[m.ri]) continue
            val tr = tracks[m.ti]
            val rg = regions[m.ri]
            if (movement(tr.rect, rg.rect) >= moveThreshold) tr.lastMoveFrame = frameIndex
            tr.rect = Rect(
                (tr.rect.left * (1 - smooth) + rg.rect.left * smooth).toInt(),
                (tr.rect.top * (1 - smooth) + rg.rect.top * smooth).toInt(),
                (tr.rect.right * (1 - smooth) + rg.rect.right * smooth).toInt(),
                (tr.rect.bottom * (1 - smooth) + rg.rect.bottom * smooth).toInt()
            )
            tr.lastSeenFrame = frameIndex
            tr.hitCount++
            matched[m.ti] = true
            used[m.ri] = true
        }

        // 未匹配：超过遗忘时间则移除
        val forgetFrames = (p.forgetMs / 33L).coerceAtLeast(3L)
        val it = tracks.iterator()
        while (it.hasNext()) {
            val tr = it.next()
            if (tr.lastSeenFrame == frameIndex) continue
            if ((frameIndex - tr.lastSeenFrame).toLong() > forgetFrames) it.remove()
        }

        // 新增目标
        for (ri in regions.indices) {
            if (used[ri]) continue
            if (regions[ri].area < minArea) continue
            if (tracks.size >= p.maxTargets) break
            tracks.add(
                Track(
                    id = nextId++,
                    rect = regions[ri].rect,
                    lastSeenFrame = frameIndex,
                    lastMoveFrame = frameIndex,
                    age = frameIndex,
                    hitCount = 1
                )
            )
        }
    }

    private fun movement(a: Rect, b: Rect): Float {
        val dx = abs((a.centerX() - b.centerX()).toFloat())
        val dy = abs((a.centerY() - b.centerY()).toFloat())
        val dw = abs((a.width() - b.width()).toFloat()) * 0.5f
        val dh = abs((a.height() - b.height()).toFloat()) * 0.5f
        return max(max(dx, dy), max(dw, dh))
    }

    private fun iou(a: Rect, b: Rect): Float {
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = min(a.right, b.right)
        val bo = min(a.bottom, b.bottom)
        if (r <= l || bo <= t) return 0f
        val inter = (r - l).toLong() * (bo - t)
        val union = a.width().toLong() * a.height() + b.width().toLong() * b.height() - inter
        return if (union <= 0) 0f else inter.toFloat() / union
    }

    /** 目标是否还在“活跃”状态（决定是否画线画框） */
    fun isActive(tr: Track, nowMs: Long): Boolean {
        val idleFrames = frameIndex - tr.lastMoveFrame
        return idleFrames * 33L <= profile.holdMs
    }
}
