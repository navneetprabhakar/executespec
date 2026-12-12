#!/usr/bin/env node

import {cp, mkdir, mkdtemp, readFile, rm, stat} from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {
  CampaignRepository,
  deploymentRunPath,
  verifyDeploymentRun,
  requireAvailableRoute,
  reconcileUsagePages,
  reconcileCampaignUsage,
  apiRequest,
  canonicalJson,
  freezeManifest,
  invalidateManifest,
  loadManifest,
  newManifest,
  parseArgs,
  requireConfirmation,
  runCommand,
  saveManifest,
  sha256,
  transition,
  validateRoute,
} from './lib.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const defaultStateRoot = path.join(os.homedir(), '.local', 'state', 'executespec', 'enterprise-litmus');
const {positional, values} = parseArgs(process.argv.slice(2));
const command = positional[0] ?? 'help';
const subcommand = positional[1];
const manifestPath = path.resolve(values.manifest ?? path.join(defaultStateRoot, 'current', 'manifest.json'));

function usage() {
  return `Usage:
  litmus.mjs init [--manifest PATH]
  litmus.mjs status [--manifest PATH]
  litmus.mjs preflight --confirm-live=YES
  litmus.mjs fixture create --confirm-live=YES --confirm-github-mutation=YES
  litmus.mjs fixture reconcile [--manifest PATH] [--confirm-live=YES]
  litmus.mjs fixture cleanup --confirm-live=YES --confirm-delete=OWNER/REPO
  litmus.mjs advance --to STATE --evidence-file PATH --confirm-external-operation-completed=YES
  GO-eligible COMPLETE also requires --org ORG --usage-file PATH
  litmus.mjs reconcile-usage --org ORG --hero ORDINAL --evidence-file PATH
  litmus.mjs freeze
  litmus.mjs invalidate --reason TEXT

Live mutations are never implied by init/status/advance/freeze. Project, paid provider, hero,
merge, CI-fix and deployment operations remain separately orchestrated and must record evidence
through advance; this driver will not auto-spend or auto-deploy.`;
}

async function init() {
  const provider = process.env.EXECUTESPEC_LITMUS_PROVIDER ?? 'DEEPSEEK';
  const model = process.env.EXECUTESPEC_LITMUS_MODEL ?? 'deepseek-v4-pro-native';
  validateRoute(provider, model);
  const requirement = await readFile(path.join(here, 'fixture', 'requirement.txt'), 'utf8');
  const runRequest = {
    userRequest: requirement.trim(),
    executionMode: 'PRODUCTION',
    skipApproval: false,
    tddMode: false,
    aiProvider: provider,
    modelName: model,
    requireConfirmationBeforeExpensiveContinuation: true,
    requireBenchmarkPriorForAutomaticContinuation: false,
    userCostCap: Number(process.env.EXECUTESPEC_LITMUS_COST_CAP_USD ?? 3),
  };
  const manifest = newManifest({
    provider,
    model,
    deployment: {expectedSha: process.env.EXECUTESPEC_LITMUS_DEPLOYED_SHA ?? ''},
    runRequest: {
      ...runRequest,
      requirementSha256: sha256(requirement.trim()),
      canonicalJsonSha256: sha256(canonicalJson(runRequest)),
    },
  });
  await saveManifest(manifestPath, manifest);
  process.stdout.write(`${manifestPath}\n`);
}

