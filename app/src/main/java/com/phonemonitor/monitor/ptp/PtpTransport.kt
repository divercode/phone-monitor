package com.phonemonitor.monitor.ptp

import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * PTP 响应。[data] 可能是调用方提供的复用缓冲区（比实际数据大），
 * 有效长度以 [dataLength] 为准。
 */
class PtpResponse(
    val code: Int,
    val params: IntArray,
    val data: ByteArray?,
    val dataLength: Int = data?.size ?: 0,
)

/** 给数据阶段提供缓冲区：参数是需要的字节数，返回容量不小于它的数组 */
typealias DataBufferProvider = (Int) -> ByteArray

/** 边收边处理数据阶段（缓冲, 偏移, 长度），用于照片这类放不进内存的大对象 */
typealias DataSink = (ByteArray, Int, Int) -> Unit

/** USB bulk 收发抽象：真机用 [UsbBulkPipe]，单测用模拟相机 */
interface BulkPipe {
    val inPacketSize: Int
    val outPacketSize: Int

    /** 返回读到的字节数；0 = 零长度包；负数 = 超时/错误 */
    fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int
    fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int
}

class UsbBulkPipe(
    private val connection: UsbDeviceConnection,
    private val endpointIn: UsbEndpoint,
    private val endpointOut: UsbEndpoint,
) : BulkPipe {
    override val inPacketSize: Int get() = endpointIn.maxPacketSize
    override val outPacketSize: Int get() = endpointOut.maxPacketSize

    override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(endpointIn, buffer, offset, length, timeoutMs)

    override fun write(buffer: ByteArray, offset: Int, length: Int, timeoutMs: Int): Int =
        connection.bulkTransfer(endpointOut, buffer, offset, length, timeoutMs)
}

/**
 * PTP（ISO 15740）USB 传输层：同步事务 = 命令 → [数据] → 响应。
 *
 * 读取按 USB 包对齐：每次 bulkTransfer 请求的长度都是端点包大小的整数倍，
 * 否则相机一个包里发来的字节多于请求长度时会 EOVERFLOW 丢数据。
 * 数据阶段可以跨任意多次传输（实时取景一帧 JPEG 约 50~300KB）。
 * 是否有数据阶段由相机发回的容器类型自动判断，调用方不需要事先知道。
 */
class PtpTransport(private val pipe: BulkPipe) {

    constructor(
        connection: UsbDeviceConnection,
        endpointIn: UsbEndpoint,
        endpointOut: UsbEndpoint,
    ) : this(UsbBulkPipe(connection, endpointIn, endpointOut))

    /** PTP 事务 ID 从 0 开始（ISO 15740：OpenSession 用 0，之后递增） */
    private var transactionId = -1

    private val inPacket = pipe.inPacketSize.coerceAtLeast(1)
    private val scratch = ByteArray(CHUNK)

    /** 上一次读取多读到的、属于下一个容器的字节（相机不发 ZLP 时可能出现） */
    private var pending: ByteArray? = null

    fun transaction(
        code: Int,
        params: IntArray = IntArray(0),
        dataOut: ByteArray? = null,
        timeoutMs: Int = TIMEOUT_MS,
        dataBuffer: DataBufferProvider? = null,
        dataSink: DataSink? = null,
    ): PtpResponse {
        val tid = ++transactionId
        writeCommand(code, params, tid)
        if (dataOut != null) writeData(code, tid, dataOut)

        var data: ByteArray? = null
        var dataLength = 0
        repeat(MAX_CONTAINERS_PER_TRANSACTION) {
            val container = readContainer(timeoutMs, dataBuffer, tid, dataSink)
            when (container.type) {
                TYPE_DATA -> {
                    // 事务 ID 对不上的是上一个（超时放弃的）事务迟到的数据，丢弃继续读
                    if (container.transactionId == tid) {
                        data = container.payload
                        dataLength = container.size
                    }
                }
                TYPE_RESPONSE -> {
                    // 事务 ID 对不上的是上一个事务的迟到响应，丢弃继续读
                    if (container.transactionId == tid) {
                        return PtpResponse(container.code, container.params, data, dataLength)
                    }
                }
                else -> error(
                    "意外的容器 type=0x${container.type.toString(16)} " +
                        "code=0x${container.code.toString(16)}",
                )
            }
        }
        error("事务 0x${code.toString(16)} 没有收到响应容器")
    }

    // ---------------------------------------------------------------- write

    private fun writeCommand(code: Int, params: IntArray, tid: Int) {
        val payload = ByteArray(params.size * 4)
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        params.forEach { bb.putInt(it) }
        writeContainer(TYPE_COMMAND, code, tid, payload)
    }

    private fun writeData(code: Int, tid: Int, data: ByteArray) {
        val bytes = writeContainer(TYPE_DATA, code, tid, data)
        // 总长度是端点包大小的整数倍时，需要 ZLP 结束数据阶段
        val maxPacket = pipe.outPacketSize
        if (maxPacket > 0 && bytes % maxPacket == 0) {
            pipe.write(ByteArray(0), 0, 0, TIMEOUT_MS)
        }
    }

    /** 返回写出的总字节数 */
    private fun writeContainer(type: Int, code: Int, tid: Int, payload: ByteArray): Int {
        val buffer = ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(HEADER + payload.size)
        buffer.putShort(type.toShort())
        buffer.putShort(code.toShort())
        buffer.putInt(tid)
        buffer.put(payload)
        val bytes = buffer.array()
        var offset = 0
        while (offset < bytes.size) {
            val chunk = minOf(CHUNK, bytes.size - offset)
            val sent = pipe.write(bytes, offset, chunk, TIMEOUT_MS)
            check(sent > 0) { "USB 写入失败（offset=$offset）" }
            offset += sent
        }
        return bytes.size
    }

