package app.bookscanner.backend

/**
 * V-01b：现有自动裁边（[AutoCrop]）没把握时，是否采用书页检测器（[PageDetector]）的结果。
 *
 * 保守规则（没把握就返回 null，调用方保留整页、标待复核）：
 * - 检测器本身已返回 null 或置信度低于 [MIN_CONFIDENCE] 时不用；
 * - 书页太小（不足画面 [MIN_AREA]）不用：可能只找到了一张便签或书的一部分；
 * - 检测框几乎就是整幅画面时不用：裁了也没有意义；
 * - 双页拆分后的半页：书脊一侧是用户设定的分割线，必须整段保留。检测到的纸面在书脊一侧
 *   离分割线超过 [SEAM_SLACK] 时（深色书沟或斜切）不用，否则把这一侧直接放到分割线上；
 * - 其余各边向外留 [PAD] 的余量，宁可多留桌面，不裁到页边文字。
 *
 * - V-03：检测框带有上下边弯曲（[PageBow]）时一并保留，裁边同时展平。
 *
 * 采用的裁边一律标「待复核」，可在复核列表中用原图重新校正。只用合成图测试过，待实拍验收。
 */
object DetectedCrop {
    const val MIN_CONFIDENCE = 0.55
    const val MIN_AREA = 0.2
    const val PAD = 0.02
    const val SEAM_SLACK = 0.04

    /** [seamLeft]：null 为整页；true 为分割线在本区域左侧（右半页）；false 为在右侧（左半页）。 */
    fun accept(result: PageDetector.Result?, seamLeft: Boolean?): PaperFrame? {
        val r = result ?: return null
        if (r.confidence < MIN_CONFIDENCE) return null
        val f = r.frame
        if (area(f) < MIN_AREA) return null
        if (seamLeft == true && maxOf(f.tl.x, f.bl.x) > SEAM_SLACK) return null
        if (seamLeft == false && minOf(f.tr.x, f.br.x) < 1 - SEAM_SLACK) return null

        fun pad(p: PaperPoint, sx: Int, sy: Int): PaperPoint {
            val x = when {
                seamLeft == true && sx < 0 -> 0.0
                seamLeft == false && sx > 0 -> 1.0
                else -> (p.x + sx * PAD).coerceIn(0.0, 1.0)
            }
            return PaperPoint(x, (p.y + sy * PAD).coerceIn(0.0, 1.0))
        }
        val tl = pad(f.tl, -1, -1)
        val tr = pad(f.tr, 1, -1)
        val br = pad(f.br, 1, 1)
        val bl = pad(f.bl, -1, 1)
        // V-03：保留检测到的上下边弯曲（展平）；弯曲后网格无效时退回直边，与没有展平时相同
        val bent = if (f.topBow == 0.0 && f.bottomBow == 0.0) null else try {
            PaperFrame(tl, tr, br, bl, f.topBow, f.bottomBow).also { PaperWarp(it) }
        } catch (_: IllegalArgumentException) {
            null
        }
        val padded = bent ?: try {
            PaperFrame(tl, tr, br, bl)
        } catch (_: IllegalArgumentException) {
            return null
        }
        // 四角都贴着画面边缘：裁边不会去掉任何东西，保持原样
        val corners = listOf(padded.tl, padded.tr, padded.br, padded.bl)
        val edge = 0.01
        if (corners.all { (it.x <= edge || it.x >= 1 - edge) && (it.y <= edge || it.y >= 1 - edge) }) return null
        return padded
    }

    /** 四边形面积（归一化坐标，整幅画面为 1）。 */
    fun area(f: PaperFrame): Double {
        val p = listOf(f.tl, f.tr, f.br, f.bl)
        var twice = 0.0
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            twice += p[i].x * p[j].y - p[j].x * p[i].y
        }
        return kotlin.math.abs(twice) / 2
    }
}
