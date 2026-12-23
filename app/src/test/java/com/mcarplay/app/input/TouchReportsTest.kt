package com.mcarplay.app.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 触摸报文格式判定（按设备 HID 描述符，不按车机型号/uuid 写死）。
 *
 * 两类设备实测：
 *  - 奥迪 MIB3 eso_touchScreen：单指 5 字节 [tip][X u16LE][Y u16LE]，描述符 62B
 *  - DiPlay 测试台 Touchscreen：双槽 12 字节，描述符含两个 Finger Collection
 */
class TouchReportsTest {
    @Test
    fun selectsOnlyRecognizedTouchDevice() {
        val keys = byteArrayOf(0x05, 0x0c, 0x09, 0x01)
        val devices = mapOf("3" to keys, "2" to audiTouchDescriptor, "4" to byteArrayOf())
        assertEquals("2", TouchReports.singleTouchDevice(devices))
        assertNull(TouchReports.singleTouchDevice(devices - "2"))
    }

    @Test
    fun skipsUnknownOrAmbiguousTouchDevice() {
        assertNull(TouchReports.singleTouchDevice(emptyMap()))
        assertNull(TouchReports.singleTouchDevice(mapOf("" to audiTouchDescriptor)))
        assertNull(TouchReports.singleTouchDevice(mapOf("1" to audiTouchDescriptor, "2" to audiTouchDescriptor)))
    }

    /** 奥迪触摸屏描述符（Digitizer 页，单指，X/Y 16bit）。 */
    private val audiTouchDescriptor =
        byteArrayOf(
            0x05,
            0x0d,
            0x09,
            0x04,
            0xa1.toByte(),
            0x01,
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x05,
            0x0d,
            0x09,
            0x33,
            0x15,
            0x00,
            0x25,
            0x01,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x75,
            0x07,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x01,
            0x05,
            0x01,
            0x09,
            0x30,
            0x15,
            0x00,
            0x26,
            0x84.toByte(),
            0x05,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x09,
            0x31,
            0x15,
            0x00,
            0x26,
            0x8e.toByte(),
            0x02,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            0xc0.toByte(),
        )

    /** DiPlay 双指描述符（两个 Finger Collection）。 */
    private val diplayTouchDescriptor =
        byteArrayOf(
            0x05,
            0x0d,
            0x09,
            0x04,
            0xa1.toByte(),
            0x01,
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x09,
            0x38,
            0x75,
            0x08,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x15,
            0x00,
            0x25,
            0x01,
            0x09,
            0x33,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x95.toByte(),
            0x07,
            0x81.toByte(),
            0x03,
            0x05,
            0x01,
            0x26,
            0x84.toByte(),
            0x05,
            0x09,
            0x30,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x26,
            0x8e.toByte(),
            0x02,
            0x09,
            0x31,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            // 第二个手指 Collection
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x09,
            0x38,
            0x75,
            0x08,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x15,
            0x00,
            0x25,
            0x01,
            0x09,
            0x33,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x95.toByte(),
            0x07,
            0x81.toByte(),
            0x03,
            0x05,
            0x01,
            0x26,
            0x84.toByte(),
            0x05,
            0x09,
            0x30,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x26,
            0x8e.toByte(),
            0x02,
            0x09,
            0x31,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            0xc0.toByte(),
        )

    /** 触摸逻辑范围 1920×720，但车机 /info 只声明 1280×720 的接收端样子。 */
    private val physicalPanelTouchDescriptor =
        byteArrayOf(
            0x05,
            0x0d,
            0x09,
            0x04,
            0xa1.toByte(),
            0x01,
            0x05,
            0x0d,
            0x09,
            0x22,
            0xa1.toByte(),
            0x02,
            0x09,
            0x42,
            0x15,
            0x00,
            0x25,
            0x01,
            0x75,
            0x01,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x05,
            0x01,
            0x09,
            0x30,
            0x15,
            0x00,
            0x26,
            0x7f,
            0x07,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0x09,
            0x31,
            0x15,
            0x00,
            0x26,
            0xcf.toByte(),
            0x02,
            0x75,
            0x10,
            0x95.toByte(),
            0x01,
            0x81.toByte(),
            0x02,
            0xc0.toByte(),
            0xc0.toByte(),
        )

    @Test
    fun audiSingleTouchDescriptorDetected() {
        assertEquals(
            TouchReports.Format.SINGLE_ABSOLUTE,
            TouchReports.formatFromDescriptor(audiTouchDescriptor),
        )
    }

