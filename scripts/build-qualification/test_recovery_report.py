import pytest
from recovery_report import verify


@pytest.mark.parametrize("change", ["", "stale", "skip", "wrong", "fail", "missing"])
def test_proof(tmp_path, change):
    report = tmp_path / "TEST-example.Scenario.xml"
    case = ('<testcase name="run" classname="example.Scenario">'
            '<system-out>RECOVERY_PROOF fresh V410</system-out></testcase>')
    case = dict(stale=case.replace("fresh", "old"), wrong=case.replace("run", "other"),
                skip=case.replace("</testcase>", "<skipped/></testcase>"),
                fail=case.replace("</testcase>", "<failure/></testcase>"), missing="").get(change, case)
    report.write_text('<testsuite name="example.Scenario" tests="1" errors="0" failures="0" skipped="0">'
                      + case + '</testsuite>')
    if change:
        with pytest.raises(ValueError):
            verify(report, "run", "fresh")
    else:
        assert verify(report, "run", "fresh") == "V410"
