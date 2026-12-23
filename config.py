"""Configuration defaults for the Smart People Counter AI (Raspberry Pi / PC)."""

import os
import secrets

BASE_DIR = os.path.dirname(os.path.abspath(__file__))

# Database & model paths
DB_PATH = os.environ.get("PEOPLE_DB_PATH", os.path.join(BASE_DIR, "data", "people.db"))
MODEL_DIR = os.environ.get("PEOPLE_MODEL_DIR", os.path.join(BASE_DIR, "models"))
TFLITE_MODEL_PATH = os.path.join(MODEL_DIR, "detect.tflite")
LABELMAP_PATH = os.path.join(MODEL_DIR, "labelmap.txt")

# Camera settings (640x360 is ideal for 1080p USB webcam on Pi 3 + remote streaming)
CAMERA_INDEX = int(os.environ.get("PEOPLE_CAMERA_INDEX", "0"))
FRAME_WIDTH = int(os.environ.get("PEOPLE_FRAME_WIDTH", "640"))
FRAME_HEIGHT = int(os.environ.get("PEOPLE_FRAME_HEIGHT", "360"))
JPEG_QUALITY = int(os.environ.get("PEOPLE_JPEG_QUALITY", "55"))

# AI & tracking tuning for human counting
# Run AI inference every N frames; tracker maintains smooth tracks in between
DETECT_EVERY_N_FRAMES = int(os.environ.get("PEOPLE_DETECT_EVERY_N", "2"))
MAX_DISAPPEARED_FRAMES = int(os.environ.get("PEOPLE_MAX_DISAPPEARED", "15"))
MAX_TRACK_DISTANCE = int(os.environ.get("PEOPLE_MAX_DISTANCE", "75"))
TFLITE_NUM_THREADS = int(os.environ.get("PEOPLE_TFLITE_THREADS", "4"))

# Web server & Authentication (change these via environment variables or .env!)
HOST = os.environ.get("PEOPLE_HOST", "0.0.0.0")
PORT = int(os.environ.get("PEOPLE_PORT", "8080"))
ADMIN_USERNAME = os.environ.get("PEOPLE_USER", "admin")
ADMIN_PASSWORD = os.environ.get("PEOPLE_PASS", "manusia123")
SECRET_KEY = os.environ.get("PEOPLE_SECRET_KEY", secrets.token_hex(32))

# Default calibration settings (percentages of frame dimensions, 0-100)
DEFAULT_SETTINGS = {
    "line_orientation": "horizontal",  # "horizontal" (Atas/Bawah) or "vertical" (Kiri/Kanan)
    "line_pos_pct": 52,                # Counting line position (% of height or width)
    "invert_direction": False,         # False: Down/Right = Masuk; True: Up/Left = Masuk
    "roi_top_pct": 12,                 # ROI top boundary (%)
    "roi_bottom_pct": 95,              # ROI bottom boundary (%)
    "roi_left_pct": 5,                 # ROI left boundary (%)
    "roi_right_pct": 95,               # ROI right boundary (%)
    "show_boxes": True,                # Toggle bounding boxes & IDs
    "show_roi": True,                  # Toggle ROI box & counting line
    "confidence_threshold": 0.45,      # Minimum AI confidence (0.20 - 0.85)
    "max_capacity": 0,                 # Optional capacity alert threshold (0 = disabled)
}

DIRECTION_TYPES = ["Masuk", "Keluar"]

DIRECTION_COLORS_BGR = {
    "Masuk": (94, 197, 34),    # Emerald Green
    "Keluar": (11, 158, 245),  # Amber / Orange
    "Orang": (212, 182, 6),    # Cyan (tracked, not yet crossed)
}
