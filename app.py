"""Main Flask application & background AI people counting engine for Raspberry Pi 3 / PC."""

import csv
import functools
import hmac
import io
import threading
import time
from datetime import datetime
from typing import Any, Dict, Optional, Tuple

import cv2
import numpy as np
from flask import (
    Flask,
    Response,
    jsonify,
    redirect,
    render_template,
    request,
    session,
    url_for,
)

import config
from database import PeopleDatabase
from detector import PersonDetector
from tracker import CentroidTracker


class PeopleEngine:
    """Background camera capture, AI person detection, bidirectional tracking, and frame rendering."""

    def __init__(self, db: PeopleDatabase):
        self.db = db
        self.detector = PersonDetector(
            model_path=config.TFLITE_MODEL_PATH,
            labelmap_path=config.LABELMAP_PATH,
            num_threads=config.TFLITE_NUM_THREADS,
        )
        self.tracker = CentroidTracker(
            max_disappeared=config.MAX_DISAPPEARED_FRAMES,
            max_distance=config.MAX_TRACK_DISTANCE,
        )
        self._frame_lock = threading.Lock()
        self._settings_lock = threading.Lock()
        self._latest_jpeg: Optional[bytes] = None
        self._settings: Dict[str, Any] = self.db.get_settings()
        self._running = False
        self._thread: Optional[threading.Thread] = None

        self.fps: float = 0.0
        self.camera_connected: bool = False
        self.active_people: int = 0

    def get_settings(self) -> Dict[str, Any]:
        with self._settings_lock:
            return dict(self._settings)

    def update_settings(self, updates: Dict[str, Any]) -> Dict[str, Any]:
        new_settings = self.db.update_settings(updates)
        with self._settings_lock:
            self._settings = dict(new_settings)
        return new_settings

    def reset_all(self) -> None:
        self.db.reset_counts()
        self.tracker.reset()

    def get_status(self) -> Dict[str, Any]:
        return {
            "fps": round(self.fps, 1),
            "camera_connected": self.camera_connected,
            "backend": self.detector.backend,
            "active_people": self.active_people,
            "resolution": f"{config.FRAME_WIDTH}x{config.FRAME_HEIGHT}",
        }

    def get_latest_jpeg(self) -> bytes:
        with self._frame_lock:
            if self._latest_jpeg is not None:
                return self._latest_jpeg
        return self._render_placeholder_jpeg("Memulakan kamera...")

    def start(self) -> None:
        if self._running:
            return
        self._running = True
        self._thread = threading.Thread(target=self._loop, daemon=True, name="PeopleEngine")
        self._thread.start()

    def stop(self) -> None:
        self._running = False

    def _open_camera(self) -> Optional[cv2.VideoCapture]:
        cap = cv2.VideoCapture(config.CAMERA_INDEX)
        if not cap.isOpened():
            cap.release()
            return None
        cap.set(cv2.CAP_PROP_FOURCC, cv2.VideoWriter_fourcc(*"MJPG"))
        cap.set(cv2.CAP_PROP_FRAME_WIDTH, config.FRAME_WIDTH)
        cap.set(cv2.CAP_PROP_FRAME_HEIGHT, config.FRAME_HEIGHT)
        cap.set(cv2.CAP_PROP_BUFFERSIZE, 1)
        return cap

    def _loop(self) -> None:
        cap = self._open_camera()
        frame_idx = 0
        fps_counter = 0
        fps_timer = time.time()

        while self._running:
            if cap is None or not cap.isOpened():
                self.camera_connected = False
                self._set_latest_jpeg(
                    self._render_placeholder_jpeg("Kamera tidak dikesan. Mencuba semula...")
                )
                time.sleep(2.0)
                cap = self._open_camera()
                continue

            ret, frame = cap.read()
            if not ret or frame is None:
                self.camera_connected = False
                cap.release()
                cap = None
                time.sleep(0.5)
                continue

            self.camera_connected = True
            if frame.shape[1] != config.FRAME_WIDTH or frame.shape[0] != config.FRAME_HEIGHT:
                frame = cv2.resize(frame, (config.FRAME_WIDTH, config.FRAME_HEIGHT))

            settings = self.get_settings()
            h, w = frame.shape[:2]
            roi = self._compute_roi_pixels(w, h, settings)
            orientation = str(settings.get("line_orientation", "horizontal"))
            invert = bool(settings.get("invert_direction", False))
            line_pos = (
                int(w * settings["line_pos_pct"] / 100.0)
                if orientation == "vertical"
                else int(h * settings["line_pos_pct"] / 100.0)
            )

            frame_idx += 1
            if frame_idx % max(1, config.DETECT_EVERY_N_FRAMES) == 0:
                detections = self.detector.detect(
                    frame,
                    roi=roi,
                    confidence_threshold=float(settings["confidence_threshold"]),
                )
                newly_counted = self.tracker.update(
                    detections,
                    line_pos=line_pos,
                    line_orientation=orientation,
                    invert_direction=invert,
                )
                for ev in newly_counted:
                    self.db.log_person(ev.direction, ev.confidence)

            self.active_people = sum(
                1 for t in self.tracker.tracks.values() if t.disappeared <= 3
            )
            annotated = self._annotate_frame(frame, roi, line_pos, orientation, invert, settings)

            ok, buffer = cv2.imencode(
                ".jpg", annotated, [cv2.IMWRITE_JPEG_QUALITY, config.JPEG_QUALITY]
            )
            if ok:
                self._set_latest_jpeg(buffer.tobytes())

            fps_counter += 1
            now = time.time()
            if now - fps_timer >= 1.0:
                self.fps = fps_counter / (now - fps_timer)
                fps_counter = 0
                fps_timer = now

            time.sleep(0.01)

        if cap is not None:
            cap.release()

    def _set_latest_jpeg(self, data: bytes) -> None:
        with self._frame_lock:
            self._latest_jpeg = data

    @staticmethod
    def _compute_roi_pixels(w: int, h: int, settings: Dict[str, Any]) -> Tuple[int, int, int, int]:
        rx1 = int(w * settings["roi_left_pct"] / 100.0)
        ry1 = int(h * settings["roi_top_pct"] / 100.0)
        rx2 = int(w * settings["roi_right_pct"] / 100.0)
        ry2 = int(h * settings["roi_bottom_pct"] / 100.0)
        rx1, rx2 = max(0, min(rx1, w - 10)), max(10, min(rx2, w))
        ry1, ry2 = max(0, min(ry1, h - 10)), max(10, min(ry2, h))
        return rx1, ry1, rx2, ry2

    def _annotate_frame(
        self,
        frame: np.ndarray,
        roi: Tuple[int, int, int, int],
        line_pos: int,
        orientation: str,
        invert: bool,
        settings: Dict[str, Any],
    ) -> np.ndarray:
        out = frame.copy()
        rx1, ry1, rx2, ry2 = roi

        if settings.get("show_roi", True):
            cv2.rectangle(out, (rx1, ry1), (rx2, ry2), (100, 116, 139), 1)
            cv2.putText(
                out,
                "ZON ROI",
                (rx1 + 6, max(38, ry1 + 16)),
                cv2.FONT_HERSHEY_SIMPLEX,
                0.45,
                (148, 163, 184),
                1,
                cv2.LINE_AA,
            )

            if orientation == "vertical":
                cv2.line(out, (line_pos, ry1), (line_pos, ry2), (212, 182, 6), 2, cv2.LINE_AA)
                hint = "MASUK <- | KELUAR ->" if invert else "MASUK -> | KELUAR <-"
                cv2.putText(
                    out,
                    hint,
                    (max(6, min(line_pos - 75, out.shape[1] - 180)), max(42, ry1 + 32)),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    0.44,
                    (238, 211, 34),
                    1,
                    cv2.LINE_AA,
                )
            else:
                cv2.line(out, (rx1, line_pos), (rx2, line_pos), (212, 182, 6), 2, cv2.LINE_AA)
                hint = "MASUK ^ | KELUAR v" if invert else "MASUK v | KELUAR ^"
                cv2.putText(
                    out,
                    f"GARISAN ({hint})",
                    (rx1 + 6, max(40, line_pos - 8)),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    0.44,
                    (238, 211, 34),
                    1,
                    cv2.LINE_AA,
                )

        if settings.get("show_boxes", True):
            for tid, track in list(self.tracker.tracks.items()):
                if track.disappeared > 3:
                    continue
                x1, y1, x2, y2 = track.bbox
                label_key = track.crossed_direction or "Orang"
                color = config.DIRECTION_COLORS_BGR.get(label_key, (212, 182, 6))
                thickness = 2 if track.counted else 1
                cv2.rectangle(out, (x1, y1), (x2, y2), color, thickness)
                cv2.circle(out, track.centroid, 3, color, -1)

                tag = f"{label_key} #{tid} {int(track.confidence * 100)}%"
                (tw, th), _ = cv2.getTextSize(tag, cv2.FONT_HERSHEY_SIMPLEX, 0.42, 1)
                ty = max(th + 28, y1)
                cv2.rectangle(out, (x1, ty - th - 6), (x1 + tw + 8, ty), color, -1)
                cv2.putText(
                    out,
                    tag,
                    (x1 + 4, ty - 4),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    0.42,
                    (15, 23, 42),
                    1,
                    cv2.LINE_AA,
                )

        hud_text = (
            f"CAM-01 PINTU  |  {datetime.now().strftime('%d/%m/%Y %H:%M:%S')}  "
            f"|  {self.fps:.1f} FPS  |  {self.active_people} ORANG"
        )
        cv2.rectangle(out, (0, 0), (out.shape[1], 24), (15, 23, 42), -1)
        cv2.putText(
            out,
            hud_text,
            (10, 16),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.42,
            (226, 232, 240),
            1,
            cv2.LINE_AA,
        )
        return out

    @staticmethod
    def _render_placeholder_jpeg(message: str) -> bytes:
        img = np.zeros((config.FRAME_HEIGHT, config.FRAME_WIDTH, 3), dtype=np.uint8)
        img[:] = (23, 18, 15)
        cv2.putText(
            img,
            "SMART PEOPLE COUNTER LIVE FEED",
            (130, 160),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.68,
            (226, 232, 240),
            2,
            cv2.LINE_AA,
        )
        cv2.putText(
            img,
            message,
            (145, 200),
            cv2.FONT_HERSHEY_SIMPLEX,
            0.55,
            (148, 163, 184),
            1,
            cv2.LINE_AA,
        )
        _, buf = cv2.imencode(".jpg", img, [cv2.IMWRITE_JPEG_QUALITY, 70])
        return buf.tobytes()


