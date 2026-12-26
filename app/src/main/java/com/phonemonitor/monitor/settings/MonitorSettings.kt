package com.phonemonitor.monitor.settings

import android.content.Context
import com.phonemonitor.monitor.scope.FalseColor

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

    /** 直方图显示 R/G/B 三通道（false = 只显示亮度） */
    var histogramRgb: Boolean
        get() = prefs.getBoolean(KEY_HISTOGRAM_RGB, false)
        set(value) = prefs.edit().putBoolean(KEY_HISTOGRAM_RGB, value).apply()

    /** 伪色 */
    var falseColor: Boolean
        get() = prefs.getBoolean(KEY_FALSE_COLOR, false)
        set(value) = prefs.edit().putBoolean(KEY_FALSE_COLOR, value).apply()

    /** 伪色刻度：IRE（显示画面）或 S-Log3 档位（原始信号） */
    var falseColorScale: FalseColor.Scale
        get() = FalseColor.Scale.values().getOrElse(prefs.getInt(KEY_FALSE_COLOR_SCALE, 0)) {
            FalseColor.Scale.IRE
        }
        set(value) = prefs.edit().putInt(KEY_FALSE_COLOR_SCALE, value.ordinal).apply()

    /** 波形示波器 */
    var waveform: Boolean
        get() = prefs.getBoolean(KEY_WAVEFORM, false)
        set(value) = prefs.edit().putBoolean(KEY_WAVEFORM, value).apply()

    /** 波形模式：[WAVEFORM_LUMA] / [WAVEFORM_PARADE] / [WAVEFORM_RGB_OVERLAY] */
    var waveformMode: Int
        get() = prefs.getInt(KEY_WAVEFORM_MODE, WAVEFORM_LUMA)
        set(value) = prefs.edit().putInt(KEY_WAVEFORM_MODE, value).apply()

    /** 矢量示波器 */
    var vectorscope: Boolean
        get() = prefs.getBoolean(KEY_VECTORSCOPE, false)
        set(value) = prefs.edit().putBoolean(KEY_VECTORSCOPE, value).apply()

    /** 示波器测量 LUT 前的原始信号（false = 测套 LUT 后的显示画面） */
    var scopesPreLut: Boolean
        get() = prefs.getBoolean(KEY_SCOPES_PRE_LUT, false)
        set(value) = prefs.edit().putBoolean(KEY_SCOPES_PRE_LUT, value).apply()

    /** 索尼 PTP：单击画面触摸对焦（关闭时单击切换 HUD） */
    var touchFocus: Boolean
        get() = prefs.getBoolean(KEY_TOUCH_FOCUS, true)
        set(value) = prefs.edit().putBoolean(KEY_TOUCH_FOCUS, value).apply()

    /** 索尼 PTP 取景画质：0 = 自动（流畅优先），1 = 高，2 = 标准 */
    var liveViewQuality: Int
        get() = prefs.getInt(KEY_LIVE_VIEW_QUALITY, 0)
        set(value) = prefs.edit().putInt(KEY_LIVE_VIEW_QUALITY, value).apply()

    /** 索尼 PTP：拍照后自动把照片传到手机相册 */
    var photoImport: Boolean
        get() = prefs.getBoolean(KEY_PHOTO_IMPORT, false)
        set(value) = prefs.edit().putBoolean(KEY_PHOTO_IMPORT, value).apply()

    /** 导入照片时另存一份套当前 LUT 的版本 */
    var photoLut: Boolean
        get() = prefs.getBoolean(KEY_PHOTO_LUT, true)
        set(value) = prefs.edit().putBoolean(KEY_PHOTO_LUT, value).apply()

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

        const val WAVEFORM_LUMA = 0
        const val WAVEFORM_PARADE = 1
        const val WAVEFORM_RGB_OVERLAY = 2

        private const val KEY_HISTOGRAM_RGB = "histogram_rgb"
        private const val KEY_FALSE_COLOR = "false_color"
        private const val KEY_FALSE_COLOR_SCALE = "false_color_scale"
        private const val KEY_WAVEFORM = "waveform"
        private const val KEY_WAVEFORM_MODE = "waveform_mode"
        private const val KEY_VECTORSCOPE = "vectorscope"
        private const val KEY_SCOPES_PRE_LUT = "scopes_pre_lut"
        private const val KEY_LIVE_VIEW_QUALITY = "live_view_quality"
        private const val KEY_PHOTO_IMPORT = "photo_import"
        private const val KEY_PHOTO_LUT = "photo_lut"
        private const val KEY_TOUCH_FOCUS = "touch_focus"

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
