package com.phonemonitor.monitor.ptp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SonyPropsTest {

    @Test
    fun formatsShutterSpeeds() {
        assertEquals("1/250", SonyProps.formatShutter((1L shl 16) or 250))
        assertEquals("2\"", SonyProps.formatShutter((20L shl 16) or 10))
        assertEquals("1.3\"", SonyProps.formatShutter((13L shl 16) or 10))
        assertEquals("BULB", SonyProps.formatShutter(0))
    }

    @Test
    fun formatsExposureValues() {
        assertEquals("F2.8", SonyProps.formatFNumber(280))
        assertEquals("F11", SonyProps.formatFNumber(1100))
        assertEquals("AUTO", SonyProps.formatIso(0xFFFFFF))
        assertEquals("6400", SonyProps.formatIso(6400))
        assertEquals("+0.7", SonyProps.formatExposureBias(700))
        assertEquals("-1.3", SonyProps.formatExposureBias(-1300))
        assertEquals("AWB", SonyProps.formatWhiteBalance(0x0002))
        assertEquals("--", SonyProps.formatBattery(-1))
    }

    @Test
    fun packIsLittleEndianAndSized() {
        assertArrayEquals(byteArrayOf(0x18, 0xFC.toByte()), SonyProps.pack(-1000, SonyProps.DTC_INT16))
        assertArrayEquals(byteArrayOf(0x32, 0, 1, 0), SonyProps.pack((1L shl 16) or 50, SonyProps.DTC_UINT32))
        assertArrayEquals(byteArrayOf(0xFF.toByte()), SonyProps.pack(0xFF, SonyProps.DTC_UINT8))
    }

    @Test
    fun parserSkipsStringsAndStopsOnGarbage() {
        // 8 字节头 + 一个字符串属性 + 一个 UINT8 范围属性 + 截断的垃圾
        val bytes = mutableListOf<Byte>()
        fun u8(v: Int) { bytes += v.toByte() }
        fun u16(v: Int) { u8(v); u8(v shr 8) }
        repeat(8) { u8(0) }
        u16(0xD222); u16(0xFFFF); u8(0); u8(1)
        u8(2); u16('a'.code); u16(0) // 默认值 "a"
        u8(2); u16('b'.code); u16(0) // 当前值 "b"
        u8(0) // 无 Form
        u16(0xD218); u16(0x0001); u8(0); u8(1)
        u8(0xFF); u8(80) // 默认 -1，当前 80
        u8(1); u8(0); u8(100); u8(1) // 范围 0..100 步长 1
        u16(0xD2C1); u8(0x04) // 截断
        val props = SonyProps.parseAll(bytes.toByteArray())
        assertEquals(setOf(0xD222, 0xD218), props.keys)
        assertEquals(null, props.getValue(0xD222).current)
        assertEquals(80L, props.getValue(0xD218).current)
        assertEquals(100L, props.getValue(0xD218).rangeMax)
        assertTrue(props.getValue(0xD218).values.isEmpty())
    }

    @Test
    fun writableRulesDifferBetweenV3AndV2() {
        fun prop(getSet: Int, enabled: Int, legacy: Boolean) =
            SonyProp(0xD21E, SonyProps.DTC_UINT32, getSet, enabled, 0, LongArray(0), legacy = legacy)
        // v3：必须 GetSet=1 且 IsEnabled=1；2 = 仅显示
        org.junit.Assert.assertTrue(prop(1, 1, false).writable)
        org.junit.Assert.assertFalse(prop(1, 2, false).writable)
        org.junit.Assert.assertFalse(prop(0, 1, false).writable)
        org.junit.Assert.assertFalse(prop(0x81, 1, false).writable)
        // v2：GetSet 最高位 = 控制项，可写；否则看 IsEnabled
        org.junit.Assert.assertTrue(prop(0x81, 0, true).writable)
        org.junit.Assert.assertTrue(prop(0, 1, true).writable)
        org.junit.Assert.assertFalse(prop(1, 0, true).writable)
    }
}
