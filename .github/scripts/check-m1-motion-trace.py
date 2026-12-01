"""Verify the actual parsed Perfetto trace has each expected app motion marker."""
import csv
import pathlib
import subprocess
import sys

def main():
    tp, directory, scope = sys.argv[1:]
    root = pathlib.Path(directory)
    with (root / "cases.csv").open(newline="") as f:
        ids = {row["case_id"] for row in csv.DictReader(f)}
    if len(ids) != {"smoke": 2, "full": 48}[scope]:
        raise ValueError("Wrong number of case IDs")
    sql = """SELECT s.name, s.dur, p.name AS process_name
FROM slice s
JOIN thread_track tt ON s.track_id = tt.id
JOIN thread t ON tt.utid = t.utid
JOIN process p ON t.upid = p.upid
WHERE s.name GLOB 'CP_QA_*' AND p.name = 'cz.craftplan.app'"""
    result = subprocess.run([tp, "query", str(root / "craftplan-editor-qa.pftrace"), sql],
                            capture_output=True, text=True, timeout=90, check=True)
    (root / "trace-markers.csv").write_text(result.stdout)
    (root / "trace-parser.log").write_text(result.stderr)
    rows = list(csv.DictReader(result.stdout.splitlines()))
    if len(rows) != len(ids) or {r["name"] for r in rows} != ids or any(
        int(r["dur"]) <= 0 or r["process_name"] != "cz.craftplan.app" for r in rows
    ):
        raise ValueError("Missing, duplicate, incomplete or incorrect app motion trace markers")
    print(f"PASS: {len(rows)} positive-duration app motion slices in parsed Perfetto trace")

if __name__ == "__main__":
    main()
