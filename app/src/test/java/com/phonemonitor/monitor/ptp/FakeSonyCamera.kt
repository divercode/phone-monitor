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
) : BulkPipe {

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
        if (length == 0) return 0
        val bb = ByteBuffer.wrap(buffer, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        val len = bb.int
        val type = bb.short.toInt()
        val code = bb.short.toInt() and 0xFFFF
        val tid = bb.int
        check(len == length) { "测试假设：命令容器一次写完" }
        check(type == 1) { "只模拟命令容器" }
        val params = IntArray((len - 12) / 4) { bb.int }
        commands += code
        handle(code, tid, params)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int {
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
                if (phases == listOf(1, 2) && params[0] == 0x012C) {
                    extInfoAfterPhase2 = true
                    sendData(code, tid, ByteArray(300) { 1 })
                    respond(OK, tid)
                } else {
                    respond(0x2006, tid)
                }
            }
            0x1015 -> {
                sendData(code, tid, byteArrayOf(if (liveViewReady) 1 else 0))
                respond(OK, tid)
            }
            0x1009 -> {
                if (params[0] != 0xFFFFC002.toInt()) {
                    respond(0x2009, tid)
                } else if (!liveViewReady) {
                    respond(0x2019, tid)
                } else {
                    sendData(code, tid, liveViewObject())
                    respond(OK, tid)
                }
            }
            else -> respond(0x2005, tid)
        }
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
