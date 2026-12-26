package com.phonemonitor.monitor.ptp

/** 输入源可以控制相机时实现这个接口（目前只有索尼 PTP） */
interface CameraControl {
    /** 排队一条控制命令；取流线程在两帧之间执行 */
    fun send(command: CameraCommand)

    /** 相机状态变化回调（工作线程调用） */
    var cameraStateListener: ((CameraState) -> Unit)?
}

/**
 * 在一条已握手的 [SonyPtpSession] 上执行控制命令、读取相机属性。纯 JVM，用模拟相机做单测。
 *
 * 设值策略（与 libgphoto2 对 v3 机身的做法一致）：
 * 1. 先用 SDIO_SetExtDevicePropValue（0x9205）直接写绝对值；
 * 2. 被拒绝时退回 SDIO_ControlDevice（0x9207）按 +1/-1 一档一档走，每走一步读回当前值，
 *    直到到达目标（老机身/部分属性只支持步进）。
 */
class SonyCameraController(
    private val session: SonyPtpSession,
    private val log: (String) -> Unit,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    var props: Map<Int, SonyProp> = emptyMap()
        private set

    val state: CameraState get() = CameraState(true, props)

    /** 重新读取全部属性；返回是否成功 */
    fun refresh(): Boolean {
        val fresh = session.getAllProps() ?: return false
        props = fresh
        return true
    }

    fun execute(command: CameraCommand) {
        when (command) {
            is CameraCommand.SetValue -> setValue(command.code, command.value)
            is CameraCommand.Step -> step(command.code, command.delta)
            is CameraCommand.ToggleRecording -> pressButton(SonyProps.CONTROL_MOVIE_REC, "录像键")
            is CameraCommand.TouchFocus -> touchFocus(command.x, command.y)
        }
    }

    private fun dataTypeOf(code: Int): Int = props[code]?.dataType ?: when (code) {
        SonyProps.SHUTTER_SPEED, SonyProps.ISO -> SonyProps.DTC_UINT32
        SonyProps.EXPOSURE_BIAS -> SonyProps.DTC_INT16
        else -> SonyProps.DTC_UINT16
    }

    private fun name(code: Int) = "0x" + Integer.toHexString(code).uppercase()

    fun setValue(code: Int, target: Long) {
        if (props[code]?.current == target) return
        if (trySet(code, target)) return
        // 由机身拨盘决定的参数要先切到电脑优先才能改；改完必须切回，否则拨盘失效
        val switched = session.setPcPriority(true) == SonyPtpSession.RESPONSE_OK
        if (switched && trySet(code, target)) {
            session.setPcPriority(false)
            return
        }
        stepToward(code, target)
        if (switched) session.setPcPriority(false)
    }

    /** 写绝对值并读回确认：有的机身返回 OK 但不生效（只认步进） */
    private fun trySet(code: Int, target: Long): Boolean {
        val resp = session.setPropValue(code, target, dataTypeOf(code))
        log("设置 ${name(code)} = ${SonyProps.format(code, target)}：响应 0x${SonyPtpSession.hex(resp)}")
        if (resp != SonyPtpSession.RESPONSE_OK) return false
        return waitUntil(code) { it == null || it == target }
    }

    /**
     * 等相机把新值反映到属性里。光圈要等镜头动作，60ms 就读回会误以为没生效，
     * 接着多发一次步进、多跳一档。
     */
    private fun waitUntil(code: Int, done: (Long?) -> Boolean): Boolean {
        repeat(SETTLE_TRIES) {
            sleep(SETTLE_MS)
            refresh()
            if (done(props[code]?.current)) return true
        }
        return false
    }

    /** 按枚举顺序一档一档走到目标值（最多 [MAX_STEPS] 步） */
    private fun stepToward(code: Int, target: Long) {
        repeat(MAX_STEPS) {
            val prop = props[code] ?: return
            val values = prop.values
            val before = prop.current ?: return
            val cur = values.indexOf(before)
            val want = values.indexOf(target)
            if (cur < 0 || want < 0 || cur == want) return
            val resp = session.controlDevice(code, if (want > cur) STEP_UP else STEP_DOWN, SonyProps.DTC_UINT8)
            if (resp != SonyPtpSession.RESPONSE_OK) {
                log("步进 ${name(code)} 被拒绝：响应 0x${SonyPtpSession.hex(resp)}")
                return
            }
            if (!waitUntil(code) { it != before }) {
                log("步进 ${name(code)} 后数值没变（相机当前模式下该项可能不可调）")
                return
            }
        }
    }

    fun step(code: Int, delta: Int) {
        val prop = props[code]
        val values = prop?.values ?: LongArray(0)
        val idx = prop?.current?.let { values.indexOf(it) } ?: -1
        if (idx >= 0) {
            val target = values[(idx + delta).coerceIn(0, values.size - 1)]
            if (target != prop?.current) setValue(code, target)
            return
        }
        // 没有枚举表：直接发步进
        val resp = session.controlDevice(code, if (delta > 0) STEP_UP else STEP_DOWN, SonyProps.DTC_UINT8)
        log("步进 ${name(code)} ${if (delta > 0) "+" else "-"}1：响应 0x${SonyPtpSession.hex(resp)}")
        refresh()
    }

    /** 按下再松开一个按键类控制项（2 = 按下，1 = 松开） */
    private fun pressButton(code: Int, label: String, holdMs: Long = BUTTON_HOLD_MS) {
        val down = session.controlDevice(code, BUTTON_DOWN, SonyProps.DTC_UINT16)
        sleep(holdMs)
        val up = session.controlDevice(code, BUTTON_UP, SonyProps.DTC_UINT16)
        log("$label：按下 0x${SonyPtpSession.hex(down)} / 松开 0x${SonyPtpSession.hex(up)}")
        refresh()
    }

    /**
     * 触摸对焦：先设对焦点位置（640×480 坐标），再半按快门触发对焦。
     * 相机对焦区域需设为「自由点」或「跟踪」类模式才会跟随。
     */
    private fun touchFocus(x: Float, y: Float) {
        val px = (x.coerceIn(0f, 1f) * SonyProps.TOUCH_MAX_X).toInt()
        val py = (y.coerceIn(0f, 1f) * SonyProps.TOUCH_MAX_Y).toInt()
        val resp = session.controlDevice(
            SonyProps.CONTROL_AF_AREA_POSITION,
            (px.toLong() shl 16) or py.toLong(),
            SonyProps.DTC_UINT32,
        )
        log("对焦点 ($px,$py)：响应 0x${SonyPtpSession.hex(resp)}")
        pressButton(SonyProps.CONTROL_HALF_PRESS, "半按对焦", HALF_PRESS_MS)
    }

    companion object {
        const val MAX_STEPS = 40
        const val STEP_UP = 0x01L
        const val STEP_DOWN = 0xFFL
        const val BUTTON_DOWN = 2L
        const val BUTTON_UP = 1L
        private const val BUTTON_HOLD_MS = 120L
        private const val HALF_PRESS_MS = 300L
        private const val SETTLE_MS = 80L
        private const val SETTLE_TRIES = 8
    }
}
