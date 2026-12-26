package com.phonemonitor.monitor.ptp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * 索尼相机属性（SDIO_GetAllExtDevicePropInfo 0x9209 返回的数据集）。
 *
 * 数据格式与 libgphoto2 `ptp_unpack_Sony_DPD` 一致：
 * 8 字节头（条目数 u32 + 保留 u32），之后每条：
 *   属性码 u16 / 数据类型 u16 / GetSet u8 / IsEnabled u8 / 默认值 / 当前值 / FormFlag u8 / Form
 * Form：1 = 范围（最小/最大/步长），2 = 枚举（u16 个数 + 值）。
 * 2024 年后的新机身在枚举后面还跟一个「可设置值」列表（u16 个数 < 0x200 时判定为第二个列表，
 * 有的话用它代替第一个）。
 */
class SonyProp(
    val code: Int,
    val dataType: Int,
    /** v3：0 = 只读，1 = 可读写；v2：最高位 0x80 = 控制项 */
    val getSet: Int,
    /** 0 = 不可用（灰），1 = 可用，2 = 仅显示 */
    val isEnabled: Int,
    /** 当前值（整数类型；字符串/数组类型为 null） */
    val current: Long?,
    /** 枚举可选值（没有枚举时为空） */
    val values: LongArray,
    val rangeMin: Long? = null,
    val rangeMax: Long? = null,
    val rangeStep: Long? = null,
    /** 旧版（v2）协议的属性表：GetSet 最高位表示控制项，IsEnabled 只有 0/1 */
    val legacy: Boolean = false,
) {
    /**
     * 能否在界面上修改。v3：GetSet = 1 且 IsEnabled = 1（0 = 灰、2 = 仅显示）；
     * v2（与 libgphoto2 一致）：GetSet 最高位是控制项（按键类，可写），否则看 IsEnabled = 1。
     */
    val writable: Boolean
        get() = if (legacy) (getSet and 0x80) != 0 || isEnabled == 1 else getSet == 1 && isEnabled == 1
}

object SonyProps {

    // ---------------------------------------------------------------- 属性码（libgphoto2 ptp.h）

    const val WHITE_BALANCE = 0x5005
    const val F_NUMBER = 0x5007
    const val EXPOSURE_PROGRAM = 0x500E
    const val EXPOSURE_BIAS = 0x5010
    const val SHUTTER_SPEED = 0xD20D
    const val BATTERY_LEVEL = 0xD218
    const val MOVIE_RECORDING_STATE = 0xD21D
    const val ISO = 0xD21E
    const val LIVE_VIEW_STATUS = 0xD221

    /** 取景图像质量：1 = 标准，2 = 高 */
    const val LIVE_VIEW_QUALITY = 0xD26A

    /** 相机内存里待取的照片：> 0x8000 = 有照片可取 */
    const val OBJECT_IN_MEMORY = 0xD215

    /** 照片保存位置：1 = 电脑，0x10 = 相机，0x11 = 电脑 + 相机 */
    const val STILL_DESTINATION = 0xD222
    const val DESTINATION_BOTH = 0x11L

    // 控制项（SDIO_ControlDevice 0x9207）
    const val CONTROL_HALF_PRESS = 0xD2C1
    const val CONTROL_MOVIE_REC = 0xD2C8
    const val CONTROL_AF_AREA_POSITION = 0xD2DC

    /** 触摸对焦坐标系：640×480 */
    const val TOUCH_MAX_X = 639
    const val TOUCH_MAX_Y = 479

    // ---------------------------------------------------------------- 数据类型

    const val DTC_INT8 = 0x0001
    const val DTC_UINT8 = 0x0002
    const val DTC_INT16 = 0x0003
    const val DTC_UINT16 = 0x0004
    const val DTC_INT32 = 0x0005
    const val DTC_UINT32 = 0x0006
    const val DTC_INT64 = 0x0007
    const val DTC_UINT64 = 0x0008
    const val DTC_STR = 0xFFFF
    private const val DTC_ARRAY_MASK = 0x4000

    /** 整数类型的字节数；不是整数类型返回 0 */
    fun scalarSize(dataType: Int): Int = when (dataType) {
        DTC_INT8, DTC_UINT8 -> 1
        DTC_INT16, DTC_UINT16 -> 2
        DTC_INT32, DTC_UINT32 -> 4
        DTC_INT64, DTC_UINT64 -> 8
        0x0009, 0x000A -> 16
        else -> 0
    }