async function preflight() {
  requireConfirmation(values, 'confirm-live');
  const manifest = await loadManifest(manifestPath);
  if (manifest.state !== 'NEW') throw new Error('Preflight requires NEW state');
  const baseUrl = process.env.EXECUTESPEC_LITMUS_BASE_URL;
  const token = process.env.EXECUTESPEC_LITMUS_ACCESS_TOKEN;
  const expectedSha = manifest.deployment.expectedSha || process.env.EXECUTESPEC_LITMUS_DEPLOYED_SHA;
  const deployedSha = process.env.EXECUTESPEC_LITMUS_DEPLOYED_SHA;
  const runningSha = process.env.EXECUTESPEC_LITMUS_RUNNING_SHA;
  const deployWorkflowRunId = process.env.EXECUTESPEC_LITMUS_DEPLOY_WORKFLOW_RUN_ID;
  const deployWorkflowRunUrl = process.env.EXECUTESPEC_LITMUS_DEPLOY_WORKFLOW_RUN_URL;
  if (!baseUrl || !token || !expectedSha || !deployedSha || !runningSha || !deployWorkflowRunId || !deployWorkflowRunUrl) {
    throw new Error('Base URL, access token, exact deploy workflow and expected/deployed/RUNNING_SHA evidence are required');
  }
  const runPath = deploymentRunPath(deployWorkflowRunUrl, deployWorkflowRunId);
  const [health, readiness, workflow, catalog] = await Promise.all([
    apiRequest(baseUrl, null, '/actuator/health'),
    apiRequest(baseUrl, token, '/api/v3/provider-readiness'),
    fixtureCommand('gh', ['api', runPath]),
    apiRequest(baseUrl, token, '/api/models/me'),
  ]);
  if (!health.ok || !['UP', 'DEGRADED'].includes(health.body?.status)) throw new Error('Deployment health is not UP/DEGRADED');
  const route = validateRoute(manifest.route.provider, manifest.route.model);
  if (!readiness.ok || !catalog.ok) throw new Error('Account readiness unavailable');
  const row = requireAvailableRoute(route, readiness.body, catalog.body);
  const updated = transition(manifest, 'PREFLIGHTED', {
    expectedSha,
    deployedSha,
    runningSha,
    runningShaAuthority: 'DEPLOYMENT_HOST:/opt/app/RUNNING_SHA',
    health: health.body.status,
    deployWorkflowRunId,
    deployWorkflowRunUrl,
    deployConclusion: verifyDeploymentRun(JSON.parse(workflow.stdout), deployWorkflowRunUrl, deployWorkflowRunId, expectedSha),
    providerState: row.state,
    providerPolicyEvidenceId: `sha256:${sha256(canonicalJson([readiness.body, catalog.body]))}`,
    ghAuth: 'VERIFIED',
  });
  await saveManifest(manifestPath, updated, manifest);
}

async function fixtureCommand(file, args, options = {}) {
  const home = await mkdtemp(path.join(os.tmpdir(), 'litmus-home-'));
  try {
    const env = {HOME:home, PATH:process.env.PATH, GIT_CONFIG_NOSYSTEM:'1',
      GIT_TERMINAL_PROMPT:'0', XDG_CONFIG_HOME:home};
    if (file === 'gh') env.GH_CONFIG_DIR = process.env.GH_CONFIG_DIR ||
      path.join(process.env.XDG_CONFIG_HOME || path.join(os.homedir(), '.config'), 'gh');
    return await runCommand(file,args,{...options,env});
  } finally { await rm(home,{force:true,recursive:true}); }
}

async function fixtureIdentity(repo, campaign) {
  const {stdout} = await fixtureCommand('gh', ['repo','view',repo,'--json','id,nameWithOwner,description,isPrivate']);
  const remote = JSON.parse(stdout);
  if (remote.nameWithOwner !== repo || remote.isPrivate !== true || remote.description !== campaign ||
      typeof remote.id !== 'string' || !remote.id.trim())
    throw new Error('Refusing unmatched fixture repository');
  return remote.id;
}

async function observeCreation(repo, campaign) {
  const owner = process.env.EXECUTESPEC_LITMUS_GITHUB_OWNER;
  if (!owner || !/^[A-Za-z0-9][A-Za-z0-9-]*$/.test(owner) ||
      repo !== owner + '/executespec-litmus-' + campaign.toLowerCase().replace(/[^a-z0-9-]/g, '-'))
    throw new Error('Fixture owner or repository mismatch');
  const {stdout} = await fixtureCommand('gh', ['api','graphql',
    '-f','query=query($owner:String!,$name:String!){repository(owner:$owner,name:$name){id nameWithOwner isPrivate description defaultBranchRef{name target{oid}}}}',
    '-f','owner='+owner,'-f','name='+repo.split('/')[1]]);
  const result = JSON.parse(stdout);
  if (result.errors?.length) throw new Error('Fixture read failed');
  return result.data?.repository;
}

