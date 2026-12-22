package app.bookscanner.backend

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 极小的 TFLite 浮点模型执行器（纯 Kotlin，V-20）。只实现 book_spread.tflite 用到的 15 种运算，
 * 不需要额外的原生运行库，也能在 JVM 单元测试里与官方参考输出核对。遇到不认识的运算直接抛异常。
 * 不是线程安全的：调用方串行使用。
 */
internal class TinyLite(bytes: ByteArray) {
    private class Tensor(val shape: IntArray, val data: FloatArray)
    private class Op(val code: Int, val inputs: IntArray, val outputs: IntArray, val options: Int)

    private val b: ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private val shapes: List<IntArray>
    private val constants = HashMap<Int, Tensor>()
    private val integers = HashMap<Int, IntArray>()
    private val ops: List<Op>
    private val input: Int
    private val output: Int
    private val lastUse = HashMap<Int, Int>()

    init {
        val model = b.getInt(0)
        val codes = tables(model, 1).map { c ->
            val old = field(c, 0)
            val new = field(c, 3)
            max(if (old != 0) b.get(old).toInt() else 0, if (new != 0) b.getInt(new) else 0)
        }
        val graph = tables(model, 2).first()
        val buffers = tables(model, 4)
        shapes = tables(graph, 0).mapIndexed { index, t ->
            val shape = ints(t, 0)
            val type = field(t, 1).let { if (it != 0) b.get(it).toInt() else 0 }
            val buffer = field(t, 2).let { if (it != 0) b.getInt(it) else 0 }
            val (at, size) = vector(buffers[buffer], 0)
            if (size > 0) when (type) {
                0 -> constants[index] = Tensor(shape, FloatArray(size / 4) { b.getFloat(at + 4 * it) })
                2 -> integers[index] = IntArray(size / 4) { b.getInt(at + 4 * it) }
                else -> error("Unsupported constant type $type")
            }
            shape
        }
        input = ints(graph, 1).single()
        output = ints(graph, 2).single()
        ops = tables(graph, 3).map { o ->
            val code = field(o, 0).let { if (it != 0) b.getInt(it) else 0 }
            val options = field(o, 4).let { if (it != 0) it + b.getInt(it) else 0 }
            Op(codes[code], ints(o, 1), ints(o, 2), options)
        }
        ops.forEachIndexed { i, op -> op.inputs.forEach { lastUse[it] = i } }
    }

    fun run(values: FloatArray): FloatArray {
        val live = HashMap<Int, Tensor>(constants)
        require(values.size == count(shapes[input]))
        live[input] = Tensor(shapes[input], values)
        ops.forEachIndexed { index, op ->
            val shape = shapes[op.outputs[0]]
            fun t(i: Int): Tensor = live.getValue(op.inputs[i])
            fun axes(i: Int): IntArray = integers.getValue(op.inputs[i])
            fun has(i: Int) = i < op.inputs.size && op.inputs[i] >= 0
            val data = when (op.code) {
                0 -> activate(broadcast(t(0), t(1), shape) { x, y -> x + y }, byteOption(op, 0))
                41 -> activate(broadcast(t(0), t(1), shape) { x, y -> x - y }, byteOption(op, 0))
                18 -> activate(broadcast(t(0), t(1), shape) { x, y -> x * y }, byteOption(op, 0))
                2 -> activate(concat(List(op.inputs.size) { t(it) }, shape, intOption(op, 0, 0)), byteOption(op, 1))
                3 -> conv(t(0), t(1), if (has(2)) t(2) else null, shape, op, false)
                4 -> conv(t(0), t(1), if (has(2)) t(2) else null, shape, op, true)
                9 -> dense(t(0), t(1), if (has(2)) t(2) else null, shape, op)
                22 -> t(0).data
                25 -> softmax(t(0))
                34 -> pad(t(0), axes(1), shape)
                39 -> transpose(t(0), axes(1), shape)
                40 -> reduce(t(0), axes(1), shape, true)
                74 -> reduce(t(0), axes(1), shape, false)
                97 -> enlarge(t(0), shape)
                117 -> FloatArray(t(0).data.size).also { out ->
                    val x = t(0).data
                    for (i in x.indices) out[i] = x[i] * min(6f, max(0f, x[i] + 3f)) / 6f
                }
                else -> error("Unsupported operator ${op.code}")
            }
            check(data.size == count(shape)) { "Operator ${op.code} produced a wrong size" }
            live[op.outputs[0]] = Tensor(shape, data)
            for (i in op.inputs) if (lastUse[i] == index && i !in constants) live.remove(i)
        }
        return live.getValue(output).data
    }

