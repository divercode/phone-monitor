package com.phonemonitor.monitor.ptp

/**
 * 取景画质（相机属性 0xD26A：1 = 标准，2 = 高）。
 *
 * [AUTO] 以流畅优先：先用高画质，传输或解码连续 [OVERLOAD_SECONDS] 秒跟不上 30fps 就降到标准，
 * 并保持到重新连接或用户改选项为止（来回切换反而会让画面一顿一顿的）。
 */
class LiveViewQuality(
    private val session: SonyPtpSession,
    private val controller: SonyCameraController,
    private val log: (String) -> Unit,
) {
    private var lastMode = -1
    private var degraded = false
    private var attempted: Long? = null

    /** 在两帧之间调用；[overloadedSeconds] = 已连续多少秒跟不上 */
    fun update(mode: Int, overloadedSeconds: Int) {
        if (mode != lastMode) {
            lastMode = mode
            degraded = false
            attempted = null
        }
        val prop = controller.props[SonyProps.LIVE_VIEW_QUALITY] ?: return
        if (mode == AUTO && !degraded && prop.current == HIGH && overloadedSeconds >= OVERLOAD_SECONDS) {
            degraded = true
            log("取景跟不上 30fps，自动降到标准画质")
        }
        val target = if (mode == STANDARD || (mode == AUTO && degraded)) LOW else HIGH
        if (prop.current == target || attempted == target) return
        if (prop.values.isNotEmpty() && target !in prop.values) return
        val resp = session.setPropValue(SonyProps.LIVE_VIEW_QUALITY, target, prop.dataType)
        log("取景画质 ${prop.current} → $target：响应 0x${SonyPtpSession.hex(resp)}")
        // 相机应用新值有延迟，也可能当前模式不允许；同一目标只写一次，避免每 0.5 秒重复写
        attempted = target
    }

    companion object {
        const val AUTO = 0
        const val HIGH_QUALITY = 1
        const val STANDARD = 2

        const val OVERLOAD_SECONDS = 3

        /** 单帧传输或解码超过这个时间就跟不上 30fps（两条线程并行，各自不能超过一帧） */
        const val FRAME_BUDGET_MS = 33.0

        private const val LOW = 1L
        private const val HIGH = 2L

        fun label(value: Long?): String = when (value) {
            LOW -> " 标准"
            HIGH -> " 高画质"
            else -> ""
        }
    }
}
