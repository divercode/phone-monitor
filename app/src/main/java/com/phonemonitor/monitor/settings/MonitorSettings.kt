package com.phonemonitor.monitor.settings

import android.content.Context

/**
 * 监看参数持久化（SharedPreferences）。
 * 所有参数变更后由 Activity 通知渲染器 requestRender。
 */
class MonitorSettings(context: Context) {

    private val prefs =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 是否启用 LUT */
    var lutEnabled: Boolean
        get() = prefs.getBoolean(KEY_LUT_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_LUT_ENABLED, value).apply()

    /** 峰值对焦 */
    var peaking: Boolean
        get() = prefs.getBoolean(KEY_PEAKING, false)
        set(value) = prefs.edit().putBoolean(KEY_PEAKING, value).apply()

    /** 峰值阈值 0..1（越大越只标最锐的边） */
    var peakingThreshold: Float
        get() = prefs.getFloat(KEY_PEAKING_THRESHOLD, 0.12f)
        set(value) = prefs.edit().putFloat(KEY_PEAKING_THRESHOLD, value).apply()

    /** 斑马纹 */
    var zebra: Boolean
        get() = prefs.getBoolean(KEY_ZEBRA, false)
        set(value) = prefs.edit().putBoolean(KEY_ZEBRA, value).apply()

    /** 斑马纹阈值 0..1（0.9 ≈ 90 IRE） */
    var zebraThreshold: Float
        get() = prefs.getFloat(KEY_ZEBRA_THRESHOLD, 0.85f)
        set(value) = prefs.edit().putFloat(KEY_ZEBRA_THRESHOLD, value).apply()

    /** 构图网格 */
    var grid: Boolean
        get() = prefs.getBoolean(KEY_GRID, false)
        set(value) = prefs.edit().putBoolean(KEY_GRID, value).apply()

    /** 安全框 */
    var safeArea: Boolean
        get() = prefs.getBoolean(KEY_SAFE_AREA, false)
        set(value) = prefs.edit().putBoolean(KEY_SAFE_AREA, value).apply()

    /** 变形宽银幕拉伸系数（1.0 = 不处理，1.33 / 2.0 = 变形镜头） */
    var desqueeze: Float
        get() = prefs.getFloat(KEY_DESQUEEZE, 1.0f)
        set(value) = prefs.edit().putFloat(KEY_DESQUEEZE, value).apply()

    /** 直方图显示 */
    var histogram: Boolean
        get() = prefs.getBoolean(KEY_HISTOGRAM, false)
        set(value) = prefs.edit().putBoolean(KEY_HISTOGRAM, value).apply()

    /** 低延迟模式：关闭垂直同步（可能轻微撕裂，但少约 1 帧显示延迟） */
    var lowLatency: Boolean
        get() = prefs.getBoolean(KEY_LOW_LATENCY, false)
        set(value) = prefs.edit().putBoolean(KEY_LOW_LATENCY, value).apply()

    /** 输入源：true = 手机系统相机（测试用），false = UVC 采集卡 */
    var useSystemCamera: Boolean
        get() = prefs.getBoolean(KEY_USE_SYSTEM_CAMERA, false)
        set(value) = prefs.edit().putBoolean(KEY_USE_SYSTEM_CAMERA, value).apply()

    /**
     * 输入源：[SOURCE_UVC] HDMI 采集卡 / [SOURCE_PTP] 索尼 Type-C PTP / [SOURCE_SYSTEM_CAMERA] 系统相机。
     * 旧版本只有 [useSystemCamera] 开关，未设置时从它迁移。
     */
    var inputSource: Int
        get() = prefs.getInt(
            KEY_INPUT_SOURCE,
            if (useSystemCamera) SOURCE_SYSTEM_CAMERA else SOURCE_UVC,
        )
        set(value) = prefs.edit()
            .putInt(KEY_INPUT_SOURCE, value)
            .putBoolean(KEY_USE_SYSTEM_CAMERA, value == SOURCE_SYSTEM_CAMERA)
            .apply()

    /** 系统相机是否用全画幅（4:3，接近传感器比例，避免上下裁剪） */
    var cameraFullFrame: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_FULL_FRAME, true)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_FULL_FRAME, value).apply()

    companion object {
        const val SOURCE_UVC = 0
        const val SOURCE_PTP = 1
        const val SOURCE_SYSTEM_CAMERA = 2

        private const val KEY_INPUT_SOURCE = "input_source"
        private const val PREFS_NAME = "monitor_settings"
        private const val KEY_LUT_ENABLED = "lut_enabled"
        private const val KEY_PEAKING = "peaking"
        private const val KEY_PEAKING_THRESHOLD = "peaking_threshold"
        private const val KEY_ZEBRA = "zebra"
        private const val KEY_ZEBRA_THRESHOLD = "zebra_threshold"
        private const val KEY_GRID = "grid"
        private const val KEY_SAFE_AREA = "safe_area"
        private const val KEY_DESQUEEZE = "desqueeze"
        private const val KEY_HISTOGRAM = "histogram"
        private const val KEY_LOW_LATENCY = "low_latency"
        private const val KEY_USE_SYSTEM_CAMERA = "use_system_camera"
        private const val KEY_CAMERA_FULL_FRAME = "camera_full_frame"
    }
}
