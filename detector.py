"""Lightweight AI person detector for Raspberry Pi 3 / PC (TFLite INT8 SSD-MobileNet COCO)."""

import os
from typing import List, Optional, Tuple

import cv2
import numpy as np

from tracker import Detection

# Standard COCO 0-indexed class ID for person is 0
COCO_PERSON_CLASS_ID = 0
PERSON_LABEL_NAMES = {"person", "pedestrian", "human"}


def _load_tflite_interpreter():
    """Import TFLite Interpreter from ai-edge-litert, tflite-runtime, or tensorflow."""
    try:
        from ai_edge_litert.interpreter import Interpreter  # type: ignore
        return Interpreter, "ai-edge-litert"
    except ImportError:
        pass
    try:
        from tflite_runtime.interpreter import Interpreter  # type: ignore
        return Interpreter, "tflite-runtime"
    except ImportError:
        pass
    try:
        from tensorflow.lite.python.interpreter import Interpreter  # type: ignore
        return Interpreter, "tensorflow-lite"
    except ImportError:
        return None, "none"


def _load_labels(labelmap_path: str) -> List[str]:
    if not os.path.isfile(labelmap_path):
        return []
    with open(labelmap_path, "r", encoding="utf-8") as f:
        lines = [line.strip() for line in f if line.strip()]
    # Some Google labelmaps have '???' as the first line
    if lines and lines[0] == "???":
        lines = lines[1:]
    return lines


def _iou(a: Detection, b: Detection) -> float:
    ix1 = max(a.x1, b.x1)
    iy1 = max(a.y1, b.y1)
    ix2 = min(a.x2, b.x2)
    iy2 = min(a.y2, b.y2)
    iw = max(0, ix2 - ix1)
    ih = max(0, iy2 - iy1)
    inter = iw * ih
    if inter <= 0:
        return 0.0
    area_a = max(1, (a.x2 - a.x1) * (a.y2 - a.y1))
    area_b = max(1, (b.x2 - b.x1) * (b.y2 - b.y1))
    return inter / float(area_a + area_b - inter)


def apply_nms(detections: List[Detection], iou_threshold: float = 0.45) -> List[Detection]:
    """Suppress overlapping duplicate person boxes so one person is not counted twice."""
    if len(detections) <= 1:
        return detections
    ordered = sorted(detections, key=lambda d: d.confidence, reverse=True)
    kept: List[Detection] = []
    for cand in ordered:
        if all(_iou(cand, existing) < iou_threshold for existing in kept):
            kept.append(cand)
    return kept


