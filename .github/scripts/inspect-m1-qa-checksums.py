"""Inspect checksum candidates only. Never change trust metadata."""
import hashlib
import re
import sys
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET

NS = {"v": "https://schema.gradle.org/dependency-verification"}
PART = re.compile(r"[A-Za-z0-9_.+\-]+\Z")
SHA256 = re.compile(r"[0-9a-f]{64}\Z")
GOOGLE = "https://dl.google.com/dl/android/maven2/"
CENTRAL = "https://repo.maven.apache.org/maven2/"
HOSTS = {"dl.google.com", "maven.google.com", "repo.maven.apache.org"}


def parse(path):
    root = ET.parse(path).getroot()
    conf = root.find("v:configuration", NS)
    if conf is None or conf.findtext("v:verify-metadata", namespaces=NS) != "true":
        raise ValueError("Missing or disabled metadata verification")
    checks = {}
    for component in root.findall("v:components/v:component", NS):
        gav = tuple(component.attrib[k] for k in ("group", "name", "version"))
        for artifact in component.findall("v:artifact", NS):
            key = gav + (artifact.attrib["name"],)
            if key in checks:
                raise ValueError(f"Duplicate artifact: {key}")
            values = frozenset(x.attrib["value"] for x in artifact.findall("v:sha256", NS))
            if not values or any(not SHA256.fullmatch(x) for x in values):
                raise ValueError(f"Missing/invalid SHA256: {key}")
            checks[key] = values
    return ET.tostring(conf), checks


def digest(url):
    sha = hashlib.sha256()
    size = 0
    with urllib.request.urlopen(url, timeout=30) as reply:
        dest = urllib.parse.urlsplit(reply.geturl())
        if dest.scheme != "https" or dest.hostname not in HOSTS:
            raise ValueError("Unexpected repository redirect")
        while chunk := reply.read(1024 * 1024):
            size += len(chunk)
            if size > 256 * 1024 * 1024:
                raise ValueError("Unexpected artifact size")
            sha.update(chunk)
    if not size:
        raise ValueError("Empty artifact")
    return sha.hexdigest()


def verify(key, expected):
    group, name, version, file = key
    parts = group.split(".") + [name, version, file]
    if any(not PART.fullmatch(x) or x in (".", "..") for x in parts):
        raise ValueError(f"Invalid coordinate: {key}")
    suffix = "/".join(parts)
    roots = (GOOGLE, CENTRAL) if group.startswith("androidx.") else (CENTRAL, GOOGLE)
    for root in roots:
        url = root + suffix
        try:
            actual = digest(url)
        except urllib.error.HTTPError as error:
            if error.code == 404:
                continue
            raise
        if actual != expected:
            raise ValueError(f"SHA256 mismatch: {url} expected {expected} got {actual}")
        return url
    raise ValueError(f"No official artifact found: {key}")


def main():
    before_config, before = parse(sys.argv[1])
    after_config, after = parse(sys.argv[2])
    if before_config != after_config:
        raise ValueError("Verification configuration changed")
    if any(after.get(key) != values for key, values in before.items()):
        raise ValueError("Existing checksums changed or disappeared")
    added = sorted(set(after) - set(before))
    if not added:
        raise ValueError("No new checksums")
    if not any(k[:3] == ("androidx.test", "runner", "1.7.0") and k[3].endswith(".aar") for k in added):
        raise ValueError("Expected runner AAR is absent")
    print("group\tartifact\tversion\tfile\tsha256\tstatus\tsource", flush=True)
    for key in added:
        if len(after[key]) != 1:
            raise ValueError(f"Multiple new SHA256 values: {key}")
        value = next(iter(after[key]))
        url = verify(key, value)
        print("\t".join((*key, value, "MATCH", url)), flush=True)
    print(f"MATCH: {len(added)} new artifacts; pending manual approval", flush=True)


if __name__ == "__main__":
    main()