def create_app(db_path: Optional[str] = None, start_camera: bool = True) -> Flask:
    app = Flask(__name__)
    app.secret_key = config.SECRET_KEY
    app.config["SESSION_COOKIE_HTTPONLY"] = True
    app.config["SESSION_COOKIE_SAMESITE"] = "Lax"

    db = PeopleDatabase(db_path or config.DB_PATH)
    engine = PeopleEngine(db)
    if start_camera:
        engine.start()

    app.extensions["people_db"] = db
    app.extensions["people_engine"] = engine

    def login_required(view):
        @functools.wraps(view)
        def wrapped(*args, **kwargs):
            if not session.get("logged_in"):
                if request.path.startswith("/api/"):
                    return jsonify({"error": "Unauthorized"}), 401
                return redirect(url_for("login", next=request.path))
            return view(*args, **kwargs)
        return wrapped

    @app.route("/login", methods=["GET", "POST"])
    def login():
        error = None
        if request.method == "POST":
            username = request.form.get("username", "").strip()
            password = request.form.get("password", "")
            user_ok = hmac.compare_digest(username, config.ADMIN_USERNAME)
            pass_ok = hmac.compare_digest(password, config.ADMIN_PASSWORD)
            if user_ok and pass_ok:
                session["logged_in"] = True
                session["username"] = username
                next_url = request.args.get("next") or url_for("index")
                if not next_url.startswith("/") or next_url.startswith("//"):
                    next_url = url_for("index")
                return redirect(next_url)
            error = "Nama pengguna atau kata laluan tidak sah."
        return render_template("login.html", error=error)

    @app.route("/logout", methods=["POST", "GET"])
    def logout():
        session.clear()
        return redirect(url_for("login"))

    @app.route("/")
    @login_required
    def index():
        return render_template(
            "index.html",
            username=session.get("username", "admin"),
            settings=engine.get_settings(),
        )

    @app.route("/video")
    @login_required
    def video():
        def generate():
            while True:
                frame_bytes = engine.get_latest_jpeg()
                yield (
                    b"--frame\r\n"
                    b"Content-Type: image/jpeg\r\n\r\n" + frame_bytes + b"\r\n"
                )
                time.sleep(0.08)

        return Response(generate(), mimetype="multipart/x-mixed-replace; boundary=frame")

    @app.route("/api/dashboard")
    @login_required
    def api_dashboard():
        date_str = request.args.get("date") or datetime.now().strftime("%Y-%m-%d")
        return jsonify(
            {
                "counts": db.get_counts(date_str),
                "hourly": db.get_hourly_counts(date_str),
                "recent": db.get_recent_events(limit=10),
                "status": engine.get_status(),
                "settings": engine.get_settings(),
            }
        )

    @app.route("/api/settings", methods=["GET", "POST"])
    @login_required
    def api_settings():
        if request.method == "POST":
            payload = request.get_json(silent=True) or {}
            updated = engine.update_settings(payload)
            return jsonify({"ok": True, "settings": updated})
        return jsonify(engine.get_settings())

    @app.route("/api/reset", methods=["POST"])
    @login_required
    def api_reset():
        engine.reset_all()
        return jsonify({"ok": True, "message": "Semua kiraan manusia telah ditetapkan semula."})

    @app.route("/export/csv")
    @login_required
    def export_csv():
        date_str = request.args.get("date")
        events = db.get_all_events(date_str=date_str)

        output = io.StringIO()
        writer = csv.writer(output)
        writer.writerow(["ID", "Tarikh & Masa", "Arah", "Keyakinan AI (%)"])
        for ev in events:
            writer.writerow(
                [
                    ev["id"],
                    ev["timestamp"],
                    ev["direction"],
                    round(float(ev["confidence"]) * 100, 1),
                ]
            )

        suffix = date_str if date_str else datetime.now().strftime("%Y%m%d_%H%M")
        filename = f"laporan_manusia_{suffix}.csv"
        return Response(
            output.getvalue(),
            mimetype="text/csv; charset=utf-8",
            headers={"Content-Disposition": f"attachment; filename={filename}"},
        )

    return app


if __name__ == "__main__":
    application = create_app(start_camera=True)
    print(f"Smart People Dashboard sedia di http://{config.HOST}:{config.PORT}")
    application.run(host=config.HOST, port=config.PORT, debug=False, threaded=True)