async function fixtureCreate() {
  requireConfirmation(values, 'confirm-live');
  requireConfirmation(values, 'confirm-github-mutation');
  const manifest = await loadManifest(manifestPath);
  if (manifest.state !== 'PREFLIGHTED') throw new Error('Fixture creation requires PREFLIGHTED state');
  const owner = process.env.EXECUTESPEC_LITMUS_GITHUB_OWNER;
  if (!owner || !/^[A-Za-z0-9][A-Za-z0-9-]*$/.test(owner)) throw new Error('A valid EXECUTESPEC_LITMUS_GITHUB_OWNER is required');
  const repo = `${owner}/executespec-litmus-${manifest.campaignId.toLowerCase().replace(/[^a-z0-9-]/g, '-')}`;
  const temporary = await mkdtemp(path.join(os.tmpdir(), 'executespec-litmus-fixture-'));
  try {
    await cp(path.join(here, 'fixture'), temporary, {recursive: true});
    await rm(path.join(temporary, 'requirement.txt'));
    await fixtureCommand('git', ['init', '-b', 'main'], {cwd: temporary});
    await fixtureCommand('git', ['add', '.'], {cwd: temporary});
    await fixtureCommand('git', ['-c', 'user.name=ExecuteSpec Litmus', '-c', 'user.email=litmus@invalid.example', 'commit', '-m', 'fixture: baseline'], {cwd: temporary});
    const {stdout: baseSha} = await fixtureCommand('git', ['rev-parse', 'HEAD'], {cwd: temporary});
    const updated = structuredClone(manifest);
    updated.fixture = {...updated.fixture, repoFullName: repo, visibility: 'PRIVATE', baseBranch: 'main', baseSha: baseSha.trim()};
    await saveManifest(manifestPath, transition(updated, 'FIXTURE_CREATED', {
      repoFullName: repo,
      baseBranch: 'main',
      visibility: 'PRIVATE',
      baseSha: baseSha.trim(),
    }), manifest, {operation:'create', apply:async stored => {
      if (stored.fixture.repoFullName !== repo) throw new Error('Fixture identity changed');
      await fixtureCommand('gh', ['repo', 'create', repo, '--private', '--description', manifest.campaignId, '--source', temporary, '--remote', 'origin', '--push']);
      return fixtureIdentity(repo,manifest.campaignId);
    }});
  } finally {
    await rm(temporary, {recursive: true, force: true});
  }
}

async function fixtureCleanup() {
  requireConfirmation(values, 'confirm-live');
  const manifest = await loadManifest(manifestPath);
  const repo = manifest.fixture?.repoFullName;
  if (!repo || values['confirm-delete'] !== repo) throw new Error(`Refusing delete: --confirm-delete=${repo || 'OWNER/REPO'} is required`);
  const ready = manifest.state === 'CLEANUP_REQUIRED' ? structuredClone(manifest) : transition(manifest, 'CLEANUP_REQUIRED', {
    reason: 'explicit cleanup after litmus evidence collection',
    cleanupPlanId: `github-delete:${manifest.campaignId}`,
  });
  ready.cleanup.githubDeletionRequested = {repoFullName: repo, at: new Date().toISOString()};
  ready.updatedAt = new Date().toISOString();
  await saveManifest(manifestPath, ready, manifest, {operation:'delete', apply:async (stored,intent) => {
    if (stored.fixture.repoFullName !== repo || !repo.endsWith('/executespec-litmus-' + manifest.campaignId.toLowerCase().replace(/[^a-z0-9-]/g, '-')))
      throw new Error('Fixture identity changed');
    const id = await new CampaignRepository(manifestPath).remoteIdentity(stored);
    if (await fixtureIdentity(repo,manifest.campaignId) !== id)
      throw new Error('Fixture identity changed');
    const {stdout} = await fixtureCommand('gh', ['api','graphql','-f',
      'query=mutation($id:ID!,$intent:String!){deleteRepository(input:{repositoryId:$id,clientMutationId:$intent}){clientMutationId}}',
      '-f','id='+id,'-f','intent='+intent]);
    const result=JSON.parse(stdout);
    if (result.errors?.length || result.data?.deleteRepository?.clientMutationId !== intent)
      throw new Error('Missing deletion confirmation');
    return id;
  }});
}