    // ---------------------------------------------------------------- read

    private fun readContainer(
        timeoutMs: Int,
        dataBuffer: DataBufferProvider?,
        expectedTid: Int,
        dataSink: DataSink? = null,
    ): Container {
        // 第一段：至少要拿到 12 字节容器头
        var n: Int
        val carried = pending
        if (carried != null) {
            pending = null
            System.arraycopy(carried, 0, scratch, 0, carried.size)
            n = carried.size
        } else {
            var zeroReads = 0
            while (true) {
                n = pipe.read(scratch, 0, CHUNK, timeoutMs)
                if (n >= HEADER) break
                // 0 字节 = 上一个容器结尾的 ZLP，跳过；负数 = 超时/断开
                check(n == 0 && ++zeroReads <= 4) { "USB 读取失败（容器头，返回 $n）" }
            }
        }

        val bb = ByteBuffer.wrap(scratch, 0, HEADER).order(ByteOrder.LITTLE_ENDIAN)
        val length = bb.int.toLong() and 0xFFFFFFFFL
        val type = bb.short.toInt() and 0xFFFF
        val code = bb.short.toInt() and 0xFFFF
        val tid = bb.int
        check(n >= HEADER) { "PTP 容器头不完整（$n 字节）" }
        val streaming = type == TYPE_DATA && dataSink != null && tid == expectedTid
        val limit = if (streaming) MAX_STREAMED else MAX_CONTAINER
        check(length >= HEADER.toLong() && length <= limit) { "PTP 容器长度非法: $length" }

        val payloadSize = (length - HEADER).toInt()
        if (streaming) {
            streamPayload(n, payloadSize, timeoutMs, dataSink!!)
            return Container(type, code, tid, ByteArray(0), payloadSize, IntArray(0))
        }
        // 数据容器优先用调用方的复用缓冲（实时取景每帧 ~150KB，避免反复分配）；
        // 别的事务的迟到数据读进临时数组丢弃，不能覆盖调用方的缓冲
        val payload = if (type == TYPE_DATA && dataBuffer != null && tid == expectedTid) {
            dataBuffer(payloadSize).also {
                check(it.size >= payloadSize) { "缓冲区太小：${it.size} < $payloadSize" }
            }
        } else {
            ByteArray(payloadSize)
        }
        var got = minOf(n - HEADER, payloadSize)
        System.arraycopy(scratch, HEADER, payload, 0, got)
        if (n - HEADER > payloadSize) {
            pending = scratch.copyOfRange(HEADER + payloadSize, n)
        }

        while (got < payloadSize) {
            val remaining = payloadSize - got
            val want = minOf(CHUNK, roundUpToPacket(remaining))
            // 目标数组放得下按包对齐的长度就直接读进去，省一次拷贝；否则经 scratch 中转
            val direct = payload.size - got >= want
            val target = if (direct) payload else scratch
            val offset = if (direct) got else 0
            val read = pipe.read(target, offset, want, timeoutMs)
            check(read > 0) { "USB 读取失败（需要 $payloadSize 字节，已读 $got，返回 $read）" }
            val take = minOf(read, remaining)
            if (!direct) System.arraycopy(scratch, 0, payload, got, take)
            if (read > take) pending = target.copyOfRange(offset + take, offset + read)
            got += take
        }

        val params = if (type == TYPE_RESPONSE && payloadSize >= 4) {
            val p = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            IntArray(payloadSize / 4) { p.int }
        } else {
            IntArray(0)
        }
        return Container(type, code, tid, payload, payloadSize, params)
    }

    /** [first] = scratch 里已读到的字节数（含容器头） */
    private fun streamPayload(first: Int, payloadSize: Int, timeoutMs: Int, sink: DataSink) {
        var got = minOf(first - HEADER, payloadSize)
        if (got > 0) sink(scratch, HEADER, got)
        if (first - HEADER > payloadSize) pending = scratch.copyOfRange(HEADER + payloadSize, first)
        while (got < payloadSize) {
            val remaining = payloadSize - got
            val read = pipe.read(scratch, 0, minOf(CHUNK, roundUpToPacket(remaining)), timeoutMs)
            check(read > 0) { "USB 读取失败（需要 $payloadSize 字节，已读 $got，返回 $read）" }
            val take = minOf(read, remaining)
            sink(scratch, 0, take)
            if (read > take) pending = scratch.copyOfRange(take, read)
            got += take
        }
    }

    private fun roundUpToPacket(size: Int): Int = ((size + inPacket - 1) / inPacket) * inPacket

    private class Container(
        val type: Int,
        val code: Int,
        val transactionId: Int,
        val payload: ByteArray,
        val size: Int,
        val params: IntArray,
    )

    companion object {
        const val TIMEOUT_MS = 3000
        private const val HEADER = 12

        /** 单次 bulkTransfer 上限（Android 9 以前超过 16384 会被截断）；是 512/1024 的整数倍 */
        private const val CHUNK = 16384
        private const val MAX_CONTAINER = 64L * 1024 * 1024
        private const val MAX_STREAMED = 512L * 1024 * 1024
        private const val MAX_CONTAINERS_PER_TRANSACTION = 6
        private const val TYPE_COMMAND = 1
        private const val TYPE_DATA = 2
        private const val TYPE_RESPONSE = 3
    }
}
