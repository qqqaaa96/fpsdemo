package com.framecheck.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/** 一个检测结果，坐标已归一化到 0~1 */
class Detection(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val score: Float,
    val classId: Int,
    val label: String
) {
    val rect: RectF get() = RectF(left, top, right, bottom)
}

/**
 * 轻量目标检测：加载 TFLite 模型做推理。
 *
 * 自动适配两种常见导出格式：
 *  1. YOLOv8 TFLite：单输出 [1, 4+nc, N]
 *  2. SSD / TF Object Detection API：box[1,N,4] + score[1,N,C]
 *
 * 输出坐标统一为 0~1 比例，调用方自行映射到屏幕。
 */
class YoloDetector(
    private val context: Context,
    private val modelAsset: String = "model.tflite",
    private val labelAsset: String = "labels.txt",
    var scoreThreshold: Float = 0.35f,
    var iouThreshold: Float = 0.45f,
    /**
     * 只保留这些类别，null 表示全部保留。
     * 默认 null：不按名字过滤，因为自训练模型的类别名不可预知（如 enemy/player/队友）。
     * 需要只保留某类时再赋值。
     */
    var keepLabels: Set<String>? = null,
    /**
     * 宽松标签模式：为 true 时即使类别名对不上也保留所有检测。
     * 用于自训练模型——它是为目标专门训的，认出来的就是目标。
     */
    var relaxedLabels: Boolean = false
) {

    private var interpreter: Interpreter? = null
    private var nnApi: NnApiDelegate? = null
    /** 实际使用的后端，用于界面展示 */
    var backend: String = ""
        private set
    /** 输入布局描述，用于界面诊断 */
    var inputLayout: String = ""
        private set
    private var labels: List<String> = emptyList()

    private var inputW = 640
    private var inputH = 640
    private var isQuantized = false
    private var isSsd = false

    /**
     * 输入布局：true = NCHW [1,3,H,W]，false = NHWC [1,H,W,3]
     * 自动从输入张量形状判断，两种模型都能跑。
     */
    private var isNchw = false

    var ready = false
        private set
    var loadError: String? = null
        private set

    fun load(): Boolean {
        return try {
            labels = readLabels()
            val model = loadModelFile()

            // 依次尝试：GPU → NNAPI → CPU
            // float16 模型必须靠 GPU delegate，CPU 内置内核不支持 fp16 卷积
            var itp: Interpreter? = null
            val errors = StringBuilder()

            // 说明：float16 模型在 Android CPU/NNAPI 上无法运行（conv 内核只支持 fp32/int8）。
            // 因此这里不再尝试 GPU，直接走 NNAPI / CPU，配合 int8 或 float32 模型使用。
            // 如果你的模型是 float16，请换成 yolov8n_full_integer_quant.tflite。

            // 1) NNAPI
            if (itp == null) {
                runCatching {
                    val nnOpts = Interpreter.Options().apply {
                        numThreads = 4
                        val delegate = NnApiDelegate()
                        nnApi = delegate
                        addDelegate(delegate)
                    }
                    itp = Interpreter(model, nnOpts)
                }.onFailure { errors.append("NNAPI: ").append(it.message ?: it.javaClass.simpleName).append(" | ") }
                if (itp == null) {
                    runCatching { nnApi?.close() }
                    nnApi = null
                }
            }

            // 2) 纯 CPU（仅 float32 / int8 模型能跑）
            if (itp == null) {
                runCatching {
                    itp = Interpreter(model, Interpreter.Options().apply { numThreads = 4 })
                }.onFailure { errors.append("CPU: ").append(it.message ?: it.javaClass.simpleName).append(" | ") }
            }

            val engine = itp ?: throw IllegalStateException(
                "模型无法运行。如果模型是 float16，请换成 int8 版（yolov8n_full_integer_quant.tflite）。\n" + errors.toString()
            )
            interpreter = engine

            val inShape = engine.getInputTensor(0).shape()
            // 自动识别布局：
            //   NHWC [1,H,W,3] → inShape[1]=H, inShape[2]=W, inShape[3]=3
            //   NCHW [1,3,H,W] → inShape[1]=3, inShape[2]=H, inShape[3]=W
            if (inShape.size == 4) {
                // NHWC: [1,H,W,3] → 最后一维是通道数 3
                // NCHW: [1,3,H,W] → 第二维是通道数 3
                if (inShape[3] == 3) {
                    isNchw = false
                    inputH = inShape[1]
                    inputW = inShape[2]
                } else if (inShape[1] == 3) {
                    isNchw = true
                    inputH = inShape[2]
                    inputW = inShape[3]
                } else {
                    // 都不是 3，退而求其次按 NHWC 处理
                    isNchw = false
                    inputH = inShape[1]
                    inputW = inShape[2]
                }
            } else if (inShape.size == 3) {
                inputH = inShape[1]
                inputW = inShape[2]
            }
            if (inputW <= 0) inputW = 640
            if (inputH <= 0) inputH = 640
            inputLayout = if (isNchw) "NCHW" else "NHWC"

            val dt = engine.getInputTensor(0).dataType()
            backend = if (nnApi != null) "NNAPI" else "CPU"
            isQuantized = dt == DataType.UINT8 || dt == DataType.INT8
            isSsd = engine.outputTensorCount >= 2

            ready = true
            true
        } catch (t: Throwable) {
            loadError = t.javaClass.simpleName + ": " + (t.message ?: "")
            ready = false
            false
        }
    }

    private fun readLabels(): List<String> = runCatching {
        context.assets.open(labelAsset).bufferedReader().useLines { seq ->
            seq.map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }
    }.getOrElse { emptyList() }

    /**
     * 加载模型文件。
     *
     * 优先用 openFd + mmap（零拷贝，最省内存）。
     * 如果 asset 被压缩，openFd 会抛异常，此时回退到流式读取，
     * 保证即使打包配置漏了 noCompress 也能正常加载。
     */
    private fun loadModelFile(): MappedByteBuffer {
        // 方案一：直接映射
        runCatching {
            val fd = context.assets.openFd(modelAsset)
            FileInputStream(fd.fileDescriptor).use { stream ->
                return stream.channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    fd.startOffset,
                    fd.declaredLength
                )
            }
        }

        // 方案二：流式读入内存再映射
        val bytes = context.assets.open(modelAsset).use { it.readBytes() }
        if (bytes.isEmpty()) throw IllegalStateException("模型文件为空") 
        val tmp = java.io.File(context.cacheDir, "__model_tmp.tflite")
        if (tmp.exists()) tmp.delete()
        tmp.writeBytes(bytes)
        val raf = java.io.RandomAccessFile(tmp, "r")
        return raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())
    }

    /** 最近一次推理耗时（毫秒），供界面展示 */
    var lastCostMs: Long = 0
        private set

    /** 最近一次推理错误，用于界面诊断 */
    var lastInferError: String = ""
        private set

    /** 最近一次 NMS 前的候选数，用于判断输出是否有效 */
    var lastRawCount: Int = 0
        private set

    /** 本帧所有锚点中的最高置信度，用于判断模型是否真的在推理 */
    var lastMaxScore: Float = 0f
        private set

    fun detect(bitmap: Bitmap): List<Detection> {
        val itp = interpreter ?: return emptyList()
        if (!ready) return emptyList()

        val t0 = System.nanoTime()
        val input = preprocess(bitmap)
        val outputs = allocateOutputs(itp)

        val result = runCatching { itp.runForMultipleInputsOutputs(arrayOf(input), outputs) }
        if (result.isFailure) {
            val e = result.exceptionOrNull()
            lastInferError = (e?.javaClass?.simpleName ?: "Error") + ": " + (e?.message ?: "")
            lastCostMs = 0
            return emptyList()
        }
        lastInferError = ""

        val dets = if (isSsd) parseSsd(outputs) else parseYolo(outputs)
        lastCostMs = (System.nanoTime() - t0) / 1_000_000L
        return dets
    }

    /** 输出缓冲复用，避免每帧重新分配几 MB 造成频繁 GC */
    private var outputCache: HashMap<Int, Any>? = null
    private var outputCacheKey: String = ""

    private fun allocateOutputs(itp: Interpreter): MutableMap<Int, Any> {
        val key = (0 until itp.outputTensorCount).joinToString("/") { i ->
            itp.getOutputTensor(i).shape().joinToString("x")
        }
        val cached = outputCache
        if (cached != null && key == outputCacheKey) return cached

        val map = HashMap<Int, Any>()
        for (i in 0 until itp.outputTensorCount) {
            val shape = itp.getOutputTensor(i).shape()
            val isFloat = itp.getOutputTensor(i).dataType() == DataType.FLOAT32
            if (shape.size < 2) continue
            map[i] = if (isFloat) {
                Array(shape[0]) { Array(shape[1]) { FloatArray(shape.getOrElse(2) { 1 }) } }
            } else {
                Array(shape[0]) { Array(shape[1]) { ByteArray(shape.getOrElse(2) { 1 }) } }
            }
        }
        outputCache = map
        outputCacheKey = key
        return map
    }

    /** letterbox 参数：缩放比 + 左侧/顶部填充量，后处理要用它反算坐标 */
    private var lbScale = 1f
    private var lbPadX = 0f
    private var lbPadY = 0f
    private var srcW = 0
    private var srcH = 0

    private fun preprocess(bitmap: Bitmap): ByteBuffer {
        srcW = bitmap.width
        srcH = bitmap.height

        // letterbox：等比缩放 + 灰色(114)填充，与训练/参考脚本一致。
        // 直接拉伸会导致比例失真、框位置整体偏移。
        val s = minOf(inputW.toFloat() / srcW, inputH.toFloat() / srcH)
        val nw = (srcW * s).toInt().coerceAtLeast(1)
        val nh = (srcH * s).toInt().coerceAtLeast(1)
        lbScale = s
        lbPadX = (inputW - nw) / 2f
        lbPadY = (inputH - nh) / 2f

        val pixels = IntArray(inputW * inputH)
        // 填充背景色 114,114,114（不透明）
        val bg = (0xFF shl 24) or (114 shl 16) or (114 shl 8) or 114
        java.util.Arrays.fill(pixels, bg)

        val scaled = Bitmap.createScaledBitmap(bitmap, nw, nh, true)
        val tmp = IntArray(nw * nh)
        scaled.getPixels(tmp, 0, nw, 0, 0, nw, nh)
        if (scaled !== bitmap) scaled.recycle()

        // 把缩放后的图贴到中心
        val ox = lbPadX.toInt()
        val oy = lbPadY.toInt()
        for (y in 0 until nh) {
            val dstRow = (oy + y) * inputW + ox
            val srcRow = y * nw
            System.arraycopy(tmp, srcRow, pixels, dstRow, nw)
        }

        val count = inputW * inputH

        // 按布局填充：NCHW 先三个通道平面，NHWC 逐像素 RGB 交错
        return if (isQuantized) {
            val buf = ByteBuffer.allocateDirect(count * 3)
            buf.order(ByteOrder.nativeOrder())
            if (isNchw) {
                for (c in 0..2) {
                    val shift = 16 - c * 8
                    for (p in pixels) {
                        buf.put(((p shr shift) and 0xFF).toByte())
                    }
                }
            } else {
                for (p in pixels) {
                    buf.put(((p shr 16) and 0xFF).toByte())
                    buf.put(((p shr 8) and 0xFF).toByte())
                    buf.put((p and 0xFF).toByte())
                }
            }
            buf.rewind()
            buf
        } else {
            val buf = ByteBuffer.allocateDirect(count * 3 * 4)
            buf.order(ByteOrder.nativeOrder())
            if (isNchw) {
                for (c in 0..2) {
                    val shift = 16 - c * 8
                    for (p in pixels) {
                        buf.putFloat(((p shr shift) and 0xFF) / 255f)
                    }
                }
            } else {
                for (p in pixels) {
                    buf.putFloat(((p shr 16) and 0xFF) / 255f)
                    buf.putFloat(((p shr 8) and 0xFF) / 255f)
                    buf.putFloat((p and 0xFF) / 255f)
                }
            }
            buf.rewind()
            buf
        }
    }

    private fun parseYolo(outputs: Map<Int, Any>): List<Detection> {
        @Suppress("UNCHECKED_CAST")
        val raw = outputs[0] as? Array<Array<FloatArray>> ?: return emptyList()
        if (raw.isEmpty()) return emptyList()
        val first = raw[0]
        if (first.isEmpty()) return emptyList()

        // 自动判断输出布局：
        //  [1,84,8400] → first.size=84（通道）, first[0].size=8400（锚点）
        //  [1,8400,84] → first.size=8400, first[0].size=84
        val isTransposed = first.size > first[0].size
        val channelsArr: Array<FloatArray>
        val anchors: Int
        val nc: Int
        if (isTransposed) {
            // 通道数据需要转置成 ch[c][a] 形式
            val rows = first.size          // 8400
            val cols = first[0].size       // 84
            nc = cols - 4
            if (nc <= 0) return emptyList()
            anchors = rows
            val rebuilt = Array(cols) { FloatArray(rows) }
            for (r in 0 until rows) {
                val row = first[r]
                for (c in 0 until cols) {
                    rebuilt[c][r] = row[c]
                }
            }
            channelsArr = rebuilt
        } else {
            channelsArr = first
            nc = first.size - 4
            if (nc <= 0) return emptyList()
            anchors = first[0].size
        }
        val ch = channelsArr

        val cands = ArrayList<Detection>()
        var maxScoreSeen = 0f
        for (a in 0 until anchors) {
            var bestScore = 0f
            var bestCls = -1
            for (c in 0 until nc) {
                val s = ch[4 + c][a]
                if (s > bestScore) {
                    bestScore = s
                    bestCls = c
                }
            }
            if (bestScore > maxScoreSeen) maxScoreSeen = bestScore
            if (bestScore < scoreThreshold || bestCls < 0) continue

            val cx = ch[0][a]
            val cy = ch[1][a]
            val ww = ch[2][a]
            val hh = ch[3][a]

            // 模型输出可能是“归一化 0~1”或“乘过 640 的像素值”两种，统一转换
            val px = if (cx > 2f) cx else cx * inputW
            val py = if (cy > 2f) cy else cy * inputH
            val pw = if (ww > 2f) ww else ww * inputW
            val ph = if (hh > 2f) hh else hh * inputH

            // 去掉 letterbox 填充、除回缩放比，得到原图坐标
            val x1 = (px - pw / 2f - lbPadX) / lbScale
            val y1 = (py - ph / 2f - lbPadY) / lbScale
            val x2 = (px + pw / 2f - lbPadX) / lbScale
            val y2 = (py + ph / 2f - lbPadY) / lbScale

            val sw = if (srcW > 0) srcW.toFloat() else 1f
            val sh = if (srcH > 0) srcH.toFloat() else 1f

            val label = labels.getOrElse(bestCls) { "class$bestCls" }
            val keep = keepLabels
            if (keep != null && label !in keep) continue

            cands.add(
                Detection(
                    (x1 / sw).coerceIn(0f, 1f),
                    (y1 / sh).coerceIn(0f, 1f),
                    (x2 / sw).coerceIn(0f, 1f),
                    (y2 / sh).coerceIn(0f, 1f),
                    bestScore, bestCls, label
                )
            )
        }
        lastRawCount = anchors
        lastMaxScore = maxScoreSeen
        val afterNms = nms(cands)
        return applyGameRules(afterNms)
    }

    /**
     * 游戏场景专用后处理（对齐参考脚本）：
     * 1. 丢弃面积 > 38% 画面的场景级垃圾框
     * 2. 宽屏对局画面：底部 15% 区域里、框高 < 45% 画面的框丢弃（那是自己的手和枪）
     * 3. 方形/竖屏（英雄卡）：多框合并成一个整体框
     */
    private fun applyGameRules(input: List<Detection>): List<Detection> {
        if (input.isEmpty()) return input
        val sw = if (srcW > 0) srcW.toFloat() else return input
        val sh = if (srcH > 0) srcH.toFloat() else return input
        val imgArea = sw * sh

        // 方形/竖屏：当作英雄卡，合并成一个整体
        if (sw / sh < 1.6f) {
            var l = 1f; var t = 1f; var r = 0f; var b = 0f
            var best = 0f; var cls = 0; var label = ""
            for (d in input) {
                if (d.left < l) l = d.left
                if (d.top < t) t = d.top
                if (d.right > r) r = d.right
                if (d.bottom > b) b = d.bottom
                if (d.score > best) { best = d.score; cls = d.classId; label = d.label }
            }
            val unionArea = (r - l) * sw * (b - t) * sh
            return if (input.size >= 2 && unionArea / imgArea > 0.45f) {
                listOf(Detection(l, t, r, b, best, cls, label))
            } else {
                input.filter { (it.right - it.left) * sw * (it.bottom - it.top) * sh < 0.38f * imgArea }
            }
        }

        // 宽屏对局画面
        val out = ArrayList<Detection>(input.size)
        for (d in input) {
            val w = (d.right - d.left) * sw
            val h = (d.bottom - d.top) * sh
            val area = w * h
            if (area > 0.38f * imgArea) continue          // 场景级大框
            val cy = (d.top + d.bottom) / 2f
            val hh = d.bottom - d.top
            if (cy > 0.85f && hh < 0.45f) continue        // 底部手/枪区
            out.add(d)
        }
        return out
    }

    private fun parseSsd(outputs: Map<Int, Any>): List<Detection> {
        @Suppress("UNCHECKED_CAST")
        val boxes = outputs[0] as? Array<Array<FloatArray>> ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        val scores = outputs[1] as? Array<Array<FloatArray>> ?: return emptyList()
        if (boxes.isEmpty() || scores.isEmpty()) return emptyList()
        val b0 = boxes[0]
        val s0 = scores[0]
        val n = min(b0.size, s0.size)

        val cands = ArrayList<Detection>()
        for (i in 0 until n) {
            val box = b0[i]
            val sc = s0[i]
            if (box.size < 4) continue
            var bestScore = 0f
            var bestCls = -1
            for (c in sc.indices) {
                if (sc[c] > bestScore) {
                    bestScore = sc[c]
                    bestCls = c
                }
            }
            if (bestScore < scoreThreshold || bestCls < 0) continue

            val label = labels.getOrElse(bestCls) { "class$bestCls" }
            val keep = keepLabels
            if (keep != null && label !in keep) continue

            val top = box[0].coerceIn(0f, 1f)
            val left = box[1].coerceIn(0f, 1f)
            val bottom = box[2].coerceIn(0f, 1f)
            val right = box[3].coerceIn(0f, 1f)
            if (right <= left || bottom <= top) continue

            cands.add(Detection(left, top, right, bottom, bestScore, bestCls, label))
        }
        return nms(cands)
    }

    private fun nms(input: List<Detection>): List<Detection> {
        if (input.isEmpty()) return emptyList()
        val sorted = input.sortedByDescending { it.score }
        val out = ArrayList<Detection>()
        val removed = BooleanArray(sorted.size)

        for (i in sorted.indices) {
            if (removed[i]) continue
            val a = sorted[i]
            out.add(a)
            for (j in i + 1 until sorted.size) {
                if (removed[j]) continue
                val b = sorted[j]
                if (a.classId != b.classId) continue
                if (iou(a, b) > iouThreshold) removed[j] = true
            }
        }
        return out
    }

    private fun iou(a: Detection, b: Detection): Float {
        val l = max(a.left, b.left)
        val t = max(a.top, b.top)
        val r = min(a.right, b.right)
        val bo = min(a.bottom, b.bottom)
        if (r <= l || bo <= t) return 0f
        val inter = (r - l) * (bo - t)
        val areaA = (a.right - a.left) * (a.bottom - a.top)
        val areaB = (b.right - b.left) * (b.bottom - b.top)
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun close() {
        runCatching { interpreter?.close() }
        interpreter = null
        runCatching { nnApi?.close() }
        nnApi = null

        outputCache = null
        outputCacheKey = ""
        ready = false
    }
}
