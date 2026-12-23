package com.peoplecounter.ai

object DirectionTypes {
    const val MASUK = "Masuk"
    const val KELUAR = "Keluar"
    const val ORANG = "Orang"

    val ALL = listOf(MASUK, KELUAR)
}

/**
 * Normalized person detection bounding box in [0f, 1f] frame coordinates.
 */
data class Detection(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val label: String = DirectionTypes.ORANG,
    val confidence: Float
) {
    val cx: Float get() = (x1 + x2) * 0.5f
    val cy: Float get() = (y1 + y2) * 0.5f
}

/**
 * Active tracked person maintained across frames.
 */
class TrackedPerson(
    val objectId: Int,
    var cx: Float,
    var cy: Float,
    var prevCx: Float,
    var prevCy: Float,
    var x1: Float,
    var y1: Float,
    var x2: Float,
    var y2: Float,
    var confidence: Float,
    var disappeared: Int = 0,
    var counted: Boolean = false,
    var crossedDirection: String? = null
) {
    val displayLabel: String
        get() = crossedDirection ?: DirectionTypes.ORANG

    fun snapshot(): TrackedSnapshot = TrackedSnapshot(
        objectId = objectId,
        cx = cx,
        cy = cy,
        x1 = x1,
        y1 = y1,
        x2 = x2,
        y2 = y2,
        label = displayLabel,
        confidence = confidence,
        counted = counted,
        crossedDirection = crossedDirection,
        disappeared = disappeared
    )
}

data class TrackedSnapshot(
    val objectId: Int,
    val cx: Float,
    val cy: Float,
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val label: String,
    val confidence: Float,
    val counted: Boolean,
    val crossedDirection: String?,
    val disappeared: Int
)

data class CrossingEvent(
    val objectId: Int,
    val direction: String, // "Masuk" or "Keluar"
    val confidence: Float
)

data class CalibrationSettings(
    val lineOrientation: String = "horizontal", // "horizontal" or "vertical"
    val linePosPct: Int = 52,
    val invertDirection: Boolean = false,
    val roiTopPct: Int = 12,
    val roiBottomPct: Int = 95,
    val roiLeftPct: Int = 5,
    val roiRightPct: Int = 95,
    val showBoxes: Boolean = true,
    val showRoi: Boolean = true,
    val confidenceThreshold: Float = 0.45f,
    val cameraZoom: Float = 1.0f,
    val useFrontCamera: Boolean = false,
    val maxCapacity: Int = 0,
    val webServerEnabled: Boolean = true,
    val webPort: Int = 8080,
    val webUsername: String = "admin",
    val webPassword: String = "manusia123",
    val viewerUsername: String = "penyelia",
    val viewerPassword: String = "" // Empty disables viewer-only account
) {
    fun withRoiTop(newTop: Int): CalibrationSettings {
        val top = newTop.coerceIn(0, 85)
        val bottom = if (roiBottomPct < top + MIN_ROI_GAP) (top + MIN_ROI_GAP).coerceAtMost(100) else roiBottomPct
        return copy(roiTopPct = top, roiBottomPct = bottom).sanitized()
    }

    fun withRoiBottom(newBottom: Int): CalibrationSettings {
        val bottom = newBottom.coerceIn(MIN_ROI_GAP, 100)
        val top = if (roiTopPct > bottom - MIN_ROI_GAP) (bottom - MIN_ROI_GAP).coerceAtLeast(0) else roiTopPct
        return copy(roiTopPct = top, roiBottomPct = bottom).sanitized()
    }

    fun withRoiLeft(newLeft: Int): CalibrationSettings {
        val left = newLeft.coerceIn(0, 85)
        val right = if (roiRightPct < left + MIN_ROI_GAP) (left + MIN_ROI_GAP).coerceAtMost(100) else roiRightPct
        return copy(roiLeftPct = left, roiRightPct = right).sanitized()
    }

    fun withRoiRight(newRight: Int): CalibrationSettings {
        val right = newRight.coerceIn(MIN_ROI_GAP, 100)
        val left = if (roiLeftPct > right - MIN_ROI_GAP) (right - MIN_ROI_GAP).coerceAtLeast(0) else roiLeftPct
        return copy(roiLeftPct = left, roiRightPct = right).sanitized()
    }

    fun sanitized(): CalibrationSettings {
        val top = roiTopPct.coerceIn(0, 100 - MIN_ROI_GAP)
        val minBottom = (top + MIN_ROI_GAP).coerceAtMost(100)
        val bottom = roiBottomPct.coerceIn(minBottom, 100)

        val left = roiLeftPct.coerceIn(0, 100 - MIN_ROI_GAP)
        val minRight = (left + MIN_ROI_GAP).coerceAtMost(100)
        val right = roiRightPct.coerceIn(minRight, 100)

        val orient = if (lineOrientation == "vertical") "vertical" else "horizontal"
        val safeConf = if (confidenceThreshold.isFinite()) confidenceThreshold.coerceIn(0.20f, 0.85f) else 0.45f
        val safeZoom = if (cameraZoom.isFinite()) cameraZoom.coerceIn(1.0f, 5.0f) else 1.0f

        return copy(
            lineOrientation = orient,
            linePosPct = linePosPct.coerceIn(5, 95),
            roiTopPct = top,
            roiBottomPct = bottom,
            roiLeftPct = left,
            roiRightPct = right,
            confidenceThreshold = safeConf,
            cameraZoom = safeZoom,
            maxCapacity = maxCapacity.coerceIn(0, 100000),
            webPort = webPort.coerceIn(1024, 65535),
            webUsername = webUsername.trim().ifEmpty { "admin" },
            webPassword = webPassword.ifEmpty { "manusia123" },
            viewerUsername = viewerUsername.trim().ifEmpty { "penyelia" },
            viewerPassword = viewerPassword
        )
    }

    companion object {
        const val MIN_ROI_GAP = 12
    }
}

data class PeopleCounts(
    val masuk: Int = 0,
    val keluar: Int = 0
) {
    val occupancy: Int get() = (masuk - keluar).coerceAtLeast(0)
    val total: Int get() = masuk + keluar
}

data class HourlyBreakdown(
    val date: String,
    val labels: List<String>,
    val masuk: IntArray,
    val keluar: IntArray
)

data class PeopleEvent(
    val id: Long,
    val timestamp: String,
    val direction: String,
    val confidence: Float
)

data class EngineStatus(
    val fps: Float = 0f,
    val cameraConnected: Boolean = false,
    val backend: String = "TFLite INT8 (Android)",
    val activePeople: Int = 0,
    val resolution: String = "640x360",
    val remoteViewers: Int = 0
)
