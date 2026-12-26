package com.phonemonitor.monitor.ptp

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 模拟一台处于「电脑遥控」模式的索尼相机（USB bulk 端）。
 *
 * 按真实 USB 语义出数据：相机发出的每个 PTP 容器是一次传输，按 [packetSize] 分包；
 * 主机一次读取若不是包大小的整数倍、而传输里还有更多数据，真机会 EOVERFLOW——
 * 这里同样返回 -1，用来抓"读取没对齐"的 bug。容器长度恰为包大小整数倍时追加 ZLP。
 */
class FakeSonyCamera(
    val packetSize: Int = 512,
    var sessionOpen: Boolean = false,
    /** 实时取景对象中 JPEG 前的填充字节数（模拟不同固件） */
    private val liveViewPadding: Int = 200,
    /** JPEG 大小（跨多个 16KB 块，验证大数据阶段） */
    private val jpegSize: Int = 150_000,
    /** 是否接受 SDIO_SetExtDevicePropValue 直接写绝对值（false = 只认步进，模拟老机身） */
    var absoluteSetSupported: Boolean = true,
    /** 0x9209 是否带第二个「可设置值」列表（2024 年后的新机身格式） */
    private val secondEnumList: Boolean = false,
    /** 相机实际协议版本：0x012C = v3；0x00C8 = v2（拒绝 v3 的 GetExtDeviceInfo） */
    val protocolVersion: Int = 0x012C,
    /** GetExtDeviceInfo 前几次只回 OK 不带数据（相机刚进遥控状态还没准备好） */
    private var extInfoEmptyReplies: Int = 0,
    /** 是否认识 0xD25A PC 优先模式 */
    private val priorityModeSupported: Boolean = true,
    /** 由机身拨盘决定的属性：只有电脑优先时才接受写入 */
    private val dialControlled: Set<Int> = emptySet(),
    /** 新值要过几次读取才反映出来（镜头光圈动作有延迟） */
    private val settleReads: Int = 0,
) : BulkPipe {

    /** 写入过的 0xD25A 值（null = 没写过） */
    var priorityMode: Long? = null

    /** 接下来几次实时取景要返回的错误码（取完再正常出帧） */
    val liveViewErrors = ArrayDeque<Int>()

    /** 往输出队列塞一个事务 ID 对不上的数据容器，模拟上一个超时事务迟到的数据 */
    fun queueStaleData(size: Int) {
        outbox.addLast(container(2, 0x1009, 0x7FFF_0000, ByteArray(size) { 0x33 }))
    }

    /** 模拟的相机属性：属性码 → (数据类型, 当前值, 可选值) */
    class Prop(val dataType: Int, var current: Long, val values: LongArray)

    val props = linkedMapOf(
        0xD21E to Prop(0x0006, 800, longArrayOf(0xFFFFFF, 100, 200, 400, 800, 1600, 3200)),
        0xD20D to Prop(
            0x0006,
            (1L shl 16) or 50,
            longArrayOf((1L shl 16) or 25, (1L shl 16) or 50, (1L shl 16) or 100, (1L shl 16) or 200),
        ),
        0x5007 to Prop(0x0004, 280, longArrayOf(180, 200, 280, 400, 560)),
        0x5010 to Prop(0x0003, 0, longArrayOf(-1000, -700, -300, 0, 300, 700, 1000)),
        0xD21D to Prop(0x0002, 0, longArrayOf(0, 1)),
        0xD215 to Prop(0x0004, 0, longArrayOf(0)),
        0xD26A to Prop(0x0002, 1, longArrayOf(1, 2)),
        0xD222 to Prop(0x0004, 0x10, longArrayOf(1, 0x11, 0x10)),
    )

    private val photos = ArrayDeque<Pair<String, ByteArray>>()

    /** 模拟按快门：照片进入相机内存，等主机来取 */
    fun takePhoto(name: String, data: ByteArray) {
        photos.addLast(name to data)
        updatePhotoCount()
    }

    private fun updatePhotoCount() {
        props.getValue(0xD215).current = if (photos.isEmpty()) 0 else 0x8000L + photos.size
    }

    private fun objectInfo(name: String, size: Int): ByteArray {
        val bb = ByteBuffer.allocate(53 + (name.length + 1) * 2 + 3).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(4, (if (name.endsWith(".JPG")) 0x3801 else 0xB101).toShort())
        bb.putInt(8, size)
        bb.put(52, (name.length + 1).toByte())
        name.forEachIndexed { i, c -> bb.putChar(53 + i * 2, c) }
        return bb.array()
    }

    /** 收到的 ControlDevice 记录：(属性码, 数据) */
    val controls = mutableListOf<Pair<Int, ByteArray>>()
    var halfPresses = 0
    var afPosition: Long? = null

    private var settling: Triple<Prop, Long, Int>? = null
    private var pendingDataCommand: Triple<Int, Int, IntArray>? = null

    /** 端点已 STALL：复位前所有收发都立即失败 */
    var stalled = false
        private set

    val commands = mutableListOf<Int>()
    var closeCount = 0
    private var phases = mutableListOf<Int>()
    private var extInfoAfterPhase2 = false
    private val outbox = ArrayDeque<ByteArray>()
    private var current: ByteArray? = null
    private var currentPos = 0
    private var pendingZlp = false

    /** 最近一次实时取景里的 JPEG，用于校验 */
    val jpeg: ByteArray = ByteArray(jpegSize) { (it * 31 + 7).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte()
        it[jpegSize - 2] = 0xFF.toByte(); it[jpegSize - 1] = 0xD9.toByte()
    }

    val liveViewReady: Boolean
        get() = phases == listOf(1, 2, 3) && extInfoAfterPhase2

    override val inPacketSize: Int get() = packetSize
    override val outPacketSize: Int get() = packetSize

    override fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (stalled) return -1
        if (length == 0) return 0
        val bb = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.int
        val type = bb.short.toInt()
        val code = bb.short.toInt() and 0xFFFF
        val tid = bb.int
        check(len == length) { "测试假设：容器一次写完" }
        if (type == 2) {
            val pending = checkNotNull(pendingDataCommand) { "数据容器前没有对应的命令" }
            pendingDataCommand = null
            check(pending.first == code && pending.second == tid) { "数据容器与命令不匹配" }
            val payload = ByteArray(len - 12).also { bb.get(it) }
            handleData(code, tid, pending.third, payload)
            return length
        }
        check(type == 1) { "只模拟命令/数据容器" }
        val params = IntArray((len - 12) / 4) { bb.int }
        commands += code
        if (code == 0x9205 || code == 0x9207) {
            pendingDataCommand = Triple(code, tid, params) // 等主机发数据阶段
        } else {
            handle(code, tid, params)
        }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
        if (stalled) return -1
        if (current == null) {
            if (pendingZlp) {
                pendingZlp = false
                return 0
            }
            current = outbox.removeFirstOrNull() ?: return -1 // 没有数据 = 超时
            currentPos = 0
        }
        val data = current!!
        val remaining = data.size - currentPos
        if (length < remaining && length % packetSize != 0) return -1 // EOVERFLOW
        val n = minOf(length, remaining)
        System.arraycopy(data, currentPos, buffer, offset, n)
        currentPos += n
        if (currentPos == data.size) {
            current = null
            pendingZlp = data.size % packetSize == 0
        }
        return n
    }

    // ---------------------------------------------------------------- camera logic

    private fun handle(code: Int, tid: Int, params: IntArray) {
        when (code) {
            0x1002 -> if (sessionOpen) {
                respond(0x201E, tid)
            } else {
                sessionOpen = true
                respond(OK, tid)
            }
            0x1003 -> {
                sessionOpen = false
                closeCount++
                phases.clear()
                extInfoAfterPhase2 = false
                respond(OK, tid)
            }
            else -> if (!sessionOpen) respond(0x2003, tid) else handleInSession(code, tid, params)
        }
    }

    private fun handleInSession(code: Int, tid: Int, params: IntArray) {
        when (code) {
            0x1001 -> {
                // 长度凑成 12 + 1012 = 1024，恰好是包大小整数倍，必须跟 ZLP
                sendData(code, tid, ByteArray(1024 - 12) { 0x41 })
                respond(OK, tid)
            }
            0x9201 -> {
                phases += params[0]
                respond(OK, tid)
            }
            0x9202 -> {
                if (phases == listOf(1, 2) && params[0] == protocolVersion) {
                    if (extInfoEmptyReplies > 0) {
                        extInfoEmptyReplies--
                        respond(OK, tid) // OK 但没有数据阶段
                        return
                    }
                    extInfoAfterPhase2 = true
                    val info = ByteArray(300) { 1 }
                    info[0] = (protocolVersion and 0xFF).toByte()
                    info[1] = (protocolVersion shr 8).toByte()
                    sendData(code, tid, info)
                    respond(OK, tid)
                } else {
                    respond(0x2006, tid)
                }
            }
            // 真机（A7M4）不支持标准 GetDevicePropValue：不回错误码，直接 STALL 端点
            0x1015 -> stalled = true
            0x1008 -> {
                val (name, data) = checkNotNull(photos.firstOrNull()) { "没有照片时读 0xFFFFC001 会卡死真机" }
                sendData(code, tid, objectInfo(name, data.size))
                respond(OK, tid)
            }
            0x1009 -> {
                if (params[0] == 0xFFFFC001.toInt()) {
                    sendData(code, tid, photos.removeFirst().second)
                    updatePhotoCount()
                    respond(OK, tid)
                } else if (params[0] != 0xFFFFC002.toInt()) {
                    respond(0x2009, tid)
                } else if (!liveViewReady) {
                    respond(0x2019, tid)
                } else if (liveViewErrors.isNotEmpty()) {
                    respond(liveViewErrors.removeFirst(), tid)
                } else {
                    sendData(code, tid, liveViewObject())
                    respond(OK, tid)
                }
            }
            0x9209 -> {
                settling?.let { (p, v, left) ->
                    if (left <= 1) p.current = v
                    settling = if (left <= 1) null else Triple(p, v, left - 1)
                }
                sendData(code, tid, allPropsPayload())
                respond(OK, tid)
            }
            else -> respond(0x2005, tid)
        }
    }

    private fun readValue(payload: ByteArray): Long {
        var v = 0L
        for (i in payload.indices) v = v or ((payload[i].toLong() and 0xFF) shl (8 * i))
        return v
    }

    private fun handleData(code: Int, tid: Int, params: IntArray, payload: ByteArray) {
        if (!sessionOpen) return respond(0x2003, tid)
        val prop = params[0]
        when (code) {
            0x9205 -> {
                if (prop == 0xD25A) {
                    if (!priorityModeSupported) return respond(0x200A, tid)
                    check(payload.size == 1) { "0xD25A 应为 INT8" }
                    priorityMode = readValue(payload)
                    return respond(OK, tid)
                }
                if (prop in dialControlled && priorityMode != 1L) return respond(0x200F, tid)
                val p = props[prop]
                if (!absoluteSetSupported || p == null) return respond(0x2005, tid)
                val raw = readValue(payload)
                val size = payload.size
                val value = if (p.dataType == 0x0003 && size == 2) raw.toShort().toLong() else raw
                if (value !in p.values) return respond(0x2006, tid)
                if (settleReads > 0) {
                    settling = Triple(p, value, settleReads)
                } else {
                    p.current = value
                }
                respond(OK, tid)
            }
            0x9207 -> {
                controls += prop to payload
                val raw = readValue(payload)
                when (prop) {
                    0xD2C8 -> if (raw == 2L) props.getValue(0xD21D).current = 1 - props.getValue(0xD21D).current
                    0xD2C1 -> if (raw == 2L) halfPresses++
                    0xD2DC -> afPosition = raw
                    else -> {
                        val p = props[prop] ?: return respond(0x2005, tid)
                        val idx = p.values.indexOf(p.current)
                        val next = if (raw == 0x01L) idx + 1 else idx - 1
                        p.current = p.values[next.coerceIn(0, p.values.size - 1)]
                    }
                }
                respond(OK, tid)
            }
        }
    }

    /** 按 libgphoto2 ptp_unpack_Sony_DPD 的格式拼出 0x9209 数据 */
    private fun allPropsPayload(): ByteArray {
        val bb = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(props.size)
        bb.putInt(0)
        fun put(dataType: Int, v: Long) = when (dataType) {
            0x0001, 0x0002 -> bb.put(v.toByte())
            0x0003, 0x0004 -> bb.putShort(v.toShort())
            else -> bb.putInt(v.toInt())
        }
        for ((code, p) in props) {
            bb.putShort(code.toShort())
            bb.putShort(p.dataType.toShort())
            bb.put(1.toByte()) // GetSet = 可读写
            bb.put(1.toByte()) // IsEnabled
            put(p.dataType, p.values.first()) // 默认值
            put(p.dataType, p.current)
            bb.put(2.toByte()) // 枚举
            if (secondEnumList) {
                // 第一个列表故意放一个不同的值，验证解析器用的是第二个列表
                bb.putShort(1)
                put(p.dataType, p.values.last())
            }
            bb.putShort(p.values.size.toShort())
            for (v in p.values) put(p.dataType, v)
        }
        return bb.array().copyOf(bb.position())
    }

    private fun liveViewObject(): ByteArray {
        val out = ByteArrayOutputStream()
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(8 + liveViewPadding)
        header.putInt(jpeg.size)
        out.write(header.array())
        out.write(ByteArray(liveViewPadding))
        out.write(jpeg)
        out.write(ByteArray(64) { 0x7E }) // v3.00 追加的对焦框信息
        return out.toByteArray()
    }

    private fun sendData(code: Int, tid: Int, payload: ByteArray) {
        outbox.addLast(container(2, code, tid, payload))
    }

    private fun respond(code: Int, tid: Int) {
        outbox.addLast(container(3, code, tid, ByteArray(0)))
    }

    private fun container(type: Int, code: Int, tid: Int, payload: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(12 + payload.size)
        bb.putShort(type.toShort())
        bb.putShort(code.toShort())
        bb.putInt(tid)
        bb.put(payload)
        return bb.array()
    }

    companion object {
        const val OK = 0x2001
    }
}