class PersonDetector:
    """
    Primary: TFLite INT8 SSD-MobileNet (COCO `person` class) — fast & accurate on Raspberry Pi 3 CPU.
    Fallback: OpenCV MOG2 background subtraction if TFLite model/runtime is not yet installed.
    """

    def __init__(self, model_path: str, labelmap_path: str, num_threads: int = 4):
        self.model_path = model_path
        self.labels = _load_labels(labelmap_path)
        self.interpreter = None
        self.backend = "mog2-fallback"
        self.input_details = None
        self.output_details = None
        self.input_height = 300
        self.input_width = 300
        self.is_float_model = False

        # Fallback MOG2 subtractor
        self._fgbg = cv2.createBackgroundSubtractorMOG2(
            history=300, varThreshold=50, detectShadows=True
        )

        self._init_tflite(num_threads)

    def _init_tflite(self, num_threads: int) -> None:
        if not os.path.isfile(self.model_path):
            print(f"[Detector] TFLite model tidak dijumpai di {self.model_path}. Guna mod fallback MOG2.")
            return

        Interpreter, runtime_name = _load_tflite_interpreter()
        if Interpreter is None:
            print("[Detector] TFLite runtime tidak dipasang. Jalankan setup_pi.sh. Guna mod fallback MOG2.")
            return

        try:
            self.interpreter = Interpreter(model_path=self.model_path, num_threads=num_threads)
            self.interpreter.allocate_tensors()
            self.input_details = self.interpreter.get_input_details()
            self.output_details = self.interpreter.get_output_details()
            shape = self.input_details[0]["shape"]
            self.input_height = int(shape[1])
            self.input_width = int(shape[2])
            self.is_float_model = self.input_details[0]["dtype"] == np.float32
            self.backend = f"tflite ({runtime_name})"
            print(f"[Detector] AI TFLite sedia! Backend: {self.backend}, Input: {self.input_width}x{self.input_height}")
        except Exception as exc:
            print(f"[Detector] Gagal muat model TFLite ({exc}). Guna mod fallback MOG2.")
            self.interpreter = None
            self.backend = "mog2-fallback"

    def detect(
        self,
        frame: np.ndarray,
        roi: Tuple[int, int, int, int],
        confidence_threshold: float = 0.45,
    ) -> List[Detection]:
        """
        Detect people within ROI (rx1, ry1, rx2, ry2) and return Detection objects
        in full-frame pixel coordinates.
        """
        rx1, ry1, rx2, ry2 = roi
        roi_frame = frame[ry1:ry2, rx1:rx2]
        if roi_frame.size == 0:
            return []

        if self.interpreter is not None:
            raw = self._detect_tflite(roi_frame, rx1, ry1, confidence_threshold)
            return apply_nms(raw, iou_threshold=0.45)
        return self._detect_mog2_fallback(roi_frame, rx1, ry1)

    def _detect_tflite(
        self,
        roi_frame: np.ndarray,
        offset_x: int,
        offset_y: int,
        confidence_threshold: float,
    ) -> List[Detection]:
        rh, rw = roi_frame.shape[:2]
        rgb = cv2.cvtColor(roi_frame, cv2.COLOR_BGR2RGB)
        resized = cv2.resize(rgb, (self.input_width, self.input_height))
        input_data = np.expand_dims(resized, axis=0)

        if self.is_float_model:
            input_data = (np.float32(input_data) - 127.5) / 127.5
        else:
            input_data = np.uint8(input_data)

        self.interpreter.set_tensor(self.input_details[0]["index"], input_data)
        self.interpreter.invoke()

        boxes = self.interpreter.get_tensor(self.output_details[0]["index"])[0]
        classes = self.interpreter.get_tensor(self.output_details[1]["index"])[0]
        scores = self.interpreter.get_tensor(self.output_details[2]["index"])[0]

        detections: List[Detection] = []
        for i in range(len(scores)):
            score = float(scores[i])
            if score < confidence_threshold:
                continue

            class_id = int(classes[i])
            if not self._is_person_class(class_id):
                continue

            ymin, xmin, ymax, xmax = boxes[i]
            x1 = max(0, int(xmin * rw)) + offset_x
            y1 = max(0, int(ymin * rh)) + offset_y
            x2 = min(rw, int(xmax * rw)) + offset_x
            y2 = min(rh, int(ymax * rh)) + offset_y

            if (x2 - x1) < 14 or (y2 - y1) < 22:
                continue

            detections.append(
                Detection(
                    x1=x1,
                    y1=y1,
                    x2=x2,
                    y2=y2,
                    label="Orang",
                    confidence=score,
                )
            )
        return detections

    def _is_person_class(self, class_id: int) -> bool:
        if self.labels and 0 <= class_id < len(self.labels):
            return self.labels[class_id].lower() in PERSON_LABEL_NAMES
        return class_id == COCO_PERSON_CLASS_ID

    def _detect_mog2_fallback(
        self,
        roi_frame: np.ndarray,
        offset_x: int,
        offset_y: int,
    ) -> List[Detection]:
        """Simple MOG2 fallback if TFLite model hasn't been downloaded yet."""
        fgmask = self._fgbg.apply(roi_frame)
        _, thresh = cv2.threshold(fgmask, 240, 255, cv2.THRESH_BINARY)
        kernel = cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5))
        cleaned = cv2.morphologyEx(thresh, cv2.MORPH_OPEN, kernel)
        cleaned = cv2.morphologyEx(cleaned, cv2.MORPH_CLOSE, kernel, iterations=2)
        contours, _ = cv2.findContours(cleaned, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)

        detections: List[Detection] = []
        for contour in contours:
            area = cv2.contourArea(contour)
            if area < 500 or area > 40000:
                continue
            x, y, w, h = cv2.boundingRect(contour)
            if w < 16 or h < 28:
                continue
            detections.append(
                Detection(
                    x1=x + offset_x,
                    y1=y + offset_y,
                    x2=x + w + offset_x,
                    y2=y + h + offset_y,
                    label="Orang",
                    confidence=0.50,
                )
            )
        return detections
