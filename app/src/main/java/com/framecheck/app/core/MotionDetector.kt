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
            // 不调用 reset()：切档时保留已有追踪，避免画面瞬间清空
            field = value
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
    private var fillFrames = 0

    private var labelMap: IntArray = IntArray(0)
    private var mask: ByteArray = ByteArray(0)
    private var parent: IntArray = IntArray(0)

    private val tracks = ArrayList<Track>()
    private var nextId = 1

    // 至少连续出现 2 帧才显示，过滤单帧噪点与拖尾
    private val minHitFrames = 2

    fun reset() {
        tracks.clear()
        initialized = false
        fillFrames = 0
        frameIndex = 0
        nextId = 1
    }

    fun trackCount(): Int = tracks.size

    fun activeTracks(nowMs: Long): List<Track> {
        val out = ArrayList<Track>(tracks.size)
        for (t in tracks) {
            // 必须真的移动过至少一次（位移超过阈值），否则只是噪点抖动
            val everMoved = t.lastMoveFrame > t.age
            if (t.hitCount >= minHitFrames && everMoved && isActive(t, nowMs)) {
                // 拷贝快照，避免跨线程读取时 Rect 被下一帧修改
                out.add(
                    Track(
                        id = t.id,
                        rect = Rect(t.rect),
                        lastSeenFrame = t.lastSeenFrame,
                        lastMoveFrame = t.lastMoveFrame,
                        age = t.age,
                        hitCount = t.hitCount,
                        lastSeenAt = t.lastSeenAt,
                        lastMoveAt = t.lastMoveAt,
                        rawCx = t.rawCx,
                        rawCy = t.rawCy
                    )
                )
            }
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

        // 前两帧只填历史缓冲，不做差分，避免 prev2 全零造成的整屏误报
        if (fillFrames < 2) {
            fillFrames++
            initialized = true
            advance()
            return emptyList()
        }

        val thr = (profile.diffThreshold / sensitivity).toInt().coerceIn(4, 90)
        // minArea：最少变化像素数。按总像素比例算，但不低于 4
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

        // 全图先清零，避免 ROI 外残留上一帧的旧标记
        java.util.Arrays.fill(mask, 0)
        for (y in y0 until y1) {
            val row = y * w
            for (x in x0 until x1) {
                val idx = row + x
                if (mask[idx].toInt() != 0) continue
                val vc = (c[idx].toInt() and 0xFF) - offset
                val d1 = abs(vc - (p[idx].toInt() and 0xFF))
                if (d1 < thr) continue
                val d2 = abs(vc - (p2[idx].toInt() and 0xFF))
                if (d2 >= thr2) mask[idx] = 1
            }
        }
    }

    private class Region(val l: Int, val t: Int, val r: Int, val b: Int, val area: Int) {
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
        val maxBoxArea = w.toLong() * h * 0.55f
        for (i in 1..count) {
            if (!seen[i] || area[i] < 2) continue
            var l = minX[i]
            var t = minY[i]
            var r = maxX[i] + 1
            var b = maxY[i] + 1
            val bw = (r - l).toLong()
            val bh = (b - t).toLong()
            if (bw * bh > maxBoxArea) continue
            // 至少在某个方向上有一定尺寸，避免单像素噪点
            if (bw <= 1 && bh <= 1) continue
            // 填充密度过滤：稀疏的零星点（如草叶尖抖动）丢弃
            val fill = area[i].toFloat() / (bw * bh).toFloat()
            if (bw * bh >= 24 && fill < 0.12f) continue
            l = max(0, l - 1)
            t = max(0, t - 1)
            r = min(w, r + 1)
            b = min(h, b + 1)
            out.add(Region(l, t, r, b, area[i]))
        }
        out.sortByDescending { it.area }
        return mergeNearby(out)
    }

    /**
     * 合并碎块，最终目标是“一个物体一个框”。
     *
     * 分两步：
     * 1. 邻近合并：间隙放大到画面宽度的 4%，把同一物体被打散的器官粘起来。
     * 2. 包含吞并：小框中心落在某个大框内部，或与大框重叠超过一半，直接并入大框。
     *    帧差经常把物体内部的纹理单独打成小块，这一步能吃掉绝大部分小框。
     */
    private fun mergeNearby(input: List<Region>): List<Region> {
        if (input.size <= 1) return input

        // 第一步：邻近合并
        val gap = max(4, (w * 0.04f).toInt())
        var list = input.toMutableList()
        var merged = true
        var guard = 0
        while (merged && guard++ < 12) {
            merged = false
            outer@ for (i in list.indices) {
                for (j in i + 1 until list.size) {
                    val a = list[i]
                    val b = list[j]
                    if (a.r + gap < b.l || b.r + gap < a.l) continue
                    if (a.b + gap < b.t || b.b + gap < a.t) continue
                    val nl = min(a.l, b.l)
                    val nt = min(a.t, b.t)
                    val nr = max(a.r, b.r)
                    val nb = max(a.b, b.b)
                    if ((nr - nl).toLong() * (nb - nt) > w.toLong() * h * 0.5f) continue
                    list[i] = Region(nl, nt, nr, nb, a.area + b.area)
                    list.removeAt(j)
                    merged = true
                    break@outer
                }
            }
        }

        // 第二步：按面积从大到小，小框被大框吞并
        list.sortByDescending { it.area }
        val kept = ArrayList<Region>(list.size)
        for (r in list) {
            var absorbed = false
            for (k in kept.indices) {
                val big = kept[k]
                val cx = (r.l + r.r) / 2
                val cy = (r.t + r.b) / 2
                // 中心点落在已有大框内
                val centerInside = cx >= big.l && cx <= big.r && cy >= big.t && cy <= big.b
                // 或者显著重叠
                val ox = min(big.r, r.r) - max(big.l, r.l)
                val oy = min(big.b, r.b) - max(big.t, r.t)
                val overlapBig = if (ox > 0 && oy > 0)
                    (ox.toLong() * oy).toFloat() / (r.r - r.l).toFloat() / (r.b - r.t).toFloat()
                else 0f
                if (centerInside || overlapBig > 0.55f) {
                    val nl = min(big.l, r.l)
                    val nt = min(big.t, r.t)
                    val nr = max(big.r, r.r)
                    val nb = max(big.b, r.b)
                    if ((nr - nl).toLong() * (nb - nt) <= w.toLong() * h * 0.55f) {
                        kept[k] = Region(nl, nt, nr, nb, big.area + r.area)
                        absorbed = true
                        break
                    }
                }
            }
            if (!absorbed) kept.add(r)
        }
        kept.sortByDescending { it.area }
        return kept
    }

    private class Match(val ti: Int, val ri: Int, val score: Float)

    private fun updateTracks(regions: List<Region>, nowMs: Long, minArea: Int) {
        val p = profile
        val used = BooleanArray(regions.size)
        val matched = BooleanArray(tracks.size)
        // 放宽匹配距离，避免快速移动的目标每帧都被当成新目标
        val maxDist = max(24f, w * 0.75f)
        val pairs = ArrayList<Match>()

        for (ti in tracks.indices) {
            val tr = tracks[ti]
            for (ri in regions.indices) {
                val rg = regions[ri]
                val iou = iouRegion(tr.rect, rg)
                val dx = tr.rect.centerX() - rg.cx
                val dy = tr.rect.centerY() - rg.cy
                val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                if (iou > 0.02f || dist < maxDist) {
                    val score = iou * 2f + (1f - (dist / maxDist)).coerceIn(0f, 1f)
                    pairs.add(Match(ti, ri, score))
                }
            }
        }
        pairs.sortByDescending { it.score }

        val smooth = 0.55f
        // 位移阈值：画面宽度的 1%，且不小于 2px。
        // 直接用目标上一帧的真实位置比较，不能用平滑后的框，否则会一直误判“在动”。
        val moveThreshold = max(2.0f, w * 0.01f)

        for (m in pairs) {
            if (matched[m.ti] || used[m.ri]) continue
            val tr = tracks[m.ti]
            val rg = regions[m.ri]
            // 与上一帧记录的原始位置比较
            val dx = abs(rg.cx - tr.rawCx)
            val dy = abs(rg.cy - tr.rawCy)
            if (dx >= moveThreshold || dy >= moveThreshold) {
                tr.lastMoveFrame = frameIndex
                tr.lastMoveAt = nowMs
            }
            tr.rawCx = rg.cx
            tr.rawCy = rg.cy
            tr.rect = Rect(
                (tr.rect.left * (1 - smooth) + rg.l * smooth).toInt(),
                (tr.rect.top * (1 - smooth) + rg.t * smooth).toInt(),
                (tr.rect.right * (1 - smooth) + rg.r * smooth).toInt(),
                (tr.rect.bottom * (1 - smooth) + rg.b * smooth).toInt()
            )
            tr.lastSeenFrame = frameIndex
            tr.lastSeenAt = nowMs
            tr.hitCount++
            matched[m.ti] = true
            used[m.ri] = true
        }

        // 未匹配：按真实时间遗忘，不再用帧数估算
        val it = tracks.iterator()
        while (it.hasNext()) {
            val tr = it.next()
            if (tr.lastSeenFrame == frameIndex) continue
            if (nowMs - tr.lastSeenAt > p.forgetMs) it.remove()
        }

        // 新增目标
        for (ri in regions.indices) {
            if (used[ri]) continue
            if (regions[ri].area < minArea) continue
            if (tracks.size >= p.maxTargets) break
            tracks.add(
                Track(
                    id = nextId++,
                    rect = Rect(regions[ri].l, regions[ri].t, regions[ri].r, regions[ri].b),
                    lastSeenFrame = frameIndex,
                    lastMoveFrame = frameIndex,
                    age = frameIndex,
                    hitCount = 1,
                    lastSeenAt = nowMs,
                    lastMoveAt = nowMs,
                    rawCx = regions[ri].cx,
                    rawCy = regions[ri].cy
                )
            )
        }
    }

    private fun iouRegion(a: Rect, b: Region): Float {
        val l = max(a.left, b.l)
        val t = max(a.top, b.t)
        val r = min(a.right, b.r)
        val bo = min(a.bottom, b.b)
        if (r <= l || bo <= t) return 0f
        val inter = (r - l).toLong() * (bo - t)
        val union = a.width().toLong() * a.height() +
            (b.r - b.l).toLong() * (b.b - b.t) - inter
        return if (union <= 0) 0f else inter.toFloat() / union
    }

    private fun movementRegion(a: Rect, b: Region): Float {
        val dx = abs((a.centerX() - b.cx))
        val dy = abs((a.centerY() - b.cy))
        val dw = abs((a.width() - (b.r - b.l)).toFloat()) * 0.5f
        val dh = abs((a.height() - (b.b - b.t)).toFloat()) * 0.5f
        return max(max(dx, dy), max(dw, dh))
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
        return nowMs - tr.lastMoveAt <= profile.holdMs
    }
}
