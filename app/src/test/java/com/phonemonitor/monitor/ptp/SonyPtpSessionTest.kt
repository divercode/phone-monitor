package com.phonemonitor.monitor.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用模拟相机跑完整的 PTP 会话：握手、取景大对象、ZLP、残留会话、CloseSession */
class SonyPtpSessionTest {

    private val log = mutableListOf<String>()
    private fun log(msg: String) {
        log += msg
    }

    private fun session(camera: FakeSonyCamera, released: BooleanArray = BooleanArray(1)) =
        SonyPtpSession(PtpTransport(camera), releaseUsb = { released[0] = true })

    @Test
    fun fullHandshakeThenLiveViewFrames() {
        val camera = FakeSonyCamera()
        val released = BooleanArray(1)
        val s = session(camera, released)

        assertTrue(s.openSession(::log))
        s.getDeviceInfo(::log) // 1024 字节容器 + ZLP
        assertTrue(s.handshake(::log))
        assertTrue(camera.liveViewReady)
        // 握手顺序：phase1 → phase2 → GetExtDeviceInfo → phase3 → PC 优先(0x9205/0xD25A)
        assertEquals(
            listOf(0x1002, 0x1001, 0x9201, 0x9201, 0x9202, 0x9201, 0x9205),
            camera.commands,
        )
        assertEquals(1L, camera.priorityMode)
        assertEquals(0x012C, s.protocolVersion)
        assertFalse(s.legacyProtocol)

        val status = s.liveViewStatus()
        assertEquals(SonyPtpSession.RESPONSE_OK, status.code)
        assertArrayEquals(byteArrayOf(1), status.data)

        repeat(3) {
            val frame = s.getLiveViewObject()
            assertEquals(SonyPtpSession.RESPONSE_OK, frame.code)
            val data = frame.data!!
            val range = SonyLiveView.locateJpeg(data)
            assertNotNull(range)
            assertEquals(8 + 200, range!!.offset)
            assertEquals(camera.jpeg.size, range.length)
            assertArrayEquals(camera.jpeg, data.copyOfRange(range.offset, range.offset + range.length))
        }

        s.close()
        assertEquals(1, camera.closeCount)
        assertFalse(camera.sessionOpen)
        assertTrue(released[0])
    }

    @Test
    fun staleSessionIsClosedAndReopened() {
        val camera = FakeSonyCamera(sessionOpen = true)
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertEquals(listOf(0x1002, 0x1003, 0x1002), camera.commands)
        assertTrue(camera.sessionOpen)
        s.close()
        assertFalse(camera.sessionOpen)
    }

    @Test
    fun liveViewBeforeHandshakeReportsBusyWithoutData() {
        val camera = FakeSonyCamera()
        val s = session(camera)
        assertTrue(s.openSession(::log))
        val frame = s.getLiveViewObject()
        assertEquals(0x2019, frame.code)
        assertNull(frame.data)
        // 之后完成握手仍可正常取帧（传输层状态没有被搞乱）
        assertTrue(s.handshake(::log))
        assertEquals(SonyPtpSession.RESPONSE_OK, s.getLiveViewObject().code)
        s.close()
    }

    @Test
    fun worksWithHighSpeedPacketSizeAndOddJpegSizes() {
        for ((packet, size) in listOf(512 to 16_371, 1024 to 98_301, 64 to 4_097)) {
            val camera = FakeSonyCamera(packetSize = packet, jpegSize = size, liveViewPadding = 3)
            val s = session(camera)
            assertTrue(s.openSession(::log))
            assertTrue(s.handshake(::log))
            val data = s.getLiveViewObject().data!!
            val range = SonyLiveView.locateJpeg(data)!!
            assertEquals("packet=$packet size=$size", size, range.length)
            s.close()
        }
    }

    @Test
    fun reusedOversizedBufferGivesExactFramesWithoutReallocation() {
        val camera = FakeSonyCamera()
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        // 取流线程的做法：一块比帧大的缓冲反复用，并且先填满垃圾，确认不会读到旧数据
        val buffer = ByteArray(400_000) { 0x5A }
        var requests = 0
        repeat(4) {
            val frame = s.getLiveViewObject { size ->
                requests++
                assertTrue(size <= buffer.size)
                buffer
            }
            assertEquals(SonyPtpSession.RESPONSE_OK, frame.code)
            assertTrue(frame.data === buffer)
            assertEquals(8 + 200 + camera.jpeg.size + 64, frame.dataLength)
            val range = SonyLiveView.locateJpeg(frame.data!!, frame.dataLength)!!
            assertArrayEquals(camera.jpeg, buffer.copyOfRange(range.offset, range.offset + range.length))
        }
        assertEquals(4, requests)
        // 普通事务不受影响，仍用独立数组
        assertEquals(SonyPtpSession.RESPONSE_OK, s.liveViewStatus().code)
        s.close()
    }

