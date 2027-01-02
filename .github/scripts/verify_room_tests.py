"""Reject empty, filtered, skipped or failed connected Room tests, including on AGP 9."""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

source = Path("src/androidTest/kotlin/org/aprsdroid/app")
expected = set()
for suite in ("StorageDatabaseUpgradeTest", "RoomRepositoryTest"):
    tests = re.findall(r"@Test\s+fun\s+(\w+)\(", (source / f"{suite}.kt").read_text(encoding="utf-8"))
    if not tests:
        raise SystemExit(f"No test methods in {suite}")
    expected.update((f"org.aprsdroid.app.{suite}", test) for test in tests)

passed = set()
for report in Path("build/outputs/androidTest-results/connected").rglob("*.xml"):
    for case in ET.parse(report).iter("testcase"):
        key = case.get("classname"), case.get("name")
        if key not in expected:
            continue
        if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
            raise SystemExit(f"Failed or skipped Room test {key}")
        passed.add(key)
if expected - passed:
    raise SystemExit(f"Missing Room results {sorted(expected - passed)}")
print(f"Verified {len(passed)} Android Room tests")
