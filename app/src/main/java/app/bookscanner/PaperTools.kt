package app.bookscanner

import kotlin.math.*

internal object PaperTools {
    enum class Filter(val label: String) {
        NONE("原样"), FINGERS("去边缘手指"), INK("去蓝绿笔迹"), RED("去红笔迹"), PENCIL("淡化铅笔")
    }
    private fun gray(p: Int) = (((p shr 16) and 255)*77 + ((p shr 8) and 255)*150 + (p and 255)*29) shr 8

    /** Projection profiles on a reduced image. Reject unstructured or sparse backgrounds. */
    fun straighten(pixels: IntArray, w: Int, h: Int): Float {
        require(w*h == pixels.size)
        val xs = IntArray(40000)
        val ys = IntArray(xs.size)
        val step = max(1, max(w,h)/450)
        var count = 0
        for (y in h/12 until h-h/12 step step) for (x in w/12 until w-w/12 step step) {
            if (gray(pixels[y*w+x]) < 122) {
                if (count == xs.size) return 0f
                xs[count] = x
                ys[count++] = y
            }
        }
        if (count < 90) return 0f
        val bins = IntArray(h+2*w+2)
        fun score(degrees: Double): Double {
            val slope = tan(Math.toRadians(degrees))
            bins.fill(0)
            for (i in 0 until count) bins[w + ys[i] - (xs[i]*slope).roundToInt()]++
            return bins.sumOf { it.toDouble()*it }
        }
        val flat = score(0.0)
        var best = flat
        var angle = 0f
        for (i in -48..48) {
            val s = score(i/4.0)
            if (s > best) { best = s; angle = -i/4f }
        }
        return if (best > flat*1.075) angle else 0f
    }

    fun adjust(p: Int, filter: Filter): Int {
        val r = (p ushr 16) and 255
        val g = (p ushr 8) and 255
        val b = p and 255
        return when (filter) {
            Filter.INK -> if (b > r+24 && b > g+13 || g > r+28 && g > b+10) -1 else p
            Filter.RED -> if (r > max(g,b)+31) -1 else p
            Filter.PENCIL -> {
                val v = gray(p)
                if (maxOf(r,g,b)-minOf(r,g,b) > 25 || v < 99) p
                else -0x1000000 or (min(255, v + (v-99)*2)*0x10101)
            }
            else -> p
        }
    }

    /** Flood only skin-colour components touching a rim. Reject thin marks, wide
     * backgrounds, enclosed stamps and components extending far into the text. */
    fun fingerMask(pixels: IntArray, w: Int, h: Int): BooleanArray {
        require(w*h == pixels.size)
        val seen = BooleanArray(pixels.size)
        val mask = BooleanArray(pixels.size)
        val queue = IntArray(pixels.size)
        var tail = 0
        fun add(i: Int) {
            if (seen[i]) return
            seen[i] = true
            val p = pixels[i]
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            if (r > 68 && g > 31 && b > 18 && r-g in 13..105 && g-b in -12..70 && r-b in 20..145)
                queue[tail++] = i
        }
        fun flood(i: Int) {
            tail = 0
            add(i)
            var head = 0
            var l = w; var r = 0; var t = h; var b = 0
            while (head < tail) {
                val j = queue[head++]
                val x = j % w; val y = j / w
                l = min(l,x); r = max(r,x); t = min(t,y); b = max(b,y)
                if (x > 0) add(j-1)
                if (x < w-1) add(j+1)
                if (y > 0) add(j-w)
                if (y < h-1) add(j+w)
            }
            if (tail < max(15,w*h/1800) || tail > w*h/15 ||
                r-l < w/50 || b-t < h/50 || tail*3 < (r-l+1)*(b-t+1) ||
                !(r < w/4 || l > w*3/4 || b < h/4 || t > h*3/4)) return
            for (k in 0 until tail) mask[queue[k]] = true
        }
        for (x in 0 until w) { flood(x); flood((h-1)*w+x) }
        for (y in 0 until h) { flood(y*w); flood(y*w+w-1) }
        return mask
    }
}
