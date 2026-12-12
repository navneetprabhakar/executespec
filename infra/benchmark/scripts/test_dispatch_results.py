"""Offline campaign transport and exit-status tests."""
import asyncio
import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock

import pytest

HERE = Path(__file__).parent


@pytest.mark.parametrize("status,frames,ok", [
    (401, [], False), (200, [], False), (200, ["COMPLETE"], True),
    (200, ["TOOL_CALL", "TOOL_CALL"], False), (200, ["DELAY"], False),
])
def test_adapter_terminal(monkeypatch, status, frames, ok):
    for name, cls in [("harbor.agents.base","BaseAgent"), ("harbor.environments.base","BaseEnvironment"),
                      ("harbor.models.agent.context","AgentContext")]:
        monkeypatch.setitem(sys.modules, name, SimpleNamespace(**{cls: object}))
    http = MagicMock()
    monkeypatch.setitem(sys.modules, "httpx", http)
    spec = importlib.util.spec_from_file_location("adapter", HERE.parent / "tb/es_harbor_agent.py")
    agent_module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(agent_module)
    agent = object.__new__(agent_module.ExecuteSpecAgent)
    agent.base = "https://example.test"
    agent.provider = agent.model = "fake"
    agent.agent_budget_seconds = agent.max_iters = 1
    agent.logger = MagicMock()
    agent.cancel_on_abort = True
    agent._post = AsyncMock(return_value={"runId":"run","sseToken":"synthetic"})
    agent._auth = AsyncMock(return_value="synthetic")
    agent._get = AsyncMock(return_value={})
    agent._delete = AsyncMock()
    agent._exec_tool = AsyncMock(return_value={})
    for name in ("_write_trajectory","_add_final_step","_add_error_step","_attach_tool_result","_add_tool_call_step"):
        setattr(agent, name, MagicMock())
    async def lines():
        for frame in frames:
            if frame == "DELAY":
                await asyncio.sleep(2)
            payload = json.dumps({"callId":"one","name":"read"}) if frame == "TOOL_CALL" else "done"
            yield "data: " + json.dumps({"type":frame,"payload":payload})
            yield ""
    client = MagicMock()
    http.AsyncClient.return_value.__aenter__.return_value = client
    client.stream.return_value.__aenter__.return_value = SimpleNamespace(status_code=status, aiter_lines=lines)
    monkeypatch.delenv("ES_ABSOLUTE_DEADLINE_EPOCH_MS", raising=False)
    run = agent.run("synthetic", None, SimpleNamespace())
    if ok:
        asyncio.run(run)
        agent._add_final_step.assert_called_once()
        agent._delete.assert_not_awaited()
    else:
        with pytest.raises((RuntimeError, TimeoutError)):
            asyncio.run(run)
        agent._add_final_step.assert_not_called()
        agent._delete.assert_awaited_once()
    assert agent._exec_tool.await_count == int("TOOL_CALL" in frames)


@pytest.mark.parametrize("script,fail", [("run-sharded.sh",True),("run-sharded.sh",False),
                                         ("sync-results.sh",True),("sync-results.sh",False)])
def test_child_exit(script, fail, tmp_path):
    (tmp_path / "set50.txt").write_text("case\n")
    (tmp_path / "run-core-codegen.sh").write_text('echo "{}" > "core-codegen-$RUN_TAG.manifest.jsonl"\nexit "$CODE"')
    stub = tmp_path / "gsutil"
    stub.write_text('#!/bin/bash\nexit "$CODE"\n')
    stub.chmod(0o700)
    proc = subprocess.run(["bash",HERE / script,"gs://synthetic"], cwd=tmp_path,
                          env=dict(PATH=f"{tmp_path}:/usr/bin:/bin",PROVIDER="FAKE",MODEL="fake",
                                   RUN_TAG="synthetic",BENCH_DIR=str(tmp_path),SHARDS="1",CODE=str(int(fail))))
    assert (proc.returncode != 0) == fail


@pytest.mark.parametrize("script,marker,failed", [
    ("deploy.sh", "# eval flag config", "login"),
    ("deploy.sh", "# eval flag config", "put"),
    ("run-tb.sh", "set_flag(){", "put"),
])
def test_flag_failure_stops_before_success(script, marker, failed, tmp_path):
    text = (HERE / script).read_text()
    part = text[text.index(marker):].split("# ── 3. launch")[0]
    result = subprocess.run(["bash","-c", """
      set -uo pipefail
      BENCH_DIR=$PWD
      COMPACTION=on
      TK=synthetic
      LOG(){ echo "$*"; }
      curl(){
        if [[ "$*" == *login* ]]; then
          if [[ "$FAIL" = login ]]; then echo '{}'; else echo '{"accessToken":"synthetic"}'; fi
        else
          return 22
        fi
      }
    """ + part],cwd=tmp_path,env=dict(PATH=os.environ["PATH"],FAIL=failed),capture_output=True,text=True)
    assert result.returncode != 0
    assert "flags applied" not in result.stdout and "flags asserted" not in result.stdout


@pytest.mark.parametrize("problem", ["empty","missing","corrupt","duplicate","valid"])
def test_exhaustive_evidence(tmp_path,problem):
    script = (HERE.parents[2] / "scripts/exhaustive-eval.sh").read_text()
    emitter = script[script.index("append_error_result()"):].split("\n}")[0]+"\n}"
    subprocess.run(["bash","-c",emitter+'\nappend_error_result FAKE one BACKEND Java TIMEOUT run'],
                   env=dict(PATH=os.environ["PATH"],RESULTS_JSONL=str(tmp_path / "runs")),check=True)
    evidence = tmp_path / "runs"
    assert len(evidence.read_text().splitlines()) == 1
    row=json.loads(evidence.read_text())
    second=dict(row, spec_name="two",run_id="another",status="PARTIAL")
    if problem=="empty":
        evidence.write_text("")
    elif problem!="missing":
        with evidence.open("a") as f:
            print("broken" if problem=="corrupt" else json.dumps(row if problem=="duplicate" else second),file=f)
    generator = script.split("<< 'PYEOF'\n",1)[1].split("\nPYEOF",1)[0]
    result=subprocess.run([sys.executable,"-",evidence,tmp_path/"report.md",tmp_path/"report.json",
                           "FAKE","one","two"],input=generator,capture_output=True,text=True)
    assert (result.returncode==0)==(problem=="valid"),result.stderr
    if problem=="valid":
        assert "0/2" in (tmp_path/"report.md").read_text()
