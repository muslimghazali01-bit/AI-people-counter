"""Centroid tracker with persistent IDs and bidirectional Masuk/Keluar virtual line crossing."""

from dataclasses import dataclass
from typing import Dict, List, Optional, Tuple


@dataclass
class Detection:
    x1: int
    y1: int
    x2: int
    y2: int
    label: str = "Orang"
    confidence: float = 0.0

    @property
    def centroid(self) -> Tuple[int, int]:
        return ((self.x1 + self.x2) // 2, (self.y1 + self.y2) // 2)


@dataclass
class TrackedPerson:
    object_id: int
    centroid: Tuple[int, int]
    prev_centroid: Tuple[int, int]
    bbox: Tuple[int, int, int, int]
    confidence: float
    disappeared: int = 0
    counted: bool = False
    crossed_direction: Optional[str] = None  # "Masuk", "Keluar", or None


@dataclass
class CrossingEvent:
    object_id: int
    direction: str  # "Masuk" or "Keluar"
    confidence: float


class CentroidTracker:
    """
    Tracks people across frames without ID collisions.
    - Uses a strictly monotonic next_object_id counter.
    - Keeps disappeared tracks for max_disappeared frames to survive brief occlusions.
    - Supports both horizontal (Up/Down) and vertical (Left/Right) counting lines.
    - Counts each tracked person strictly once with Masuk / Keluar direction.
    """

    def __init__(self, max_disappeared: int = 15, max_distance: int = 75):
        self.next_object_id = 1
        self.tracks: Dict[int, TrackedPerson] = {}
        self.max_disappeared = max_disappeared
        self.max_distance = max_distance

    def reset(self) -> None:
        self.tracks.clear()
        self.next_object_id = 1

    def _register(self, det: Detection) -> TrackedPerson:
        cx, cy = det.centroid
        track = TrackedPerson(
            object_id=self.next_object_id,
            centroid=(cx, cy),
            prev_centroid=(cx, cy),
            bbox=(det.x1, det.y1, det.x2, det.y2),
            confidence=det.confidence,
        )
        self.tracks[self.next_object_id] = track
        self.next_object_id += 1
        return track

    def _deregister(self, object_id: int) -> None:
        self.tracks.pop(object_id, None)

    def update(
        self,
        detections: List[Detection],
        line_pos: int,
        line_orientation: str = "horizontal",
        invert_direction: bool = False,
    ) -> List[CrossingEvent]:
        """
        Update tracked people with current detections.
        Returns a list of CrossingEvent objects that newly crossed the line on this frame.
        """
        newly_counted: List[CrossingEvent] = []

        if not detections:
            for object_id in list(self.tracks.keys()):
                self.tracks[object_id].disappeared += 1
                if self.tracks[object_id].disappeared > self.max_disappeared:
                    self._deregister(object_id)
            return newly_counted

        if not self.tracks:
            for det in detections:
                self._register(det)
            return newly_counted

        # Compute pairwise Euclidean distances between existing tracks and new detections
        object_ids = list(self.tracks.keys())
        pairs: List[Tuple[float, int, int]] = []
        for oid in object_ids:
            tx, ty = self.tracks[oid].centroid
            for d_idx, det in enumerate(detections):
                dx, dy = det.centroid
                dist = ((tx - dx) ** 2 + (ty - dy) ** 2) ** 0.5
                if dist <= self.max_distance:
                    pairs.append((dist, oid, d_idx))

        # Greedy closest-first matching prevents ID swaps and duplicate assignments
        pairs.sort(key=lambda item: item[0])

        used_oids = set()
        used_didxs = set()

        for _, oid, d_idx in pairs:
            if oid in used_oids or d_idx in used_didxs:
                continue
            used_oids.add(oid)
            used_didxs.add(d_idx)

            det = detections[d_idx]
            track = self.tracks[oid]
            old_cx, old_cy = track.centroid
            new_cx, new_cy = det.centroid

            track.prev_centroid = (old_cx, old_cy)
            track.centroid = (new_cx, new_cy)
            track.bbox = (det.x1, det.y1, det.x2, det.y2)
            track.confidence = det.confidence
            track.disappeared = 0

            if not track.counted:
                direction = self.detect_crossing(
                    prev_centroid=(old_cx, old_cy),
                    curr_centroid=(new_cx, new_cy),
                    line_pos=line_pos,
                    line_orientation=line_orientation,
                    invert_direction=invert_direction,
                )
                if direction is not None:
                    track.counted = True
                    track.crossed_direction = direction
                    newly_counted.append(
                        CrossingEvent(
                            object_id=track.object_id,
                            direction=direction,
                            confidence=track.confidence,
                        )
                    )

        # Age unmatched existing tracks
        for oid in object_ids:
            if oid not in used_oids:
                self.tracks[oid].disappeared += 1
                if self.tracks[oid].disappeared > self.max_disappeared:
                    self._deregister(oid)

        # Register unmatched new detections with unique monotonic IDs
        for d_idx, det in enumerate(detections):
            if d_idx not in used_didxs:
                self._register(det)

        return newly_counted

    @staticmethod
    def detect_crossing(
        prev_centroid: Tuple[int, int],
        curr_centroid: Tuple[int, int],
        line_pos: int,
        line_orientation: str = "horizontal",
        invert_direction: bool = False,
    ) -> Optional[str]:
        """
        Determine whether a person crossed the virtual line and in which direction.
        - horizontal: Down (prev_y < line <= curr_y) = Masuk, Up = Keluar (flipped if invert_direction)
        - vertical:   Right (prev_x < line <= curr_x) = Masuk, Left = Keluar (flipped if invert_direction)
        """
        if line_orientation == "vertical":
            prev_val, curr_val = prev_centroid[0], curr_centroid[0]
        else:
            prev_val, curr_val = prev_centroid[1], curr_centroid[1]

        crossed_positive = prev_val < line_pos <= curr_val
        crossed_negative = prev_val > line_pos >= curr_val

        if crossed_positive:
            return "Keluar" if invert_direction else "Masuk"
        if crossed_negative:
            return "Masuk" if invert_direction else "Keluar"
        return None
