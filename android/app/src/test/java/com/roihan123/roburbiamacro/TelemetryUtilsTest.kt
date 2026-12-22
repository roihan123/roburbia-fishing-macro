package com.roihan123.roburbiamacro

import com.roihan123.roburbiamacro.model.IntRect
import com.roihan123.roburbiamacro.telemetry.TelemetryManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelemetryUtilsTest {

    @Test
    fun testFormatUptime() {
        assertEquals("42s", TelemetryManager.formatUptime(42))
        assertEquals("5m 07s", TelemetryManager.formatUptime(307))
        assertEquals("2h 05m", TelemetryManager.formatUptime(7500))
    }

    @Test
    fun testHexToColorInt() {
        assertEquals(0x3B82F6, TelemetryManager.hexToColorInt("#3b82f6"))
        assertEquals(0x10B981, TelemetryManager.hexToColorInt("10b981"))
        assertEquals(0x3B82F6, TelemetryManager.hexToColorInt("not-a-color"))
    }

    @Test
    fun testIntRectGeometry() {
        val r = IntRect(100, 200, 180, 160)
        assertTrue(r.isValid)
        assertEquals(280, r.right)
        assertEquals(360, r.bottom)
        assertEquals(190f, r.centerX, 0.01f)
        assertEquals(280f, r.centerY, 0.01f)
        assertFalse(IntRect(0, 0, 5, 5).isValid)
    }
}
