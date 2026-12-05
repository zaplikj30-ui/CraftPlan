#!/usr/bin/env python3
"""Overlay QA identity on a clean, detached m1-complete worktree only."""
from pathlib import Path
import subprocess
import sys

M1 = "1eff20874e7779e1f4e42c5d8c2c4f6b2b85cfe5"
TEST = Path("app/src/editorQa/java/cz/craftplan/app/SignedUpgradeRehearsalQaTest.kt")
GRADLE = Path("app/build.gradle.kts")


def git(path, *args):
    return subprocess.check_output(["git", "-C", str(path), *args], text=True).strip()


def replace_once(text, before, after):
    if text.count(before) != 1:
        raise SystemExit(f"Unexpected M1 source marker: {before}")
    return text.replace(before, after, 1)


def main():
    if len(sys.argv) != 2:
        raise SystemExit("Usage: prepare-m1-upgrade-qa.py CLEAN_DETACHED_M1_WORKTREE")
    target = Path(sys.argv[1]).resolve(strict=True)
    source = Path(__file__).resolve().parents[1]
    if (target == source or Path(git(target, "rev-parse", "--show-toplevel")).resolve() != target
            or git(target, "rev-parse", "HEAD") != M1
            or git(target, "status", "--porcelain")
            or git(target, "rev-parse", "--abbrev-ref", "HEAD") != "HEAD"):
        raise SystemExit("Use an unmodified detached worktree at the exact m1-complete commit.")
    gradle = (target / GRADLE).read_text()
    gradle = replace_once(gradle, "        versionCode = 1", "        versionCode = 1266")
    gradle = replace_once(gradle,
        '    buildTypes.getByName("debug").buildConfigField("boolean", "ENABLE_STRESS_TOOLS", "true")',
        '''    buildTypes.getByName("debug").apply {
        applicationIdSuffix = ".m1m2upgradeqa"
        manifestPlaceholders["craftplanLauncherLabel"] = "CraftPlan QA (M1 → M2)"
        buildConfigField("boolean", "ENABLE_STRESS_TOOLS", "true")
        buildConfigField("int", "M1_BUILD_NUMBER", "266")
    }''')
    gradle = replace_once(gradle, 'buildConfigField("boolean", "USE_LEGACY_EDITOR_DEFAULTS", "true")',
        'buildConfigField("boolean", "USE_LEGACY_EDITOR_DEFAULTS", "false")')
    harness = (source / TEST).read_text()
    cut = "    @Test\n    fun readMigratedM2Workspace()"
    if harness.count(cut) != 1 or (target / TEST).exists():
        raise SystemExit("Unexpected upgrade harness state.")
    (target / TEST).write_text(harness.split(cut, 1)[0] + "}\n")
    (target / GRADLE).write_text(gradle)
    print("M1 rehearsal overlay prepared. No build, signing operation or device action was executed.")


if __name__ == "__main__":
    main()
