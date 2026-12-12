import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {dirname, resolve} from 'node:path';

const dir = dirname(fileURLToPath(import.meta.url));

test('reuse mode publishes a labelled Phase-B-only artifact and does not overwrite hero.webm', async () => {
  const source = await readFile(resolve(dir, 'record-hero.mjs'), 'utf8');
  const docs = await readFile(resolve(dir, 'README.md'), 'utf8');
  assert.match(source, /PHASE_B_ONLY_FILE\s*=\s*resolve\(OUT_DIR, 'hero-phase-b-only\.webm'\)/);
  assert.match(source, /copyFileSync\(SKIP_PHASE_A \? RAW_B : OUT_FILE, staged\)/);
  assert.doesNotMatch(source, /if \(REUSE_RUN_ID && SKIP_PHASE_A && !existsSync\(RAW_A\)\) \{\s*copyFileSync\(RAW_B, OUT_FILE\)/s);
  assert.match(docs, /hero-phase-b-only\.webm/);
});

import {validateCuts, validateMode, requireRun} from './recording-policy.mjs';

test('conflicting reuse modes and invalid times fail before submission', () => {
  for (const args of [['id',false,false], ['',true,false], ['id',true,true]]) {
    assert.throws(() => validateMode(...args, 100, 1, 2, 0, 1, 1));
  }
  validateMode('id',true,false,100,1,2,0,1,1);
  assert.throws(() => validateMode('',false,false,100,2,1,0,1,1));
  assert.throws(() => validateCuts(10, [[1,3],[2,4]]));
  assert.throws(() => validateCuts(10, [[NaN,3]]));
  assert.throws(() => requireRun({runId:'a',projectId:'p'}, 'b','p'));
  assert.throws(() => requireRun({runId:'a',projectId:'p'}, 'a','q'));
});

import {boundedSubmission, recordingCap, acceptedGeneration, checkBudget} from './recording-policy.mjs';

test('fresh run requires an explicit budget and keeps a stricter UI cap', () => {
  for (const value of [undefined, 'NaN', 0, 0.09, Infinity, 1001]) assert.throws(() => recordingCap(value));
  const body = {projectId:'p', executionMode:'PRODUCTION', userRequest:'make', userCostCap:1};
  assert.equal(boundedSubmission(body, 'p', 'make', 2).userCostCap, 1);
  assert.equal(boundedSubmission(body, 'p', 'make', 0.5).userCostCap, 0.5);
  assert.throws(() => boundedSubmission(body, 'q', 'make', 1));
  assert.throws(() => boundedSubmission(body, 'p', 'other', 1));
  checkBudget({userCostCapUsd:1,costEstimateHigh:1}, 1);
  for (const costEstimateHigh of [null, undefined, 2, -1, NaN]) {
    assert.throws(() => checkBudget({userCostCapUsd:1, costEstimateHigh}, 1));
  }
  assert.throws(() => checkBudget({userCostCapUsd:2,costEstimateHigh:1}, 1));
});

test('terminal run needs an accepted generation', () => {
  for (const value of [null, undefined, '', 'a'.repeat(63)]) {
    assert.throws(() => acceptedGeneration({runMode:'BUILD', acceptedWorkspaceGeneration:value}));
  }
  assert.throws(() => acceptedGeneration({runMode:'PATCH', acceptedWorkspaceGeneration:'a'.repeat(64)}));
  const hash = 'a'.repeat(64);
  assert.throws(() => acceptedGeneration({acceptedWorkspaceGeneration:hash}));
  assert.equal(acceptedGeneration({runMode:'BUILD', acceptedWorkspaceGeneration:hash}), hash);
  assert.equal(acceptedGeneration({runMode:'PATCH', evidenceWorkspaceGeneration:hash}), hash);
});
