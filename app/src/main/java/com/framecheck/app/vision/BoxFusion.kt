package com.framecheck.app.vision

import android.graphics.RectF
import kotlin.math.max
import kotlin.math.min

/**
 * 多模型结果融合。
 *
 * 两个模型各自输出一批框，直接叠加会出现重叠的双框。
 * 这里把“同一目标”的框合并成一个，不同目标则都保留。
 *
 * 合并规则（按 IoU 分级）：
 *  - IoU >= 0.55：几乎同一目标 → 合并为并集框（框更完整），置信度取高
 *  - 0.25 <= IoU < 0.55：部分重叠 → 保留面积大的那个
 *  - IoU < 0.25：不同目标 → 都保留
 */
object BoxFusion {

    /** 一个待融合的框 */
    class Item(
        val rect: RectF,
        val score: Float,
        val isPerson: Boolean,
        /** 来源模型标识，调试用 */
        val from: String = ""
    )

    private const val MERGE_IOU = 0.55f
    private const val DROP_IOU = 0.25f

    /**
     * 融合多组检测结果。
     * @param groups 每个模型的框列表
     */
    fun fuse(groups: List<List<Item>>): List<Item> {
        val all = ArrayList<Item>()
        for (g in groups) {
            for (it in g) {
                if (it.rect.width() < 4f || it.rect.height() < 4f) continue
                all.add(it)
            }
        }
        if (all.size <= 1) return all

        // 按面积从大到小处理：大框优先占位，小框跟它比
        all.sortByDescending { it.rect.width() * it.rect.height() }

        val kept = ArrayList<Item>()
        for (item in all) {
            var mergedInto = -1
            var drop = false

            for (i in kept.indices) {
                val k = kept[i]
                val ov = iou(item.rect, k.rect)
                if (ov >= MERGE_IOU) {
                    // 同一目标：取并集，置信度取高，person 标记取或
                    kept[i] = Item(
                        union(item.rect, k.rect),
                        max(item.score, k.score),
                        item.isPerson || k.isPerson,
                        k.from
                    )
                    mergedInto = i
                    break
                } else if (ov >= DROP_IOU) {
                    // 部分重叠：保留大的（当前 k 已在 kept 且更大）
                    drop = true
                    break
                }
            }

            if (mergedInto >= 0) continue
            if (drop) continue
            kept.add(item)
        }

        kept.sortByDescending { it.score }
        return kept
    }

    private fun iou(a: RectF, b: RectF): Float {
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = min(a.right, b.right)
        val bo = min(a.bottom, b.bottom)
        if (r <= l || bo <= t) return 0f
        val inter = (r - l) * (bo - t)
        val areaA = a.width() * a.height()
        val areaB = b.width() * b.height()
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    private fun union(a: RectF, b: RectF): RectF = RectF(
        min(a.left, b.left),
        min(a.top, b.top),
        max(a.right, b.right),
        max(a.bottom, b.bottom)
    )
}
