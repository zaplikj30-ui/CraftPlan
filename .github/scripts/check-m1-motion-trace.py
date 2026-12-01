"""Verify parsed motion markers against the instrumented test's identity and BOOTTIME."""
import csv
import pathlib
import subprocess
import sys

# LEFT JOIN intentionally retains unexpected markers without a thread/process link.
SQL = """SELECT s.name, s.ts, s.dur, p.pid, t.tid, p.upid, t.utid,
       p.name AS process_name,
       (SELECT COUNT(*) FROM clock_snapshot WHERE clock_name = 'BOOTTIME'
        AND ts = clock_value) AS boottime_snapshots,
       (SELECT COUNT(*) FROM clock_snapshot WHERE clock_name = 'BOOTTIME'
        AND ts != clock_value) AS bad_clock_snapshots
FROM slice s
LEFT JOIN thread_track tt ON s.track_id = tt.id
LEFT JOIN thread t ON tt.utid = t.utid
LEFT JOIN process p ON t.upid = p.upid
WHERE s.name GLOB 'CP_QA_*'"""
# Allow small cross-clock sampling/rounding error, not a different gesture window.
CLOCK_TOLERANCE_NS = 1_000_000


def validate(cases, rows, scope, candidate="C"):
    expected = {
        f"CP_QA_{count}_{mode}_{gesture}_{rep}"
        for count in (20, 50, 100, 500) for mode in ("A", candidate)
        for gesture in ("pan", "zoom") for rep in (1, 2, 3)
    }
    if scope == "smoke":
        expected = {key for key in expected if key.startswith("CP_QA_20_") and key.endswith("_1")
                    and (candidate == "G" or key.startswith("CP_QA_20_A_"))}
    if scope not in ("smoke", "full") or candidate not in ("C", "G"):
        raise ValueError("Invalid motion scope")
    if len(cases) != len(expected) or {c["case_id"] for c in cases} != expected:
        raise ValueError("Missing, duplicate or incorrect motion cases")
    if len(rows) != len(expected) or {r["name"] for r in rows} != expected:
        raise ValueError("Missing, duplicate or incorrect app motion trace markers")
    by_id = {c["case_id"]: c for c in cases}
    identities = set()
    for r in rows:
        c = by_id[r["name"]]
        pid, tid, upid, utid = (int(r[k]) for k in ("pid", "tid", "upid", "utid"))
        if min(pid, tid, upid, utid) <= 0 or (pid, tid) != (int(c["marker_pid"]), int(c["marker_tid"])):
            raise ValueError(f"{r['name']}: incorrect marker process/thread identity")
        identities.add((pid, tid, upid, utid))
        if int(r["boottime_snapshots"]) <= 0 or int(r["bad_clock_snapshots"]) != 0:
            raise ValueError("Trace clock is not verified as BOOTTIME")
        start, end = int(c["trace_start_ns"]), int(c["trace_end_ns"])
        ts, dur = int(r["ts"]), int(r["dur"])
        if (not 0 < start < end or dur <= 0 or ts < start - CLOCK_TOLERANCE_NS
                or ts + dur > end + CLOCK_TOLERANCE_NS or ts >= end or ts + dur <= start):
            raise ValueError(f"{r['name']}: invalid duration or marker outside BOOTTIME interval")
    if len(identities) != 1:
        raise ValueError("Motion markers span multiple process/thread instances")
    return len(rows)


def main():
    tp, directory, scope, *candidate = sys.argv[1:]
    root = pathlib.Path(directory)
    with (root / "cases.csv").open(newline="") as f:
        cases = list(csv.DictReader(f))
    result = subprocess.run([tp, "query", str(root / "craftplan-editor-qa.pftrace"), SQL],
                            capture_output=True, text=True, timeout=90, check=True)
    (root / "trace-markers.csv").write_text(result.stdout)
    (root / "trace-parser.log").write_text(result.stderr)
    rows = list(csv.DictReader(result.stdout.splitlines()))
    count = validate(cases, rows, scope, *candidate)
    health = subprocess.run(
        [tp, "query", str(root / "craftplan-editor-qa.pftrace"),
         """SELECT name, idx, severity, source, value FROM stats
            WHERE value != 0 AND (severity IN ('data_loss', 'error')
                  OR name = 'config_write_into_file_no_flush') ORDER BY name, idx"""],
        capture_output=True, text=True, timeout=90, check=True,
    )
    (root / "trace-health.csv").write_text(health.stdout)
    health_rows = list(csv.DictReader(health.stdout.splitlines()))
    status = "PARTIAL" if health_rows else "NO_REPORTED_LOSS_OR_ERROR"
    (root / "trace-health-status.txt").write_text(status + "\n")
    print(f"PASS: {count} positive-duration app motion slices with matching identity and BOOTTIME")
    print(f"Perfetto health: {status}; see trace-health.csv")


if __name__ == "__main__":
    main()
