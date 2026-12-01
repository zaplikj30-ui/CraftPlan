"""Validate complete reference matrix; report window timings, not GPU/presentation."""
import csv
import json
import math
import pathlib
import re
import sys
from collections import defaultdict


def load(path):
    with path.open(newline="", encoding="utf-8") as file:
        return list(csv.DictReader(file))


def percentile(values, p):
    values = sorted(values)
    return values[math.ceil(len(values) * p) - 1] / 1e6


def expected_cases(scope, candidate):
    if scope not in ("smoke", "screen", "full", "gestures") or candidate not in ("C", "G", "H", "I"):
        raise ValueError("Invalid motion scope or candidate")
    counts, modes, repeats = (20, 50, 100, 500), ("A", candidate), (1, 2, 3)
    if scope == "smoke":
        counts, repeats = (20,), (1,)
        if candidate == "C":
            modes = ("A",)
    if scope == "screen":
        if candidate not in ("H", "I"):
            raise ValueError("Short screening requires an atlas candidate")
        counts, repeats = (20, 500), (1, 2)
    gestures = ("pan", "zoom")
    if scope == "gestures":
        if candidate != "I":
            raise ValueError("Isolated gestures require I")
        counts, repeats = (50, 500), (1, 2)
        gestures = ("fitpan", "zoompan", "zoomin", "zoomout")
    return {
        f"CP_QA_{count}_{mode}_{gesture}_{rep}"
        for count in counts for mode in modes
        for gesture in gestures for rep in repeats
    }


