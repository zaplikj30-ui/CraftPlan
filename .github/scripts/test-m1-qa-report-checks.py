"""Host-side regression tests for the fail-closed QA report gates (synthetic only)."""
import csv
import importlib.util
import json
import pathlib
import tempfile
import unittest
import xml.etree.ElementTree as ET


def module(filename):
    path = pathlib.Path(__file__).with_name(filename)
    spec = importlib.util.spec_from_file_location(path.stem, path)
    result = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(result)
    return result


junit = module("check-m1-qa-results.py")
motion = module("check-m1-motion-results.py")
trace = module("check-m1-motion-trace.py")
atlas_screen = module("check-m1-atlas-screen.py")


class AtlasScreenGate(unittest.TestCase):
    def setUp(self):
        self.summary = {"cases": [
            dict(case_id=case, dropped_callbacks=0, window_p95_ms=80 if "_H_" in case else 100)
            for case in sorted(motion.expected_cases("screen", "H"))
        ]}
        self.parity = [
            dict(pose=pose, reference_ink="100", candidate_error="25")
            for pose in ("fit", "zoom")
        ]

    def test_paired_gain_and_visual_gate(self):
        self.assertEqual("PASS", atlas_screen.assess(self.summary, self.parity)["decision"])
        self.parity[0]["candidate_error"] = "36"
        self.assertEqual("FAIL", atlas_screen.assess(self.summary, self.parity)["decision"])

    def test_do_not_continue_without_high_load_improvement(self):
        for case in self.summary["cases"]:
            if case["case_id"] == "CP_QA_500_H_zoom_2":
                case["window_p95_ms"] = 86
        self.assertEqual("FAIL", atlas_screen.assess(self.summary, self.parity)["decision"])

    def test_ordinary_load_regression_requires_two_pairs(self):
        cases = [case for case in self.summary["cases"] if "20_H_pan" in case["case_id"]]
        cases[0]["window_p95_ms"] = 120
        self.assertEqual("PASS", atlas_screen.assess(self.summary, self.parity)["decision"])
        cases[1]["window_p95_ms"] = 120
        self.assertEqual("FAIL", atlas_screen.assess(self.summary, self.parity)["decision"])



