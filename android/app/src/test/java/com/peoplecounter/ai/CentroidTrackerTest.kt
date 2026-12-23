package com.peoplecounter.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CentroidTrackerTest {

    @Test
    fun noDuplicateIdsWhenMultiplePeopleEnterSameFrame() {
        val tracker = CentroidTracker(maxDisappeared = 5, maxDistance = 0.14f)
        val dets = listOf(
            Detection(0.05f, 0.10f, 0.15f, 0.35f, DirectionTypes.ORANG, 0.85f),
            Detection(0.40f, 0.10f, 0.50f, 0.35f, DirectionTypes.ORANG, 0.78f),
            Detection(0.75f, 0.10f, 0.85f, 0.35f, DirectionTypes.ORANG, 0.90f)
        )
        tracker.update(dets, linePos = 0.5f)
        val ids = tracker.getSnapshots().map { it.objectId }.sorted()
        assertEquals(listOf(1, 2, 3), ids)
    }

    @Test
    fun horizontalBidirectionalCountingAndOcclusionSurvival() {
        val tracker = CentroidTracker(maxDisappeared = 5, maxDistance = 0.14f)
        val lineY = 0.50f

        // Person 1 above line (cy=0.42), Person 2 below line (cy=0.58)
        var events = tracker.update(
            listOf(
                Detection(0.10f, 0.32f, 0.20f, 0.52f, DirectionTypes.ORANG, 0.88f),
                Detection(0.60f, 0.48f, 0.70f, 0.68f, DirectionTypes.ORANG, 0.84f)
            ),
            linePos = lineY,
            lineOrientation = "horizontal",
            invertDirection = false
        )
        assertTrue(events.isEmpty())

        // Brief occlusion -> tracks survive
        events = tracker.update(emptyList(), linePos = lineY)
        assertTrue(events.isEmpty())
        assertEquals(2, tracker.getSnapshots().size)

        // Both cross in opposite directions
        events = tracker.update(
            listOf(
                Detection(0.10f, 0.44f, 0.20f, 0.64f, DirectionTypes.ORANG, 0.90f), // cy=0.54 -> Masuk
                Detection(0.60f, 0.36f, 0.70f, 0.56f, DirectionTypes.ORANG, 0.86f)  // cy=0.46 -> Keluar
            ),
            linePos = lineY,
            lineOrientation = "horizontal",
            invertDirection = false
        )
        assertEquals(2, events.size)
        val byId = events.associate { it.objectId to it.direction }
        assertEquals(DirectionTypes.MASUK, byId[1])
        assertEquals(DirectionTypes.KELUAR, byId[2])

        // Moving further past line does not double-count
        events = tracker.update(
            listOf(
                Detection(0.10f, 0.55f, 0.20f, 0.75f, DirectionTypes.ORANG, 0.91f),
                Detection(0.60f, 0.25f, 0.70f, 0.45f, DirectionTypes.ORANG, 0.87f)
            ),
            linePos = lineY
        )
        assertTrue(events.isEmpty())
    }

    @Test
    fun verticalLineAndInvertDirectionWorkCorrectly() {
        val tracker = CentroidTracker(maxDisappeared = 5, maxDistance = 0.14f)
        val lineX = 0.50f

        tracker.update(
            listOf(Detection(0.38f, 0.20f, 0.48f, 0.70f, DirectionTypes.ORANG, 0.85f)), // cx=0.43
            linePos = lineX,
            lineOrientation = "vertical",
            invertDirection = true
        )
        val events = tracker.update(
            listOf(Detection(0.49f, 0.20f, 0.59f, 0.70f, DirectionTypes.ORANG, 0.88f)), // cx=0.54
            linePos = lineX,
            lineOrientation = "vertical",
            invertDirection = true
        )
        assertEquals(1, events.size)
        assertEquals(DirectionTypes.KELUAR, events[0].direction)
    }

    @Test
    fun nmsRemovesOverlappingDuplicateDetections() {
        val dets = listOf(
            Detection(0.10f, 0.10f, 0.30f, 0.60f, DirectionTypes.ORANG, 0.92f),
            Detection(0.11f, 0.11f, 0.31f, 0.61f, DirectionTypes.ORANG, 0.65f),
            Detection(0.60f, 0.10f, 0.80f, 0.60f, DirectionTypes.ORANG, 0.80f)
        )
        val kept = TFLitePersonDetector.applyNms(dets, 0.45f)
        assertEquals(2, kept.size)
        assertEquals(0.92f, kept[0].confidence, 0.001f)
        assertEquals(0.80f, kept[1].confidence, 0.001f)
    }
}
