package app.bookscanner

import android.content.Context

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

    /** 灵敏度 → 帧间差值阈值（1 → 18.4，10 → 4.0）。 */
    val motionThreshold: Float get() = 20f - sensitivity * 1.6f

    /** 保存时长边上限，0 表示原图。 */
    val maxEdge: Int get() = RESOLUTIONS[resolutionIndex]

    companion object {
        val RESOLUTIONS = intArrayOf(1600, 2400, 3200, 0)
        fun resolutionLabel(idx: Int): String =
            if (RESOLUTIONS[idx] == 0) "原图" else "${RESOLUTIONS[idx]} 像素"
    }
}
