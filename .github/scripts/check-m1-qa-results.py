"""Fail closed when Gradle did not produce successful, executed test cases."""
import pathlib
import sys
import xml.etree.ElementTree as ET


def check(directory, expected_file=None):
    files = sorted(pathlib.Path(directory).rglob("TEST-*.xml"))
    if not files:
        raise ValueError("No JUnit TEST-*.xml reports")
    total = 0
    identities = []
    for file in files:
        root = ET.parse(file).getroot()
        if root.tag not in ("testsuite", "testsuites"):
            raise ValueError(f"{file}: not a JUnit report")
        cases = list(root.iter("testcase"))
        if not cases:
            raise ValueError(f"{file}: no executed test cases")
        for suite in root.iter():
            if suite.tag in ("testsuite", "testsuites"):
                for key in ("failures", "errors", "skipped", "disabled"):
                    if int(suite.get(key, "0")) != 0:
                        raise ValueError(f"{file}: {key}={suite.get(key)}")
                if "tests" in suite.attrib and int(suite.attrib["tests"]) != len(list(suite.iter("testcase"))):
                    raise ValueError(f"{file}: inconsistent test count")
        for case in cases:
            if any(child.tag in ("failure", "error", "skipped") for child in case):
                raise ValueError(f"{file}: non-PASS test {case.get('name')}")
        for case in cases:
            identities.append(case.get("classname", "") + "#" + case.get("name", ""))
        total += len(cases)
    if expected_file is not None:
        expected = [line.strip() for line in pathlib.Path(expected_file).read_text().splitlines() if line.strip()]
        if not expected or len(set(expected)) != len(expected):
            raise ValueError("Invalid expected test manifest")
        if len(set(identities)) != len(identities) or set(identities) != set(expected):
            raise ValueError(f"Android test coverage mismatch: missing={sorted(set(expected)-set(identities))} unexpected={sorted(set(identities)-set(expected))} duplicate={len(identities)!=len(set(identities))}")
    return total


if __name__ == "__main__":
    try:
        if len(sys.argv) not in (2, 3):
            raise ValueError("Provide report directory and optional expected test manifest")
        count = check(sys.argv[1], sys.argv[2] if len(sys.argv) == 3 else None)
    except (OSError, ET.ParseError, ValueError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        sys.exit(1)
    print(f"PASS: {count} JUnit test case records, no failures or skips")