    // ---- 运算 ----

    private fun activate(x: FloatArray, kind: Int): FloatArray {
        when (kind) {
            0 -> Unit
            1 -> for (i in x.indices) x[i] = max(0f, x[i])
            3 -> for (i in x.indices) x[i] = min(6f, max(0f, x[i]))
            else -> error("Unsupported activation $kind")
        }
        return x
    }

    private fun conv(x: Tensor, w: Tensor, bias: Tensor?, shape: IntArray, op: Op, depthwise: Boolean): FloatArray {
        val sx = intOption(op, 1, 1)
        val sy = intOption(op, 2, 1)
        val k = if (depthwise) 4 else 3
        check(intOption(op, k + 1, 1) == 1 && intOption(op, k + 2, 1) == 1) { "Dilation is not supported" }
        val h = x.shape[1]
        val wide = x.shape[2]
        val ci = x.shape[3]
        val oh = shape[1]
        val ow = shape[2]
        val co = shape[3]
        val kh = w.shape[1]
        val kw = w.shape[2]
        val same = byteOption(op, 0) == 0
        val py = if (same) max((oh - 1) * sy + kh - h, 0) / 2 else 0
        val px = if (same) max((ow - 1) * sx + kw - wide, 0) / 2 else 0
        val a = x.data
        val f = w.data
        val out = FloatArray(oh * ow * co)
        // 逐通道卷积：每个输入通道产生 many 个输出通道
        val many = if (depthwise) co / ci else 1
        if (depthwise) check(many * ci == co)
        for (y in 0 until oh) for (xx in 0 until ow) {
            val o = (y * ow + xx) * co
            val y0 = y * sy - py
            val x0 = xx * sx - px
            for (j in max(0, -y0) until min(kh, h - y0)) for (i in max(0, -x0) until min(kw, wide - x0)) {
                val s = ((y0 + j) * wide + x0 + i) * ci
                if (depthwise) {
                    val q = (j * kw + i) * co
                    if (many == 1) for (c in 0 until co) out[o + c] += a[s + c] * f[q + c]
                    else for (c in 0 until co) out[o + c] += a[s + c / many] * f[q + c]
                } else {
                    for (c in 0 until co) {
                        val q = ((c * kh + j) * kw + i) * ci
                        var sum = 0f
                        for (d in 0 until ci) sum += a[s + d] * f[q + d]
                        out[o + c] += sum
                    }
                }
            }
            if (bias != null) for (c in 0 until co) out[o + c] += bias.data[c]
        }
        return activate(out, byteOption(op, k))
    }

    private fun dense(x: Tensor, w: Tensor, bias: Tensor?, shape: IntArray, op: Op): FloatArray {
        val co = w.shape[0]
        val ci = w.shape[1]
        val rows = x.data.size / ci
        val out = FloatArray(count(shape))
        for (r in 0 until rows) for (c in 0 until co) {
            var sum = bias?.data?.get(c) ?: 0f
            for (d in 0 until ci) sum += x.data[r * ci + d] * w.data[c * ci + d]
            out[r * co + c] = sum
        }
        return activate(out, byteOption(op, 0))
    }

    private inline fun broadcast(a: Tensor, c: Tensor, shape: IntArray, f: (Float, Float) -> Float): FloatArray {
        val out = FloatArray(count(shape))
        val sa = strides(a.shape, shape.size)
        val sc = strides(c.shape, shape.size)
        val at = IntArray(shape.size)
        var i = 0
        var j = 0
        for (o in out.indices) {
            out[o] = f(a.data[i], c.data[j])
            var d = shape.size - 1
            while (d >= 0) {
                at[d]++
                i += sa[d]
                j += sc[d]
                if (at[d] < shape[d]) break
                i -= sa[d] * shape[d]
                j -= sc[d] * shape[d]
                at[d] = 0
                d--
            }
        }
        return out
    }

    /** 各维步长；长度为 1 的维（广播）步长为 0。维数不足时在前面补。 */
    private fun strides(shape: IntArray, rank: Int): IntArray {
        val out = IntArray(rank)
        var step = 1
        for (d in shape.indices.reversed()) {
            out[rank - shape.size + d] = if (shape[d] == 1) 0 else step
            step *= shape[d]
        }
        return out
    }

    private fun concat(parts: List<Tensor>, shape: IntArray, axis: Int): FloatArray {
        val d = if (axis < 0) axis + shape.size else axis
        var outer = 1
        for (i in 0 until d) outer *= shape[i]
        val out = FloatArray(count(shape))
        var at = 0
        for (o in 0 until outer) for (p in parts) {
            val n = p.data.size / outer
            p.data.copyInto(out, at, o * n, (o + 1) * n)
            at += n
        }
        return out
    }

