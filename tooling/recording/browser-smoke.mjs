// Opt-in. Uses a synthetic loopback UI and private output directories, never a provider.
import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {createHash} from 'node:crypto';
import {createServer} from 'node:http';
import {mkdirSync, mkdtempSync, copyFileSync, symlinkSync, readFileSync, readdirSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {promisify} from 'node:util';

const html = `<!doctype html><meta charset="utf-8">
<div class="ide-side-body"><button class="ide-tree-item">project</button></div>
<a class="ide-rtab">Architecture</a><div class="signal-md">${'test '.repeat(80)}</div>
<textarea class="ide-textarea"></textarea><button class="ide-badge" onclick="this.innerText='✓'">Repo</button>
<button class="ide-btn" onclick="submitRun()">Submit run</button>
<div class="ide-card">Plan</div><div class="ide-card">Tasks</div>
<button class="ide-btn" onclick="approve()">Approve</button>
<div class="ide-pane">Executing</div><div class="ide-rtabs">95 / 100</div>
<button class="ide-rtab">Code</button><div class="ide-split-files"><button class="ide-tree-item">TicTacToe.java</button></div>
<div class="ide-split-main"><button>Diff</button><div class="ide-code-row add">+test</div></div>
<script>
async function submitRun(){
 const response=await fetch('/api/runs',{method:'POST',headers:{'Content-Type':'application/json'},
 body:JSON.stringify({userRequest:document.querySelector('textarea').value,projectId:'project',executionMode:'PRODUCTION'})});
 history.pushState({},'', '/plan/'+(await response.json()).runId);
}
async function approve(){
 const response=await fetch('/api/runs/aaaa-bbbb/approve',{method:'POST',body:JSON.stringify({approved:true})});
 if(response.ok)history.pushState({},'', '/live/aaaa-bbbb');
}
</script>`;

async function smoke(scenario) {
  const reuse = ['reuse', 'changed'].includes(scenario);
  const root = mkdtempSync(join(tmpdir(), 'record-test-'));
  const dir = join(root,'tooling','recording');
  mkdirSync(dir,{recursive:true});
  for (const file of ['record-hero.mjs','recording-policy.mjs'])
    copyFileSync(new URL(file,import.meta.url),join(dir,file));
  symlinkSync(new URL('node_modules',import.meta.url), join(dir,'node_modules'),'dir');
  let approved = reuse, created = 0, cancelled = 0, reads = 0;
  const server = createServer(async (req,res) => {
    const json = value => { res.setHeader('Content-Type','application/json'); res.end(JSON.stringify(value)); };
    if (req.url === '/api/auth/login') return json({accessToken:'synthetic'});
    if (req.url === '/api/runs') {
      let body = '';
      for await (const chunk of req) body += chunk;
      assert.equal(JSON.parse(body).userCostCap,1);
      created++;
      return json({runId:'aaaa-bbbb'});
    }
    if (req.url === '/api/runs/aaaa-bbbb/approve') {
      if (scenario === 'denied') res.statusCode = 409;
      else approved = true;
      return json({});
    }
    if (req.url === '/api/runs/aaaa-bbbb') {
      if (req.method === 'DELETE') { cancelled++; return json({}); }
      reads++;
      return json({runId:'aaaa-bbbb',projectId:'project',runMode:reuse?'PATCH':'BUILD',
        status: approved ? (scenario==='timeout'?'RUNNING':'COMPLETE') : 'AWAITING_APPROVAL',
        userCostCapUsd:1,costEstimateHigh:scenario==='budget'?2:0.5,actualCostUsd:0.3,
        acceptedWorkspaceGeneration:'a'.repeat(64),
        evidenceWorkspaceGeneration:(scenario==='changed' && reads>1?'b':'a').repeat(64)});
    }
    res.setHeader('Content-Type','text/html');
    res.end(html);
  });
  await new Promise(resolve => server.listen(0,'127.0.0.1',resolve));
  try {
    const origin='http://127.0.0.1:'+server.address().port;
    const env={PATH:process.env.PATH,PLAYWRIGHT_BROWSERS_PATH:process.env.PLAYWRIGHT_BROWSERS_PATH,
      HOME:process.env.HOME,APP_URL:origin,API_URL:origin,ES_PROJECT_ID:'project',ES_RUN_SPEC:'synthetic test',
      ES_EMAIL:'test@example.test',ES_PASSWORD:'synthetic',ES_RECORDING_MAX_USD:'1',
      RUN_TIMEOUT_MS:'1500',TARGET_MIN_S:'1',TARGET_MAX_S:'150',
      ...(reuse?{ES_SKIP_PHASE_A:'1',ES_RUN_ID:'aaaa-bbbb'}:{})};
    const failure = {changed:/Run changed/,denied:/Plan approval failed/,budget:/outside recording budget/,timeout:/did not finish/}[scenario];
    const run=promisify(execFile)(process.execPath,['record-hero.mjs'],{cwd:dir,env,timeout:150000});
    if (failure) await assert.rejects(run,failure);
    else await run;
    assert.equal(created,reuse?0:1);
    assert.equal(cancelled, failure && !reuse ? 1 : 0);
    const media=join(root,'website','media');
    const manifests=readdirSync(join(dir,'.video-out')).filter(file=>file.endsWith('.json'));
    assert.equal(manifests.length,failure?0:1);
    if(failure) assert.deepEqual(readdirSync(media),[]);
    else {
      const manifest=JSON.parse(readFileSync(join(dir,'.video-out',manifests[0])));
      assert.equal(manifest.generation,'a'.repeat(64));
      assert.equal(Boolean(manifest.phaseA),!reuse);
      const bytes=readFileSync(join(media,reuse?'hero-phase-b-only.webm':'hero.webm'));
      assert.equal(createHash('sha256').update(bytes).digest('hex'),manifest.output);
    }
    console.log('passed',scenario);
  } finally {
    server.close();
    rmSync(root,{recursive:true,force:true});
  }
}

const cases = ['fresh','reuse','changed','denied','budget','timeout'];
for (const scenario of process.argv.length>2 ? process.argv.slice(2) : cases) {
  assert.ok(cases.includes(scenario));
  await smoke(scenario);
}