def check(directory, scope="full", candidate="C"):
    expected = expected_cases(scope, candidate)
    root = pathlib.Path(directory)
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
        if scope == "gestures":
            phases = {}
            for phase in ("draw", "command_issue", "swap", "gpu"):
                values = [int(f[f"{phase}_ns"]) for f in samples]
                if any(value < -1 for value in values):
                    raise ValueError(f"{key}: invalid frame phase")
                available = [value for value in values if value >= 0]
                phases[phase] = dict(samples=len(available),
                                     p95_ms=percentile(available, .95) if available else None)
            report[-1]["frame_phases"] = phases
    if len(profiles) != 1:
        raise ValueError("Device/view profile changed during matrix")
    diag = (root / "diagnostics.txt").read_text()
    sections = re.split(r"^===== (CP_QA_\w+) =====$", diag, flags=re.MULTILINE)
    if len(sections[1::2]) != len(expected) or set(sections[1::2]) != expected:
        raise ValueError("Incomplete, duplicate or unexpected diagnostics")
    report_by_id = {row["case_id"]: row for row in report}
    for key, body in zip(sections[1::2], sections[2::2]):
        if "_G_" not in key:
            continue
        evidence = re.search(r"^dimension_text_paths draws=(\d+) hits=(\d+) builds=(\d+)"
                             r" fallbacks=(\d+) entries=(\d+) gesture_hits=(\d+)$", body, re.MULTILINE)
        if evidence is None:
            raise ValueError(f"{key}: vector path reuse not demonstrated")
        draws, hits, builds, fallbacks, entries, gesture_hits = map(int, evidence.groups())
        if draws <= 0 or not 0 < gesture_hits <= hits or not 0 < entries <= min(builds, 512):
            raise ValueError(f"{key}: vector path reuse not demonstrated")
        report_by_id[key]["vector_paths"] = dict(draws=draws, hits=hits, builds=builds,
                                                fallbacks=fallbacks, entries=entries, gesture_hits=gesture_hits)
    for key, body in zip(sections[1::2], sections[2::2]):
        if "_H_" not in key and "_I_" not in key:
            continue
        evidence = re.search(
            r"^dimension_text_atlas draws=(\d+) hits=(\d+) fallbacks=(\d+) entries=(\d+)"
            r" bytes=(\d+) prepare_ns=(\d+) gesture_hits=(\d+)$", body, re.MULTILINE,
        )
        if evidence is None:
            raise ValueError(f"{key}: atlas use not demonstrated")
        draws, hits, fallbacks, entries, size, prepare_ns, gesture_hits = map(int, evidence.groups())
        page_budget = (4 if "_I_" in key else 16) * 1024 * 1024
        if not (draws > 0 and 0 < gesture_hits <= hits and 0 < entries <= 512
                and 0 < size <= page_budget and prepare_ns > 0):
            raise ValueError(f"{key}: atlas use or budget not demonstrated")
        report_by_id[key]["atlas"] = dict(draws=draws, hits=hits, fallbacks=fallbacks, entries=entries,
                                         bytes=size, prepare_ns=prepare_ns, gesture_hits=gesture_hits)
    if candidate in ("G", "H", "I"):
        viewports = {}
        for key, body in zip(sections[1::2], sections[2::2]):
            count, mode, gesture, rep = key.removeprefix("CP_QA_").split("_")
            sample = re.search(r"^\d+	dimension_text mode=(\w) count=(\d+) scale=(\S+)"
                               r" left_px=(\S+) top_px=(\S+)$", body, re.MULTILINE)
            if sample is None or sample.groups()[:2] != (mode, count):
                raise ValueError(f"{key}: missing initial viewport evidence")
            viewport = tuple(map(float, sample.groups()[2:]))
            if viewport[0] <= 0 or not all(map(math.isfinite, viewport)):
                raise ValueError(f"{key}: invalid initial viewport")
            pair = viewports.setdefault((count, gesture, rep), {})
            pair[mode] = viewport
            report_by_id[key]["initial_viewport"] = viewport
        if any(pair["A"] != pair[candidate] for pair in viewports.values()):
            raise ValueError(f"Initial viewport differs within A/{candidate} pair")
    if scope == "gestures":
        endpoints = {}
        for case in cases:
            key, gesture = case["case_id"], case["gesture"]
            before = report_by_id[key]["initial_viewport"]
            fit, scale, left, top = (float(case[field]) for field in
                                     ("fit_scale", "end_scale", "end_left_px", "end_top_px"))
            if not all(map(math.isfinite, (fit, scale, left, top))) or min(fit, scale) <= 0:
                raise ValueError(f"{key}: invalid gesture viewport")
            if gesture in ("zoompan", "zoomout") and before[0] < fit * 1.65:
                raise ValueError(f"{key}: missing magnified start")
            if gesture in ("fitpan", "zoomin") and not math.isclose(before[0], fit, rel_tol=1e-5):
                raise ValueError(f"{key}: missing fit start")
            if gesture.endswith("pan") and (scale != before[0] or math.hypot(left-before[1], top-before[2]) < 1):
                raise ValueError(f"{key}: missing translation at constant scale")
            if gesture == "zoomin" and scale < before[0] * 1.65:
                raise ValueError(f"{key}: missing zoom-in")
            if gesture == "zoomout" and scale > before[0] / 1.65:
                raise ValueError(f"{key}: missing zoom-out")
            reported = report_by_id[key]
            reported["fit_scale"] = fit
            reported["end_viewport"] = (scale, left, top)
            pair = endpoints.setdefault((case["count"], gesture, case["repeat"]), {})
            pair[case["mode"]] = (fit, scale, left, top)
        for pair in endpoints.values():
            if any(not math.isclose(a, i, rel_tol=1e-5, abs_tol=.1 if index >= 2 else 1e-6)
                   for index, (a, i) in enumerate(zip(pair["A"], pair["I"]))):
                raise ValueError("End viewports differ within gesture pair")
    result = {
        "scope": "window FrameMetrics, not presentation/GPU; trace validation is independent",
        "device_profile": list(next(iter(profiles))),
        "cases": report,
    }
    (root / "window-summary.json").write_text(json.dumps(result, indent=2) + "\n")
    return len(report)


if __name__ == "__main__":
    try:
        if len(sys.argv) not in (2, 3, 4):
            raise ValueError("Provide motion report directory [smoke|screen|full|gestures] [C|G|H|I]")
        print(f"PASS: {check(*sys.argv[1:])} complete motion cases; trace verified separately")
    except (OSError, KeyError, ValueError, ZeroDivisionError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        sys.exit(1)
