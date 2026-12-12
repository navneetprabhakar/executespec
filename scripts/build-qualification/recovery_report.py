"""Require one fresh, successful JUnit scenario before issuing its recovery summary."""
import hashlib
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET


def source_digest():
    digest = hashlib.sha256()
    for root in ("pom.xml", "src/main/java", "src/main/resources/db/migration",
                 "src/test/java", "scripts/build-qualification"):
        path = Path(root)
        for item in sorted(path.rglob("*")) if path.is_dir() else [path]:
            if item.is_file() and "__pycache__" not in item.parts:
                digest.update(bytes(item) + b"\0" + hashlib.sha256(item.read_bytes()).digest())
    return digest.hexdigest()


def verify(report, method, nonce):
    suite = ET.parse(report).getroot()
    expected = Path(report).stem.removeprefix("TEST-")
    cases = suite.findall("testcase")
    if (suite.tag != "testsuite" or suite.get("name") != expected
            or [suite.get(k) for k in ("tests", "errors", "failures", "skipped")] != ["1", "0", "0", "0"]
            or len(cases) != 1 or cases[0].get("classname") != expected
            or cases[0].get("name") != method
            or any(child.tag in ("failure", "error", "skipped") for child in suite.iter())):
        raise ValueError("Incomplete recovery test evidence")
    proofs = re.findall(r"^RECOVERY_PROOF (\S+) (V\d+)$", cases[0].findtext("system-out", ""), re.M)
    if len(proofs) != 1 or not nonce or proofs[0][0] != nonce:
        raise ValueError("Missing or stale migration evidence")
    return proofs[0][1]


if __name__ == "__main__":
    print(source_digest() if sys.argv[1:] == ["source"] else verify(*sys.argv[1:]))
