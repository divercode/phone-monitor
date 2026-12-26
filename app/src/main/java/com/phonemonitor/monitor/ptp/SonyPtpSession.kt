package com.phonemonitor.monitor.ptp

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import java.util.Locale

/**
 * 一条到索尼相机（USB 连接模式 = 电脑遥控 / PC Remote）的 PTP 会话。
 *
 * 封装 ISO 15740 会话 + 索尼 SDIO 扩展握手 + 实时取景取帧，诊断（[PtpProbe]）与
 * 取流（[PtpFrameSource]）共用。所有方法都是阻塞的，必须在工作线程调用，且同一会话
 * 只能由一个线程使用。
 *
 * 用完必须 [close]：会话不关闭相机会卡在遥控状态，要断电/重插才能恢复。
 */
class SonyPtpSession internal constructor(
    private val transport: PtpTransport,
    /** 释放 USB 接口与连接（单测里为空操作） */
    private val releaseUsb: () -> Unit,
    /**
     * 读事件端点（interrupt IN）：(缓冲, 超时ms) → 字节数，≤0 表示没有事件。
     * 没有事件端点时为 null。
     */
    private val readEvent: ((ByteArray, Int) -> Int)? = null,
) {
    /** PTP 事件（来自 interrupt 端点） */
    class Event(val code: Int, val params: IntArray)

    private var sessionOpen = false
    private var eventThread: Thread? = null

    @Volatile
    private var eventsRunning = false

    /** 收到的事件总数（诊断用） */
    @Volatile
    var eventCount = 0
        private set

    /**
     * 后台持续读取事件端点。相机的事件队列不被读走时，个别固件会停发实时取景；
     * 顺便把 0xC203（属性变化）里的 0xD221 取景状态变化记进日志。
     */
    fun startEventPump(log: (String) -> Unit) {
        val reader = readEvent ?: return
        if (eventThread != null) return
        eventsRunning = true
        eventThread = Thread({
            val buf = ByteArray(1024)
            while (eventsRunning) {
                val n = runCatching { reader(buf, EVENT_POLL_MS) }.getOrDefault(-1)
                if (!eventsRunning) break
                if (n < 12) {
                    if (n < 0) Thread.sleep(20) // 超时或无数据，稍等再读
                    continue
                }
                eventCount++
                val event = parseEvent(buf, n)
                if (event.code == EVENT_PROPERTY_CHANGED &&
                    event.params.contains(PROP_LIVE_VIEW_STATUS)
                ) {
                    log("事件：实时取景状态变化（0xC203 / 0xD221）")
                } else if (eventCount <= 5) {
                    log("事件 0x${hex(event.code)} 参数=${event.params.joinToString { "0x" + Integer.toHexString(it) }}")
                }
            }
        }, "PtpEvents").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopEventPump() {
        eventsRunning = false
        eventThread?.join((EVENT_POLL_MS + 300).toLong())
        eventThread = null
    }

    /** OpenSession；遇到"会话已打开"（上次异常退出的残留）会先关再开一次 */
    fun openSession(log: (String) -> Unit): Boolean {
        var open = transport.transaction(OP_OPEN_SESSION, intArrayOf(SESSION_ID))
        log("OpenSession 响应=0x${hex(open.code)}（${responseHint(open.code)}）")
        if (open.code == RESPONSE_SESSION_ALREADY_OPEN) {
            log("检测到残留会话，先 CloseSession 再重开…")
            runCatching { transport.transaction(OP_CLOSE_SESSION) }
            open = transport.transaction(OP_OPEN_SESSION, intArrayOf(SESSION_ID))
            log("OpenSession 重试响应=0x${hex(open.code)}（${responseHint(open.code)}）")
        } else if (open.code == RESPONSE_DEVICE_BUSY) {
            log("设备忙，500ms 后重试一次…")
            Thread.sleep(500)
            open = transport.transaction(OP_OPEN_SESSION, intArrayOf(SESSION_ID))
            log("OpenSession 重试响应=0x${hex(open.code)}（${responseHint(open.code)}）")
        }
        sessionOpen = open.code == RESPONSE_OK
        return sessionOpen
    }

    fun getDeviceInfo(log: (String) -> Unit) {
        val info = transport.transaction(OP_GET_DEVICE_INFO)
        log(
            "GetDeviceInfo 响应=0x${hex(info.code)}（${responseHint(info.code)}），" +
                "数据 ${info.data?.size ?: 0} 字节",
        )
    }

    /**
     * 索尼 SDIO 握手，顺序与 Sony Camera Remote Command 文档 / libgphoto2 一致：
     * SDIO_Connect(1) → SDIO_Connect(2) → SDIO_GetExtDeviceInfo → SDIO_Connect(3)。
     * 完成后相机才接受私有属性与实时取景对象。
     */
    fun handshake(log: (String) -> Unit): Boolean {
        for (phase in 1..2) {
            if (!sdioConnect(phase, log)) return false
        }

        var extOk = false
        // 相机刚进遥控状态时会先回 OK 但不带数据，要一直重试到拿到数据为止（libgphoto2 最多 20 次）；
        // v3.00 被拒再退到 v2.00。数据开头的 u16 就是相机实际使用的协议版本
        attempts@ for (attempt in 1..EXT_INFO_ATTEMPTS) {
            for (version in intArrayOf(PROTOCOL_V3, PROTOCOL_V2)) {
                val resp = transport.transaction(SDIO_GET_EXT_DEVICE_INFO, intArrayOf(version, 1))
                if (attempt == 1 || resp.dataLength >= 2) {
                    log(
                        "SDIO_GetExtDeviceInfo(ver=0x${hex(version)}) 第 $attempt 次 " +
                            "响应=0x${hex(resp.code)}（${responseHint(resp.code)}）" +
                            " 数据 ${resp.dataLength} 字节",
                    )
                }
                if (resp.code != RESPONSE_OK) continue
                val data = resp.data
                if (data != null && resp.dataLength >= 2) {
                    protocolVersion = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                    log("相机协议版本 0x${hex(protocolVersion)}（${if (legacyProtocol) "v2 旧版" else "v3"}）")
                    extOk = true
                    break@attempts
                }
                break // OK 但还没有数据：同一版本稍后再试
            }
            Thread.sleep(EXT_INFO_RETRY_MS)
        }
        if (!extOk) log("→ SDIO_GetExtDeviceInfo 未拿到数据，继续尝试 phase3（部分固件可忽略）")

        if (!sdioConnect(3, log)) return false

        // 必须听机身：写 1（电脑优先）后，机身上的模式拨盘和照片/视频切换都会失效，拔线才恢复。
        // 需要电脑优先才能改的参数由 SonyCameraController 临时切换，改完切回
        val priority = setPcPriority(false)
        log("设置机身拨盘优先(0xD25A=0) 响应=0x${hex(priority)}（${responseHint(priority)}）")
        return true
    }

    /** SDIO_GetExtDeviceInfo 返回的协议版本（0x012C = v3，0x00C8 = v2）；握手前为 0 */
    @Volatile
    var protocolVersion = 0
        private set

    /** 旧版（v2）协议：属性可写判断规则不同 */
    val legacyProtocol: Boolean get() = protocolVersion != 0 && protocolVersion < PROTOCOL_V3

    /** 0xD25A：false = 听机身拨盘（平时），true = 听电脑。返回响应码；不支持的机型会拒绝 */
    fun setPcPriority(enabled: Boolean): Int =
        setPropValue(PROP_PRIORITY_MODE, if (enabled) 1 else 0, SonyProps.DTC_INT8)

    private fun sdioConnect(phase: Int, log: (String) -> Unit): Boolean {
        val resp = transport.transaction(SDIO_CONNECT, intArrayOf(phase, 0, 0))
        log("SDIO_Connect phase$phase 响应=0x${hex(resp.code)}（${responseHint(resp.code)}）")
        if (resp.code != RESPONSE_OK) {
            log("→ SDIO_Connect 在 phase$phase 失败：相机不在电脑遥控模式，或固件协议版本不同")
        }
        return resp.code == RESPONSE_OK
    }

    /**
     * 取一帧实时取景对象。返回的 [PtpResponse.data] 用 [SonyLiveView.locateJpeg] 解析；
     * 响应码不是 OK（例如相机还没准备好）时 data 可能为空，调用方稍后重试即可。
     */
    fun getLiveViewObject(dataBuffer: DataBufferProvider? = null): PtpResponse =
        transport.transaction(
            OP_GET_OBJECT,
            intArrayOf(HANDLE_LIVE_VIEW),
            timeoutMs = LIVE_VIEW_TIMEOUT_MS,
            dataBuffer = dataBuffer,
        )

    /**
     * SDIO_GetAllExtDevicePropInfo：读全部属性（ISO/快门/光圈/录制状态/0xD221 取景状态等）。
     *
     * 索尼私有属性只能从这里读。**不要用标准的 GetDevicePropValue(0x1015)**：A7M4 不回错误码，
     * 而是直接 STALL bulk 端点，之后同一会话的所有命令都会写入失败（真机确认）。
     */
    fun getAllProps(): Map<Int, SonyProp>? {
        val resp = transport.transaction(SDIO_GET_ALL_EXT_DEVICE_PROP_INFO)
        val data = resp.data ?: return null
        if (resp.code != RESPONSE_OK) return null
        return SonyProps.parseAll(data, resp.dataLength, legacyProtocol)
    }

    /** 刚拍的照片的信息；相机还没准备好时返回 null。只能在 0xD215 就绪后调用 */
    fun capturedInfo(): CapturedInfo? {
        val resp = transport.transaction(OP_GET_OBJECT_INFO, intArrayOf(HANDLE_CAPTURED))
        val data = resp.data ?: return null
        if (resp.code != RESPONSE_OK) return null
        return parseObjectInfo(data, resp.dataLength)
    }

    /** 下载刚拍的照片，边收边交给 [sink] */
    fun downloadCaptured(sink: DataSink): PtpResponse =
        transport.transaction(
            OP_GET_OBJECT,
            intArrayOf(HANDLE_CAPTURED),
            timeoutMs = PHOTO_TIMEOUT_MS,
            dataSink = sink,
        )

    /** SDIO_SetExtDevicePropValue（0x9205）：按属性的数据类型写入绝对值，返回响应码 */
    fun setPropValue(code: Int, value: Long, dataType: Int): Int =
        transport.transaction(
            SDIO_SET_EXT_DEVICE_PROP_VALUE,
            intArrayOf(code),
            dataOut = SonyProps.pack(value, dataType),
        ).code

    /** SDIO_ControlDevice（0x9207）：按键/步进/对焦点等控制项，返回响应码 */
    fun controlDevice(code: Int, value: Long, dataType: Int): Int =
        transport.transaction(
            SDIO_CONTROL_DEVICE,
            intArrayOf(code),
            dataOut = SonyProps.pack(value, dataType),
        ).code

    /** 关会话 + 释放接口 + 关连接。任何路径（含异常/拔线）都要走到这里 */
    fun close() {
        stopEventPump()
        if (sessionOpen) {
            sessionOpen = false
            runCatching { transport.transaction(OP_CLOSE_SESSION, timeoutMs = 1000) }
        }
        runCatching { releaseUsb() }
    }

    companion object {
        const val SONY_VENDOR_ID = 0x054C

        private const val EVENT_POLL_MS = 300
        const val EVENT_PROPERTY_CHANGED = 0xC203

        /** 解析事件容器：12 字节头（长度/类型 4/事件码/事务 ID）+ 最多 3 个 u32 参数 */
        fun parseEvent(buf: ByteArray, n: Int): Event {
            val bb = java.nio.ByteBuffer.wrap(buf, 0, n).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val length = minOf(bb.int, n)
            bb.short // type
            val code = bb.short.toInt() and 0xFFFF
            bb.int // transaction id
            val count = ((length - 12).coerceAtLeast(0) / 4).coerceAtMost(3)
            return Event(code, IntArray(count) { bb.int })
        }

        /** 解析 PTP ObjectInfo：格式在 4、大小在 8、文件名（长度 + UTF-16LE）在 52；格式为 0 = 还没就绪 */
        fun parseObjectInfo(data: ByteArray, length: Int = data.size): CapturedInfo? {
            if (length < 53) return null
            val bb = java.nio.ByteBuffer.wrap(data, 0, length).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val format = bb.getShort(4).toInt() and 0xFFFF
            if (format == 0) return null
            val size = bb.getInt(8).toLong() and 0xFFFFFFFFL
            val chars = minOf(data[52].toInt() and 0xFF, (length - 53) / 2)
            val name = String(CharArray(chars) { bb.getChar(53 + it * 2) }).trimEnd('\u0000')
            return CapturedInfo(format, size, name)
        }

        const val RESPONSE_OK = 0x2001
        private const val RESPONSE_DEVICE_BUSY = 0x2019
        private const val RESPONSE_SESSION_ALREADY_OPEN = 0x201E

        private const val OP_GET_DEVICE_INFO = 0x1001
        private const val OP_OPEN_SESSION = 0x1002
        private const val OP_CLOSE_SESSION = 0x1003
        private const val OP_GET_OBJECT_INFO = 0x1008
        private const val OP_GET_OBJECT = 0x1009

        private const val SDIO_CONNECT = 0x9201
        private const val SDIO_GET_EXT_DEVICE_INFO = 0x9202
        private const val SDIO_SET_EXT_DEVICE_PROP_VALUE = 0x9205
        private const val SDIO_CONTROL_DEVICE = 0x9207
        private const val SDIO_GET_ALL_EXT_DEVICE_PROP_INFO = 0x9209
        private const val PROP_LIVE_VIEW_STATUS = 0xD221
        private const val PROP_PRIORITY_MODE = 0xD25A
        private const val EXT_INFO_ATTEMPTS = 20
        private const val EXT_INFO_RETRY_MS = 100L

        private const val PROTOCOL_V3 = 0x012C
        private const val PROTOCOL_V2 = 0x00C8

        /** 实时取景图像的固定对象句柄 */
        private const val HANDLE_LIVE_VIEW = 0xFFFFC002.toInt()

        /** 刚拍的照片的固定对象句柄 */
        private const val HANDLE_CAPTURED = 0xFFFFC001.toInt()
        private const val PHOTO_TIMEOUT_MS = 10_000
        private const val LIVE_VIEW_TIMEOUT_MS = 2500
        private const val SESSION_ID = 1

        private const val ACTION_USB_PERMISSION = "com.phonemonitor.USB_PERMISSION"

        fun findSonyDevice(manager: UsbManager): UsbDevice? =
            manager.deviceList.values.firstOrNull { it.vendorId == SONY_VENDOR_ID }

        /** 弹系统 USB 授权框；结果用 [UsbManager.hasPermission] 轮询 */
        fun requestPermission(context: Context, manager: UsbManager, device: UsbDevice) {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            var flags = PendingIntent.FLAG_UPDATE_CURRENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                flags = flags or PendingIntent.FLAG_MUTABLE
            }
            val pending = PendingIntent.getBroadcast(context, 0, intent, flags)
            manager.requestPermission(device, pending)
        }

        /** 打开设备并认领 PTP 接口（需已有 USB 权限）。失败返回 null，原因写进 log */
        fun open(
            manager: UsbManager,
            device: UsbDevice,
            log: (String) -> Unit,
            /** 上次会话异常中断时为 true：先做 PTP 设备复位 + 重置端点（清 HALT 与数据切换位） */
            reset: Boolean = false,
        ): SonyPtpSession? {
            val resolved = findInterface(device)
            if (resolved == null) {
                log("没有找到可用的 bulk 接口（相机可能处于 MSC/充电模式）")
                return null
            }
            val (intf, inEp, outEp) = resolved
            val eventEp = (0 until intf.endpointCount).map { intf.getEndpoint(it) }.firstOrNull {
                it.type == UsbConstants.USB_ENDPOINT_XFER_INT && it.direction == UsbConstants.USB_DIR_IN
            }
            log(
                "使用接口 #${intf.id} class=${intf.interfaceClass} " +
                    "subclass=${intf.interfaceSubclass} protocol=${intf.interfaceProtocol}",
            )
            val connection = manager.openDevice(device)
            if (connection == null) {
                log("openDevice 失败（设备可能被其他程序占用）")
                return null
            }
            if (!connection.claimInterface(intf, true)) {
                log("claimInterface 失败（相机可能被其他 App 占用，或 USB 需要重插）")
                runCatching { connection.close() }
                return null
            }
            if (reset) {
                log("上次传输中断，复位 USB PTP 管道…")
                // PTP over USB 类请求 Device Reset (0x66)
                val devReset = connection.controlTransfer(0x21, 0x66, 0, intf.id, null, 0, 1000)
                // 不能直接发 CLEAR_FEATURE(ENDPOINT_HALT) 控制包：那样只复位了相机一侧的
                // DATA0/1 切换位，主机侧没变，两边错位后第一包数据会被静默丢掉。
                // SET_INTERFACE 由内核处理，会同时复位两侧切换位并清 HALT
                // （单 altsetting 设备 STALL 时内核自动退回逐个 clear_halt）
                val setIntf = connection.setInterface(intf)
                log("Device Reset 结果=$devReset，SET_INTERFACE ${if (setIntf) "成功" else "失败"}")
            }
            // 排空 IN 端点里上次残留的半截容器，否则第一个事务会读到垃圾数据
            val drain = ByteArray(16384)
            var drained = 0
            for (i in 0 until 16) {
                val n = connection.bulkTransfer(inEp, drain, drain.size, 30)
                if (n <= 0) break
                drained += n
            }
            if (drained > 0) log("已丢弃残留数据 $drained 字节")
            // bulkTransfer 对 interrupt 端点同样可用，且与 bulk 端点的读写可以并发
            val readEvent: ((ByteArray, Int) -> Int)? = eventEp?.let { ep ->
                { buf: ByteArray, timeout: Int -> connection.bulkTransfer(ep, buf, buf.size, timeout) }
            }
            return SonyPtpSession(
                PtpTransport(connection, inEp, outEp),
                releaseUsb = {
                    runCatching { connection.releaseInterface(intf) }
                    connection.close()
                },
                readEvent = readEvent,
            )
        }

        private fun findInterface(
            device: UsbDevice,
        ): Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? {
            val candidates = (0 until device.interfaceCount).mapNotNull { index ->
                val intf = device.getInterface(index)
                var inEp: UsbEndpoint? = null
                var outEp: UsbEndpoint? = null
                for (i in 0 until intf.endpointCount) {
                    val ep = intf.getEndpoint(i)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) inEp = ep else outEp = ep
                }
                val a = inEp
                val b = outEp
                if (a != null && b != null) Triple(intf, a, b) else null
            }
            // 优先 PTP 标准接口类 6（Still Image），其次任意带 bulk 收发的接口
            return candidates.firstOrNull { it.first.interfaceClass == 6 }
                ?: candidates.firstOrNull()
        }

        fun responseHint(code: Int): String = when (code) {
            0x2001 -> "成功"
            0x2002 -> "通用错误"
            0x2003 -> "会话未打开"
            0x2004 -> "事务 ID 非法"
            0x2005 -> "操作不支持"
            0x2006 -> "参数不支持"
            0x2009 -> "对象句柄无效"
            0x200A -> "属性不支持"
            0x200F -> "拒绝访问"
            0x2019 -> "设备忙"
            0x201E -> "会话已打开"
            else -> "未知响应"
        }

        fun hex(value: Int): String = String.format(Locale.US, "%04X", value and 0xFFFF)
    }
}
