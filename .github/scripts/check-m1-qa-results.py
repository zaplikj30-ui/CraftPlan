"""Fail closed when Gradle did not produce successful, executed test cases."""
import pathlib
import sys
import xml.etree.ElementTree as ET


def check(directory):
    files = sorted(pathlib.Path(directory).rglob("TEST-*.xml"))
    if not files:
        raise ValueError("No JUnit TEST-*.xml reports")
    total = 0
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
        total += len(cases)
    return total


if __name__ == "__main__":
    try:
        if len(sys.argv) != 2:
            raise ValueError("Provide one report directory")
        count = check(sys.argv[1])
    except (OSError, ET.ParseError, ValueError) as error:
        print(f"FAIL: {error}", file=sys.stderr)
        sys.exit(1)
    print(f"PASS: {count} JUnit test case records, no failures or skips")
