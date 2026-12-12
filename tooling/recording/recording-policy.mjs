export function validateMode(id, skip, debug, timeout, min, max, head, up, down) {
  if (Boolean(id) !== skip || (debug && skip) || (id && !/^[a-zA-Z0-9_-]+$/.test(id))) {
    throw new Error('Provide ES_RUN_ID and ES_SKIP_PHASE_A=1 together for verdict-only reuse');
  }
  if (![timeout, min, max, head, up, down].every(Number.isFinite) ||
      timeout <= 0 || min <= 0 || max < min || head < 0 || up < 1 || down < 1) {
    throw new Error('Invalid timing or playback limits');
  }
}

export function requireRun(run, id, project) {
  if (!id || run.runId !== id || run.projectId !== project) throw new Error('Recording identity changed');
  return run;
}

export function validateCuts(duration, spans) {
  let cursor = 0;
  for (const [start, end] of spans) {
    if (![duration, start, end].every(Number.isFinite) || start < cursor || end <= start || end >= duration) {
      throw new Error('Invalid, overlapping or unordered trim');
    }
    cursor = end;
  }
  return spans;
}

export function recordingCap(value) {
  const cap = Number(value);
  if (!Number.isFinite(cap) || cap < 0.1 || cap > 1000) {
    throw new Error('Set ES_RECORDING_MAX_USD between 0.10 and 1000 for a fresh recording');
  }
  return cap;
}

export function boundedSubmission(body, project, spec, cap) {
  if (body.projectId !== project || body.executionMode !== 'PRODUCTION' ||
      body.userRequest !== spec.trim()) throw new Error('Unexpected recording submission');
  return {...body, userCostCap: Math.min(recordingCap(body.userCostCap ?? cap), recordingCap(cap))};
}

export function checkBudget(run, cap) {
  if (!Number.isFinite(run.userCostCapUsd) || run.userCostCapUsd !== cap ||
      !Number.isFinite(run.costEstimateHigh) || run.costEstimateHigh < 0 || run.costEstimateHigh > cap) {
    throw new Error('Run cap or estimated cost outside recording budget');
  }
}

export function acceptedGeneration(run) {
  if (!['BUILD', 'PATCH'].includes(run.runMode)) throw new Error('Unknown recording mode');
  const value = run.runMode === 'PATCH' ? run.evidenceWorkspaceGeneration : run.acceptedWorkspaceGeneration;
  if (typeof value !== 'string' || !/^[0-9a-f]{64}$/.test(value)) throw new Error('No accepted generation');
  return value;
}
