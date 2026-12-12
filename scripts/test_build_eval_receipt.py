import runpy
from pathlib import Path

verify = runpy.run_path(str(Path(__file__).with_name("build-eval-receipt.py")))["verify"]


def test_exit_and_receipt_must_agree():
    complete = '{"passed":5,"total":5}'
    failed = '{"passed":3,"total":5}'
    assert verify(0, complete)
    assert verify(1, failed)
    assert not verify(1, complete)
    assert not verify(0, failed)
    assert not verify(2, failed)
    for bad in ('PASS 5/5', '{}', '{"passed":true,"total":1}', '{"passed":0,"total":0}', complete + complete):
        assert not verify(0, bad)


def test_duplicate_or_unrepresentable_scores_are_rejected():
    assert not verify(0, '{"passed":0,"passed":1,"total":1}')
    assert not verify(0, '{"passed":9007199254740993,"total":9007199254740993}')


def test_build_scoring_keeps_one_row_per_attempt_and_binds_receipts(tmp_path):
    exercise_scoring(tmp_path, None)


def test_isolated_build_scoring(tmp_path):
    import os
    import pytest
    image = os.getenv("EXECUTESPEC_TEST_EVAL_IMAGE")
    if not image:
        pytest.skip("Set EXECUTESPEC_TEST_EVAL_IMAGE to a local evaluator by digest")
    exercise_scoring(tmp_path, image)


def exercise_scoring(tmp_path, image):
    import hashlib
    import json
    import os
    import subprocess
    import zipfile

    script = Path(__file__).with_name("build-eval.sh")
    with zipfile.ZipFile(tmp_path / "sample.zip", "w") as archive:
        archive.writestr("code.txt", "synthetic archive")
    curl = tmp_path / "curl"
    curl.write_text("""#!/bin/bash
case "$*" in
  *api/auth/login*) echo '{"accessToken":"synthetic"}' ;;
  *download*)
    while (($#)); do
      case "$1" in
        --dump-header) printf 'x-executespec-workspace-generation: %s\\n' "$HEADER" > "$2" ;;
        -o) cp "$SAMPLE" "$2" ;;
      esac
      shift
    done ;;
  *api/runs/test*) echo "$RUN_JSON" ;;
  *api/runs*) echo '{"runId":"test"}' ;;
  *) exit 2 ;;
esac
""")
    if not image:
        docker = tmp_path / "docker"
        docker.write_text("""#!/bin/bash
[[ "$1" == image ]] && exit 0
[[ "$*" == *--network=none* && "$*" == *--pull=never* ]] || exit 2
echo '{"passed":1,"total":1}'
exit "$RESULT"
""")
        docker.chmod(0o700)
    curl.chmod(0o700)
    generation = "a" * 64
    cases = [
        ("FAILED", generation, 0, "FAILED,0,0"),
        ("COMPLETE", "b" * 64, 0, "GENERATION_UNAVAILABLE,0,0"),
        ("COMPLETE", generation, 1, "EVALUATOR_UNAVAILABLE,0,0"),
        ("COMPLETE", generation, 0, "COMPLETE,1,1"),
    ]
    if image:
        cases[2:] = [
            ("COMPLETE", generation, 2, "EVALUATOR_UNAVAILABLE,0,0"),
            ("COMPLETE", generation, 1, "COMPLETE,4,5"),
            ("COMPLETE", generation, 0, "COMPLETE,5,5"),
        ]
    for index, (status, header, rc, expected) in enumerate(cases):
        if image and rc != 2 and expected.startswith("COMPLETE,"):
            with zipfile.ZipFile(tmp_path / "sample.zip", "w") as archive:
                archive.writestr("requirements.txt", "fastapi" if rc == 0 else "")
                archive.writestr("main.py", """from fastapi import FastAPI
app = FastAPI()
items = {}
@app.get('/health')
def health():
    return {'status':'ok'}
@app.get('/todos')
def todos():
    return list(items.values())
@app.post('/todos')
def create(data: dict):
    key = len(items) + 1
    items[key] = dict(id=key, title=data['title'], done=False)
    return items[key]
@app.delete('/todos/{key}')
def remove(key: int):
    return dict(deleted=items.pop(key, None) is not None)
""")
        out = tmp_path / str(index)
        env = dict(PATH=f"{tmp_path}:{os.environ['PATH']}", PASSWORD="synthetic",
                   OUT_DIR=str(out), BUILD_EVAL_IMAGE=image or "example@sha256:" + "1" * 64,
                   HEADER=header, SAMPLE=str(tmp_path / "sample.zip"), RESULT=str(rc),
                   RUN_JSON=json.dumps(dict(runId="test", status=status, runMode="BUILD",
                                           acceptedWorkspaceGeneration=generation)))
        if image:
            env["HOME"] = os.environ["HOME"]
        result = subprocess.run(["bash", str(script), "--case", "rest-api-low", "--timeout", "1"],
                                env=env, capture_output=True, text=True, timeout=150 if image else 15)
        assert result.returncode == 0, result.stderr
        assert "Attempted 1" in result.stderr
        rows = next(out.glob("*.csv")).read_text().splitlines()
        assert rows == ["case,band,status,held_out_passed,held_out_total", "rest-api-low,LOW," + expected], result.stderr
        stored = (out / "artifacts/completed-runs.jsonl").read_text()
        if expected.startswith("COMPLETE,"):
            assert json.loads(stored)["costUsd"] is None
            evidence = json.loads((out / "artifacts/workspace-test.zip.evaluation.json").read_text())
            assert evidence["generation"] == generation
            evaluator = script.parent / "build-eval-cases/rest-api-low/acceptance/run.sh"
            assert evidence["evaluatorSha256"] == hashlib.sha256(evaluator.read_bytes()).hexdigest()
            assert evidence["archiveSha256"] == hashlib.sha256((tmp_path / "sample.zip").read_bytes()).hexdigest()
            assert evidence["image"] == env["BUILD_EVAL_IMAGE"]
            assert evidence["exitCode"] == rc
        else:
            assert not stored
