#!/usr/bin/env python3
"""Verify the actual signed isolated APK; do not infer contents from source sets."""
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import zipfile


PACKAGE = "cz.craftplan.app.releasecheck"
PREFIX = "Lcz/craftplan/app/"
LABEL = "CraftPlan – kontrolní"
REQUIRED_ASSETS = ("Noto-OFL.txt", "NotoSans-Regular.ttf", "atlas.json", "atlas.png")
# Unique real development implementations, not the variant-specific no-op adapters.
FORBIDDEN = (
    "SyntheticDimensions", "DimensionGlyphAtlas", "DimensionTextAtlas",
    "DimensionTextNodeCache", "DimensionTextPathCache", "DimensionTextRasterCache",
    "DimensionLabelTexture", "NativeProfileController", "NativeProfileSettingsKt",
    "PenWindowObserver", "KeypadWindowDiagnosticsKt", "EditorDiagnostics$Event",
    "EditorPerformanceProbe$Session", "EditorStressMetrics$Snapshot",
    "PhotoEditorStressToolsKt", "PhotoEditorDiagnosticToolsKt",
    "EditorDiagnosticsUiKt", "EditorPerformanceProbeUiKt",
)


def require(condition, message):
    if not condition:
        raise SystemExit("FAIL: " + message)


def output(*args):
    return subprocess.check_output(args, text=True, encoding="utf-8")


def verify(apk, tools):
    badging = output(str(tools / "aapt"), "dump", "badging", str(apk))
    require(badging.startswith(f"package: name='{PACKAGE}' versionCode='1' "),
            "unexpected package or version code")
    require(f"application-label:'{LABEL}'" in badging.splitlines() or
            any(line.startswith(f"application: label='{LABEL}'") for line in badging.splitlines()),
            "unexpected application label")
    require("application-debuggable" not in badging.splitlines(), "debuggable APK")

    manifest = output(str(tools / "aapt"), "dump", "xmltree", str(apk), "AndroidManifest.xml")
    authorities = []
    for line in manifest.splitlines():
        if "A: android:authorities(" in line:
            match = re.search(r'="([^"]+)"', line)
            require(match is not None, "unresolved provider authority")
            authorities.extend(match.group(1).split(";"))
    require(PACKAGE + ".camera-output" in authorities, "wrong or missing camera provider")
    require(all(a.startswith(PACKAGE + ".") for a in authorities), "non-isolated provider authority")
    require(re.search(r"A: android:allowBackup\([^)]*\)=\(type 0x12\)0x0+\s*$",
                      manifest, re.MULTILINE) is not None, "backup not explicitly disabled")
    print("PASS: isolated package, label, non-debuggable, providers and backup policy")

    classes = set()
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as temp:
        names = archive.namelist()
        require(len(names) == len(set(names)), "duplicate ZIP members")
        for name in REQUIRED_ASSETS:
            asset = "assets/msdf/" + name
            expected = Path("app/src/main") / asset
            require(asset in names, "missing " + asset)
            digest = hashlib.sha256(archive.read(asset)).hexdigest()
            require(digest == hashlib.sha256(expected.read_bytes()).hexdigest(),
                    "asset bytes differ: " + asset)
            print("PASS: " + asset + " " + digest)
        stress_assets = Path("app/src/stress/assets")
        if stress_assets.exists():
            for asset in stress_assets.rglob("*"):
                if asset.is_file():
                    require("assets/" + asset.relative_to(stress_assets).as_posix() not in names,
                            "stress-only asset: " + str(asset))
        dex_names = [name for name in names if re.fullmatch(r"classes(?:[2-9][0-9]*|1[0-9]+)?\.dex", name)]
        require("classes.dex" in dex_names, "missing primary DEX")
        for name in dex_names:
            path = Path(temp) / name
            path.write_bytes(archive.read(name))
            with subprocess.Popen([str(tools / "dexdump"), str(path)], stdout=subprocess.PIPE,
                                  text=True, encoding="utf-8", errors="replace") as process:
                for line in process.stdout:
                    match = re.search(r"Class descriptor\s*:\s*'(L[^']+;)'", line)
                    if match:
                        classes.add(match.group(1))
                require(process.wait() == 0, "dexdump failed for " + name)
    for name in ("PhotoEditorView", "MsdfDimensionAtlas", "CanvasDimensionTextKt"):
        require(PREFIX + name + ";" in classes, "missing production class " + name)
    for name in FORBIDDEN:
        require(not any(c == PREFIX + name + ";" or c.startswith(PREFIX + name + "$")
                        for c in classes), "development implementation present: " + name)
    print(f"PASS: {len(dex_names)} DEX files, {len(classes)} classes; required production classes, no listed stress implementations")


if __name__ == "__main__":
    require(len(sys.argv) == 3, "usage: verify-m1-release-check.py APK BUILD_TOOLS")
    verify(Path(sys.argv[1]), Path(sys.argv[2]))
