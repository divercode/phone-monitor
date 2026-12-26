package com.phonemonitor.monitor.ptp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LiveViewQualityTest {

    private val camera = FakeSonyCamera()
    private val session = SonyPtpSession(PtpTransport(camera), releaseUsb = {})
    private val controller = SonyCameraController(session, {}, {})
    private val quality = LiveViewQuality(session, controller) {}

    @Before
    fun connect() {
        assertTrue(session.openSession {})
        assertTrue(session.handshake {})
        assertTrue(controller.refresh())
    }

    private fun run(mode: Int, overloaded: Int = 0): Long {
        quality.update(mode, overloaded)
        controller.refresh()
        return camera.props.getValue(0xD26A).current
    }

    @Test
    fun autoStartsHighAndStaysDownAfterOverload() {
        assertEquals(2L, run(LiveViewQuality.AUTO))
        assertEquals(2L, run(LiveViewQuality.AUTO, LiveViewQuality.OVERLOAD_SECONDS - 1))
        assertEquals(1L, run(LiveViewQuality.AUTO, LiveViewQuality.OVERLOAD_SECONDS))
        assertEquals(1L, run(LiveViewQuality.AUTO, 0)) // 不来回跳
    }

    @Test
    fun manualChoiceIsNeverOverridden() {
        assertEquals(2L, run(LiveViewQuality.HIGH_QUALITY, 99))
        assertEquals(1L, run(LiveViewQuality.STANDARD))
        assertEquals(2L, run(LiveViewQuality.AUTO))
    }

    @Test
    fun ignoredWriteIsNotRepeatedEveryPoll() {
        camera.absoluteSetSupported = false
        repeat(5) { run(LiveViewQuality.HIGH_QUALITY) }
        assertEquals(2, camera.commands.count { it == 0x9205 }) // 握手里的 PC 优先 + 这里一次
    }
}