    @Test
    fun diplayMultitouchDescriptorDetected() {
        assertEquals(
            TouchReports.Format.MULTI_SLOT,
            TouchReports.formatFromDescriptor(diplayTouchDescriptor),
        )
    }

    @Test
    fun nonDigitizerDescriptorIsNotTouch() {
        // Consumer Control（媒体键）不是触摸设备
        val consumer =
            byteArrayOf(
                0x05,
                0x0c,
                0x09,
                0x01,
                0xa1.toByte(),
                0x01,
                0x15,
                0x00,
                0x25,
                0x08,
                0x05,
                0x0c,
                0x0a,
                0xb0.toByte(),
                0x00,
                0x75,
                0x08,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x00,
                0xc0.toByte(),
            )
        assertNull(TouchReports.formatFromDescriptor(consumer))
        assertNull(TouchReports.coordinateRange(consumer))
    }

    @Test
    fun touchRangeComesFromDescriptorNotAdvertisedDisplay() {
        val range = TouchReports.coordinateRange(physicalPanelTouchDescriptor)!!
        assertEquals(0, range.minX)
        assertEquals(1919, range.maxX)
        assertEquals(0, range.minY)
        assertEquals(719, range.maxY)
        assertTrue(range.isValid)
    }

    @Test
    fun touchRangeFallsBackWhenDescriptorHasNoLogicalExtents() {
        // 旧式描述符只有 Usage 没有 Logical Maximum：返回 null，由调用方按 displays[0] 回退。
        val noExtents =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x01,
                0x09,
                0x30,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        assertNull(TouchReports.coordinateRange(noExtents))
    }

    @Test
    fun audiSingleTouchReportParses() {
        // [tip=1][X=0x0200 LE][Y=0x0100 LE]
        val report = byteArrayOf(0x01, 0x00, 0x02, 0x00, 0x01)
        val contacts =
            TouchReports.parse(
                report,
                TouchReports.formatFromDescriptor(audiTouchDescriptor),
            )!!
        assertEquals(1, contacts.size)
        assertTrue(contacts[0].down)
        assertEquals(0x0200, contacts[0].xPixels)
        assertEquals(0x0100, contacts[0].yPixels)
    }

    @Test
    fun diplayMultiSlotReportParses() {
        // 槽0 按下 (100,200)、槽1 抬起 (0,0)
        val report =
            byteArrayOf(
                0x00,
                0x01,
                100.toByte(),
                0,
                200.toByte(),
                0,
                0x01,
                0x00,
                0,
                0,
                0,
                0,
            )
        val contacts =
            TouchReports.parse(
                report,
                TouchReports.formatFromDescriptor(diplayTouchDescriptor),
            )!!
        assertEquals(2, contacts.size)
        assertTrue(contacts[0].down)
        assertEquals(100, contacts[0].xPixels)
        assertEquals(200, contacts[0].yPixels)
        assertEquals(false, contacts[1].down)
    }

    @Test
    fun lengthFallbackWhenDescriptorMissing() {
        // 描述符不可得：5B → 单指；12B → 多槽；其它 → 不解析
        assertEquals(1, TouchReports.parse(byteArrayOf(0x01, 0x00, 0x02, 0x00, 0x01), null)!!.size)
        assertEquals(2, TouchReports.parse(ByteArray(12), null)!!.size)
        assertNull(TouchReports.parse(byteArrayOf(0x00, 0x00, 0x00, 0x00), null))
    }