    @Test
    fun bufferExactlyFrameSizeStillWorks() {
        val camera = FakeSonyCamera(jpegSize = 70_001)
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        // 缓冲刚好等于数据大小：尾部放不下按包对齐的读取，要走 scratch 中转
        val frame = s.getLiveViewObject { size -> ByteArray(size) }
        val range = SonyLiveView.locateJpeg(frame.data!!, frame.dataLength)!!
        assertEquals(70_001, range.length)
        s.close()
    }

    @Test
    fun eventPumpDrainsEventsAndStopsOnClose() {
        val camera = FakeSonyCamera()
        val event = java.nio.ByteBuffer.allocate(16).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(16).putShort(4).putShort(0xC203.toShort()).putInt(0).putInt(0xD221).array()
        val queue = java.util.concurrent.LinkedBlockingQueue(listOf(event, event, event))
        var readsAfterClose = 0
        var closed = false
        val reader = { buf: ByteArray, timeout: Int ->
            if (closed) readsAfterClose++
            val e = queue.poll(timeout.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            if (e == null) -1 else { System.arraycopy(e, 0, buf, 0, e.size); e.size }
        }
        val s = SonyPtpSession(PtpTransport(camera), {}, reader)
        val lines = java.util.Collections.synchronizedList(mutableListOf<String>())
        assertTrue(s.openSession { lines += it })
        s.startEventPump { lines += it }
        val deadline = System.currentTimeMillis() + 3000
        while (s.eventCount < 3 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(3, s.eventCount)
        assertTrue(lines.any { it.contains("0xC203") })
        s.close()
        closed = true
        Thread.sleep(400)
        assertEquals(0, readsAfterClose)
        assertEquals(1, camera.closeCount)
    }

    @Test
    fun parseEventReadsCodeAndParams() {
        val buf = java.nio.ByteBuffer.allocate(64).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .putInt(20).putShort(4).putShort(0xC203.toShort()).putInt(7).putInt(0xD221).putInt(5)
            .array()
        val e = SonyPtpSession.parseEvent(buf, 64)
        assertEquals(0xC203, e.code)
        assertArrayEquals(intArrayOf(0xD221, 5), e.params)
    }

    @Test
    fun extDeviceInfoIsRetriedUntilDataArrives() {
        val camera = FakeSonyCamera(extInfoEmptyReplies = 3)
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        assertTrue(camera.liveViewReady)
        assertEquals(4, camera.commands.count { it == 0x9202 })
        assertEquals(0x012C, s.protocolVersion)
        s.close()
    }

    @Test
    fun legacyCameraFallsBackToV2AndMarksPropsLegacy() {
        val camera = FakeSonyCamera(protocolVersion = 0x00C8)
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        assertEquals(0x00C8, s.protocolVersion)
        assertTrue(s.legacyProtocol)
        val props = s.getAllProps()!!
        assertTrue(props.values.all { it.legacy })
        s.close()
    }

    @Test
    fun priorityModeRejectionDoesNotFailHandshake() {
        val camera = FakeSonyCamera(priorityModeSupported = false)
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        assertNull(camera.priorityMode)
        assertEquals(SonyPtpSession.RESPONSE_OK, s.getLiveViewObject().code)
        s.close()
    }

    @Test
    fun liveViewErrorCodesArePassedThrough() {
        val camera = FakeSonyCamera()
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        camera.liveViewErrors += listOf(0x2009, 0x200F)
        assertEquals(0x2009, s.getLiveViewObject().code)
        assertEquals(0x200F, s.getLiveViewObject().code)
        assertEquals(SonyPtpSession.RESPONSE_OK, s.getLiveViewObject().code)
        s.close()
    }

    @Test
    fun staleDataContainerIsDiscardedWithoutTouchingCallerBuffer() {
        val camera = FakeSonyCamera()
        val s = session(camera)
        assertTrue(s.openSession(::log))
        assertTrue(s.handshake(::log))
        camera.queueStaleData(500_000) // 比调用方缓冲还大，若误用缓冲会直接失败
        val buffer = ByteArray(400_000)
        var requests = 0
        val frame = s.getLiveViewObject { size ->
            requests++
            buffer
        }
        assertEquals(SonyPtpSession.RESPONSE_OK, frame.code)
        assertEquals(1, requests)
        assertTrue(frame.data === buffer)
        val range = SonyLiveView.locateJpeg(buffer, frame.dataLength)!!
        assertArrayEquals(camera.jpeg, buffer.copyOfRange(range.offset, range.offset + range.length))
        s.close()
    }

    @Test
    fun closeWithoutOpenDoesNotSendCloseSession() {
        val camera = FakeSonyCamera()
        val released = BooleanArray(1)
        session(camera, released).close()
        assertTrue(camera.commands.isEmpty())
        assertTrue(released[0])
    }
}
