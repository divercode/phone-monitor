package com.phonemonitor.monitor.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 相机控制：属性读取、绝对值设置、步进回退、录像键、触摸对焦（模拟相机） */
class SonyCameraControllerTest {

    private val log = mutableListOf<String>()

    private fun connected(camera: FakeSonyCamera): SonyCameraController {
        val session = SonyPtpSession(PtpTransport(camera), releaseUsb = {})
        assertTrue(session.openSession { log += it })
        assertTrue(session.handshake { log += it })
        return SonyCameraController(session, { log += it }, sleep = {}).also {
            assertTrue(it.refresh())
        }
    }

    @Test
    fun readsAllPropertiesWithCurrentValues() {
        val c = connected(FakeSonyCamera())
        val state = c.state
        assertEquals("800", state.text(SonyProps.ISO))
        assertEquals("1/50", state.text(SonyProps.SHUTTER_SPEED))
        assertEquals("F2.8", state.text(SonyProps.F_NUMBER))
        assertEquals("±0.0", state.text(SonyProps.EXPOSURE_BIAS))
        assertFalse(state.recording)
        assertEquals(7, state.props.getValue(SonyProps.ISO).values.size)
        assertEquals(-1000L, state.props.getValue(SonyProps.EXPOSURE_BIAS).values.first())
    }

    @Test
    fun secondEnumListReplacesFirst() {
        val camera = FakeSonyCamera(secondEnumList = true)
        val c = connected(camera)
        // 第一个列表只有 1 个值；解析器应改用第二个（完整）列表，且后续属性不错位
        assertEquals(7, c.props.getValue(SonyProps.ISO).values.size)
        assertEquals(5, c.props.getValue(SonyProps.F_NUMBER).values.size)
        assertEquals(280L, c.props.getValue(SonyProps.F_NUMBER).current)
        assertEquals(camera.props.size, c.props.size)
    }

    @Test
    fun setValueUsesAbsoluteSet() {
        val camera = FakeSonyCamera()
        val c = connected(camera)
        c.execute(CameraCommand.SetValue(SonyProps.ISO, 3200))
        assertEquals(3200L, camera.props.getValue(0xD21E).current)
        assertEquals("3200", c.state.text(SonyProps.ISO))
        assertTrue(camera.controls.isEmpty())
    }

    @Test
    fun dialControlledValueUsesPcPriorityThenRestoresDial() {
        val camera = FakeSonyCamera(dialControlled = setOf(SonyProps.SHUTTER_SPEED))
        val c = connected(camera)
        c.execute(CameraCommand.SetValue(SonyProps.SHUTTER_SPEED, (1L shl 16) or 200))
        assertEquals((1L shl 16) or 200, camera.props.getValue(0xD20D).current)
        assertEquals(0L, camera.priorityMode) // 改完必须把控制权还给机身拨盘
        assertTrue(camera.controls.isEmpty())
    }

    @Test
    fun rejectedValueAlsoRestoresDial() {
        val camera = FakeSonyCamera(absoluteSetSupported = false)
        val c = connected(camera)
        c.execute(CameraCommand.SetValue(SonyProps.ISO, 12345))
        assertEquals(0L, camera.priorityMode)
    }

    @Test
    fun slowApertureIsNotSteppedTwice() {
        val camera = FakeSonyCamera(settleReads = 4)
        val c = connected(camera)
        c.execute(CameraCommand.SetValue(SonyProps.F_NUMBER, 400))
        assertEquals(400L, camera.props.getValue(0x5007).current)
        assertTrue(camera.controls.isEmpty()) // 没有多余的步进
    }

    @Test
    fun setValueFallsBackToStepping() {
        val camera = FakeSonyCamera(absoluteSetSupported = false)
        val c = connected(camera)
        c.execute(CameraCommand.SetValue(SonyProps.F_NUMBER, 560))
        assertEquals(560L, camera.props.getValue(0x5007).current)
        // 280 → 400 → 560：两次 +1 步进，数据是 UINT8 0x01
        assertEquals(2, camera.controls.size)
        camera.controls.forEach { (code, data) ->
            assertEquals(0x5007, code)
            assertArrayEquals(byteArrayOf(0x01), data)
        }
        c.execute(CameraCommand.SetValue(SonyProps.F_NUMBER, 180))
        assertEquals(180L, camera.props.getValue(0x5007).current)
        assertArrayEquals(byteArrayOf(0xFF.toByte()), camera.controls.last().second)
    }

    @Test
    fun stepMovesOneEnumEntryAndClampsAtEnds() {
        val camera = FakeSonyCamera()
        val c = connected(camera)
        c.execute(CameraCommand.Step(SonyProps.EXPOSURE_BIAS, -1))
        assertEquals(-300L, camera.props.getValue(0x5010).current)
        assertEquals("-0.3", c.state.text(SonyProps.EXPOSURE_BIAS))
        repeat(10) { c.execute(CameraCommand.Step(SonyProps.EXPOSURE_BIAS, 1)) }
        assertEquals(1000L, camera.props.getValue(0x5010).current)
    }

    @Test
    fun toggleRecordingPressesAndReleasesButton() {
        val camera = FakeSonyCamera()
        val c = connected(camera)
        c.execute(CameraCommand.ToggleRecording)
        assertTrue(c.state.recording)
        val rec = camera.controls.filter { it.first == 0xD2C8 }
        assertEquals(2, rec.size)
        assertArrayEquals(byteArrayOf(2, 0), rec[0].second) // UINT16 按下
        assertArrayEquals(byteArrayOf(1, 0), rec[1].second) // UINT16 松开
        c.execute(CameraCommand.ToggleRecording)
        assertFalse(c.state.recording)
    }

    @Test
    fun touchFocusSendsPositionThenHalfPress() {
        val camera = FakeSonyCamera()
        val c = connected(camera)
        c.execute(CameraCommand.TouchFocus(0.5f, 1f))
        assertEquals((319L shl 16) or 479L, camera.afPosition)
        assertEquals(1, camera.halfPresses)
        assertEquals(0xD2DC, camera.controls.first().first)
    }
}
