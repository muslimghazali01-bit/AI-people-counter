"""Unit and integration tests for bidirectional CentroidTracker, NMS, PeopleDatabase, and Flask Auth/API."""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import config
from app import create_app
from database import PeopleDatabase
from detector import apply_nms
from tracker import CentroidTracker, Detection


class TestCentroidTrackerAndNms(unittest.TestCase):
    def test_no_duplicate_ids_when_multiple_people_enter_same_frame(self):
        tracker = CentroidTracker(max_disappeared=5, max_distance=75)
        dets = [
            Detection(10, 10, 50, 90, "Orang", 0.85),
            Detection(200, 10, 240, 90, "Orang", 0.78),
            Detection(400, 10, 445, 95, "Orang", 0.90),
        ]
        tracker.update(dets, line_pos=150)
        self.assertEqual(len(tracker.tracks), 3)
        self.assertEqual(sorted(tracker.tracks.keys()), [1, 2, 3])

    def test_horizontal_masuk_and_keluar_and_occlusion_survival(self):
        tracker = CentroidTracker(max_disappeared=5, max_distance=75)
        line_y = 150

        # Person 1 walks downward (Masuk), Person 2 walks upward (Keluar)
        ev = tracker.update(
            [
                Detection(100, 90, 140, 150, "Orang", 0.88),   # cy=120
                Detection(300, 160, 340, 220, "Orang", 0.84),  # cy=190
            ],
            line_pos=line_y,
            line_orientation="horizontal",
            invert_direction=False,
        )
        self.assertEqual(len(ev), 0)

        # Brief occlusion frame -> tracks survive
        ev = tracker.update([], line_pos=line_y)
        self.assertEqual(len(ev), 0)
        self.assertEqual(len(tracker.tracks), 2)

        # Both cross line_y=150 in opposite directions
        ev = tracker.update(
            [
                Detection(102, 135, 142, 195, "Orang", 0.90),  # cy=165 -> Masuk
                Detection(298, 100, 338, 160, "Orang", 0.86),  # cy=130 -> Keluar
            ],
            line_pos=line_y,
            line_orientation="horizontal",
            invert_direction=False,
        )
        self.assertEqual(len(ev), 2)
        dirs = {e.object_id: e.direction for e in ev}
        self.assertEqual(dirs[1], "Masuk")
        self.assertEqual(dirs[2], "Keluar")

        # Continuing past line does NOT double count
        ev = tracker.update(
            [
                Detection(104, 175, 144, 235, "Orang", 0.91),
                Detection(296, 65, 336, 125, "Orang", 0.87),
            ],
            line_pos=line_y,
        )
        self.assertEqual(len(ev), 0)

    def test_vertical_line_and_invert_direction(self):
        tracker = CentroidTracker(max_disappeared=5, max_distance=75)
        line_x = 300

        # Person walks left-to-right across vertical line with invert_direction=True -> Keluar
        tracker.update([Detection(240, 100, 280, 200, "Orang", 0.85)], line_pos=line_x, line_orientation="vertical", invert_direction=True)
        ev = tracker.update([Detection(300, 100, 340, 200, "Orang", 0.88)], line_pos=line_x, line_orientation="vertical", invert_direction=True)
        self.assertEqual(len(ev), 1)
        self.assertEqual(ev[0].direction, "Keluar")

    def test_nms_suppresses_overlapping_duplicate_person_box(self):
        dets = [
            Detection(100, 100, 160, 220, "Orang", 0.91),
            Detection(105, 104, 164, 222, "Orang", 0.67),  # heavy overlap
            Detection(300, 100, 360, 220, "Orang", 0.80),  # distinct person
        ]
        kept = apply_nms(dets, iou_threshold=0.45)
        self.assertEqual(len(kept), 2)
        self.assertAlmostEqual(kept[0].confidence, 0.91)
        self.assertAlmostEqual(kept[1].confidence, 0.80)


class TestDatabaseAndWebApp(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self.tmpdir.name, "test_people.db")
        self.app = create_app(db_path=self.db_path, start_camera=False)
        self.app.config["TESTING"] = True
        self.client = self.app.test_client()

    def tearDown(self):
        self.tmpdir.cleanup()

    def _login(self):
        return self.client.post(
            "/login",
            data={"username": config.ADMIN_USERNAME, "password": config.ADMIN_PASSWORD},
            follow_redirects=True,
        )

    def test_auth_protects_dashboard_and_apis(self):
        self.assertEqual(self.client.get("/").status_code, 302)
        self.assertEqual(self.client.get("/api/dashboard").status_code, 401)
        self.assertEqual(self.client.post("/api/reset").status_code, 401)
        self.assertEqual(self.client.get("/export/csv").status_code, 302)

    def test_full_authenticated_workflow(self):
        resp = self._login()
        self.assertEqual(resp.status_code, 200)
        self.assertIn(b"Smart People Control Center", resp.data)

        db: PeopleDatabase = self.app.extensions["people_db"]
        db.log_person("Masuk", 0.91, timestamp="2026-12-22 09:10:00")
        db.log_person("Masuk", 0.85, timestamp="2026-12-22 09:20:00")
        db.log_person("Masuk", 0.88, timestamp="2026-12-22 10:05:00")
        db.log_person("Keluar", 0.83, timestamp="2026-12-22 10:15:00")

        dash = self.client.get("/api/dashboard?date=2026-12-22").get_json()
        self.assertEqual(dash["counts"]["Masuk"], 3)
        self.assertEqual(dash["counts"]["Keluar"], 1)
        self.assertEqual(dash["counts"]["occupancy"], 2)
        self.assertEqual(dash["counts"]["total"], 4)
        self.assertEqual(dash["hourly"]["series"]["Masuk"][9], 2)
        self.assertEqual(dash["hourly"]["series"]["Masuk"][10], 1)
        self.assertEqual(dash["hourly"]["series"]["Keluar"][10], 1)

        # Update calibration settings
        upd = self.client.post(
            "/api/settings",
            json={
                "line_orientation": "vertical",
                "line_pos_pct": 60,
                "invert_direction": True,
                "max_capacity": 50,
                "show_boxes": False,
            },
        ).get_json()
        self.assertTrue(upd["ok"])
        self.assertEqual(upd["settings"]["line_orientation"], "vertical")
        self.assertEqual(upd["settings"]["line_pos_pct"], 60)
        self.assertTrue(upd["settings"]["invert_direction"])
        self.assertEqual(upd["settings"]["max_capacity"], 50)
        self.assertFalse(upd["settings"]["show_boxes"])

        # Export CSV
        csv_resp = self.client.get("/export/csv?date=2026-12-22")
        self.assertEqual(csv_resp.status_code, 200)
        self.assertIn("text/csv", csv_resp.content_type)
        self.assertIn(b"Masuk", csv_resp.data)
        self.assertIn(b"Keluar", csv_resp.data)

        # Reset via POST
        reset_resp = self.client.post("/api/reset").get_json()
        self.assertTrue(reset_resp["ok"])
        after = self.client.get("/api/dashboard?date=2026-12-22").get_json()
        self.assertEqual(after["counts"]["total"], 0)
        self.assertEqual(after["counts"]["occupancy"], 0)


if __name__ == "__main__":
    unittest.main()
