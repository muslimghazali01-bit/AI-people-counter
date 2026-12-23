"""Thread-safe SQLite database layer for people crossing events and calibration settings."""

import json
import os
import sqlite3
import threading
from datetime import datetime
from typing import Any, Dict, List, Optional

from config import DEFAULT_SETTINGS, DIRECTION_TYPES


class PeopleDatabase:
    """Thread-safe SQLite wrapper using WAL mode and short-lived connections."""

    def __init__(self, db_path: str):
        self.db_path = db_path
        self._lock = threading.Lock()
        parent = os.path.dirname(os.path.abspath(db_path))
        if parent:
            os.makedirs(parent, exist_ok=True)
        self._init_db()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.db_path, timeout=10.0)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute("PRAGMA synchronous=NORMAL;")
        return conn

    def _init_db(self) -> None:
        with self._lock:
            conn = self._connect()
            try:
                conn.executescript(
                    """
                    CREATE TABLE IF NOT EXISTS people_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        timestamp TEXT NOT NULL,
                        direction TEXT NOT NULL,
                        confidence REAL DEFAULT 0.0
                    );

                    CREATE INDEX IF NOT EXISTS idx_people_events_timestamp
                    ON people_events(timestamp);

                    CREATE TABLE IF NOT EXISTS settings (
                        key TEXT PRIMARY KEY,
                        value TEXT NOT NULL
                    );
                    """
                )
                for key, val in DEFAULT_SETTINGS.items():
                    conn.execute(
                        "INSERT OR IGNORE INTO settings (key, value) VALUES (?, ?)",
                        (key, json.dumps(val)),
                    )
                conn.commit()
            finally:
                conn.close()

    def log_person(
        self,
        direction: str,
        confidence: float = 0.0,
        timestamp: Optional[str] = None,
    ) -> None:
        if direction not in DIRECTION_TYPES:
            direction = "Masuk"
        ts = timestamp or datetime.now().strftime("%Y-%m-%d %H:%M:%S")
        with self._lock:
            conn = self._connect()
            try:
                conn.execute(
                    "INSERT INTO people_events (timestamp, direction, confidence) VALUES (?, ?, ?)",
                    (ts, direction, round(float(confidence), 3)),
                )
                conn.commit()
            finally:
                conn.close()

    def get_counts(self, date_str: Optional[str] = None) -> Dict[str, int]:
        """Return Masuk, Keluar, estimated occupancy (Di Dalam), and total footfall for a date."""
        target_date = date_str or datetime.now().strftime("%Y-%m-%d")
        counts = {dtype: 0 for dtype in DIRECTION_TYPES}
        with self._lock:
            conn = self._connect()
            try:
                rows = conn.execute(
                    """
                    SELECT direction, COUNT(*) AS cnt
                    FROM people_events
                    WHERE timestamp LIKE ?
                    GROUP BY direction
                    """,
                    (f"{target_date}%",),
                ).fetchall()
                for row in rows:
                    if row["direction"] in counts:
                        counts[row["direction"]] = int(row["cnt"])
            finally:
                conn.close()

        masuk = counts["Masuk"]
        keluar = counts["Keluar"]
        counts["occupancy"] = max(0, masuk - keluar)
        counts["total"] = masuk + keluar
        return counts

    def get_hourly_counts(self, date_str: Optional[str] = None) -> Dict[str, Any]:
        """Return 24-hour breakdown of Masuk & Keluar for Chart.js."""
        target_date = date_str or datetime.now().strftime("%Y-%m-%d")
        labels = [f"{h:02d}:00" for h in range(24)]
        series = {dtype: [0] * 24 for dtype in DIRECTION_TYPES}

        with self._lock:
            conn = self._connect()
            try:
                rows = conn.execute(
                    """
                    SELECT substr(timestamp, 12, 2) AS hr, direction, COUNT(*) AS cnt
                    FROM people_events
                    WHERE timestamp LIKE ?
                    GROUP BY hr, direction
                    """,
                    (f"{target_date}%",),
                ).fetchall()
                for row in rows:
                    try:
                        hr = int(row["hr"])
                    except (TypeError, ValueError):
                        continue
                    dtype = row["direction"]
                    if 0 <= hr < 24 and dtype in series:
                        series[dtype][hr] = int(row["cnt"])
            finally:
                conn.close()

        return {"date": target_date, "labels": labels, "series": series}

    def get_recent_events(self, limit: int = 12) -> List[Dict[str, Any]]:
        with self._lock:
            conn = self._connect()
            try:
                rows = conn.execute(
                    """
                    SELECT id, timestamp, direction, confidence
                    FROM people_events
                    ORDER BY id DESC
                    LIMIT ?
                    """,
                    (limit,),
                ).fetchall()
                return [dict(r) for r in rows]
            finally:
                conn.close()

    def get_all_events(self, date_str: Optional[str] = None) -> List[Dict[str, Any]]:
        with self._lock:
            conn = self._connect()
            try:
                if date_str:
                    rows = conn.execute(
                        """
                        SELECT id, timestamp, direction, confidence
                        FROM people_events
                        WHERE timestamp LIKE ?
                        ORDER BY id ASC
                        """,
                        (f"{date_str}%",),
                    ).fetchall()
                else:
                    rows = conn.execute(
                        """
                        SELECT id, timestamp, direction, confidence
                        FROM people_events
                        ORDER BY id ASC
                        """
                    ).fetchall()
                return [dict(r) for r in rows]
            finally:
                conn.close()

    def reset_counts(self) -> None:
        with self._lock:
            conn = self._connect()
            try:
                conn.execute("DELETE FROM people_events")
                conn.commit()
            finally:
                conn.close()

    def get_settings(self) -> Dict[str, Any]:
        result = dict(DEFAULT_SETTINGS)
        with self._lock:
            conn = self._connect()
            try:
                rows = conn.execute("SELECT key, value FROM settings").fetchall()
                for row in rows:
                    if row["key"] in result:
                        try:
                            result[row["key"]] = json.loads(row["value"])
                        except json.JSONDecodeError:
                            pass
            finally:
                conn.close()
        return result

    def update_settings(self, updates: Dict[str, Any]) -> Dict[str, Any]:
        current = self.get_settings()
        sanitized = self._sanitize_settings(current, updates)
        with self._lock:
            conn = self._connect()
            try:
                for key, val in sanitized.items():
                    conn.execute(
                        "INSERT OR REPLACE INTO settings (key, value) VALUES (?, ?)",
                        (key, json.dumps(val)),
                    )
                conn.commit()
            finally:
                conn.close()
        return sanitized

    @staticmethod
    def _sanitize_settings(current: Dict[str, Any], updates: Dict[str, Any]) -> Dict[str, Any]:
        merged = dict(current)

        def clamp_int(val: Any, lo: int, hi: int, fallback: int) -> int:
            try:
                return max(lo, min(hi, int(val)))
            except (TypeError, ValueError):
                return fallback

        def clamp_float(val: Any, lo: float, hi: float, fallback: float) -> float:
            try:
                return round(max(lo, min(hi, float(val))), 2)
            except (TypeError, ValueError):
                return fallback

        if "line_orientation" in updates and updates["line_orientation"] in ("horizontal", "vertical"):
            merged["line_orientation"] = updates["line_orientation"]
        if "line_pos_pct" in updates:
            merged["line_pos_pct"] = clamp_int(updates["line_pos_pct"], 5, 95, merged["line_pos_pct"])
        if "invert_direction" in updates:
            merged["invert_direction"] = bool(updates["invert_direction"])

        if "roi_top_pct" in updates:
            merged["roi_top_pct"] = clamp_int(updates["roi_top_pct"], 0, 85, merged["roi_top_pct"])
        if "roi_bottom_pct" in updates:
            merged["roi_bottom_pct"] = clamp_int(updates["roi_bottom_pct"], 15, 100, merged["roi_bottom_pct"])
        if merged["roi_bottom_pct"] <= merged["roi_top_pct"] + 10:
            merged["roi_bottom_pct"] = min(100, merged["roi_top_pct"] + 15)

        if "roi_left_pct" in updates:
            merged["roi_left_pct"] = clamp_int(updates["roi_left_pct"], 0, 85, merged["roi_left_pct"])
        if "roi_right_pct" in updates:
            merged["roi_right_pct"] = clamp_int(updates["roi_right_pct"], 15, 100, merged["roi_right_pct"])
        if merged["roi_right_pct"] <= merged["roi_left_pct"] + 10:
            merged["roi_right_pct"] = min(100, merged["roi_left_pct"] + 15)

        if "show_boxes" in updates:
            merged["show_boxes"] = bool(updates["show_boxes"])
        if "show_roi" in updates:
            merged["show_roi"] = bool(updates["show_roi"])
        if "confidence_threshold" in updates:
            merged["confidence_threshold"] = clamp_float(
                updates["confidence_threshold"], 0.20, 0.85, merged["confidence_threshold"]
            )
        if "max_capacity" in updates:
            merged["max_capacity"] = clamp_int(updates["max_capacity"], 0, 100000, merged["max_capacity"])

        return merged
