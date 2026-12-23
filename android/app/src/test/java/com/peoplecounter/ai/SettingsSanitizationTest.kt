package com.peoplecounter.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsSanitizationTest {

    @Test
    fun roiSlidersNeverInvertOrCollapse() {
        val base = CalibrationSettings(roiTopPct = 12, roiBottomPct = 95, roiLeftPct = 5, roiRightPct = 95)
        val pushedDown = base.withRoiTop(85)
        assertTrue(pushedDown.roiBottomPct >= pushedDown.roiTopPct + CalibrationSettings.MIN_ROI_GAP)

        val pushedRight = base.withRoiLeft(85)
        assertTrue(pushedRight.roiRightPct >= pushedRight.roiLeftPct + CalibrationSettings.MIN_ROI_GAP)
    }

    @Test
    fun invalidValuesAreSanitizedSafely() {
        val bad = CalibrationSettings(
            lineOrientation = "diagonal",
            linePosPct = 200,
            confidenceThreshold = Float.NaN,
            cameraZoom = -5f,
            maxCapacity = -10,
            webUsername = "   ",
            webPassword = ""
        ).sanitized()

        assertEquals("horizontal", bad.lineOrientation)
        assertEquals(95, bad.linePosPct)
        assertEquals(0.45f, bad.confidenceThreshold, 0.001f)
        assertEquals(1.0f, bad.cameraZoom, 0.001f)
        assertEquals(0, bad.maxCapacity)
        assertEquals("admin", bad.webUsername)
        assertEquals("manusia123", bad.webPassword)
    }

    @Test
    fun occupancyNeverDropsBelowZero() {
        val counts = PeopleCounts(masuk = 3, keluar = 7)
        assertEquals(0, counts.occupancy)
        assertEquals(10, counts.total)

        val normal = PeopleCounts(masuk = 12, keluar = 4)
        assertEquals(8, normal.occupancy)
        assertEquals(16, normal.total)
    }
}
