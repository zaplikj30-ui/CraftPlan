"""Decide whether the short atlas comparison warrants the full matrix."""
import csv
import json
import pathlib
import sys


def assess(summary, parity, candidate="H"):
    by_id = {row["case_id"]: row for row in summary["cases"]}
    if candidate not in ("H", "I") or len(by_id) != 16:
        raise ValueError("Expected 16 short atlas cases")
    ratios = {}
    reasons = []
    for count in (20, 500):
        for gesture in ("pan", "zoom"):
            label = f"{count}_{gesture}"
            paired = []
            for rep in (1, 2):
                a = by_id[f"CP_QA_{count}_A_{gesture}_{rep}"]
                h = by_id[f"CP_QA_{count}_{candidate}_{gesture}_{rep}"]
                if a["dropped_callbacks"] or h["dropped_callbacks"]:
                    reasons.append(f"{label}_{rep}: dropped FrameMetrics callbacks")
                paired.append(h["window_p95_ms"] / a["window_p95_ms"])
            ratios[label] = paired
            if count == 500 and any(ratio > .85 for ratio in paired):
                reasons.append(f"{label}: <15% gain in at least one pair")
            if count == 20 and all(ratio > 1.10 for ratio in paired):
                reasons.append(f"{label}: repeatable >10% ordinary-load regression")
    if len(parity) != 2 or {row["pose"] for row in parity} != {"fit", "zoom"}:
        raise ValueError("Expected fit and zoom visual samples")
    errors = {}
    for row in parity:
        ink = int(row["reference_ink"])
        error = int(row["candidate_error"])
        if ink <= 0 or error < 0:
            raise ValueError("Invalid visual reference")
        errors[row["pose"]] = error / ink
        if error / ink > .35:
            reasons.append(f"{row['pose']}: A/{candidate} pixel error exceeds 35% of reference text contrast")
    return dict(decision="FAIL" if reasons else "PASS", paired_p95_ratios=ratios,
                normalized_pixel_error=errors, reasons=reasons)


if __name__ == "__main__":
    root = pathlib.Path(sys.argv[1])
    candidate = sys.argv[2] if len(sys.argv) > 2 else "H"
    summary = json.loads((root / "window-summary.json").read_text())
    with (root / "label-parity.csv").open(newline="", encoding="utf-8") as file:
        print(json.dumps(assess(summary, list(csv.DictReader(file)), candidate), indent=2))
