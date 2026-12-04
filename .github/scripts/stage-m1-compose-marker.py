"""Stage the single, approved Compose marker for a disposable signing runner."""
import hashlib
import pathlib
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

group = "org.jetbrains.kotlin.plugin.compose"
module = f"{group}.gradle.plugin"
source = pathlib.Path("app/build.gradle.kts").read_text(encoding="utf-8")
version, = re.findall(r'id\("org\.jetbrains\.kotlin\.plugin\.compose"\)\s+version\s+"([0-9]+\.[0-9]+\.[0-9]+)"', source)
filename = f"{module}-{version}.pom"
relative = pathlib.Path(*group.split("."), module, version, filename)
verified = ET.parse("gradle/verification-metadata.xml")
components = verified.findall(f".//{{*}}component[@group='{group}'][@name='{module}'][@version='{version}']")
component, = components
artifact, = component.findall(f"./{{*}}artifact[@name='{filename}']")
approval, = artifact.findall("./{*}sha256")
digest = approval.attrib["value"]
if not re.fullmatch(r"[a-f0-9]{64}", digest):
    raise SystemExit("Invalid approved SHA-256")

root = pathlib.Path(sys.argv[1])
root.mkdir(parents=False, exist_ok=False)
target = root / relative
target.parent.mkdir(parents=True)
content = subprocess.run(
    ["curl", "--fail", "--silent", "--show-error", "--proto", "=https",
     "--connect-timeout", "10", "--max-time", "25", "--retry", "4",
     "--retry-connrefused", "--retry-max-time", "90",
     f"https://repo.maven.apache.org/maven2/{relative.as_posix()}"],
    check=True, stdout=subprocess.PIPE,
).stdout
if hashlib.sha256(content).hexdigest() != digest:
    raise SystemExit(f"SHA-256 mismatch for {filename}; refusing to stage it")
target.write_bytes(content)
print(f"Verified Maven Central Compose marker {filename} SHA-256 {digest}")