async function readAdvanceEvidence() {
  const evidenceFile = values['evidence-file'];
  if (evidenceFile && values.evidence) throw new Error('Use exactly one of --evidence-file or --evidence');
  if (evidenceFile) {
    return readPrivateFile(evidenceFile);
  }
  if (!values.evidence) throw new Error('--evidence-file is required (bounded non-secret --evidence is also accepted)');
  if (Buffer.byteLength(values.evidence, 'utf8') > 16_384) throw new Error('Inline --evidence exceeds the 16 KiB non-secret bound; use --evidence-file');
  if (/bearer\s|(?:ghp|github_pat|es_pat)_|api.?key|password|secret/i.test(values.evidence)) {
    throw new Error('Inline --evidence appears to contain a secret; use a sanitized 0600 evidence file');
  }
  return JSON.parse(values.evidence);
}

async function readPrivateFile(evidenceFile) {
  const file = path.resolve(evidenceFile);
  const metadata = await stat(file);
  if (!metadata.isFile() || (metadata.mode & 0o077) !== 0 || (metadata.mode & 0o600) !== 0o600) {
    throw new Error('Evidence must be a regular file with mode 0600');
  }
  return JSON.parse(await readFile(file, 'utf8'));
}

async function advance() {
  requireConfirmation(values, 'confirm-external-operation-completed');
  const manifest = await loadManifest(manifestPath);
  const next = String(values.to ?? '');
  if (!next) throw new Error('--to is required');
  const evidence = await readAdvanceEvidence();
  if (!evidence || typeof evidence !== 'object' || Array.isArray(evidence) || Object.keys(evidence).length === 0) {
    throw new Error('--evidence must be a non-empty JSON object');
  }
  const candidate = transition(manifest, next, evidence);
  if (next === 'COMPLETE' && (candidate.cleanup.audit.goEligible || values['usage-file'])) {
    if (!values['usage-file']) throw new Error('COMPLETE requires a private --usage-file');
    reconcileCampaignUsage(manifest, values.org, await readPrivateFile(values['usage-file']));
  }
  await saveManifest(manifestPath, candidate, manifest);
}

async function main() {
  if (command === 'help' || values.help) return process.stdout.write(`${usage()}\n`);
  if (command === 'init') return init();
  if (command === 'status') return process.stdout.write(`${JSON.stringify(await loadManifest(manifestPath), null, 2)}\n`);
  if (command === 'preflight') return preflight();
  if (command === 'fixture' && subcommand === 'reconcile') return new CampaignRepository(manifestPath)
    .reconcile(values['confirm-live'] === 'YES' ? observeCreation : undefined);
  if (command === 'fixture' && subcommand === 'create') return fixtureCreate();
  if (command === 'fixture' && subcommand === 'cleanup') return fixtureCleanup();
  if (command === 'reconcile-usage') {
    if (!values['evidence-file'] || !/^[1-3]$/.test(values.hero) ||
        typeof values.org !== 'string' || !values.org.trim())
      throw new Error('Usage reconciliation needs --org, --hero and a private --evidence-file');
    const manifest = await loadManifest(manifestPath);
    const hero = manifest.heroes[Number(values.hero) - 1];
    if (!hero) throw new Error('Missing verified hero');
    const result = reconcileUsagePages(await readAdvanceEvidence(), values.org, manifest.project.projectId, hero);
    return process.stdout.write(JSON.stringify(result) + '\n');
  }
  if (command === 'advance') return advance();
  if (command === 'freeze' || command === 'invalidate') {
    const current = await loadManifest(manifestPath);
    const next = command === 'freeze' ? freezeManifest(current) : invalidateManifest(current, values.reason);
    return saveManifest(manifestPath, next, current);
  }
  throw new Error(`Unknown command\n${usage()}`);
}

main().catch((error) => {
  process.stderr.write(`${error instanceof Error ? error.message : String(error)}\n`);
  process.exitCode = 1;
});
