package com.mcarplay.app.session

import org.junit.Assert.assertSame
import org.junit.Test

class HidReportFieldsTest {
    @Test
    fun acceptsNestedFieldsAndPreservesTopLevelReports() {
        val nested = mapOf("uuid" to "3", "hidReport" to byteArrayOf(1, 2, 3, 4, 5))
        val wrapper = mapOf("type" to "hidSendReport", "params" to nested)
        assertSame(nested, hidReportFields(wrapper))
        val top = wrapper + ("hidReport" to byteArrayOf(1))
        assertSame(top, hidReportFields(top))
    }
}
