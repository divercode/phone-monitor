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
        SonyPtpSession(PtpTransport(camera)) { released[0] = true }

    @Test
    fun fullHandshakeThenLiveViewFrames() {
        val camera = FakeSonyCamera()
        val released = BooleanArray(1)
        val s = session(camera, released)

        assertTrue(s.openSession(::log))
        s.getDeviceInfo(::log) // 1024 字节容器 + ZLP
        assertTrue(s.handshake(::log))
        assertTrue(camera.liveViewReady)
        // 握手顺序：phase1 → phase2 → GetExtDeviceInfo → phase3
        assertEquals(
            listOf(0x1002, 0x1001, 0x9201, 0x9201, 0x9202, 0x9201),
            camera.commands,
        )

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
    fun closeWithoutOpenDoesNotSendCloseSession() {
        val camera = FakeSonyCamera()
        val released = BooleanArray(1)
        session(camera, released).close()
        assertTrue(camera.commands.isEmpty())
        assertTrue(released[0])
    }
}
