"""Validate complete reference matrix; report window timings, not GPU/presentation."""
import csv
import json
import math
import pathlib
import sys
from collections import defaultdict


def load(path):
    with path.open(newline="", encoding="utf-8") as file:
        return list(csv.DictReader(file))


def percentile(values, p):
    values = sorted(values)
    return values[math.ceil(len(values) * p) - 1] / 1e6


def check(directory, scope="full"):
    if scope not in ("smoke", "full"):
        raise ValueError("Invalid motion scope")
    root = pathlib.Path(directory)
    expected = {
        f"CP_QA_{count}_{mode}_{gesture}_{rep}"
        for count in (20, 50, 100, 500)
        for mode in ("A", "C")
        for gesture in ("pan", "zoom")
        for rep in (1, 2, 3)
    }
    if scope == "smoke":
        expected = {"CP_QA_20_A_pan_1", "CP_QA_20_A_zoom_1"}
    cases = load(root / "cases.csv")
    if len(cases) != len(expected) or {r["case_id"] for r in cases} != expected:
        raise ValueError("Incomplete/duplicate reference cases")
    frames = defaultdict(list)
    for row in load(root / "frames.csv"):
        if row["case_id"] not in expected:
            raise ValueError("Unexpected frame case")
        frames[row["case_id"]].append(row)
    report = []
    profiles = set()
    for case in cases:
        key = case["case_id"]
        count, mode, gesture, rep = key.removeprefix("CP_QA_").split("_")
        if (count, mode, gesture, rep) != (case["count"], case["mode"], case["gesture"], case["repeat"]):
            raise ValueError(f"{key}: case identity mismatch")
        start, end = int(case["start_ns"]), int(case["end_ns"])
        samples = frames[key]
        if start >= end or len(samples) != int(case["frames"]) or not samples:
            raise ValueError(f"{key}: invalid frame count or interval")
        duration = [int(f["duration_ns"]) for f in samples]
        known = [f for f in samples if int(f["deadline_ns"]) > 0]
        misses = sum(int(f["duration_ns"]) >= int(f["deadline_ns"]) for f in known)
        dropped = sum(int(f["dropped_callbacks"]) for f in samples)
        if any(not start <= int(f["vsync_ns"]) <= end for f in samples) or any(t <= 0 for t in duration):
            raise ValueError(f"{key}: frame outside measured interval")
        if not known or len(known) != int(case["known_deadlines"]) or misses != int(case["misses"]):
            raise ValueError(f"{key}: inconsistent deadline counts")
        if dropped != int(case["dropped_callbacks"]) or any(int(f["dropped_callbacks"]) < 0 for f in samples):
            raise ValueError(f"{key}: inconsistent dropped callback count")
        profile = (int(case["width"]), int(case["height"]), int(case["density_dpi"]), float(case["refresh_hz"]))
        if any(not math.isfinite(v) or v <= 0 for v in profile) or int(case["pss_kb"]) <= 0:
            raise ValueError(f"{key}: invalid device/memory evidence")
        profiles.add(profile)
        report.append({
            "case_id": key,
            "frames": len(samples),
            "window_p95_ms": percentile(duration, .95),
            "window_p99_ms": percentile(duration, .99),
            "deadline_misses": misses,
            "known_deadlines": len(known),
            "dropped_callbacks": dropped,
            "pss_kb": int(case["pss_kb"]),
        })
    if len(profiles) != 1:
        raise ValueError("Device/view profile changed during matrix")
    diag = (root / "diagnostics.txt").read_text()
    for key in expected:
        marker = "===== " + key + " ====="
        if diag.count(marker) != 1:
            raise ValueError(f"{key}: missing/duplicate diagnostics")
    if (root / "craftplan-editor-qa.pftrace").stat().st_size <= 0:
        raise ValueError("Missing or empty Perfetto trace")
    result = {
        "scope": "window FrameMetrics, not presentation/GPU; trace still requires independent analysis",
        "device_profile": list(next(iter(profiles))),
        "cases": report,
    }
    (root / "window-summary.json").write_text(json.dumps(result, indent=2) + "\n")
    return len(report)


if __name__ == "__main__":
    try:
        if len(sys.argv) not in (2, 3):
            raise ValueError("Provide motion report directory [smoke|full]")
        print(f"PASS: {check(sys.argv[1], sys.argv[2] if len(sys.argv) == 3 else 'full')} complete motion cases; trace verified separately")
    except (OSError, KeyError, ValueError, ZeroDivisionError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        sys.exit(1)