    private fun signed(dataType: Int) = dataType == DTC_INT8 || dataType == DTC_INT16 ||
        dataType == DTC_INT32 || dataType == DTC_INT64

    /** 把整数值按数据类型打包成小端字节（用于 SetExtDevicePropValue / ControlDevice 数据阶段） */
    fun pack(value: Long, dataType: Int): ByteArray {
        val size = scalarSize(dataType).coerceIn(1, 8)
        val bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(value)
        return bb.array().copyOf(size)
    }

    // ---------------------------------------------------------------- 解析

    private class Reader(val buf: ByteBuffer, val end: Int) {
        fun remaining() = end - buf.position()
        fun need(n: Int) = check(remaining() >= n) { "属性数据截断" }
        fun u8(): Int {
            need(1); return buf.get().toInt() and 0xFF
        }
        fun u16(): Int {
            need(2); return buf.short.toInt() and 0xFFFF
        }
        fun peekU16(): Int? = if (remaining() >= 2) buf.getShort(buf.position()).toInt() and 0xFFFF else null
        fun u32(): Long {
            need(4); return buf.int.toLong() and 0xFFFFFFFFL
        }
        fun skip(n: Int) {
            need(n); buf.position(buf.position() + n)
        }

        /** 读一个值；整数类型返回数值，其他类型跳过并返回 null */
        fun value(dataType: Int): Long? {
            val size = scalarSize(dataType)
            return when {
                dataType == DTC_STR -> {
                    val chars = u8()
                    skip(chars * 2)
                    null
                }
                dataType and DTC_ARRAY_MASK != 0 -> {
                    val count = u32()
                    val elem = scalarSize(dataType and DTC_ARRAY_MASK.inv())
                    check(elem > 0 && count <= 100_000) { "数组类型 0x${Integer.toHexString(dataType)}" }
                    skip((count * elem).toInt())
                    null
                }
                size == 0 -> error("未知数据类型 0x${Integer.toHexString(dataType)}")
                size == 16 -> {
                    skip(16)
                    null
                }
                else -> {
                    need(size)
                    var v = 0L
                    for (i in 0 until size) v = v or ((buf.get().toLong() and 0xFF) shl (8 * i))
                    if (signed(dataType) && size < 8) {
                        val shift = 64 - 8 * size
                        v = (v shl shift) shr shift
                    }
                    v
                }
            }
        }
    }

