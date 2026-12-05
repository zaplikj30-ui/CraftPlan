#!/usr/bin/env python3
"""Read-only preflight for an internal update; not a substitute for Android QA."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys

PACKAGE = "cz.craftplan.app"
M1_MILESTONE_VERSION = 1266

def run(tool, *args):
    return subprocess.run([str(tool), *args], check=True, capture_output=True,
                          text=True, timeout=60).stdout

def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def inspect(tools, path, *, candidate):
    badging = run(tools / "aapt", "dump", "badging", str(path))
    match = re.search(r"^package: name='([^']+)' versionCode='([0-9]+)'", badging, re.M)
    if not match or match[1] != PACKAGE:
        raise ValueError(f"{path.name}: expected package {PACKAGE}")
    if candidate:
        manifest = run(tools / "aapt", "dump", "xmltree", str(path), "AndroidManifest.xml")
        if "application-debuggable" in badging or any(
            re.search(r"android:(?:debuggable|testOnly)\(", line)
            and not re.search(r"=\(type 0x12\)0x0+$", line.strip())
            for line in manifest.splitlines()
        ):
            raise ValueError(f"{path.name}: debuggable or test-only candidate")
        if not re.search(r"^\s*E: application(?:\s|$)", manifest, re.M):
            raise ValueError(f"{path.name}: cannot inspect application manifest")
    signature = run(tools / "apksigner", "verify", "--min-sdk-version", "33",
                    "--verbose", "--print-certs", str(path))
    certs = re.findall(r"^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]{64})$",
                       signature, re.M)
    if len(certs) != 1 or not re.search(
        r"^Verified using v[23](?:\.1)? scheme .*: true$", signature, re.M
    ):
        raise ValueError(f"{path.name}: expected one verified APK signer")
    return int(match[2]), certs[0]

def verify(tools, baseline, candidate):
    before, baseline_cert = inspect(tools, baseline, candidate=False)
    if before < M1_MILESTONE_VERSION:
        raise ValueError("Reference predates the accepted M1 milestone (1266)")
    after, candidate_cert = inspect(tools, candidate, candidate=True)
    if after <= before:
        raise ValueError(f"Candidate must have versionCode greater than {before}")
    if baseline_cert != candidate_cert:
        raise ValueError("Candidate signer differs from the reference APK")
    return before, after, baseline_cert

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-tools", type=Path, required=True)
    parser.add_argument("baseline", type=Path, help="known-good APK from the ordinary update track")
    parser.add_argument("candidate", type=Path)
    args = parser.parse_args()
    try:
        # Absolute paths also prevent filenames beginning with '-' becoming options.
        tools, baseline, candidate = (p.resolve(strict=True) for p in
                                       (args.build_tools, args.baseline, args.candidate))
        before, after, cert = verify(tools, baseline, candidate)
        print(f"PASS (APK metadata and signature only): {PACKAGE} {before} -> {after}")
        print(f"signer SHA-256: {cert}")
        print(f"baseline APK SHA-256: {sha256(baseline)}")
        print(f"candidate APK SHA-256: {sha256(candidate)}")
        print("NOT RUN: installation, migration, and feature gates")
    except (ValueError, OSError, subprocess.SubprocessError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        return 1
    return 0

if __name__ == "__main__":
    sys.exit(main())