class JunitGate(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.xml = self.root / "TEST-synthetic.xml"
        self.expected = self.root / "expected.txt"
        self.expected.write_text("test.Class#one\ntest.Class#two\n")

    def write(self, body, count=2, **attrs):
        attributes = {"tests": str(count), **{k: str(v) for k, v in attrs.items()}}
        root = ET.Element("testsuite", attributes)
        for name, result in body:
            case = ET.SubElement(root, "testcase", classname="test.Class", name=name)
            if result:
                ET.SubElement(case, result)
        ET.ElementTree(root).write(self.xml, encoding="utf-8")

    def valid(self):
        self.write([("one", None), ("two", None)])

    def test_exact_manifest(self):
        self.valid()
        self.assertEqual(2, junit.check(self.root, self.expected))

    def test_quick_without_manifest(self):
        self.valid()
        self.assertEqual(2, junit.check(self.root))

    def test_missing(self):
        with self.assertRaises(ValueError):
            junit.check(self.root)

    def test_empty(self):
        self.write([], count=0)
        with self.assertRaises(ValueError):
            junit.check(self.root)

    def test_failures_errors_and_skips(self):
        for result in ("failure", "error", "skipped"):
            with self.subTest(result=result):
                self.write([("one", result), ("two", None)])
                with self.assertRaises(ValueError):
                    junit.check(self.root, self.expected)

    def test_bad_count(self):
        self.write([("one", None), ("two", None)], count=3)
        with self.assertRaises(ValueError):
            junit.check(self.root)

    def test_partial_manifest(self):
        self.write([("one", None)], count=1)
        with self.assertRaises(ValueError):
            junit.check(self.root, self.expected)

    def test_duplicate(self):
        self.write([("one", None), ("one", None)])
        with self.assertRaises(ValueError):
            junit.check(self.root, self.expected)

    def test_unexpected(self):
        self.write([("one", None), ("other", None)])
        with self.assertRaises(ValueError):
            junit.check(self.root, self.expected)

    def test_malformed_xml(self):
        self.xml.write_text("<testsuite")
        with self.assertRaises(ET.ParseError):
            junit.check(self.root)


class MotionGate(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = pathlib.Path(self.temp.name)
        self.cases = []
        self.frames = []
        self.diag = []
        for count in (20, 50, 100, 500):
            for mode in ("A", "C"):
                for gesture in ("pan", "zoom"):
                    for rep in (1, 2, 3):
                        key = f"CP_QA_{count}_{mode}_{gesture}_{rep}"
                        self.cases.append(dict(case_id=key, count=count, mode=mode,
                            gesture=gesture, repeat=rep, start_ns=100, end_ns=300,
                            frames=2, known_deadlines=2, misses=1, dropped_callbacks=0,
                            pss_kb=200000, width=1080, height=1920, density_dpi=420,
                            refresh_hz=60))
                        for time, duration in [(120, 10_000_000), (220, 20_000_000)]:
                            self.frames.append(dict(case_id=key, vsync_ns=time,
                                duration_ns=duration, deadline_ns=16_666_667, dropped_callbacks=0))
                        self.diag.append(f"===== {key} =====\n")

    def write(self):
        for name, rows in (("cases.csv", self.cases), ("frames.csv", self.frames)):
            with (self.root / name).open("w", newline="") as file:
                writer = csv.DictWriter(file, fieldnames=list(rows[0]))
                writer.writeheader()
                writer.writerows(rows)
        (self.root / "diagnostics.txt").write_text("".join(self.diag))

    def reject(self):
        self.write()
        with self.assertRaises((ValueError, KeyError, OSError)):
            motion.check(self.root)

    def test_complete_matrix(self):
        self.write()
        self.assertEqual(48, motion.check(self.root))
        self.assertTrue((self.root / "window-summary.json").is_file())
        self.assertEqual(20.0, motion.percentile([10_000_000,20_000_000], .95))

    def test_smoke_matrix(self):
        ids = {"CP_QA_20_A_pan_1", "CP_QA_20_A_zoom_1"}
        self.cases = [r for r in self.cases if r["case_id"] in ids]
        self.frames = [r for r in self.frames if r["case_id"] in ids]
        self.diag = [line for line in self.diag if any(key in line for key in ids)]
        self.write()
        self.assertEqual(2, motion.check(self.root, "smoke"))
        with self.assertRaises(ValueError):
            motion.check(self.root)

    def test_vector_matrix_requires_gesture_reuse(self):
        for row in self.cases + self.frames:
            row["case_id"] = row["case_id"].replace("_C_", "_G_")
        for row in self.cases:
            if row["mode"] == "C":
                row["mode"] = "G"
        self.diag = []
        for row in self.cases:
            count, mode, key = row["count"], row["mode"], row["case_id"]
            self.diag.append(f"===== {key} =====\n"
                             f"0\tdimension_text mode={mode} count={count} scale=1 left_px=0 top_px=0\n")
            if mode == "G":
                self.diag.append("dimension_text_paths draws=5 hits=7 builds=4 fallbacks=0 entries=4 gesture_hits=3\n")
        self.write()
        self.assertEqual(48, motion.check(self.root, "full", "G"))
        index = next(i for i, line in enumerate(self.diag) if "mode=G" in line)
        original = self.diag[index]
        self.diag[index] = original.replace("scale=1", "scale=2")
        self.write()
        with self.assertRaisesRegex(ValueError, "viewport differs"):
            motion.check(self.root, "full", "G")
        self.diag[index] = original
        self.diag = [line.replace("gesture_hits=3", "gesture_hits=0") for line in self.diag]
        self.write()
        with self.assertRaisesRegex(ValueError, "reuse not demonstrated"):
            motion.check(self.root, "full", "G")

    def test_atlas_screen_requires_matching_fit_and_real_atlas_use(self):
        for row in self.cases + self.frames:
            row["case_id"] = row["case_id"].replace("_C_", "_H_")
        keys = motion.expected_cases("screen", "H")
        self.cases = [row for row in self.cases if row["case_id"] in keys]
        self.frames = [row for row in self.frames if row["case_id"] in keys]
        self.diag = []
        for row in self.cases:
            if row["mode"] == "C":
                row["mode"] = "H"
            count, mode, key = row["count"], row["mode"], row["case_id"]
            self.diag.append(f"===== {key} =====\n"
                             f"0\tdimension_text mode={mode} count={count} scale=1 left_px=0 top_px=0\n")
            if mode == "H":
                self.diag.append("dimension_text_atlas draws=5 hits=7 fallbacks=1 entries=4"
                                 " bytes=10240 prepare_ns=35 gesture_hits=3\n")
        self.write()
        self.assertEqual(16, motion.check(self.root, "screen", "H"))
        for row in self.cases + self.frames:
            row["case_id"] = row["case_id"].replace("_H_", "_I_")
            if row.get("mode") == "H":
                row["mode"] = "I"
        self.diag = [line.replace("_H_", "_I_").replace("mode=H", "mode=I") for line in self.diag]
        self.write()
        self.assertEqual(16, motion.check(self.root, "screen", "I"))
        self.diag = [line.replace("bytes=10240", "bytes=5000000") for line in self.diag]
        self.write()
        with self.assertRaisesRegex(ValueError, "budget not demonstrated"):
            motion.check(self.root, "screen", "I")
        self.diag = [line.replace("bytes=5000000", "bytes=10240") for line in self.diag]
        index = next(i for i, line in enumerate(self.diag) if "mode=I" in line)
        self.diag[index] = self.diag[index].replace("scale=1", "scale=2")
        self.write()
        with self.assertRaisesRegex(ValueError, "viewport differs"):
            motion.check(self.root, "screen", "I")

    def isolated_gesture_fixture(self):
        case, frame = self.cases[0], self.frames[0]
        self.cases, self.frames, self.diag = [], [], []
        for key in sorted(motion.expected_cases("gestures", "I")):
            count, mode, gesture, repeat = key.removeprefix("CP_QA_").split("_")
            start = 2 if gesture in ("zoompan", "zoomout") else 1
            end = {"zoomout": 1, "zoomin": 2}.get(gesture, start)
            self.cases.append(dict(case, case_id=key, count=count, mode=mode, gesture=gesture,
                                   repeat=repeat, frames=1, known_deadlines=1, misses=0,
                                   fit_scale=1, end_scale=end, end_left_px=15, end_top_px=0))
            self.frames.append(dict(frame, case_id=key, draw_ns=1_000_000, command_issue_ns=2_000_000,
                                    swap_ns=300_000, gpu_ns=-1))
            self.diag.append(f"===== {key} =====\n"
                             f"0\tdimension_text mode={mode} count={count} scale={start} left_px=0 top_px=0\n")
            if mode == "I":
                self.diag.append("dimension_text_atlas draws=5 hits=7 fallbacks=1 entries=4"
                                 " bytes=10240 prepare_ns=35 gesture_hits=3\n")

    def test_isolated_gesture_phases_and_unavailable_gpu(self):
        self.isolated_gesture_fixture()
        self.write()
        self.assertEqual(32, motion.check(self.root, "gestures", "I"))
        cases = json.loads((self.root / "window-summary.json").read_text())["cases"]
        self.assertEqual({"samples": 1, "p95_ms": 2}, cases[0]["frame_phases"]["command_issue"])
        self.assertEqual({"samples": 0, "p95_ms": None}, cases[0]["frame_phases"]["gpu"])

    def test_isolated_gesture_rejects_wrong_direction_or_different_end(self):
        self.isolated_gesture_fixture()
        item = next(row for row in self.cases if row["gesture"] == "zoomout")
        item["end_scale"] = 2
        self.write()
        with self.assertRaisesRegex(ValueError, "missing zoom-out"):
            motion.check(self.root, "gestures", "I")
        item["end_scale"] = 1
        item["end_left_px"] = 17
        self.write()
        with self.assertRaisesRegex(ValueError, "End viewports differ"):
            motion.check(self.root, "gestures", "I")

    def test_missing_case(self):
        self.cases.pop()
        self.reject()

    def test_duplicate_case(self):
        self.cases[-1] = self.cases[0].copy()
        self.reject()

    def test_missing_frame(self):
        self.frames.pop()
        self.reject()

    def test_outside_interval(self):
        self.frames[0]["vsync_ns"] = 99
        self.reject()

    def test_bad_deadline_count(self):
        self.cases[0]["misses"] = 0
        self.reject()

    def test_bad_drop_count(self):
        self.frames[0]["dropped_callbacks"] = 1
        self.reject()

    def test_changed_device_profile(self):
        self.cases[0]["width"] = 1000
        self.reject()

    def test_missing_diagnostics(self):
        self.diag.pop()
        self.reject()

    def test_window_reports_survive_missing_trace(self):
        self.write()
        self.assertEqual(48, motion.check(self.root))

class TraceGate(unittest.TestCase):
    def setUp(self):
        self.cases = []
        self.rows = []
        for i, gesture in enumerate(("pan", "zoom")):
            name = f"CP_QA_20_A_{gesture}_1"
            start = 10_000_000 + i * 100_000_000
            self.cases.append(dict(case_id=name, marker_pid=3481, marker_tid=3594,
                                   trace_start_ns=start, trace_end_ns=start + 50_000_000))
            self.rows.append(dict(name=name, pid=3481, tid=3594, upid=347, utid=600,
                                  ts=start + 10_000, dur=49_000_000, process_name="zygote64",
                                  boottime_snapshots=9, bad_clock_snapshots=0))

    def reject(self):
        with self.assertRaises((ValueError, KeyError, TypeError)):
            trace.validate(self.cases, self.rows, "smoke")

    def test_stale_process_name(self):
        self.assertEqual(2, trace.validate(self.cases, self.rows, "smoke"))
        self.rows[0]["process_name"] = "cz.craftplan.app"
        self.assertEqual(2, trace.validate(self.cases, self.rows, "smoke"))

    def test_empty_missing_duplicate_and_unexpected(self):
        original = self.rows
        for rows in ([], original[:1], [original[0]] * 2,
                     original + [dict(original[0], name="CP_QA_extra")]):
            with self.subTest(rows=rows):
                self.rows = rows
                self.reject()

    def test_wrong_identity(self):
        original = self.rows[0].copy()
        for field in ("pid", "tid", "upid", "utid"):
            with self.subTest(field=field):
                self.rows[0] = dict(original, **{field: 9999})
                self.reject()
        self.rows[0] = dict(original, pid="[NULL]")
        self.reject()

    def test_nonpositive_duration(self):
        for duration in (0, -1):
            self.rows[0]["dur"] = duration
            self.reject()

    def test_wrong_time(self):
        original = self.rows[0].copy()
        for fields in (dict(ts=1), dict(ts=100_000_000), dict(dur=99_000_000)):
            self.rows[0] = dict(original, **fields)
            self.reject()

    def test_wrong_clock(self):
        self.rows[0]["boottime_snapshots"] = 0
        self.reject()
        self.rows[0]["boottime_snapshots"] = 9
        self.rows[0]["bad_clock_snapshots"] = 1
        self.reject()

    def test_missing_identity_report(self):
        del self.cases[0]["marker_pid"]
        self.reject()

    def test_duplicate_case(self):
        self.cases[1] = self.cases[0].copy()
        self.reject()

    def test_full_scope(self):
        cases, rows = [], []
        for count in (20, 50, 100, 500):
            for mode in ("A", "C"):
                for gesture in ("pan", "zoom"):
                    for rep in (1, 2, 3):
                        name = f"CP_QA_{count}_{mode}_{gesture}_{rep}"
                        start = 10_000_000 + len(cases) * 100_000_000
                        cases.append(dict(self.cases[0], case_id=name,
                                          trace_start_ns=start, trace_end_ns=start + 50_000_000))
                        rows.append(dict(self.rows[0], name=name, ts=start + 10_000))
        self.assertEqual(48, trace.validate(cases, rows, "full"))
        with self.assertRaises(ValueError):
            trace.validate(cases[:-1], rows[:-1], "full")


if __name__ == "__main__":
    unittest.main()