    @Test
    fun compositeMouseDescriptorCannotOverrideDigitizerRange() {
        val descriptor =
            byteArrayOf(
                // Mouse Application: 16-bit X/Y with a 0..127 logical range.
                0x05,
                0x01,
                0x09,
                0x02,
                0xa1.toByte(),
                0x01,
                0x09,
                0x01,
                0xa1.toByte(),
                0x00,
                0x05,
                0x01,
                0x09,
                0x30,
                0x15,
                0x00,
                0x25,
                0x7f,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x15,
                0x00,
                0x25,
                0x7f,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
                // Digitizer Application: physical panel 1920x720.
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x01,
                0x09,
                0x30,
                0x15,
                0x00,
                0x26,
                0x7f,
                0x07,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x15,
                0x00,
                0x26,
                0xcf.toByte(),
                0x02,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(0, range.minX)
        assertEquals(1919, range.maxX)
        assertEquals(0, range.minY)
        assertEquals(719, range.maxY)
        assertEquals(TouchReports.Format.SINGLE_ABSOLUTE, TouchReports.formatFromDescriptor(descriptor))
    }

    @Test
    fun longItemIsSkippedInsteadOfDesynchronizingParser() {
        val descriptor =
            byteArrayOf(0xfe.toByte(), 0x03, 0x10, 0xaa.toByte(), 0xbb.toByte(), 0xcc.toByte()) +
                physicalPanelTouchDescriptor
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(1919, range.maxX)
        assertEquals(719, range.maxY)
    }

    @Test
    fun usageMinimumAndMaximumIdentifyBothAxes() {
        val descriptor =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x01,
                0x15,
                0x00,
                0x26,
                0x7f,
                0x07,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x19,
                0x30,
                0x29,
                0x31,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(0, range.minX)
        assertEquals(1919, range.maxX)
        assertEquals(0, range.minY)
        assertEquals(1919, range.maxY)
        assertEquals(TouchReports.Format.SINGLE_ABSOLUTE, TouchReports.formatFromDescriptor(descriptor))
    }

    @Test
    fun extendedUsageCarriesItsOwnPage() {
        val descriptor =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x00,
                0x0b,
                0x30,
                0x00,
                0x01,
                0x00,
                0x15,
                0x00,
                0x26,
                0x7f,
                0x07,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x0b,
                0x31,
                0x00,
                0x01,
                0x00,
                0x15,
                0x00,
                0x26,
                0xcf.toByte(),
                0x02,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(1919, range.maxX)
        assertEquals(719, range.maxY)
    }

    @Test
    fun negativeLogicalRangeKeepsSignedMaximumAndReportValues() {
        val descriptor =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x01,
                0x09,
                0x30,
                0x16,
                0x18,
                0xfc.toByte(),
                0x26,
                0xff.toByte(),
                0xff.toByte(),
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x16,
                0x18,
                0xfc.toByte(),
                0x26,
                0xff.toByte(),
                0xff.toByte(),
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(-1000, range.minX)
        assertEquals(-1, range.maxX)
        assertEquals(-1000, range.minY)
        assertEquals(-1, range.maxY)
        val signed =
            TouchReports.signedContacts(
                listOf(TouchReports.Contact(0, 0xfc18, 0xffff, true)),
                range,
            )
        assertEquals(-1000, signed.single().xPixels)
        assertEquals(-1, signed.single().yPixels)
    }

    @Test
    fun globalPushPopRestoresTouchRangeAroundButtonField() {
        val descriptor =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0x05,
                0x01,
                0x09,
                0x30,
                0x15,
                0x00,
                0x26,
                0x7f,
                0x07,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                // Save touch globals, then let a button field replace them.
                0xa4.toByte(),
                0x05,
                0x09,
                0x09,
                0x01,
                0x15,
                0x00,
                0x25,
                0x01,
                0x75,
                0x01,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xb4.toByte(),
                // Pop must restore Usage Page, logical range and Report Size.
                0x09,
                0x30,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x15,
                0x00,
                0x26,
                0xcf.toByte(),
                0x02,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(0, range.minX)
        assertEquals(1919, range.maxX)
        assertEquals(0, range.minY)
        assertEquals(719, range.maxY)
        assertEquals(TouchReports.Format.SINGLE_ABSOLUTE, TouchReports.formatFromDescriptor(descriptor))
    }

    @Test
    fun popWithoutPushDoesNotCorruptGlobalState() {
        val descriptor =
            byteArrayOf(
                0x05,
                0x0d,
                0x09,
                0x04,
                0xa1.toByte(),
                0x01,
                0x05,
                0x0d,
                0x09,
                0x22,
                0xa1.toByte(),
                0x02,
                0xb4.toByte(),
                0x05,
                0x01,
                0x09,
                0x30,
                0x15,
                0x00,
                0x26,
                0x7f,
                0x07,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0x09,
                0x31,
                0x15,
                0x00,
                0x26,
                0xcf.toByte(),
                0x02,
                0x75,
                0x10,
                0x95.toByte(),
                0x01,
                0x81.toByte(),
                0x02,
                0xc0.toByte(),
                0xc0.toByte(),
            )
        val range = TouchReports.coordinateRange(descriptor)!!
        assertEquals(1919, range.maxX)
        assertEquals(719, range.maxY)
    }
}