    /**
     * 解析 0x9209 的完整数据。遇到无法解析的条目时停止并返回已解析的部分
     * （与 libgphoto2 行为一致，不让一个新属性类型拖垮整个界面）。
     */
    fun parseAll(data: ByteArray, length: Int = data.size, legacy: Boolean = false): Map<Int, SonyProp> {
        val out = LinkedHashMap<Int, SonyProp>()
        if (length <= 8) return out
        val reader = Reader(ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN), length)
        reader.skip(8)
        while (reader.remaining() >= 6) {
            val prop = runCatching { parseOne(reader, legacy) }.getOrNull() ?: break
            out[prop.code] = prop
        }
        return out
    }

    private fun parseOne(r: Reader, legacy: Boolean): SonyProp {
        val code = r.u16()
        val dataType = r.u16()
        val getSet = r.u8()
        val isEnabled = r.u8()
        r.value(dataType) // 出厂默认值
        if (dataType == DTC_STR && r.remaining() == 0) {
            return SonyProp(code, dataType, getSet, isEnabled, null, LongArray(0), legacy = legacy)
        }
        val current = r.value(dataType)
        var values = LongArray(0)
        var min: Long? = null
        var max: Long? = null
        var step: Long? = null
        val formFlag = if (r.remaining() >= 1) r.u8() else 0
        when (formFlag) {
            1 -> {
                min = r.value(dataType)
                max = r.value(dataType)
                step = r.value(dataType)
            }
            2 -> {
                values = readEnum(r, dataType)
                // 新机身的第二个列表（可设置值）。没有的话下两个字节是下一条的属性码（≥ 0x5000）
                val next = r.peekU16()
                if (next != null && next < 0x200) values = readEnum(r, dataType)
            }
        }
        return SonyProp(code, dataType, getSet, isEnabled, current, values, min, max, step, legacy)
    }

    private fun readEnum(r: Reader, dataType: Int): LongArray {
        val n = r.u16()
        return LongArray(n) { r.value(dataType) ?: 0L }
    }

    // ---------------------------------------------------------------- 显示格式

    /** 快门：高 16 位分子、低 16 位分母；0 = B 门 */
    fun formatShutter(v: Long): String {
        if (v == 0L) return "BULB"
        val num = (v shr 16 and 0xFFFF).toInt()
        val den = (v and 0xFFFF).toInt()
        if (den == 0) return "--"
        return when {
            num == 1 && den > 1 -> "1/$den"
            num % den == 0 -> "${num / den}\""
            else -> String.format(Locale.US, "%.1f\"", num.toDouble() / den)
        }
    }

    /** 光圈：值 ×100 */
    fun formatFNumber(v: Long): String {
        if (v <= 0) return "--"
        val f = v / 100.0
        return if (f >= 10) String.format(Locale.US, "F%.0f", f) else String.format(Locale.US, "F%.1f", f)
    }

    /** ISO：低 24 位为数值，0xFFFFFF = AUTO；高位是多帧降噪标志 */
    fun formatIso(v: Long): String {
        val iso = v and 0xFFFFFF
        val mfnr = (v shr 24) and 0xFF
        val base = if (iso == 0xFFFFFFL) "AUTO" else iso.toString()
        return if (mfnr != 0L) "$base NR" else base
    }

    /** 曝光补偿：INT16，单位 1/1000 EV */
    fun formatExposureBias(v: Long): String {
        val ev = v / 1000.0
        return when {
            v == 0L -> "±0.0"
            ev > 0 -> String.format(Locale.US, "+%.1f", ev)
            else -> String.format(Locale.US, "%.1f", ev)
        }
    }

    fun formatWhiteBalance(v: Long): String = when (v.toInt()) {
        0x0002 -> "AWB"
        0x0004 -> "日光"
        0x8011 -> "阴影"
        0x8010 -> "阴天"
        0x0006 -> "白炽灯"
        0x8001 -> "荧光-暖白"
        0x8002 -> "荧光-冷白"
        0x8003 -> "荧光-日白"
        0x8004 -> "荧光-日光"
        0x0007 -> "闪光灯"
        0x8030 -> "水下"
        0x8012 -> "色温"
        0x8020, 0x8021, 0x8022, 0x8023 -> "自定义${v.toInt() - 0x801F}"
        else -> "0x" + Integer.toHexString(v.toInt()).uppercase(Locale.US)
    }

    fun formatBattery(v: Long): String = if (v < 0 || v > 100) "--" else "$v%"

    /** 按属性码选择格式化函数 */
    fun format(code: Int, v: Long): String = when (code) {
        SHUTTER_SPEED -> formatShutter(v)
        F_NUMBER -> formatFNumber(v)
        ISO -> formatIso(v)
        EXPOSURE_BIAS -> formatExposureBias(v)
        WHITE_BALANCE -> formatWhiteBalance(v)
        BATTERY_LEVEL -> formatBattery(v)
        else -> v.toString()
    }
}

/** 相机当前状态快照（UI 显示用） */
class CameraState(
    val connected: Boolean,
    val props: Map<Int, SonyProp>,
) {
    fun value(code: Int): Long? = props[code]?.current

    fun text(code: Int): String = value(code)?.let { SonyProps.format(code, it) } ?: "--"

    /** 0xD21D：非 0 = 正在录制 */
    val recording: Boolean get() = (value(SonyProps.MOVIE_RECORDING_STATE) ?: 0L) != 0L

    companion object {
        val DISCONNECTED = CameraState(false, emptyMap())
    }
}

/** 发给相机的控制命令（由取流线程在两帧之间执行） */
sealed class CameraCommand {
    /** 把属性设成枚举里的某个值 */
    class SetValue(val code: Int, val value: Long) : CameraCommand()

    /** 属性按枚举顺序走 [delta] 档（+1 / -1） */
    class Step(val code: Int, val delta: Int) : CameraCommand()

    /** 按一下录像键（开始/停止切换） */
    object ToggleRecording : CameraCommand()

    /** 触摸对焦：画面内归一化坐标（0..1，左上角为原点） */
    class TouchFocus(val x: Float, val y: Float) : CameraCommand()
}
