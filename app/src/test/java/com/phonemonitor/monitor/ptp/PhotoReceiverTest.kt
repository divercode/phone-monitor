package com.phonemonitor.monitor.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhotoReceiverTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val camera = FakeSonyCamera()
    private val session = SonyPtpSession(PtpTransport(camera), releaseUsb = {})
    private val controller = SonyCameraController(session, {}, {})
    private val received = mutableListOf<Pair<String, ByteArray>>()

    private inner class Listener(override val photoImportEnabled: Boolean) : PhotoListener {
        override val photoInbox: File get() = tmp.root
        override fun onPhotoReceived(file: File, name: String) {
            received += name to file.readBytes()
            file.delete()
        }
    }

    private fun bytes(n: Int) = ByteArray(n) { (it * 17 + it / 251).toByte() }

    @Before
    fun connect() {
        assertTrue(session.openSession {})
        assertTrue(session.handshake {})
        assertTrue(controller.refresh())
    }

    @Test
    fun receivesQueuedPhotosByteExact() {
        // 覆盖：跨多个 16KB 块、容器恰为包大小整数倍（ZLP）、不足一包
        val sizes = listOf(3_000_123, 16384 * 3 - 12, 100)
        sizes.forEachIndexed { i, n -> camera.takePhoto("DSC0000$i.JPG", bytes(n)) }
        controller.refresh()
        PhotoReceiver(session, controller) {}.poll(Listener(true))
        assertEquals(listOf("DSC00000.JPG", "DSC00001.JPG", "DSC00002.JPG"), received.map { it.first })
        sizes.forEachIndexed { i, n -> assertArrayEquals(bytes(n), received[i].second) }
        assertEquals(0, tmp.root.list()!!.size)
        // 收完照片后取景不受影响
        assertEquals(SonyPtpSession.RESPONSE_OK, session.getLiveViewObject().code)
    }

    @Test
    fun switchesDestinationToBothOnlyWhenEnabled() {
        val receiver = PhotoReceiver(session, controller) {}
        receiver.poll(Listener(false))
        assertEquals(0x10L, camera.props.getValue(0xD222).current)
        receiver.poll(Listener(true))
        assertEquals(0x11L, camera.props.getValue(0xD222).current)
        // 没有照片时绝不能去读 0xFFFFC001
        assertFalse(camera.commands.contains(0x1008))
    }

    @Test
    fun unsafeOrMissingNamesAreReplaced() {
        assertEquals("DSC01.ARW", PhotoReceiver.safeName("DSC01.ARW", 0xB101))
        assertEquals("x_y.JPG", PhotoReceiver.safeName("../x/y.JPG", 0x3801))
        assertEquals("photo.JPG", PhotoReceiver.safeName("", 0x3801))
    }
}
