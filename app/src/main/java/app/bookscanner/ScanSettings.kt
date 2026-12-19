package app.bookscanner

import android.content.Context
import app.bookscanner.processing.ProcessOptions
import app.bookscanner.processing.ScanMode

/** 持久化的扫描设置。 */
class ScanSettings(context: Context) {
    private val prefs = context.getSharedPreferences("scan_settings", Context.MODE_PRIVATE)

    /** 灵敏度 1..10，越大越灵敏。 */
    var sensitivity: Int
        get() = prefs.getInt("sensitivity", 6)
        set(v) = prefs.edit().putInt("sensitivity", v.coerceIn(1, 10)).apply()

    /** 稳定等待时间（毫秒）300..3000。 */
    var stableMillis: Long
        get() = prefs.getLong("stable_ms", 800L)
        set(v) = prefs.edit().putLong("stable_ms", v.coerceIn(300L, 3000L)).apply()

    /** 额外旋转：0/90/180/270。 */
    var extraRotation: Int
        get() = prefs.getInt("extra_rotation", 0)
        set(v) = prefs.edit().putInt("extra_rotation", ((v % 360) + 360) % 360).apply()

    /** RESOLUTIONS 下标。 */
    var resolutionIndex: Int
        get() = prefs.getInt("resolution_idx", 1)
        set(v) = prefs.edit().putInt("resolution_idx", v.coerceIn(0, RESOLUTIONS.size - 1)).apply()

    var detectLayout: Boolean
        get() = prefs.getBoolean("layout_auto", !prefs.contains("split") && autoCrop)
        set(v) = prefs.edit().putBoolean("layout_auto", v).apply()

    var script: app.bookscanner.processing.Script
        get() = app.bookscanner.processing.Script.entries.firstOrNull {
            it.name == prefs.getString("ocr_script", null)
        } ?: app.bookscanner.processing.Script.ZH
        set(v) = prefs.edit().putString("ocr_script", v.name).apply()

    var splitSpread: Boolean
        get() = prefs.getBoolean("split", false)
        set(v) = prefs.edit().putBoolean("split", v).apply()

    /** 双页分割位置（输出图从左往右的比例），0.5 为正中。 */
    var splitAt: Float
        get() = prefs.getFloat("split_at", 0.5f)
        set(v) = prefs.edit().putFloat("split_at", if (v.isFinite()) v.coerceIn(0.1f, 0.9f) else 0.5f).apply()

    var rightFirst: Boolean
        get() = prefs.getBoolean("right_first", false)
        set(v) = prefs.edit().putBoolean("right_first", v).apply()

    var sound: Boolean
        get() = prefs.getBoolean("sound", true)
        set(v) = prefs.edit().putBoolean("sound", v).apply()

    /** 扫描效果（BE-05 / C-09），默认彩色增强。 */
    var scanMode: ScanMode
        get() = modeOf(prefs.getString("scan_mode", null))
        set(v) = prefs.edit().putString("scan_mode", v.name).apply()

    /** 自动裁边（BE-05 / C-09），负责人要求默认开启。 */
    var autoCrop: Boolean
        get() = prefs.getBoolean("auto_crop", true)
        set(v) = prefs.edit().putBoolean("auto_crop", v).apply()

    /** 拍摄和重新处理使用的处理选项（当前设置的快照）。 */
    fun processOptions(): ProcessOptions =
        ProcessOptions(splitSpread, rightFirst, maxEdge, splitAt, scanMode, autoCrop)

    /** 灵敏度 → 帧间差值阈值（1 → 18.4，10 → 4.0）。 */
    val motionThreshold: Float get() = 20f - sensitivity * 1.6f

    /** 保存时长边上限，0 表示原图。 */
    val maxEdge: Int get() = RESOLUTIONS[resolutionIndex]

    companion object {
        val RESOLUTIONS = intArrayOf(1600, 2400, 3200, 0)
        /** 设置中的扫描效果顺序（与界面单选按钮一致）。 */
        val SCAN_MODES = listOf(ScanMode.COLOR, ScanMode.GRAY, ScanMode.BW, ScanMode.ORIGINAL)

        /** 存储值 → 扫描效果；没有或无法识别时为默认的彩色增强。 */
        fun modeOf(stored: String?): ScanMode =
            ScanMode.values().find { it.name == stored } ?: ScanMode.COLOR

        fun scanModeLabel(mode: ScanMode): String = when (mode) {
            ScanMode.COLOR -> "彩色（保留印章）"
            ScanMode.GRAY -> "灰度"
            ScanMode.BW -> "黑白（最像扫描件）"
            ScanMode.ORIGINAL -> "原色（不增强）"
        }

        fun resolutionLabel(idx: Int): String =
            if (RESOLUTIONS[idx] == 0) "原图" else "${RESOLUTIONS[idx]} 像素"
    }
}