    private fun softmax(x: Tensor): FloatArray {
        val n = x.shape.last()
        val out = FloatArray(x.data.size)
        for (r in 0 until x.data.size / n) {
            var top = Float.NEGATIVE_INFINITY
            for (i in 0 until n) top = max(top, x.data[r * n + i])
            var sum = 0f
            for (i in 0 until n) {
                val e = exp(x.data[r * n + i] - top)
                out[r * n + i] = e
                sum += e
            }
            for (i in 0 until n) out[r * n + i] /= sum
        }
        return out
    }

    private fun index(at: IntArray, stride: IntArray): Int {
        var s = 0
        for (d in at.indices) s += at[d] * stride[d]
        return s
    }

    private fun next(at: IntArray, shape: IntArray) {
        var d = shape.size - 1
        while (d >= 0) {
            if (++at[d] < shape[d]) return
            at[d--] = 0
        }
    }

    private fun pad(x: Tensor, pads: IntArray, shape: IntArray): FloatArray {
        val out = FloatArray(count(shape))
        val stride = strides(shape, shape.size)
        val at = IntArray(shape.size)
        var base = 0
        for (d in shape.indices) base += pads[2 * d] * stride[d]
        for (v in x.data) {
            out[base + index(at, stride)] = v
            next(at, x.shape)
        }
        return out
    }

    private fun transpose(x: Tensor, order: IntArray, shape: IntArray): FloatArray {
        val source = strides(x.shape, x.shape.size)
        val stride = IntArray(order.size) { source[order[it]] }
        val at = IntArray(shape.size)
        return FloatArray(count(shape)) {
            val v = x.data[index(at, stride)]
            next(at, shape)
            v
        }
    }

    private fun reduce(x: Tensor, axes: IntArray, shape: IntArray, mean: Boolean): FloatArray {
        val rank = x.shape.size
        val drop = BooleanArray(rank)
        for (a in axes) drop[if (a < 0) a + rank else a] = true
        val stride = IntArray(rank)
        var step = 1
        var folded = 1
        for (d in rank - 1 downTo 0) {
            if (drop[d]) folded *= x.shape[d] else {
                stride[d] = step
                step *= x.shape[d]
            }
        }
        val out = FloatArray(count(shape))
        val at = IntArray(rank)
        for (v in x.data) {
            out[index(at, stride)] += v
            next(at, x.shape)
        }
        if (mean) for (i in out.indices) out[i] /= folded
        return out
    }

    private fun enlarge(x: Tensor, shape: IntArray): FloatArray {
        val fy = shape[1] / x.shape[1]
        val fx = shape[2] / x.shape[2]
        check(fy * x.shape[1] == shape[1] && fx * x.shape[2] == shape[2])
        val c = shape[3]
        val out = FloatArray(count(shape))
        for (y in 0 until shape[1]) for (xx in 0 until shape[2]) {
            val s = (y / fy * x.shape[2] + xx / fx) * c
            x.data.copyInto(out, (y * shape[2] + xx) * c, s, s + c)
        }
        return out
    }

    // ---- FlatBuffer 读取 ----

    private fun count(shape: IntArray): Int = shape.fold(1) { a, n -> a * n }

    private fun field(table: Int, index: Int): Int {
        val v = table - b.getInt(table)
        val slot = 4 + 2 * index
        if (slot >= b.getShort(v).toInt()) return 0
        val offset = b.getShort(v + slot).toInt() and 0xFFFF
        return if (offset == 0) 0 else table + offset
    }

    private fun vector(table: Int, index: Int): Pair<Int, Int> {
        val f = field(table, index)
        if (f == 0) return 0 to 0
        val p = f + b.getInt(f)
        return p + 4 to b.getInt(p)
    }

    private fun tables(table: Int, index: Int): List<Int> {
        val (p, n) = vector(table, index)
        return List(n) { p + 4 * it + b.getInt(p + 4 * it) }
    }

    private fun ints(table: Int, index: Int): IntArray {
        val (p, n) = vector(table, index)
        return IntArray(n) { b.getInt(p + 4 * it) }
    }

    private fun byteOption(op: Op, index: Int): Int {
        val f = if (op.options != 0) field(op.options, index) else 0
        return if (f != 0) b.get(f).toInt() else 0
    }

    private fun intOption(op: Op, index: Int, default: Int): Int {
        val f = if (op.options != 0) field(op.options, index) else 0
        return if (f != 0) b.getInt(f) else default
    }
}
