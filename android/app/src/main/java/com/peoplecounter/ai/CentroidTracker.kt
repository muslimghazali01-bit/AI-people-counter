package com.peoplecounter.ai

import kotlin.math.hypot

/**
 * Bidirectional centroid tracker with persistent monotonic IDs, occlusion patience,
 * horizontal/vertical line support, and strictly-once Masuk/Keluar crossing detection.
 * Operates in normalized [0f, 1f] coordinates so it is resolution-independent.
 */
class CentroidTracker(
    private val maxDisappeared: Int = 15,
    private val maxDistance: Float = 0.13f
) {
    private var nextObjectId = 1
    private val tracks = LinkedHashMap<Int, TrackedPerson>()

    @Synchronized
    fun reset() {
        tracks.clear()
        nextObjectId = 1
    }

    @Synchronized
    fun getSnapshots(): List<TrackedSnapshot> = tracks.values.map { it.snapshot() }

    @Synchronized
    fun activeVisibleCount(): Int = tracks.values.count { it.disappeared <= 3 }

    private fun register(det: Detection): TrackedPerson {
        val id = nextObjectId++
        val track = TrackedPerson(
            objectId = id,
            cx = det.cx,
            cy = det.cy,
            prevCx = det.cx,
            prevCy = det.cy,
            x1 = det.x1,
            y1 = det.y1,
            x2 = det.x2,
            y2 = det.y2,
            confidence = det.confidence
        )
        tracks[id] = track
        return track
    }

    @Synchronized
    fun update(
        detections: List<Detection>,
        linePos: Float,
        lineOrientation: String = "horizontal",
        invertDirection: Boolean = false
    ): List<CrossingEvent> {
        val newlyCounted = mutableListOf<CrossingEvent>()

        if (detections.isEmpty()) {
            val iterator = tracks.entries.iterator()
            while (iterator.hasNext()) {
                val track = iterator.next().value
                track.disappeared++
                if (track.disappeared > maxDisappeared) {
                    iterator.remove()
                }
            }
            return newlyCounted
        }

        if (tracks.isEmpty()) {
            for (det in detections) {
                register(det)
            }
            return newlyCounted
        }

        val existingIds = tracks.keys.toList()
        data class PairDist(val dist: Float, val oid: Int, val dIdx: Int)
        val pairs = ArrayList<PairDist>(existingIds.size * detections.size)

        for (oid in existingIds) {
            val t = tracks[oid] ?: continue
            for (dIdx in detections.indices) {
                val d = detections[dIdx]
                val dist = hypot((t.cx - d.cx).toDouble(), (t.cy - d.cy).toDouble()).toFloat()
                if (dist <= maxDistance) {
                    pairs.add(PairDist(dist, oid, dIdx))
                }
            }
        }

        // Greedy closest-first matching prevents ID swaps and duplicate assignments
        pairs.sortBy { it.dist }

        val usedOids = HashSet<Int>()
        val usedDidxs = HashSet<Int>()

        for (p in pairs) {
            if (p.oid in usedOids || p.dIdx in usedDidxs) continue
            usedOids.add(p.oid)
            usedDidxs.add(p.dIdx)

            val track = tracks[p.oid] ?: continue
            val det = detections[p.dIdx]
            val oldCx = track.cx
            val oldCy = track.cy
            val newCx = det.cx
            val newCy = det.cy

            track.prevCx = oldCx
            track.prevCy = oldCy
            track.cx = newCx
            track.cy = newCy
            track.x1 = det.x1
            track.y1 = det.y1
            track.x2 = det.x2
            track.y2 = det.y2
            track.confidence = det.confidence
            track.disappeared = 0

            if (!track.counted) {
                val dir = detectCrossing(
                    prevCx = oldCx,
                    prevCy = oldCy,
                    currCx = newCx,
                    currCy = newCy,
                    linePos = linePos,
                    lineOrientation = lineOrientation,
                    invertDirection = invertDirection
                )
                if (dir != null) {
                    track.counted = true
                    track.crossedDirection = dir
                    newlyCounted.add(
                        CrossingEvent(
                            objectId = track.objectId,
                            direction = dir,
                            confidence = track.confidence
                        )
                    )
                }
            }
        }

        // Age unmatched existing tracks
        for (oid in existingIds) {
            if (oid !in usedOids) {
                val track = tracks[oid] ?: continue
                track.disappeared++
                if (track.disappeared > maxDisappeared) {
                    tracks.remove(oid)
                }
            }
        }

        // Register unmatched new detections with strictly unique monotonic IDs
        for (dIdx in detections.indices) {
            if (dIdx !in usedDidxs) {
                register(detections[dIdx])
            }
        }

        return newlyCounted
    }

    companion object {
        fun detectCrossing(
            prevCx: Float,
            prevCy: Float,
            currCx: Float,
            currCy: Float,
            linePos: Float,
            lineOrientation: String,
            invertDirection: Boolean
        ): String? {
            val prevVal = if (lineOrientation == "vertical") prevCx else prevCy
            val currVal = if (lineOrientation == "vertical") currCx else currCy

            val crossedPositive = prevVal < linePos && currVal >= linePos
            val crossedNegative = prevVal > linePos && currVal <= linePos

            return when {
                crossedPositive -> if (invertDirection) DirectionTypes.KELUAR else DirectionTypes.MASUK
                crossedNegative -> if (invertDirection) DirectionTypes.MASUK else DirectionTypes.KELUAR
                else -> null
            }
        }
    }
}
