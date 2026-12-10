import {useSessionGeneration} from '@/hooks/useSessionGeneration';
import {useEffect, useMemo, useRef, useState} from 'react';
import {Link, useNavigate, useParams} from 'react-router-dom';
import {
  Archive,
  ArchiveRestore,
  ArrowUpFromLine,
  ChevronDown,
  Cloud,
  Download,
  ExternalLink,
  GitFork,
  MoreHorizontal,
  Pause,
  Play,
  RotateCw,
  Share2,
  Trash2,
  Undo2,
  X,
} from 'lucide-react';
import {PrCommentInbox} from '@/signal/components/PrCommentInbox';
import {RunPrCiPanel} from '@/ide/PrCiWebhook';
import {humanStatusReason, providerLabel} from '@/signal/lib/runUtils';
import {RunTimeline} from '@/ide/RunTimeline';
import {RunTechnicalDetails} from '@/ide/RunTechnicalDetails';
import {LoadError} from '@/ide/LoadError';
import {toLoadFailure, type LoadFailure} from '@/lib/loadState';
import IdeRunScreens from '@/ide/IdeRunScreens';
import Crumbs from '@/ide/Crumbs';
import {useDocumentTitle} from '@/hooks/useDocumentTitle';
import {Markdown} from '@/signal/components/Markdown';
import {ConfirmModal} from '@/signal/components/Modal';
import * as api from '@/lib/api';
import {executeRunMutation} from '@/lib/runMutationAttempt';
import {
  normalizeUiProvider,
  UI_PROVIDER_USAGE,
  uiSlashHelp,
  uiSlashSuggestions,
  uiSlashUsage,
} from '@/lib/uiSlash';
import {agentTurnToRunChatMessages} from '@/ide/agentChatHistory';
import {selectScopedAgentSession, webAgentSessionRequest} from '@/ide/agentSession';
import {streamWebAgentChatReply} from '@/ide/agentChatStream';
import {
  attemptSummary,
  costReconciliation,
  knownCallCost,
  phaseCostRows,
  stepCallsView,
} from '@/ide/runCostLedger';
import {providerIsDispatchable} from '@/ide/providerReadiness';
import {useProviderReadiness} from '@/ide/useProviderReadiness';
import {retryRunSameRoute, retryRunWithProvider} from '@/ide/providerRetry';
import {useAuthStore, selectIsSuperAdmin} from '@/stores/useAuthStore';
import {
  IdeBadge,
  IdeCodeViewer,
  IdeFileTree,
  IdeLoader,
  FileIcon,
  ResizeHandle,
  hunkRevertRequest,
  type DiffLine,
} from '@/ide/IdeKit';
import {ScoreBadge} from '@/ide/ScoreBadge';
import {
  authoritativeProductFileCount,
  confidenceColor,
  continuationApprovalCandidate,
  continuationApprovalReason,
  countProducedWorkspaceFiles,
  customerContinuationSummary,
  customerLimitSummary,
  customerStepSummary,
  currentValidationReport,
  buildEvidenceSummary,
  customerStepStatusLabel,
  customerStepTitle,
  creditsReservedDisplay,
  evidenceKind,
  emptyCodeTabMessage,
  fileCountSummary,
  fmtDur,
  goalDecisionHelp,
  goalDecisionLabel,
  goalEvidenceKind,
  goalEvidenceLabel,
  goalProofKind,
  goalProofLabel,
  independentProofGapNotice,
  reportModelDisplay,
  hasRunCostEvidence,
  isNoisyLogEvent,
  isFailedTerminalStatus,
  lineDiff,
  logIcon,
  logLabel,
  logMeta,
  logMessage,
  missingValidationReportExplanation,
  missingScoreExplanation,
  modelRankingCandidateLabel,
  modelRankingCandidateMetrics,
  modelRankingDetails,
  modelRankingLabel,
  num,
  latestContinuationAction,
  correctionEvidenceHistory,
  correctionEvidenceInvalidationLabel,
  reportPipelineLabel,
  reviewerSignal,
  publicationTrustFacts,
  runSurfaceDestination,
  runArtifactActionAvailability,
  friendlyAiFailureMessage,
  runChatResponseContent,
  runPhaseDiagnosis,
  SEV,
  shouldUseRunEvidenceChat,
  shouldShowModelRanking,
  headerStatusNoteFor,
  isTestExecutionTerminal,
  recoveryCardTitleFor,
  splitActionLabel,
  TEST_EXECUTION_MAX_POLLS,
  TEST_EXECUTION_POLL_INTERVAL_MS,
  TABS,
  TAB_LABEL,
  testRerunState,
  taskBudgetFacts,
  taskGoalLine,
  terminalFailureEvidence,
  terminalOutcomePrimaryAction,
  testEvidenceSummary,
  timelineTiming,
  testResultSummary,
  type Tab,
  type CorrectionEvidenceAction,
  toLines,
  usd,
  verdictFor,
} from '@/ide/runResultUtils';

function Kv({k, v}: {k: string; v: React.ReactNode}) {
  return (
    <div className='ide-kv'>
      <span>{k}</span>
      <span>{v}</span>
    </div>
  );
}

function correctionSnapshotValue(
  snapshot: NonNullable<CorrectionEvidenceAction['validationDelta']>['before'],
  key: 'build' | 'tests' | 'workflow' | 'reviewer' | 'contracts' | 'score',
): string {
  if (!snapshot) return 'unavailable';
  if (key === 'build') return snapshot.build?.verdict || 'UNKNOWN';
  if (key === 'tests') {
    const tests = snapshot.tests;
    return tests
      ? `${tests.verdict || 'UNKNOWN'}${tests.total != null ? ` · ${tests.passed ?? 0}/${tests.total}` : ''}${
          tests.executionVerified === true ? ' · execution verified' : ''
        }`
      : 'UNKNOWN';
  }
  if (key === 'workflow') return snapshot.workflow?.status || 'UNKNOWN';
  if (key === 'reviewer') return snapshot.reviewer?.verdict || 'UNKNOWN';
  if (key === 'contracts') return snapshot.contracts?.status || 'UNKNOWN';
  return snapshot.score?.verifiedScore == null
    ? 'unavailable'
    : `${snapshot.score.verifiedScore}/100`;
}

function CorrectionEvidenceCard({
  action,
  taskTitle,
  ordinal,
  total,
}: {
  action: CorrectionEvidenceAction;
  taskTitle: string;
  ordinal: number;
  total: number;
}) {
  const status = (action.status || action.code || 'RECORDED').toUpperCase();
  const failed = ['REJECTED', 'ROLLED_BACK', 'FAILED'].includes(status);
  const delta = action.validationDelta;
  const rows = [
    ['Build', 'build'],
    ['Tests', 'tests'],
    ['Workflow/config', 'workflow'],
    ['Protected contracts', 'contracts'],
    ['Reviewer', 'reviewer'],
    ['Verified score', 'score'],
  ] as const;
  const patch = action.unifiedPatch?.trim();
  const patchMeta = action.patchMetadata;
  return (
    <div className='ide-card' style={{marginTop: 14}} data-testid='correction-evidence-card'>
      <div style={{display: 'flex', alignItems: 'center', gap: 8, flexWrap: 'wrap'}}>
        <div className='ide-h2' style={{margin: 0}}>
          Correction transaction {ordinal}/{total}
        </div>
        <IdeBadge kind={failed ? 'bad' : status === 'ACCEPTED' ? 'ok' : 'warn'}>{status}</IdeBadge>
        {action.code && <span className='ide-mono'>{action.code}</span>}
      </div>
      <div style={{marginTop: 6, color: 'var(--ide-fg-muted)', fontSize: 'var(--ide-t-caption)'}}>
        Durable task/action order · {taskTitle || 'Untitled task'}
      </div>
      {action.reason && (
        <p style={{margin: '10px 0', color: 'var(--ide-fg-muted)'}}>{action.reason}</p>
      )}
      <Kv
        k='Checkpoint'
        v={`${action.beforeWorkspaceGeneration?.slice(0, 12) || 'unknown'} → ${
          action.afterWorkspaceGeneration?.slice(0, 12) || 'unknown'
        }`}
      />
      <Kv
        k='Invalidated evidence'
        v={correctionEvidenceInvalidationLabel(action.evidenceInvalidated)}
      />
      <Kv
        k='Regenerated validation'
        v={action.validationRegenerated === true ? 'Yes' : 'No fresh validation report recorded'}
      />
      <Kv
        k='Changed files'
        v={action.changedFiles?.length ? action.changedFiles.join(', ') : 'Unavailable'}
      />
      {delta && (
        <div style={{marginTop: 14}}>
          <div style={{fontWeight: 600, marginBottom: 8}}>Validation delta</div>
          <div style={{display: 'grid', gap: 6}}>
            {rows.map(([label, key]) => (
              <div
                key={key}
                style={{
                  display: 'grid',
                  gridTemplateColumns: '150px 1fr',
                  gap: 10,
                  fontSize: 'var(--ide-t-caption)',
                }}
              >
                <span style={{color: 'var(--ide-fg-muted)'}}>{label}</span>
                <span className='ide-mono'>
                  {correctionSnapshotValue(delta.before, key)} →{' '}
                  {correctionSnapshotValue(delta.after, key)}
                </span>
              </div>
            ))}
          </div>
        </div>
      )}
      <details style={{marginTop: 14}}>
        <summary style={{cursor: 'pointer', fontWeight: 600}}>
          Correction diff{action.diffDigest ? ` · ${action.diffDigest.slice(0, 12)}` : ''}
        </summary>
        <div
          style={{margin: '8px 0', color: 'var(--ide-fg-muted)', fontSize: 'var(--ide-t-caption)'}}
        >
          {patchMeta
            ? `${patchMeta.capturedBytes ?? 0}/${patchMeta.fullBytes ?? 0} bytes captured${
                patchMeta.truncated ? ' · truncated' : ''
              }${patchMeta.redacted ? ' · sensitive paths redacted' : ''}`
            : 'Patch metadata unavailable'}
        </div>
        {patch ? (
          <pre
            className='ide-mono'
            style={{
              whiteSpace: 'pre-wrap',
              overflowWrap: 'anywhere',
              maxHeight: 420,
              overflow: 'auto',
            }}
          >
            {patch}
          </pre>
        ) : (
          <div style={{color: 'var(--ide-fg-muted)', fontSize: 'var(--ide-t-caption)'}}>
            Patch content unavailable for this historical correction.
          </div>
        )}
      </details>
    </div>
  );
}

export default function IdeRunResult() {
  const params = useParams();
  const generation = useSessionGeneration();
  const runId = params.runId || params.runShort || '';
  return <ScopedRunResult key={`${generation}:${runId}`} runId={runId} />;
}

function ScopedRunResult({runId}: {runId: string}) {
  const scopeActive = useRef(false);
  useEffect(() => {
    scopeActive.current = true;
    return () => {
      scopeActive.current = false;
    };
  }, []);
  const routerNavigate = useNavigate();
  const navigate = (to: string, options?: {replace?: boolean}) => {
    if (scopeActive.current) routerNavigate(to, options);
  };
  const isSuperAdmin = useAuthStore(selectIsSuperAdmin);
  const providerReadiness = useProviderReadiness();
  const [run, setRun] = useState<api.RunDetail | null>(null);
  const [costEvidence, setCostEvidence] = useState<api.RunCostEvidence | null>(null);
  const [storedReport, setReport] = useState<api.ValidationReportData | null>(null);
  const [publication, setPublication] = useState<api.PublicationEligibility | null>(null);
  const report = currentValidationReport(storedReport, publication?.currentWorkspaceGeneration);
  const [publicationFailure, setPublicationFailure] = useState<LoadFailure | null>(null);
  // The validation report is produced after the executor's task-boundary decision and can carry
  // stronger final proof. Prefer it so Steps does not keep saying "Keep working" while Evidence
  // already says the completed run is proven.
  const effectiveRunGoal =
    storedReport && !report ? null : (report?.runGoalDecision ?? run?.runGoalDoneness);
  const goalProofReferences = report?.goalProofReferences ?? [];
  // D4 — the run-detail surfaces below all render affirmative absence claims
  // ("No evidence report.", "No files", "No timeline data yet.", and the
  // fabricated "patch and benchmark runs aren't scored" explanation). Track the
  // failure separately so a fetch error can never masquerade as one of them.
  const [reportFailure, setReportFailure] = useState<LoadFailure | null>(null);
  const [filesFailure, setFilesFailure] = useState<LoadFailure | null>(null);
  const [timelineFailure, setTimelineFailure] = useState<LoadFailure | null>(null);
  const [tests, setTests] = useState<api.TestReportData | null>(null);
  // D4 — a failed read here rendered "No test report yet." and disabled the
  // Re-run button with "No generated code or test plan is available to re-run".
  const [testsFailure, setTestsFailure] = useState<LoadFailure | null>(null);
  const [costEvidenceFailure, setCostEvidenceFailure] = useState<LoadFailure | null>(null);
  // RR-1552 — separates "the ledger was withheld from this reader" from "this run made no
  // provider calls"; both used to render as the latter.
  const stepCalls = useMemo(() => stepCallsView(costEvidence), [costEvidence]);
  const [testPlan, setTestPlan] = useState<api.TestPlanData | null>(null);
  const [testRunPending, setTestRunPending] = useState(false);
  const [files, setFiles] = useState<string[]>([]);
  const [producedWorkspaceFileCount, setProducedWorkspaceFileCount] = useState(0);
  const [openFiles, setOpenFiles] = useState<string[]>([]);
  const [activeFile, setActiveFile] = useState<string | null>(null);
  // RR-767 — a cache entry is either loaded source (`content`/`diff`) or an
  // explicit `failure`. A failed read must NOT be stored as diagnostic prose in
  // `content`, which the code viewer would render indistinguishably from real
  // workspace source (copyable, reviewable, revertable).
  const [cache, setCache] = useState<
    Record<string, {content: string; diff: DiffLine[] | null; failure?: LoadFailure}>
  >({});
  const [filesWidth, setFilesWidth] = useState(240);
  const [tab, setTab] = useState<Tab>('Overview');
  const [tabMenuOpen, setTabMenuOpen] = useState(false);
  const [msg, setMsg] = useState('');
  const [busy, setBusy] = useState('');
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<'not-found' | 'forbidden' | 'error' | null>(null);
  // Single confirm-modal slot — multiple destructive actions on this page
  // (delete run / deploy / stop preview / mark-test-invalid) drive it via a
  // discriminated payload that carries the action to run on confirm.
  const [confirm, storeConfirm] = useState<{
    generation: number;
    title: string;
    body: string;
    confirmLabel: string;
    danger?: boolean;
    onConfirm: () => void | Promise<void>;
  } | null>(null);
  function setConfirm(value: Omit<NonNullable<typeof confirm>, 'generation'> | null) {
    storeConfirm(value ? {...value, generation: loadGen.current} : null);
  }
  // RR-763 — a one-shot pending latch so a confirmation dialog cannot fire its
  // (paid / destructive) callback twice while the first is still in flight. The
  // ref decides synchronously; the state drives the disabled/'…' rendering.
  const [confirmBusy, setConfirmBusy] = useState(false);
  const confirmBusyRef = useRef(false);
  // RR-768 — the single in-flight exclusive run-lifecycle op. A second conflicting
  // mutation is refused while this is set, and the shared busy label is cleared
  // only by the op that still owns it (no last-writer-wins clobber).
  const exclusiveBusyRef = useRef<string | null>(null);
  // RES-1 — run-management overflow menu (Fork / Archive / Delete).
  const [moreOpen, setMoreOpen] = useState(false);
  // Timeline + Chat — IDE parity with Signal ResultPage.
  const [timeline, setTimeline] = useState<api.TimelineData | null>(null);
  const [chat, setChat] = useState<api.RunChatMessage[] | null>(null);
  // RR-766 — a failed history read is not an empty conversation. Track it so the
  // panel shows a retryable error instead of a false "No messages yet".
  const [chatFailure, setChatFailure] = useState<LoadFailure | null>(null);
  const [runAgentSessionId, setRunAgentSessionId] = useState<string | null>(null);
  const [chatInput, setChatInput] = useState('');
  const [chatBusy, setChatBusy] = useState(false);
  const chatEndRef = useRef<HTMLDivElement | null>(null);
  // Preview lifecycle — status / logs / iframe embed once a preview is live.
  const [preview, setPreview] = useState<api.LocalPreviewStatus | null>(null);
  const [previewLogs, setPreviewLogs] = useState<string[] | null>(null);
  const [previewStarted, setPreviewStarted] = useState(false);
  const [previewEpoch, setPreviewEpoch] = useState(0);
  // RL-2026-05-046 — Logs tab: the run's live-log events (persisted SSE replay, 24h).
  const [eventLog, setEventLog] = useState<api.RunLogEvent[] | null>(null);
  const [eventReplay, setEventReplay] = useState<api.RunReplayLog | null>(null);

  async function loadEventLog() {
    const gen = loadGen.current;
    const replay = await api.getRunEventLog(runId);
    if (!scopeActive.current || gen !== loadGen.current) return;
    setEventReplay(replay);
    setEventLog(replay.events);
  }

  // RR-757 — the [runId] load effect launches run/report/files requests. Without a request
  // generation it can commit run A's response under run B's URL after navigation or out-of-order
  // completion — an evidence-integrity issue that can also surface stale data across project
  // contexts. `loadGen` is bumped per load; every commit checks it, and openFile() captures it too.
  const loadGen = useRef(0);
  const [evidenceEpoch, setEvidenceEpoch] = useState(0);

  // D4 — extracted so the Overview and Evidence failure states can offer Retry.
  function reloadReport() {
    if (!runId) return;
    const gen = loadGen.current;
    api
      .getValidationReport(runId)
      .then((r) => {
        if (gen !== loadGen.current) return;
        setReport(r);
        setReportFailure(null);
      })
      .catch((e: unknown) => {
        if (gen !== loadGen.current) return;
        setReportFailure(toLoadFailure(e));
      });
  }

  function reloadPublicationEligibility() {
    if (!runId) return;
    const gen = loadGen.current;
    api
      .getPublicationEligibility(runId)
      .then((result) => {
        if (gen !== loadGen.current) return;
        setPublication(result);
        setPublicationFailure(null);
      })
      .catch((e: unknown) => {
        if (gen !== loadGen.current) return;
        setPublication(null);
        setPublicationFailure(toLoadFailure(e));
      });
  }

  useEffect(() => {
    if (!runId) return;
    const gen = ++loadGen.current;
    // Reset run-scoped state synchronously so the previous run's data is never shown under the new
    // URL while requests are in flight (RR-757). This includes lazy tab data and the selected tab:
    // React keeps this component mounted when /result/:runId changes, so retaining either would
    // render evidence from run A under run B until the user manually changed tabs.
    setTab('Overview');
    setTabMenuOpen(false);
    setRun(null);
    setCostEvidence(null);
    setCostEvidenceFailure(null);
    setReport(null);
    setReportFailure(null);
    setPublication(null);
    setPublicationFailure(null);
    setTests(null);
    setTestsFailure(null);
    setTestPlan(null);
    setFiles([]);
    setProducedWorkspaceFileCount(0);
    setFilesFailure(null);
    setOpenFiles([]);
    setActiveFile(null);
    setCache({});
    setTimeline(null);
    setTimelineFailure(null);
    setChat(null);
    setChatFailure(null);
    setRunAgentSessionId(null);
    setChatInput('');
    setEventLog(null);
    setEventReplay(null);
    setPreview(null);
    setPreviewLogs(null);
    setPreviewStarted(false);
    setMsg('');
    setBusy('');
    setLoadError(null);
    setLoading(true);
    api
      .getRun(runId)
      .then((r) => {
        if (gen !== loadGen.current) return;
        setRun(r);
      })
      .catch((e: unknown) => {
        if (gen !== loadGen.current) return;
        const status = typeof e === 'object' && e ? Number((e as {status?: number}).status) : 0;
        setLoadError(status === 404 ? 'not-found' : status === 403 ? 'forbidden' : 'error');
      })
      .finally(() => {
        if (gen === loadGen.current) setLoading(false);
      });
    if (!scopeActive.current || gen !== loadGen.current) return;
    reloadReport();
    reloadPublicationEligibility();
    api
      .getFilesWithStatus(runId)
      .then((entries) => {
        if (gen !== loadGen.current) return;
        const f = entries.map((entry) => entry.path);
        setFiles(f);
        setProducedWorkspaceFileCount(countProducedWorkspaceFiles(entries));
        setFilesFailure(null);
        if (f.length) openFile(f[0]);
      })
      .catch((e: unknown) => {
        if (gen !== loadGen.current) return;
        setFilesFailure(toLoadFailure(e));
      });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [runId]);

  // BUG-FIX (2026-05-29, founder reports #1 + #3) — the result page is the TERMINAL
  // run surface; it never offered an Approve action, so a run opened here at the plan
  // gate (e.g. from a stale link / notification) showed Pause but no way to approve.
  // And an actively-running run opened here showed the empty terminal chrome instead
  // of the live console ("two different views for the same run"). Fix both by routing
  // a non-terminal run to its correct surface as soon as we know its status:
  //   AWAITING_APPROVAL → /plan/:id  (IdePlan owns the tested approve/cancel/revise gate)
  //   actively running  → /live/:id  (IdeLive owns the SSE console; it auto-returns here on terminal)
  // PAUSED + every terminal status stay here (the result page owns resume + the full detail).
  useEffect(() => {
    if (!runId || !run) return;
    const destination = runSurfaceDestination(run.status);
    if (destination === 'plan') {
      navigate(`/plan/${runId}`, {replace: true});
    } else if (destination === 'live') {
      navigate(`/live/${runId}`, {replace: true});
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [run?.status, runId]);

  useEffect(() => {
    if (!runId) return;
    let active = true;
    const gen = loadGen.current;
    const current = () => active && scopeActive.current && gen === loadGen.current;
    if (tab === 'Tests' && !tests)
      api
        .getTestReport(runId)
        .then((t) => {
          if (!current()) return;
          setTests(t);
          setTestsFailure(null);
        })
        .catch((e: unknown) => {
          if (current()) setTestsFailure(toLoadFailure(e));
        });
    if (tab === 'Tests' && !testPlan)
      api
        .getTestPlan(runId)
        .then((plan) => {
          if (current()) setTestPlan(plan);
        })
        .catch(() => {
          if (current()) setTestPlan(null);
        });
    if (tab === 'Timeline' && !timeline)
      api
        .getTimeline(runId)
        .then((t) => {
          if (!current()) return;
          setTimeline(t);
          setTimelineFailure(null);
        })
        .catch((e: unknown) => {
          if (current()) setTimelineFailure(toLoadFailure(e));
        });
    if (tab === 'Logs' && !eventLog)
      void loadEventLog().catch(() => {
        if (!current()) return;
        setEventReplay({
          events: [],
          available: false,
          reason: 'STORE_UNAVAILABLE',
          retainedUntil: null,
          lastEventId: null,
          truncated: false,
        });
        setEventLog([]);
      });
    if (tab === 'Cost' && !costEvidence)
      api
        .getLiveCost(runId)
        .then((c) => {
          if (!current()) return;
          setCostEvidence(c);
          setCostEvidenceFailure(null);
        })
        .catch((e: unknown) => {
          if (current()) setCostEvidenceFailure(toLoadFailure(e));
        });
    // RR-766 — do not re-fire the load when the last attempt failed (chat stays
    // null on failure); the Retry button owns the re-attempt.
    if (tab === 'Chat' && !chat && !chatFailure) void loadRunChat();
    return () => {
      active = false;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [tab, evidenceEpoch]);

  // Manual test execution is accepted asynchronously. Reconcile the report
  // and plan until the backend marks the plan terminal, so the Tests tab does
  // not remain stuck at the pre-execution 0/0 snapshot. The bound prevents a
  // broken preview/runner from creating an unbounded request loop.
  useEffect(() => {
    if (!runId || !testRunPending) return;
    let cancelled = false;
    let polls = 0;
    let timer: ReturnType<typeof setTimeout> | null = null;

    const poll = async () => {
      polls += 1;
      // RR-758 — a single rejected read used to escape as an unhandled rejection
      // that never scheduled another timer and never cleared `testRunPending`,
      // leaving a permanent "Tests running" banner + disabled rerun. Handle the
      // failure: keep polling within the budget, then terminate into an explicit
      // recoverable failure state rather than spinning forever.
      let nextTests: Awaited<ReturnType<typeof api.getTestReport>> | null = null;
      let nextPlan: Awaited<ReturnType<typeof api.getTestPlan>> | null = null;
      try {
        [nextTests, nextPlan] = await Promise.all([
          api.getTestReport(runId),
          api.getTestPlan(runId),
        ]);
      } catch (e: unknown) {
        if (cancelled) return;
        if (polls >= TEST_EXECUTION_MAX_POLLS) {
          setTestRunPending(false);
          setTestsFailure(toLoadFailure(e));
          return;
        }
        timer = setTimeout(poll, TEST_EXECUTION_POLL_INTERVAL_MS);
        return;
      }
      if (cancelled) return;
      if (nextTests) setTests(nextTests);
      if (nextPlan) setTestPlan(nextPlan);
      // A recovered poll clears any earlier failure so a stale error cannot keep
      // hiding a now-successful result.
      setTestsFailure(null);

      const status = nextTests?.status || nextPlan?.status;
      if (isTestExecutionTerminal(status)) {
        setTestRunPending(false);
        setMsg(
          status?.toUpperCase() === 'FAILED'
            ? 'Test run failed. Review the test errors below.'
            : 'Test run complete — results refreshed.',
        );
        return;
      }
      if (polls >= TEST_EXECUTION_MAX_POLLS) {
        setTestRunPending(false);
        setMsg('Test run is still processing. Refresh Tests later to see the final report.');
        return;
      }
      timer = setTimeout(poll, TEST_EXECUTION_POLL_INTERVAL_MS);
    };

    void poll();
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [runId, testRunPending]);

  useEffect(() => {
    if (!runId || eventLog) return;
    const s = (run?.status || '').toUpperCase();
    if (!['REVIEWING', 'VALIDATING', 'GENERATING_REPORT', 'REPORTING'].includes(s)) return;
    const generation = loadGen.current;
    let active = true;
    void api
      .getRunEventLog(runId)
      .then((replay) => {
        if (!active || generation !== loadGen.current) return;
        setEventReplay(replay);
        setEventLog(replay.events);
      })
      // D4: this used to fall through to "No activity is retained for this
      // run." The honest STORE_UNAVAILABLE branch already exists two effects
      // up; route the failure into it instead of inventing a retention claim.
      .catch(() => {
        if (!active || generation !== loadGen.current) return;
        setEventReplay({
          events: [],
          available: false,
          reason: 'STORE_UNAVAILABLE',
          retainedUntil: null,
          lastEventId: null,
          truncated: false,
        });
        setEventLog([]);
      });
    return () => {
      active = false;
    };
  }, [eventLog, run?.status, runId, evidenceEpoch]);

  // Keep the chat thread pinned to the newest message — but only when the user
  // is already near the bottom (RES-8: don't yank the view while they're
  // reading history).
  useEffect(() => {
    if (tab !== 'Chat') return;
    const box = chatEndRef.current?.parentElement;
    if (!box) return;
    const nearBottom = box.scrollHeight - box.scrollTop - box.clientHeight < 160;
    if (nearBottom) box.scrollTop = box.scrollHeight;
  }, [tab, chat, chatBusy]);

  // Preview status poll — once a preview has been started, poll status + logs
  // while the lifecycle is non-terminal (IDLE → BUILDING → … → RUNNING/FAILED).
  useEffect(() => {
    if (!runId || !previewStarted) return;
    let cancelled = false;
    let timer: ReturnType<typeof setTimeout> | null = null;
    const TERMINAL = ['RUNNING', 'FAILED', 'STOPPED', 'TIMED_OUT', 'IDLE'];
    const tick = async () => {
      try {
        const s = await api.getPreviewStatus(runId);
        if (cancelled) return;
        setPreview(s);
        api
          .getPreviewLogs(runId, 200)
          .then((l) => !cancelled && setPreviewLogs(l.lines || []))
          .catch(() => {});
        if (!TERMINAL.includes(s.status)) timer = setTimeout(tick, 3000);
      } catch {
        if (!cancelled) timer = setTimeout(tick, 5000);
      }
    };
    void tick();
    return () => {
      cancelled = true;
      if (timer) clearTimeout(timer);
    };
  }, [runId, previewStarted, previewEpoch]);

  async function openFile(path: string, force = false) {
    if (!scopeActive.current) return;
    setActiveFile(path);
    setOpenFiles((o) => (o.includes(path) ? o : [...o, path]));
    if (!force && cache[path]) return;
    const gen = loadGen.current; // RR-757: discard reads that resolve after a run change.
    try {
      const d = await api.getFileDiff(runId, path);
      if (gen !== loadGen.current) return;
      // ADDED → every head line is an addition. MODIFIED → real LCS diff over
      // base (old) + head (new). UNCHANGED/other → no diff toggle.
      let diff: DiffLine[] | null = null;
      if (d.status === 'ADDED') {
        diff = toLines(d.head || '').map((t) => ({sign: '+' as const, text: t}));
      } else if (d.status === 'MODIFIED' && (d.base || d.head)) {
        diff = lineDiff(d.base || '', d.head || '');
      }
      setCache((c) => ({...c, [path]: {content: d.head ?? '', diff}}));
    } catch {
      if (!scopeActive.current || gen !== loadGen.current) return;
      try {
        const content = await api.getFile(runId, path);
        if (gen !== loadGen.current) return;
        setCache((c) => ({...c, [path]: {content, diff: null}}));
      } catch (e: unknown) {
        if (gen !== loadGen.current) return;
        // RR-767 — record a typed failure, not fabricated source content.
        setCache((c) => ({...c, [path]: {content: '', diff: null, failure: toLoadFailure(e)}}));
      }
    }
  }

  // RR-767 — drop a failed entry and re-read the file for the Retry button.
  function retryOpenFile(path: string) {
    setCache((c) => {
      const next = {...c};
      delete next[path];
      return next;
    });
    void openFile(path, true);
  }
  function closeFile(path: string, e?: React.MouseEvent) {
    e?.stopPropagation();
    setOpenFiles((o) => {
      const next = o.filter((f) => f !== path);
      if (activeFile === path) setActiveFile(next[next.length - 1] ?? null);
      return next;
    });
  }

  // RR-764 — reconcile the authoritative run + report (+ visible tests) after a
  // mutation settles, so controls do not stay enabled against stale status and
  // invalidated tests/scores reflect the new state without a full reload.
  async function reloadRun() {
    if (!runId || !scopeActive.current) return;
    const gen = ++loadGen.current;
    setConfirm(null);
    setCache({});
    setFiles([]);
    setOpenFiles([]);
    setActiveFile(null);
    setProducedWorkspaceFileCount(0);
    setReport(null);
    setPublication(null);
    setTests(null);
    setTestPlan(null);
    setTestRunPending(false);
    setCostEvidence(null);
    setTimeline(null);
    setEventLog(null);
    setEvidenceEpoch((epoch) => epoch + 1);
    try {
      const r = await api.getRun(runId);
      if (scopeActive.current && gen === loadGen.current) setRun(r);
    } catch {
      // Preserve the last-known run status; refreshed evidence remains unavailable.
    }
    if (!scopeActive.current || gen !== loadGen.current) return;
    reloadReport();
    reloadPublicationEligibility();
    try {
      const entries = await api.getFilesWithStatus(runId);
      if (!scopeActive.current || gen !== loadGen.current) return;
      const paths = entries.map((entry) => entry.path);
      setFiles(paths);
      setProducedWorkspaceFileCount(countProducedWorkspaceFiles(entries));
      setFilesFailure(null);
      if (paths.length) void openFile(paths[0], true);
    } catch (error) {
      if (scopeActive.current && gen === loadGen.current) setFilesFailure(toLoadFailure(error));
    }
  }

  // RR-768 — downloads are independent and non-conflicting; every other op is a
  // run-lifecycle mutation that must be serialized against the others.
  function isExclusiveAction(name: string): boolean {
    return name !== 'pdf' && name !== 'pdf2' && name !== 'code' && name !== 'share';
  }

  async function action(
    name: string,
    fn: () => Promise<unknown>,
    ok: (r: unknown) => string,
    settle?: () => void | Promise<void>,
  ) {
    if (!scopeActive.current) return;
    const exclusive = isExclusiveAction(name);
    // RR-768 — refuse a second conflicting mutation while one is already running.
    if (exclusive && exclusiveBusyRef.current) return;
    if (exclusive) exclusiveBusyRef.current = name;
    setBusy(name);
    setMsg('');
    try {
      const r = await fn();
      if (!scopeActive.current) return;
      setMsg(ok(r));
      // RR-764 — settle the affected resources on success.
      if (settle) await settle();
    } catch (e: unknown) {
      setMsg(e instanceof Error ? e.message : 'Failed.');
    } finally {
      if (exclusive) exclusiveBusyRef.current = null;
      // RR-768 — clear the label only if this op still owns it.
      setBusy((prev) => (prev === name ? '' : prev));
    }
  }

  // RR-762 — human label for the SCM provider that opened the PR; falls back to the neutral "SCM".
  function scmProviderLabel(provider?: string | null): string {
    switch ((provider || '').toUpperCase()) {
      case 'GITHUB':
        return 'GitHub';
      case 'BITBUCKET':
        return 'Bitbucket';
      default:
        return 'SCM';
    }
  }

  // RR-897 — /push-scm returns HTTP 200 for logical FAILED / NO_CONFIGURATION / PARTIAL / NO_CHANGES
  // outcomes, so an unconditional "Pushed — PR opening." success message hid missing credentials, an
  // empty diff, total failure and partial multi-repo failure. Map the logical status to honest copy;
  // only a real success claims a PR is opening.
  function pushOutcomeMessage(r: unknown): string {
    const res = (r ?? {}) as {
      status?: string;
      repoUrl?: string;
      prUrl?: string;
      message?: string;
      code?: string;
      blockingGate?: string | null;
      publicationEligible?: boolean;
      retryable?: boolean;
      retryGuidance?: string;
      remediation?: string | null;
    };
    const status = (res.status || '').toUpperCase();
    const eligibility = res.publicationEligible === false ? 'Publication ineligible' : undefined;
    const retry =
      res.retryable === false && status === 'FAILED' ? 'Direct retry disabled' : undefined;
    const guidance = res.remediation || res.retryGuidance;
    const diagnostic = [eligibility, retry, res.blockingGate, res.code, res.message, guidance]
      .filter(Boolean)
      .join(' · ');
    switch (status) {
      case 'SUCCESS':
      case 'OK':
      case 'PUSHED':
        return res.prUrl ? `Pushed — PR opening at ${res.prUrl}` : 'Pushed successfully.';
      case 'NO_CHANGES':
        return diagnostic || 'Nothing to push — the workspace has no changes.';
      case 'NO_CONFIGURATION':
        return (
          diagnostic ||
          'No repository provider is configured for this run — connect one under Integrations first.'
        );
      case 'PARTIAL':
        return (
          diagnostic ||
          'Partial push — some repositories failed. Check the PR tab for per-repo status.'
        );
      case 'FAILED':
        return diagnostic || 'Push failed — no pull request was opened.';
      default:
        return diagnostic || (status ? `Push result: ${status}` : 'Push complete.');
    }
  }

  async function rerunTests() {
    if (!runId || testRunPending) return;
    await action(
      'runtests',
      () => api.runTests(runId),
      () => {
        setTestRunPending(true);
        return 'Test run queued — waiting for results…';
      },
    );
  }
  function tryProvider(p: string) {
    if (!run) return;
    action(
      'reprovider',
      () =>
        executeRunMutation(`fork:provider:${runId}`, {aiProvider: p}, (idempotencyKey) =>
          retryRunWithProvider(api.forkRun, runId, p, idempotencyKey),
        ),
      (r) => {
        const id = (r as {runId?: string})?.runId;
        if (id) navigate(`/live/${id}`);
        return 'Re-run started.';
      },
    );
  }

  function trySameRoute() {
    if (!run) return;
    action(
      'reroute-same',
      () =>
        executeRunMutation(`fork:same-route:${runId}`, {}, (idempotencyKey) =>
          retryRunSameRoute(api.forkRun, runId, idempotencyKey),
        ),
      (r) => {
        const id = (r as {runId?: string})?.runId;
        if (id) navigate(`/live/${id}`);
        return 'Re-run started on the same route.';
      },
    );
  }

  function requestHunkRevert(filePath: string, diff: DiffLine[], hunkIndex: number) {
    if (!runId || !diff.length || !run) return;
    const request = hunkRevertRequest(filePath, diff, hunkIndex);
    if (!request) return;
    setConfirm({
      title: `Prepare revert for hunk ${hunkIndex + 1}`,
      body: 'This creates a fresh forked run containing only the requested hunk reversal. It does not mutate this run or your repository. You will review the new plan and diff before approval; run credits apply only after approval.',
      confirmLabel: 'Create revert run',
      onConfirm: () =>
        action(
          'revert-hunk',
          () => {
            const overrides = {userRequest: request};
            return executeRunMutation(`fork:revert:${runId}`, overrides, (idempotencyKey) =>
              api.forkRun(runId, overrides, idempotencyKey),
            );
          },
          (result) => {
            navigate(`/plan/${(result as {runId: string}).runId}`);
            return 'Revert run created for review.';
          },
        ),
    });
  }

  // Run management — fork / archive / unarchive / soft-delete (dark endpoints).
  // 'delete' is confirmed by the caller via the ConfirmModal before reaching here.
  async function manageRun(act: 'fork' | 'archive' | 'unarchive' | 'delete') {
    if (!runId) return;
    await action(
      act,
      async () => {
        if (act === 'fork')
          return executeRunMutation(`fork:${runId}`, {}, (idempotencyKey) =>
            api.forkRun(runId, undefined, idempotencyKey),
          );
        if (act === 'delete') return api.softDeleteRun(runId);
        return act === 'archive' ? api.archiveRun(runId) : api.unarchiveRun(runId);
      },
      (result) => {
        if (act === 'fork') navigate(`/plan/${(result as {runId: string}).runId}`);
        if (act === 'delete') navigate('/runs');
        return act === 'archive'
          ? 'Run archived.'
          : act === 'unarchive'
            ? 'Run unarchived.'
            : 'Action completed.';
      },
      act === 'archive' || act === 'unarchive' ? reloadRun : undefined,
    );
  }

  // RR-766 — durable turns are paginated (limit + `before` cursor). Replay the
  // full transcript in bounded pages instead of silently reading only the first
  // 50, so older evidence is not dropped from the view.
  async function loadAllRunAgentTurns(sessionId: string): Promise<api.AgentTurnResponse[]> {
    const PAGE = 100;
    const MAX_PAGES = 20; // hard bound: at most 2,000 turns rendered
    const byId = new Map<string, api.AgentTurnResponse>();
    let before: string | null = null;
    for (let page = 0; page < MAX_PAGES; page++) {
      const batch = await api.listAgentTurns(sessionId, {limit: PAGE, before});
      if (!batch.length) break;
      const sizeBefore = byId.size;
      for (const t of batch) byId.set(t.turnId, t);
      // Stop if the cursor made no progress (server without a `before` contract
      // would otherwise return the same page forever).
      if (byId.size === sizeBefore || batch.length < PAGE) break;
      // Cursor on the oldest turn seen so far so the next page walks further back.
      before = batch.reduce((min, t) => (t.sequence < min.sequence ? t : min), batch[0]).turnId;
    }
    // Present oldest → newest regardless of page order.
    return [...byId.values()].sort((a, b) => a.sequence - b.sequence);
  }

  async function loadRunChat() {
    if (!runId) return;
    setChatFailure(null);
    // RR-766 — legacy and durable reads fail independently. A real outage must
    // surface as an error, not collapse into a false "No messages yet".
    let legacy: api.RunChatMessage[] = [];
    let legacyFailed = false;
    try {
      legacy = await api.getRunChat(runId);
    } catch {
      legacyFailed = true;
    }
    let sessions: api.AgentSessionResponse[];
    try {
      sessions = await api.listAgentSessions(100);
    } catch (e: unknown) {
      if (legacyFailed) {
        setChatFailure(toLoadFailure(e));
        setChat(null);
      } else {
        setChat(legacy);
      }
      return;
    }
    const session = selectScopedAgentSession(sessions, {projectId: run?.projectId, runId});
    if (!session) {
      setChat(legacy);
      return;
    }
    setRunAgentSessionId(session.id);
    try {
      const turns = await loadAllRunAgentTurns(session.id);
      setChat([...legacy, ...turns.flatMap(agentTurnToRunChatMessages)]);
    } catch (e: unknown) {
      if (legacyFailed) {
        setChatFailure(toLoadFailure(e));
        setChat(null);
      } else {
        // Show the legacy history we do have; durable turns are unavailable.
        setChat(legacy);
      }
    }
  }

  async function ensureRunAgentSession(): Promise<api.AgentSessionResponse> {
    if (runAgentSessionId) {
      try {
        return await api.getAgentSession(runAgentSessionId);
      } catch {
        setRunAgentSessionId(null);
      }
    }
    const sessions = await api.listAgentSessions(100);
    const existing = selectScopedAgentSession(sessions, {projectId: run?.projectId, runId});
    if (existing) {
      setRunAgentSessionId(existing.id);
      return existing;
    }
    const created = await api.createAgentSession(
      webAgentSessionRequest({projectId: run?.projectId, runId}),
    );
    setRunAgentSessionId(created.id);
    return created;
  }

  // Run-scoped chat: append the user message optimistically, then stream the reply through
  // the durable agent-session protocol. Legacy /runs/{id}/chat remains read-only history.
  async function sendChat() {
    if (!runId || !chatInput.trim() || chatBusy) return;
    const text = chatInput.trim();
    setChatInput('');
    setChatBusy(true);
    try {
      if (await handleRunSlash(text)) return;
      setChat((prev) => [...(prev || []), {role: 'user', content: text}]);
      if (shouldUseRunEvidenceChat(text)) {
        const reply = await api.sendRunChatMessage(runId, text);
        setChat((prev) => [
          ...(prev || []),
          {
            role: 'assistant',
            content: runChatResponseContent(reply),
          },
        ]);
        return;
      }
      const session = await ensureRunAgentSession();
      const reply = await streamWebAgentChatReply(session.id, text, {
        label: 'run agent',
        href: `/runs/${runId}/agent`,
      });
      setChat((prev) => [
        ...(prev || []),
        {
          role: 'assistant',
          content: friendlyAiFailureMessage(reply),
        },
      ]);
    } catch (e: unknown) {
      setMsg(friendlyAiFailureMessage(e));
    } finally {
      setChatBusy(false);
    }
  }

  const runSlashSuggestions = uiSlashSuggestions(chatInput, 'run');

  function appendRunChatNote(content: string) {
    setChat((prev) => [...(prev || []), {role: 'assistant', content}]);
  }

  async function handleRunSlash(raw: string): Promise<boolean> {
    if (!raw.startsWith('/')) return false;
    const [cmd, arg] = raw.split(/\s+/, 2);
    if (cmd === '/help') {
      appendRunChatNote(uiSlashHelp('run'));
      return true;
    }
    if (cmd === '/team' || cmd === '/invite') {
      navigate('/org-members');
      return true;
    }
    if (cmd === '/clear') {
      const session = await ensureRunAgentSession();
      await api.clearAgentSessionHistory(session.id);
      // RR-766 — only the durable agent-session transcript is clearable; the legacy
      // /runs/{id}/chat history is immutable server-side. Reload so the view reflects
      // the real persisted state (legacy retained) instead of a local blank that
      // silently reappears on the next reload.
      await loadRunChat();
      appendRunChatNote(
        'Cleared this session’s durable history. Earlier read-only run chat is retained and will still appear on reload.',
      );
      return true;
    }
    if (cmd === '/projects') {
      const projects = await api.getProjects();
      appendRunChatNote(
        projects.length
          ? projects
              .slice(0, 8)
              .map((p) => `${p.name} · ${p.id}`)
              .join('\n')
          : 'No projects found.',
      );
      return true;
    }
    if (cmd === '/runs') {
      const runs = await api.getRuns({scope: 'mine', size: 8});
      appendRunChatNote(
        runs.content.length
          ? runs.content
              .map((r) => `${r.status} · ${r.runId.slice(0, 8)} · ${r.userRequest || 'Untitled'}`)
              .join('\n')
          : 'No recent work found.',
      );
      return true;
    }
    if (cmd === '/status') {
      appendRunChatNote(
        `Run ${runId.slice(0, 8)} · ${run?.status ?? 'loading'} · score ${run?.verifiedScore ?? 'n/a'}`,
      );
      return true;
    }
    if (cmd === '/provider') {
      const provider = normalizeUiProvider(arg);
      if (!provider) {
        appendRunChatNote(`Usage: ${UI_PROVIDER_USAGE}`);
        return true;
      }
      const saved = await api.updateProviderPreference(provider);
      appendRunChatNote(`Provider preference saved: ${saved.provider}`);
      return true;
    }
    return false;
  }

  // Iterate as new run — forks the run's codebase + spec into a fresh run via the
  // backend /iterate endpoint, then routes to the new run's gate (PRODUCTION) or
  // live view (PROTOTYPE).
  async function iterateAsNewRun() {
    if (!runId || chatBusy) return;
    const instruction = chatInput.trim();
    if (!instruction) {
      setMsg('Type the change you want before starting a new iteration.');
      return;
    }
    setChatBusy(true);
    setMsg('');
    try {
      const payload = {userRequest: instruction};
      const {runId: newId} = await executeRunMutation(
        `iterate:${runId}`,
        payload,
        (idempotencyKey) => api.iterateRun(runId, instruction, idempotencyKey),
      );
      if (newId) {
        setChatInput('');
        const prod = (run?.executionMode || '').toUpperCase() === 'PRODUCTION';
        navigate(prod ? `/plan/${newId}` : `/live/${newId}`);
      }
    } catch (e: unknown) {
      setMsg(e instanceof Error ? e.message : 'Iterate failed.');
    } finally {
      setChatBusy(false);
    }
  }

  const statusUpper = (run?.status || '').toUpperCase();
  const terminal = ['COMPLETE', 'COMPLETED', 'FAILED', 'CANCELLED', 'PARTIAL'].includes(
    statusUpper,
  );
  const failedTerminal = isFailedTerminalStatus(statusUpper);
  const failedTasks =
    run?.tasks?.filter((t) =>
      ['FAILED', 'PARTIAL', 'BLOCKED'].includes((t.status || '').toUpperCase()),
    ) ?? [];
  // Power-ops gating: pause is only meaningful while running; resume only when paused.
  const canPause = [
    'RUNNING',
    'EXECUTING',
    'IN_PROGRESS',
    'PLANNING',
    'AWAITING_APPROVAL',
  ].includes(statusUpper);
  const canResume = statusUpper === 'PAUSED';
  const score = report?.verifiedScore ?? null;
  const v = verdictFor(score, run?.status, run?.terminalOutcome);
  const measuredTestsTotal = tests?.totalTests ?? report?.testsTotal ?? null;
  const measuredTestsPassed = tests?.passed ?? report?.testsPassed ?? null;
  const testsEvidence = report?.verificationLedger?.find((row) => row.id === 'tests');
  const testProof = testEvidenceSummary(measuredTestsPassed, measuredTestsTotal, testsEvidence);
  const testsSignal = testProof.measured ? testProof.label : score != null ? 'not measured' : '—';
  const testsSummary = tests ? testResultSummary(tests) : null;
  const scoredWithoutFunctionalTests = score != null && !testProof.functional;
  const prUrl = run?.scmPrUrl || run?.githubPrUrl || null;
  const active = activeFile ? cache[activeFile] : null;
  const issues = report?.issues ?? [];
  const reportedFiles = report?.filesGenerated ?? null;
  const workspaceFiles = producedWorkspaceFileCount;
  const productFiles = authoritativeProductFileCount(reportedFiles, workspaceFiles);
  const fileCounts = fileCountSummary({reportedFiles, workspaceFiles});
  const currentProvider = (run?.requestedProvider || run?.aiProvider || '').toLowerCase();
  const alternativeProviders = providerReadiness.supported
    ? providerReadiness.rows
        .filter((row) => providerIsDispatchable(row))
        .map((row) => row.provider.toLowerCase())
        .filter((provider) => provider !== currentProvider)
    : [];
  const hasExecutionEvidence =
    report != null ||
    Boolean(run?.tasks?.some((task) => task.startedAt != null || task.completedAt != null));
  const artifactActions = runArtifactActionAvailability({
    status: run?.status,
    changedWorkspaceFiles: productFiles,
    hasExecutionEvidence,
    hasValidationReport: report != null,
    publication,
    publicationCheckFailed: publicationFailure != null,
  });
  const hasCostEvidence = hasRunCostEvidence(run);
  const {canRerunTests, emptyMessage: noCodeTestMessage} = testRerunState({
    status: run?.status,
    hasTestPlan: Boolean(testPlan),
    hasTests: Boolean(tests),
    hasProducedWorkspace: artifactActions.codeZip,
  });
  const phaseDiagnosis = runPhaseDiagnosis({
    status: run?.status,
    tasks: run?.tasks,
    report,
    tests,
    eventLog,
  });
  const failureText =
    run?.terminalOutcome?.customerMessage ||
    run?.failureReason ||
    (run?.statusReason ? humanStatusReason(run.statusReason) : '') ||
    (failedTasks.length > 0
      ? `${failedTasks.length} step${failedTasks.length === 1 ? '' : 's'} need attention.`
      : issues.length > 0
        ? `${issues.length} validation issue${issues.length === 1 ? '' : 's'} found.`
        : 'Open the logs and evidence to identify the failing stage.');
  const headerStatusNote = headerStatusNoteFor(
    v.label,
    run?.terminalOutcome?.customerTitle,
    run?.statusReason ? humanStatusReason(run.statusReason) : '',
  );
  const recoveryCardTitle = recoveryCardTitleFor(v.label, run?.terminalOutcome?.customerTitle);
  const durableFailureEvidence = terminalFailureEvidence(run);
  const terminalPrimaryAction = terminalOutcomePrimaryAction(run?.terminalOutcome);
  const primaryActionCopy = splitActionLabel(terminalPrimaryAction?.label);
  const stoppedByUser = run?.terminalOutcome?.category === 'USER_STOPPED';
  // ONE accent-filled commit action per surface. When the recovery card is showing the
  // server-owned primary action, that IS the surface's next step, so the "Next action" CTA
  // below demotes to a ghost rather than offering a second, equally-loud blue button.
  const recoveryOwnsPrimary = Boolean((failedTerminal || stoppedByUser) && terminalPrimaryAction);
  const nextActionClass = recoveryOwnsPrimary ? 'ide-btn ghost' : 'ide-btn';
  const trustFacts = publicationTrustFacts(run, publication);
  const correctionHistory = correctionEvidenceHistory(run);
  // C2 — tab title carries the run name once loaded.
  useDocumentTitle(run?.runTitle || (run ? `R-${runId.slice(0, 6)}` : null));

  if (loading) {
    return (
      <div style={{position: 'absolute', inset: 0}}>
        <IdeLoader label='Loading run…' />
      </div>
    );
  }

  if (loadError || !run) {
    const forbidden = loadError === 'forbidden';
    const unavailable = loadError === 'error';
    return (
      <div className='ide-pane' role='alert'>
        <div className='ide-empty'>
          <strong>
            {forbidden ? 'Run access denied' : unavailable ? 'Run unavailable' : 'Run not found'}
          </strong>
          <div>
            {forbidden
              ? 'You do not have access to this run.'
              : unavailable
                ? 'The run could not be loaded. Try again shortly.'
                : 'This run does not exist or was removed.'}
          </div>
          <Link to='/runs'>Back to work</Link>
        </div>
      </div>
    );
  }

  return (
    <div style={{position: 'absolute', inset: 0, display: 'flex', flexDirection: 'column'}}>
      {/* tab strip */}
      <div className='ide-result-mobile-nav'>
        <button
          type='button'
          className='ide-project-mobile-trigger'
          aria-haspopup='menu'
          aria-expanded={tabMenuOpen}
          onClick={() => setTabMenuOpen((v) => !v)}
        >
          <span>
            {TAB_LABEL[tab]}
            {tab === 'Code' && productFiles ? ` · ${productFiles}` : ''}
            {tab === 'Tasks' && run?.tasks?.length ? ` · ${run.tasks.length}` : ''}
            {tab === 'Validation' && issues.length ? ` · ${issues.length}` : ''}
          </span>
          <ChevronDown className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
        </button>
        {tabMenuOpen && (
          <div className='ide-project-mobile-menu' role='menu'>
            {TABS.map((t) => {
              const badge =
                t === 'Code'
                  ? productFiles
                  : t === 'Tasks'
                    ? run?.tasks?.length
                    : t === 'Validation'
                      ? issues.length
                      : null;
              return (
                <button
                  key={t}
                  type='button'
                  className={`ide-project-mobile-item${tab === t ? ' active' : ''}`}
                  role='menuitem'
                  onClick={() => {
                    setTab(t);
                    setTabMenuOpen(false);
                  }}
                >
                  {TAB_LABEL[t]}
                  {badge ? ` · ${badge}` : ''}
                </button>
              );
            })}
          </div>
        )}
      </div>
      <div className='ide-rtabs ide-result-tabs'>
        {TABS.map((t) => {
          const badge =
            t === 'Code'
              ? productFiles
              : t === 'Tasks'
                ? run?.tasks?.length
                : t === 'Validation'
                  ? issues.length
                  : null;
          return (
            <button
              key={t}
              className={`ide-rtab${tab === t ? ' active' : ''}`}
              onClick={() => setTab(t)}
            >
              {TAB_LABEL[t]}
              {badge ? <span className='ide-rtab-badge'>{badge}</span> : null}
            </button>
          );
        })}
      </div>

      {msg && (
        <div
          className='ide-card'
          role='status'
          style={{margin: '8px 12px 0', color: 'var(--ide-blue)', flex: '0 0 auto'}}
        >
          {msg}
        </div>
      )}

      <div style={{flex: 1, minHeight: 0, position: 'relative', overflow: 'hidden'}}>
        {/* ── Overview ── */}
        {tab === 'Overview' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <Crumbs
              items={[
                {label: 'Work', to: '/runs'},
                {label: run?.runTitle || `R-${runId.slice(0, 6)}`},
              ]}
            />
            <h1
              className='ide-h1 ide-clamp2'
              title={run?.runTitle || run?.userRequest || undefined}
            >
              {run ? run.runTitle || (run.userRequest || '').slice(0, 70) || 'Work' : 'Loading…'}
            </h1>
            {/* Wraps: the status note is server-supplied sentence-length text and used to be
                pinned to the right of a flex spacer that could not give way at 375px. */}
            <div className='rl-row' style={{gap: 8, margin: '8px 0 18px'}}>
              <IdeBadge kind={v.kind}>{v.label}</IdeBadge>
              {score != null && (
                <ScoreBadge score={score} verificationLedger={report?.verificationLedger} />
              )}
              <span style={{flex: '1 1 0', minWidth: 0}} />
              {headerStatusNote && (
                <span
                  className='rl-break'
                  style={{color: 'var(--ide-fg-muted)', fontSize: 'var(--ide-t-caption)'}}
                >
                  {headerStatusNote}
                </span>
              )}
            </div>

            {(failedTerminal || stoppedByUser) && (
              /* The variant is required: `.ide-recovery-card` is state-neutral and puts state on
                 a 3px leading edge. A user-initiated stop is NOT a failure, and the class used to
                 paint both the same red. */
              <div className={`ide-recovery-card ${stoppedByUser ? 'is-stopped' : 'is-failed'}`}>
                <div className='ide-recovery-main'>
                  <div className='ide-recovery-kicker'>
                    {stoppedByUser ? 'Run stopped' : 'Next step'}
                  </div>
                  {recoveryCardTitle && (
                    <div className='ide-recovery-title'>{recoveryCardTitle}</div>
                  )}
                  <div className='ide-recovery-copy'>{failureText}</div>
                  {primaryActionCopy.prose && (
                    <div className='ide-recovery-copy'>{primaryActionCopy.prose}</div>
                  )}
                  <div className='ide-recovery-meta'>
                    {!stoppedByUser && (
                      <span>
                        {failedTasks.length} blocked step{failedTasks.length === 1 ? '' : 's'}
                      </span>
                    )}
                    <span>
                      {issues.length} evidence issue{issues.length === 1 ? '' : 's'}
                    </span>
                    <span>
                      {productFiles} product file change{productFiles === 1 ? '' : 's'}
                    </span>
                    {run?.terminalOutcome?.supportCode && (
                      <span>Support code {run.terminalOutcome.supportCode}</span>
                    )}
                  </div>
                </div>
                <div className='ide-recovery-actions'>
                  {terminalPrimaryAction && (
                    <div aria-label='Primary outcome action'>
                      {terminalPrimaryAction.behavior === 'navigate' ? (
                        terminalPrimaryAction.href?.startsWith('/') ? (
                          <Link
                            className='ide-btn'
                            to={terminalPrimaryAction.href}
                            title={primaryActionCopy.prose || undefined}
                          >
                            {primaryActionCopy.button}
                          </Link>
                        ) : (
                          <a
                            className='ide-btn'
                            href={terminalPrimaryAction.href}
                            title={primaryActionCopy.prose || undefined}
                          >
                            {primaryActionCopy.button}
                          </a>
                        )
                      ) : (
                        <button
                          className='ide-btn'
                          disabled={
                            terminalPrimaryAction.behavior === 'retry' && busy === 'reroute-same'
                          }
                          onClick={() => {
                            if (terminalPrimaryAction.behavior === 'retry') trySameRoute();
                            else if (terminalPrimaryAction.tab) setTab(terminalPrimaryAction.tab);
                          }}
                          title={primaryActionCopy.prose || undefined}
                        >
                          {primaryActionCopy.button}
                        </button>
                      )}
                    </div>
                  )}
                  <div
                    aria-label='Diagnostic navigation'
                    style={{display: 'flex', gap: 8, flexWrap: 'wrap'}}
                  >
                    <button className='ide-btn ghost' onClick={() => setTab('Logs')}>
                      Logs
                    </button>
                    <button className='ide-btn ghost' onClick={() => setTab('Validation')}>
                      Evidence
                    </button>
                    <button className='ide-btn ghost' onClick={() => setTab('Code')}>
                      Files
                    </button>
                  </div>
                </div>
              </div>
            )}

            {!failedTerminal && !stoppedByUser && phaseDiagnosis && (
              /* "Current diagnosis" is a run that is still working — it is NOT a failure, and the
                 shared class was painting it in the same red as a failed run. */
              <div className='ide-recovery-card is-progress'>
                <div className='ide-recovery-main'>
                  <div className='ide-recovery-kicker'>Current diagnosis</div>
                  <div className='ide-recovery-title'>{phaseDiagnosis.title}</div>
                  <div className='ide-recovery-copy'>{phaseDiagnosis.body}</div>
                  {phaseDiagnosis.facts.length > 0 && (
                    <div className='ide-recovery-meta'>
                      {phaseDiagnosis.facts.map((fact) => (
                        <span key={fact}>{fact}</span>
                      ))}
                    </div>
                  )}
                </div>
                <div className='ide-recovery-actions' aria-label='Diagnosis actions'>
                  <button className='ide-btn' onClick={() => setTab(phaseDiagnosis.primaryTab)}>
                    {phaseDiagnosis.primaryTab === 'Tasks' ? 'Open steps' : 'Open logs'}
                  </button>
                  <button className='ide-btn ghost' onClick={() => setTab('Validation')}>
                    Evidence
                  </button>
                  <button className='ide-btn ghost' onClick={() => setTab('Chat')}>
                    Ask about it
                  </button>
                </div>
              </div>
            )}

            <div style={{display: 'flex', gap: 12, flexWrap: 'wrap'}}>
              {/* RES-3 — when nothing was measured (patch/bench runs), one honest
                  line beats a wall of em-dashes that reads as "broken". */}
              {reportFailure ? (
                <div className='ide-card' style={{flex: 1, minWidth: 240}}>
                  <LoadError
                    failure={reportFailure}
                    what='verified score evidence'
                    onRetry={reloadReport}
                  />
                </div>
              ) : !report && !tests && score == null ? (
                <div
                  className='ide-card'
                  style={{
                    flex: 1,
                    minWidth: 240,
                    color: 'var(--ide-fg-muted)',
                    fontSize: 'var(--ide-t-caption)',
                  }}
                >
                  {missingScoreExplanation(run)}
                </div>
              ) : (
                <div className='ide-card' style={{flex: 1, minWidth: 240}}>
                  <div className='ide-h2' style={{marginTop: 0}}>
                    Signals
                  </div>
                  <Kv k='Build' v={buildEvidenceSummary(report)} />
                  <Kv k='Tests' v={testsSignal} />
                  <Kv k='Reviewer' v={reviewerSignal(report)} />
                  <Kv k='Issues' v={issues.length} />
                  <Kv
                    k='Files'
                    v={
                      reportedFiles != null ? (
                        <span title={fileCounts.title}>{fileCounts.label}</span>
                      ) : (
                        workspaceFiles
                      )
                    }
                  />
                  <Kv k='Pipeline' v={reportPipelineLabel(report)} />
                  {fileCounts.explanation && (
                    <div className='ide-note warn' style={{marginTop: 12}}>
                      {fileCounts.explanation}
                    </div>
                  )}
                  {scoredWithoutFunctionalTests && (
                    <div className='ide-note warn' style={{marginTop: 12}}>
                      No independently verified functional test run backs this score. Fresh
                      workspace tests remain useful code-level evidence, but they do not prove
                      deployed product journeys or external integrations end to end.
                    </div>
                  )}
                </div>
              )}
              <div className='ide-card' style={{flex: 1, minWidth: 240}}>
                <div className='ide-h2' style={{marginTop: 0}}>
                  Execution details
                </div>
                <Kv k='Status' v={run?.status ?? '—'} />
                {/* RR-761 — always render the run's PERSISTED provider/model. The viewer's current
                    FREE tier lock is prospective policy, not what a historical run used (it may
                    predate the lock, or have run under another tier / explicit route / failover).
                    Overwriting the recorded route with today's tier corrupts audit + debug evidence. */}
                <Kv k='Provider' v={(run?.aiProvider || '—').toLowerCase()} />
                <Kv
                  k='Requested route'
                  v={
                    run?.requestedProvider
                      ? `${run.requestedProvider.toLowerCase()}${run.requestedModel ? ` / ${run.requestedModel}` : ''}`
                      : '—'
                  }
                />
                <Kv
                  k='Route policy'
                  v={
                    run?.routingMode
                      ? `${run.routingMode}${run.routePinned ? ' (locked)' : ''}`
                      : '—'
                  }
                />
                <Kv
                  k='Worker'
                  v={
                    <span className='ide-mono' style={{fontSize: 'var(--ide-t-caption)'}}>
                      {run?.workerModel || '—'}
                    </span>
                  }
                />
                <Kv k='AI credits used' v={run?.aiCreditsCharged ?? '—'} />
                <Kv k='Run credits reserved' v={creditsReservedDisplay(run)} />
                {isSuperAdmin && <Kv k='Cost' v={usd(run?.actualCostUsd)} />}
              </div>
            </div>

            {run?.userRequest && (
              <>
                <div className='ide-h2'>Original request</div>
                <div
                  className='ide-card ide-mono'
                  style={{
                    fontSize: 'var(--ide-t-caption)',
                    lineHeight: 1.6,
                    whiteSpace: 'pre-wrap',
                  }}
                >
                  {run.userRequest}
                </div>
              </>
            )}

            <div className='ide-h2'>Next action</div>
            {/* RES-1 — one context-aware primary CTA; everything else is a ghost
                or lives in the ⋯ overflow. Bench/patch runs with no workspace
                files get "Iterate in chat" instead of a blue Push-to-GitHub. */}
            <div style={{display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center'}}>
              {canResume && (
                <button
                  className='ide-btn'
                  disabled={busy === 'resume'}
                  onClick={() =>
                    action(
                      'resume',
                      () => api.resumeRun(runId),
                      () => 'Run resumed.',
                      reloadRun,
                    )
                  }
                >
                  {busy === 'resume' ? (
                    'Resuming…'
                  ) : (
                    <>
                      <Play className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                      Resume
                    </>
                  )}
                </button>
              )}
              {!canResume &&
                (prUrl ? (
                  <a className={nextActionClass} href={prUrl} target='_blank' rel='noreferrer'>
                    <>
                      <ExternalLink
                        className='rl-icon'
                        size='1em'
                        strokeWidth={1.75}
                        aria-hidden='true'
                      />
                      Open PR
                    </>
                  </a>
                ) : artifactActions.push ? (
                  <button
                    className={nextActionClass}
                    disabled={busy === 'push' || !artifactActions.push}
                    title={
                      !artifactActions.push
                        ? artifactActions.publicationReason || artifactActions.workspaceReason
                        : undefined
                    }
                    onClick={() =>
                      action('push', () => api.pushToScm(runId), pushOutcomeMessage, reloadRun)
                    }
                  >
                    {busy === 'push' ? (
                      'Pushing…'
                    ) : (
                      <>
                        <ArrowUpFromLine
                          className='rl-icon'
                          size='1em'
                          strokeWidth={1.75}
                          aria-hidden='true'
                        />
                        Push changes
                      </>
                    )}
                  </button>
                ) : (
                  <button className={nextActionClass} onClick={() => setTab('Chat')}>
                    <RotateCw
                      className='rl-icon'
                      size='1em'
                      strokeWidth={1.75}
                      aria-hidden='true'
                    />
                    Iterate in chat
                  </button>
                ))}
              {canPause && (
                <button
                  className='ide-btn ghost'
                  disabled={busy === 'pause'}
                  onClick={() =>
                    action(
                      'pause',
                      () => api.pauseRun(runId),
                      () => 'Run paused.',
                    )
                  }
                >
                  {busy === 'pause' ? (
                    'Pausing…'
                  ) : (
                    <>
                      <Pause className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                      Pause
                    </>
                  )}
                </button>
              )}
              {artifactActions.revertWorkspace &&
                ['COMPLETE', 'PARTIAL', 'FAILED', 'CANCELLED'].includes(
                  String(run?.status || '').toUpperCase(),
                ) && (
                  <button
                    className='ide-btn ghost danger'
                    disabled={busy === 'revert-workspace'}
                    onClick={() =>
                      setConfirm({
                        title: 'Revert workspace to run start',
                        body: 'This resets the cloned workspace to the exact commit captured when this run started. It does not change the remote repository or open a PR. Continue?',
                        confirmLabel: 'Revert workspace',
                        danger: true,
                        onConfirm: () =>
                          action(
                            'revert-workspace',
                            () => api.syncRunToOriginal(runId),
                            (result) => {
                              const response = result as {status?: string; reposSynced?: number};
                              return response.status === 'failed'
                                ? 'Workspace revert failed.'
                                : `Workspace reverted (${response.reposSynced ?? 0} repos).`;
                            },
                            reloadRun,
                          ),
                      })
                    }
                  >
                    {busy === 'revert-workspace' ? (
                      'Reverting…'
                    ) : (
                      <>
                        <Undo2
                          className='rl-icon'
                          size='1em'
                          strokeWidth={1.75}
                          aria-hidden='true'
                        />
                        Revert workspace
                      </>
                    )}
                  </button>
                )}
              <button
                className='ide-btn ghost'
                disabled={busy === 'preview' || !artifactActions.preview}
                title={!artifactActions.preview ? artifactActions.workspaceReason : undefined}
                onClick={() =>
                  action(
                    'preview',
                    async () => {
                      const s = await api.startPreview(runId);
                      setPreview(s);
                      setPreviewStarted(true);
                      setPreviewEpoch((epoch) => epoch + 1);
                      return s;
                    },
                    (r) => `Preview: ${(r as {url?: string})?.url || 'starting'}`,
                  )
                }
              >
                <Play className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                Preview
              </button>
              <button
                className='ide-btn ghost'
                disabled={busy === 'deploy' || !artifactActions.deploy}
                title={
                  !artifactActions.deploy
                    ? artifactActions.publicationReason || artifactActions.workspaceReason
                    : undefined
                }
                onClick={() =>
                  setConfirm({
                    title: 'Deploy to Cloud Run',
                    body: 'Deploy this run to a permanent Cloud Run service?',
                    confirmLabel: 'Deploy',
                    onConfirm: () =>
                      action(
                        'deploy',
                        async () => {
                          const deployment = await api.createDeployment({runId});
                          navigate(`/deployments?runId=${encodeURIComponent(runId)}`);
                          return deployment;
                        },
                        (r) =>
                          `Deployed: ${(r as {serviceUrl?: string})?.serviceUrl || 'provisioning'}`,
                      ),
                  })
                }
              >
                {busy === 'deploy' ? (
                  'Deploying…'
                ) : (
                  <>
                    <Cloud className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                    Deploy
                  </>
                )}
              </button>
              <button
                className='ide-btn ghost'
                disabled={busy === 'pdf' || !artifactActions.reportPdf}
                title={!artifactActions.reportPdf ? artifactActions.reportReason : undefined}
                onClick={() =>
                  action(
                    'pdf',
                    () => api.downloadValidationReportPdf(runId),
                    () => 'Report downloaded.',
                  )
                }
              >
                <Download className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                Report PDF
              </button>
              <button
                className='ide-btn ghost'
                disabled={busy === 'code' || !artifactActions.codeZip}
                title={
                  !artifactActions.codeZip
                    ? artifactActions.workspaceReason
                    : 'Download the generated code as a clean repository zip.'
                }
                onClick={() =>
                  action(
                    'code',
                    () => api.downloadRunCode(runId, 'repo'),
                    () => 'Code downloaded.',
                  )
                }
              >
                <Download className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                Code ZIP
              </button>
              <button
                className='ide-btn ghost'
                disabled={busy === 'share' || !artifactActions.shareReport}
                title={!artifactActions.shareReport ? artifactActions.reportReason : undefined}
                onClick={() =>
                  action(
                    'share',
                    () => api.shareValidationReport(runId),
                    (r) => `Shared: ${(r as {shareUrl?: string})?.shareUrl || 'link created'}`,
                  )
                }
              >
                <Share2 className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                Share
              </button>
              <button
                className='ide-btn ghost'
                onClick={() =>
                  setConfirm({
                    title: `Run again on ${providerLabel(currentProvider)}`,
                    body: `This dispatches a new paid run on the same persisted provider/model route${run?.requestedModel ? ` (${run.requestedModel})` : ''}. Continue?`,
                    confirmLabel: 'Dispatch run',
                    onConfirm: trySameRoute,
                  })
                }
              >
                <RotateCw className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                Run again · {providerLabel(currentProvider)}
              </button>
              <details style={{position: 'relative'}}>
                <summary className='ide-btn ghost' style={{listStyle: 'none', cursor: 'pointer'}}>
                  Change route…
                </summary>
                <div
                  className='ide-card'
                  style={{
                    position: 'absolute',
                    top: 'calc(100% + 4px)',
                    right: 0,
                    zIndex: 60,
                    minWidth: 280,
                    padding: 6,
                    display: 'flex',
                    flexDirection: 'column',
                    gap: 2,
                    boxShadow: '0 6px 16px var(--ide-shadow)',
                  }}
                >
                  <div
                    style={{
                      padding: '8px 10px',
                      color: 'var(--ide-fg-muted)',
                      fontSize: 'var(--ide-t-caption)',
                    }}
                  >
                    {run?.routePinned
                      ? 'This run used an exact route. Changing provider clears that model pin.'
                      : 'Changing provider starts a separate paid run.'}
                  </div>
                  {alternativeProviders.map((provider) => (
                    <button
                      key={provider}
                      className='ide-btn ghost'
                      style={{justifyContent: 'flex-start'}}
                      onClick={() =>
                        setConfirm({
                          title: `Change route to ${providerLabel(provider)}`,
                          body: `This dispatches a new run on ${providerLabel(provider)} and does not preserve the current model pin. It consumes credits like any run. Continue?`,
                          confirmLabel: 'Change route and dispatch',
                          onConfirm: () => tryProvider(provider.toUpperCase()),
                        })
                      }
                    >
                      {providerLabel(provider)}
                    </button>
                  ))}
                  {!providerReadiness.loading && alternativeProviders.length === 0 && (
                    <div
                      style={{
                        padding: '8px 10px',
                        color: 'var(--ide-fg-muted)',
                        fontSize: 'var(--ide-t-caption)',
                      }}
                    >
                      {providerReadiness.error
                        ? 'Provider readiness unavailable; route changes are disabled.'
                        : 'No other provider is currently ready for dispatch.'}
                    </div>
                  )}
                </div>
              </details>
              {/* Run management lives in an overflow so the row stays scannable. */}
              <div style={{position: 'relative'}}>
                <button
                  className='ide-btn ghost'
                  aria-haspopup='menu'
                  aria-expanded={moreOpen}
                  onClick={() => setMoreOpen((o) => !o)}
                >
                  <MoreHorizontal
                    className='rl-icon'
                    size='1em'
                    strokeWidth={1.75}
                    aria-hidden='true'
                  />
                  More
                </button>
                {moreOpen && (
                  <div
                    role='menu'
                    className='ide-card'
                    style={{
                      position: 'absolute',
                      top: 'calc(100% + 4px)',
                      left: 0,
                      zIndex: 60,
                      minWidth: 160,
                      padding: 6,
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 2,
                      boxShadow: '0 6px 16px var(--ide-shadow)',
                    }}
                  >
                    <button
                      className='ide-btn ghost'
                      style={{justifyContent: 'flex-start'}}
                      disabled={busy === 'fork'}
                      onClick={() => {
                        setMoreOpen(false);
                        manageRun('fork');
                      }}
                    >
                      <GitFork
                        className='rl-icon'
                        size='1em'
                        strokeWidth={1.75}
                        aria-hidden='true'
                      />
                      Fork
                    </button>
                    <button
                      className='ide-btn ghost'
                      style={{justifyContent: 'flex-start'}}
                      disabled={busy === 'archive' || busy === 'unarchive'}
                      onClick={() => {
                        setMoreOpen(false);
                        manageRun(run?.archivedAt ? 'unarchive' : 'archive');
                      }}
                    >
                      {run?.archivedAt ? (
                        <>
                          <ArchiveRestore
                            className='rl-icon'
                            size='1em'
                            strokeWidth={1.75}
                            aria-hidden='true'
                          />
                          Unarchive
                        </>
                      ) : (
                        <>
                          <Archive
                            className='rl-icon'
                            size='1em'
                            strokeWidth={1.75}
                            aria-hidden='true'
                          />
                          Archive
                        </>
                      )}
                    </button>
                    {terminal && (
                      <button
                        className='ide-btn ghost'
                        style={{justifyContent: 'flex-start', color: 'var(--ide-red)'}}
                        disabled={busy === 'delete'}
                        onClick={() => {
                          setMoreOpen(false);
                          setConfirm({
                            title: 'Delete run',
                            body: 'Delete this run? It is soft-deleted with a 30-day undo window.',
                            confirmLabel: 'Delete',
                            danger: true,
                            onConfirm: () => manageRun('delete'),
                          });
                        }}
                      >
                        <Trash2
                          className='rl-icon'
                          size='1em'
                          strokeWidth={1.75}
                          aria-hidden='true'
                        />
                        Delete
                      </button>
                    )}
                  </div>
                )}
              </div>
            </div>

            {/* Preview lifecycle — status + iframe embed + logs + rebuild/stop. */}
            {(previewStarted || preview) &&
              (() => {
                const ps = (preview?.status || 'STARTING').toUpperCase();
                const previewUrl = preview?.url || '';
                const live = ps === 'RUNNING' && !!previewUrl;
                const failed = ps === 'FAILED' || ps === 'TIMED_OUT';
                const settled = live || failed || ps === 'STOPPED';
                return (
                  <>
                    <div
                      className='ide-h2'
                      style={{display: 'flex', alignItems: 'center', gap: 10}}
                    >
                      Preview
                      <IdeBadge kind={live ? 'ok' : failed ? 'bad' : 'warn'}>{ps}</IdeBadge>
                      {preview?.ttlRemainingSeconds ? (
                        <span
                          style={{fontSize: 'var(--ide-t-caption)', color: 'var(--ide-fg-muted)'}}
                        >
                          TTL {Math.max(0, Math.round(preview.ttlRemainingSeconds))}s
                        </span>
                      ) : null}
                      <span style={{flex: 1}} />
                      <button
                        className='ide-btn ghost'
                        style={{padding: '4px 10px'}}
                        disabled={busy === 'preview-rebuild'}
                        onClick={() =>
                          action(
                            'preview-rebuild',
                            async () => {
                              const s = await api.rebuildPreview(runId);
                              setPreview(s);
                              setPreviewStarted(true);
                              setPreviewEpoch((epoch) => epoch + 1);
                              return s;
                            },
                            () => 'Rebuilding preview…',
                          )
                        }
                      >
                        {busy === 'preview-rebuild' ? (
                          'Rebuilding…'
                        ) : (
                          <>
                            <RotateCw
                              className='rl-icon'
                              size='1em'
                              strokeWidth={1.75}
                              aria-hidden='true'
                            />
                            Rebuild
                          </>
                        )}
                      </button>
                      <button
                        className='ide-btn ghost'
                        style={{padding: '4px 10px', color: 'var(--ide-red)'}}
                        disabled={busy === 'preview-stop'}
                        onClick={() =>
                          setConfirm({
                            title: 'Stop preview',
                            body: 'Stop this preview?',
                            confirmLabel: 'Stop',
                            danger: true,
                            onConfirm: () =>
                              action(
                                'preview-stop',
                                async () => {
                                  await api.stopPreview(runId);
                                  setPreviewStarted(false);
                                  setPreview((p) => (p ? {...p, status: 'STOPPED', url: null} : p));
                                  return null;
                                },
                                () => 'Preview stopped.',
                              ),
                          })
                        }
                      >
                        {busy === 'preview-stop' ? 'Stopping…' : '■ Stop'}
                      </button>
                    </div>

                    {preview?.errorMessage && failed && (
                      <div
                        className='ide-card'
                        style={{
                          color: 'var(--ide-red)',
                          fontSize: 'var(--ide-t-caption)',
                          marginBottom: 10,
                        }}
                      >
                        {preview.errorMessage}
                      </div>
                    )}

                    {live ? (
                      <div className='ide-card' style={{padding: 0, overflow: 'hidden'}}>
                        <div
                          style={{
                            display: 'flex',
                            alignItems: 'center',
                            gap: 8,
                            padding: '6px 12px',
                            borderBottom: '1px solid var(--ide-border)',
                          }}
                        >
                          <span
                            className='ide-mono'
                            style={{
                              fontSize: 'var(--ide-t-caption)',
                              color: 'var(--ide-fg-muted)',
                              flex: 1,
                              minWidth: 0,
                              whiteSpace: 'nowrap',
                              overflow: 'hidden',
                              textOverflow: 'ellipsis',
                            }}
                          >
                            {previewUrl}
                          </span>
                          <a
                            className='ide-btn ghost'
                            style={{padding: '3px 9px'}}
                            href={previewUrl || '#'}
                            target='_blank'
                            rel='noreferrer'
                          >
                            <ExternalLink
                              className='rl-icon'
                              size='1em'
                              strokeWidth={1.75}
                              aria-hidden='true'
                            />
                            Open
                          </a>
                        </div>
                        <iframe
                          title='Run preview'
                          src={previewUrl}
                          sandbox='allow-scripts allow-same-origin allow-forms allow-popups'
                          style={{
                            width: '100%',
                            height: 420,
                            border: 'none',
                            // Deliberate: webpage canvas default, theme-independent.
                            background: '#fff',
                          }}
                        />
                      </div>
                    ) : (
                      !settled && (
                        <div
                          className='ide-card'
                          style={{fontSize: 'var(--ide-t-caption)', color: 'var(--ide-fg-muted)'}}
                        >
                          Preview is {ps.toLowerCase()}… this can take up to a minute.
                        </div>
                      )
                    )}

                    {previewLogs && previewLogs.length > 0 && (
                      <>
                        <div className='ide-h2' style={{fontSize: 'var(--ide-t-caption)'}}>
                          Preview logs
                        </div>
                        <pre
                          className='ide-card ide-mono'
                          style={{
                            fontSize: 'var(--ide-t-caption)',
                            lineHeight: 1.5,
                            maxHeight: 220,
                            overflow: 'auto',
                            whiteSpace: 'pre-wrap',
                            wordBreak: 'break-all',
                            margin: 0,
                          }}
                        >
                          {previewLogs.join('\n')}
                        </pre>
                      </>
                    )}
                  </>
                );
              })()}
          </div>
        )}

        {/* ── Code ── */}
        {tab === 'Code' && (
          <div className='ide-split'>
            <div className='ide-split-files' style={{width: filesWidth}}>
              <div
                className='ide-side-head'
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                }}
              >
                <span>
                  Explorer
                  {productFiles
                    ? ` · ${productFiles} product change${productFiles === 1 ? '' : 's'}`
                    : files.length
                      ? ` · ${files.length} bootstrap/workspace`
                      : ''}
                </span>
                {files.length > 0 && (
                  <button
                    className='ide-btn ghost'
                    style={{padding: '2px 8px', fontSize: 'var(--ide-t-caption)'}}
                    disabled={busy === 'code' || !artifactActions.codeZip}
                    title={
                      artifactActions.codeZip
                        ? 'Download the generated code as a zip'
                        : artifactActions.workspaceReason
                    }
                    onClick={() =>
                      action(
                        'code',
                        () => api.downloadRunCode(runId, 'repo'),
                        () => 'Code downloaded.',
                      )
                    }
                  >
                    {busy === 'code' ? (
                      '…'
                    ) : (
                      <>
                        <Download
                          className='rl-icon'
                          size='1em'
                          strokeWidth={1.75}
                          aria-hidden='true'
                        />
                        Zip
                      </>
                    )}
                  </button>
                )}
              </div>
              {files.length ? (
                <IdeFileTree files={files} activePath={activeFile} onOpen={openFile} />
              ) : filesFailure ? (
                <div className='ide-empty' style={{padding: 14}}>
                  File list unavailable
                </div>
              ) : (
                <div className='ide-empty' style={{padding: 14}}>
                  No files
                </div>
              )}
            </div>
            <ResizeHandle
              onDelta={(dx) => setFilesWidth((w) => Math.max(160, Math.min(520, w + dx)))}
            />
            <div className='ide-split-main'>
              {files.length > 0 && (
                <div className='ide-mobile-file-picker'>
                  <select
                    className='ide-select'
                    aria-label='Select a file to view'
                    value={activeFile || ''}
                    onChange={(e) => {
                      if (e.target.value) void openFile(e.target.value);
                    }}
                  >
                    <option value=''>Select a file</option>
                    {files.map((f) => (
                      <option key={f} value={f}>
                        {f}
                      </option>
                    ))}
                  </select>
                </div>
              )}
              {openFiles.length > 0 && (
                <div className='ide-tabs'>
                  {openFiles.map((f) => (
                    <div
                      key={f}
                      className={`ide-tab${activeFile === f ? ' active' : ''}`}
                      onClick={() => setActiveFile(f)}
                      title={f}
                    >
                      <FileIcon name={f.split('/').pop() || f} />
                      {f.split('/').pop()}
                      <span
                        className='ide-tab-close'
                        role='button'
                        aria-label={`Close ${f.split('/').pop()}`}
                        onClick={(e) => closeFile(f, e)}
                      >
                        <X size='1em' strokeWidth={1.75} aria-hidden='true' />
                      </span>
                    </div>
                  ))}
                </div>
              )}
              {active?.failure ? (
                // RR-767 — the file could not be read; show a retryable failure
                // rather than fabricated "// could not load" source text.
                <LoadError
                  failure={active.failure}
                  what='this file'
                  onRetry={() => activeFile && retryOpenFile(activeFile)}
                />
              ) : active ? (
                <IdeCodeViewer
                  filename={activeFile || ''}
                  content={active.content}
                  diff={active.diff}
                  onRevertHunk={
                    active.diff
                      ? (hunkIndex) =>
                          requestHunkRevert(activeFile || '', active.diff ?? [], hunkIndex)
                      : undefined
                  }
                />
              ) : filesFailure ? (
                <LoadError failure={filesFailure} what='generated files' />
              ) : (
                <div className='ide-empty'>
                  {emptyCodeTabMessage({hasFiles: files.length > 0, status: run?.status})}
                </div>
              )}
            </div>
          </div>
        )}

        {/* ── Tasks ── */}
        {tab === 'Tasks' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1'>Steps</h1>
            {effectiveRunGoal && (
              <div className='ide-card' style={{marginBottom: 12}}>
                <div style={{display: 'flex', alignItems: 'center', gap: 8}}>
                  <IdeBadge kind={goalEvidenceKind(effectiveRunGoal)}>
                    {goalEvidenceLabel(effectiveRunGoal)}
                  </IdeBadge>
                  {effectiveRunGoal.recommendedDecision && (
                    <span className='ide-mono' style={{fontSize: 'var(--ide-t-caption)'}}>
                      {goalDecisionLabel(effectiveRunGoal.recommendedDecision)}
                    </span>
                  )}
                </div>
                {/* Disclosure-only proof gap: informational copy, never warning styling. */}
                {(independentProofGapNotice(effectiveRunGoal) ||
                  goalDecisionHelp(effectiveRunGoal.recommendedDecision)) && (
                  <div
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      marginTop: 8,
                      color: 'var(--ide-fg-muted)',
                    }}
                  >
                    {independentProofGapNotice(effectiveRunGoal) ??
                      goalDecisionHelp(effectiveRunGoal.recommendedDecision)}
                  </div>
                )}
                {(effectiveRunGoal.reason ||
                  effectiveRunGoal.recommendedNextStep ||
                  effectiveRunGoal.evidence?.length ||
                  effectiveRunGoal.incompleteItems?.length ||
                  effectiveRunGoal.risks?.length) && (
                  <RunTechnicalDetails style={{marginTop: 10}}>
                    {effectiveRunGoal.reason && (
                      <div>
                        <strong>Recorded reason:</strong> {effectiveRunGoal.reason}
                      </div>
                    )}
                    {effectiveRunGoal.recommendedNextStep && (
                      <div>
                        <strong>Recorded next step:</strong> {effectiveRunGoal.recommendedNextStep}
                      </div>
                    )}
                    {!!effectiveRunGoal.incompleteItems?.length && (
                      <div>
                        <strong>Incomplete:</strong> {effectiveRunGoal.incompleteItems.join(' · ')}
                      </div>
                    )}
                    {!!effectiveRunGoal.risks?.length && (
                      <div>
                        <strong>Risks:</strong> {effectiveRunGoal.risks.join(' · ')}
                      </div>
                    )}
                    {!!effectiveRunGoal.evidence?.length && (
                      <div>
                        <strong>Evidence:</strong>
                        <ul style={{margin: '4px 0 0', paddingLeft: 18}}>
                          {effectiveRunGoal.evidence.map((item, idx) => (
                            <li key={`${idx}:${item}`}>{item}</li>
                          ))}
                        </ul>
                      </div>
                    )}
                  </RunTechnicalDetails>
                )}
              </div>
            )}
            {!run?.tasks?.length ? (
              durableFailureEvidence ? (
                <div className='ide-card' role='alert'>
                  <div style={{fontWeight: 600}}>{durableFailureEvidence.title}</div>
                  <div
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      color:
                        durableFailureEvidence.kind === 'bad'
                          ? 'var(--ide-red)'
                          : 'var(--ide-fg-muted)',
                      marginTop: 6,
                    }}
                  >
                    {durableFailureEvidence.detail}
                  </div>
                  {durableFailureEvidence.nextAction && (
                    <div
                      style={{
                        fontSize: 'var(--ide-t-caption)',
                        color: 'var(--ide-fg-muted)',
                        marginTop: 8,
                      }}
                    >
                      Next: {durableFailureEvidence.nextAction}
                    </div>
                  )}
                  {durableFailureEvidence.supportCode && (
                    <div
                      style={{
                        fontSize: 'var(--ide-t-caption)',
                        color: 'var(--ide-fg-muted)',
                        marginTop: 8,
                      }}
                    >
                      Support code: {durableFailureEvidence.supportCode}
                    </div>
                  )}
                  <div
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      color: 'var(--ide-fg-muted)',
                      marginTop: 8,
                    }}
                  >
                    Execution did not start, so no worker steps were created.
                  </div>
                </div>
              ) : (
                <div className='ide-empty'>No steps.</div>
              )
            ) : (
              <div className='ide-card' style={{padding: 0}}>
                {run.tasks.map((t, i) => {
                  const taskComplete = t.status === 'COMPLETE' || t.status === 'SUCCESS';
                  const safeTitle = customerStepTitle(t, i);
                  const safeSummary = customerStepSummary(t);
                  const continuationSummary = customerContinuationSummary(t);
                  const limitSummary = customerLimitSummary(t);
                  const goalLine = taskGoalLine(t);
                  const continuationActionLine = latestContinuationAction(t);
                  const budgetFacts = taskBudgetFacts(t);
                  const incompleteItems = t.goalDoneness?.incompleteItems || [];
                  const risks = t.goalDoneness?.risks || [];
                  const approvalCandidate = continuationApprovalCandidate(t);
                  const approvalReason = continuationApprovalReason(t);
                  const policy = t.continuationDecision?.policy;
                  const rankingCandidates = policy?.topEligibleCandidates?.slice(0, 3) || [];
                  const showModelRanking =
                    isSuperAdmin && !taskComplete && shouldShowModelRanking(t);
                  const rankingDetails = policy ? modelRankingDetails(policy) : [];
                  const rejectedRankingCount =
                    policy?.rejectedBelowQualityThresholdCount ??
                    policy?.topRejectedCandidates?.length ??
                    0;
                  return (
                    <div
                      key={t.taskId}
                      style={{
                        padding: '12px 16px',
                        borderBottom:
                          i < run.tasks.length - 1 ? '1px solid var(--ide-border)' : 'none',
                      }}
                    >
                      {/* The status badge is a fixed-width COLUMN. "Complete", "Failed",
                          "Needs input", "Needs review" and "In progress" span ~48px of label
                          width, so letting the badge size the first cell started every step title
                          at a different x and the list had no left edge to scan down. */}
                      <div className='rl-row'>
                        <span className='rl-status-col'>
                          <IdeBadge
                            kind={
                              t.status === 'COMPLETE' || t.status === 'SUCCESS'
                                ? 'ok'
                                : t.status === 'FAILED'
                                  ? 'bad'
                                  : 'warn'
                            }
                          >
                            {customerStepStatusLabel(t.status)}
                          </IdeBadge>
                        </span>
                        <span className='rl-row-title'>{safeTitle}</span>
                        <span className='rl-row-meta'>{fmtDur(t.durationMs)}</span>
                        {(t.status === 'FAILED' ||
                          t.status === 'PARTIAL' ||
                          t.status === 'BLOCKED') && (
                          <button
                            className='ide-btn ghost'
                            style={{padding: '3px 8px'}}
                            disabled={busy === t.taskId}
                            onClick={() =>
                              action(
                                t.taskId,
                                () => api.retryTask(runId, t.taskId),
                                () => 'Retry started.',
                                reloadRun,
                              )
                            }
                          >
                            Retry
                          </button>
                        )}
                        {approvalCandidate && (
                          /* Ghost. `primary` is not a defined variant, so this rendered as the
                             accent-filled base — one per blocked step, competing with the
                             surface's single Next-action CTA. */
                          <button
                            className='ide-btn ghost'
                            style={{padding: '3px 8px'}}
                            disabled={busy === `continuation-${t.taskId}`}
                            title='Approve the recommended recovery'
                            onClick={() =>
                              action(
                                `continuation-${t.taskId}`,
                                () => api.approveContinuation(runId, t.taskId),
                                (r) =>
                                  typeof r === 'object' && r && 'message' in r
                                    ? String(r.message)
                                    : 'Continuation approved.',
                                reloadRun,
                              )
                            }
                          >
                            Approve recovery
                          </button>
                        )}
                      </div>
                      <div
                        style={{
                          fontSize: 'var(--ide-t-caption)',
                          color: 'var(--ide-fg-muted)',
                          marginTop: 6,
                        }}
                      >
                        {safeSummary}
                      </div>
                      <div
                        className='ide-mono'
                        style={{
                          fontSize: 'var(--ide-t-caption)',
                          color: 'var(--ide-fg-muted)',
                          marginTop: 4,
                        }}
                      >
                        {(t.complexity || 'complexity pending').toUpperCase()} ·{' '}
                        {t.routingTaskCategory || 'category pending'} ·{' '}
                        {t.routingTier || 'tier pending'} ·{' '}
                        {t.effectiveRouteAttribution === 'LEDGER'
                          ? `${(t.effectiveProvider || 'unknown').toLowerCase()}/${t.effectiveModel || 'unknown'}`
                          : t.effectiveRouteAttribution === 'MIXED'
                            ? 'multiple effective routes'
                            : `${(t.provider || 'unknown').toLowerCase()}/${t.model || t.assignedModel || 'unknown'} (requested)`}
                        {t.routeDiverged ? ' · changed during execution' : ''}
                      </div>
                      {continuationSummary && (
                        <div
                          style={{
                            fontSize: 'var(--ide-t-caption)',
                            color: 'var(--ide-amber)',
                            marginTop: 4,
                          }}
                        >
                          {continuationSummary}
                        </div>
                      )}
                      {limitSummary && (
                        <div
                          style={{
                            fontSize: 'var(--ide-t-caption)',
                            color: 'var(--ide-amber)',
                            marginTop: 4,
                          }}
                        >
                          {limitSummary}
                        </div>
                      )}
                      <RunTechnicalDetails style={{marginTop: 8}}>
                        {safeTitle !== t.title && (
                          <div>
                            <strong>Planner step:</strong> {t.title}
                          </div>
                        )}
                        {t.objective && (
                          <div>
                            <strong>Objective:</strong> {t.objective}
                          </div>
                        )}
                        {t.failureReason && (
                          <div style={{color: 'var(--ide-red)'}}>
                            <strong>Failure:</strong> {t.failureReason}
                          </div>
                        )}
                        <div className='ide-mono'>
                          Requested route: {(t.provider || 'unknown').toLowerCase()} ·{' '}
                          {t.model || t.assignedModel || 'unknown'}
                        </div>
                        <div className='ide-mono'>
                          Effective route:{' '}
                          {t.effectiveRouteAttribution === 'LEDGER'
                            ? `${(t.effectiveProvider || 'unknown').toLowerCase()} · ${t.effectiveModel || 'unknown'}`
                            : t.effectiveRouteAttribution === 'MIXED'
                              ? 'multiple provider/model routes'
                              : 'not yet attributed'}{' '}
                          · {num(t.inputTokens + t.outputTokens)} tokens
                        </div>
                        <div>
                          Routing policy: {t.routingTier || 'pending'} ·{' '}
                          {t.routingTaskCategory || 'category pending'} ·{' '}
                          {t.routingSource || 'source pending'}
                        </div>
                        {goalLine && <div>{goalLine}</div>}
                        {approvalReason && (
                          <div style={{color: 'var(--ide-amber)'}}>{approvalReason}</div>
                        )}
                        {continuationActionLine && <div>{continuationActionLine}</div>}
                        {!taskComplete && t.goalDoneness?.recommendedNextStep && (
                          <div>Recorded next step: {t.goalDoneness.recommendedNextStep}</div>
                        )}
                        {t.goalDoneness?.reason && (
                          <div>Recorded reason: {t.goalDoneness.reason}</div>
                        )}
                        {showModelRanking && policy && (
                          <div
                            style={{
                              border: '1px solid var(--ide-border)',
                              borderRadius: 'var(--ide-r-control)',
                              padding: '7px 8px',
                            }}
                          >
                            <div
                              style={{
                                display: 'flex',
                                gap: 8,
                                alignItems: 'center',
                                flexWrap: 'wrap',
                                marginBottom: 5,
                              }}
                            >
                              <span style={{color: 'var(--ide-fg-bright)'}}>
                                Model route choice
                              </span>
                              <span className='ide-mono'>
                                {modelRankingLabel(policy.rankingPolicy)}
                              </span>
                              {rankingDetails.map((detail) => (
                                <span key={detail}>{detail}</span>
                              ))}
                              {rejectedRankingCount > 0 && (
                                <span>{rejectedRankingCount} below quality bar</span>
                              )}
                            </div>
                            <div style={{display: 'grid', gap: 4}}>
                              {rankingCandidates.map((candidate, idx) => (
                                <div
                                  key={`${candidate.provider || 'provider'}:${candidate.model || idx}`}
                                  style={{
                                    display: 'grid',
                                    gridTemplateColumns: 'repeat(auto-fit, minmax(160px, 1fr))',
                                    gap: 8,
                                    alignItems: 'center',
                                  }}
                                >
                                  <span className='ide-mono' style={{overflowWrap: 'anywhere'}}>
                                    {idx + 1}. {modelRankingCandidateLabel(candidate)}
                                  </span>
                                  <span>{modelRankingCandidateMetrics(candidate)}</span>
                                </div>
                              ))}
                            </div>
                          </div>
                        )}
                        {budgetFacts.length > 0 && (
                          <div
                            style={{
                              display: 'grid',
                              gridTemplateColumns: 'repeat(auto-fit, minmax(140px, 1fr))',
                              gap: 6,
                            }}
                          >
                            {budgetFacts.map((fact) => (
                              <div
                                key={fact.k}
                                style={{
                                  border: '1px solid var(--ide-border)',
                                  borderRadius: 'var(--ide-r-control)',
                                  padding: '6px 8px',
                                  minWidth: 0,
                                }}
                              >
                                <div
                                  style={{
                                    fontSize: 'var(--ide-t-caption)',
                                    textTransform: 'uppercase',
                                  }}
                                >
                                  {fact.k}
                                </div>
                                <div className='ide-mono'>{fact.v}</div>
                              </div>
                            ))}
                          </div>
                        )}
                        {(incompleteItems.length > 0 || risks.length > 0) && (
                          <div
                            style={{
                              display: 'grid',
                              gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
                              gap: 8,
                            }}
                          >
                            {incompleteItems.length > 0 && (
                              <div>
                                <div style={{color: 'var(--ide-fg-bright)'}}>Incomplete</div>
                                {incompleteItems.map((item, idx) => (
                                  <div key={`${idx}:${item}`}>- {item}</div>
                                ))}
                              </div>
                            )}
                            {risks.length > 0 && (
                              <div>
                                <div style={{color: 'var(--ide-fg-bright)'}}>Risks</div>
                                {risks.map((risk, idx) => (
                                  <div key={`${idx}:${risk}`}>- {risk}</div>
                                ))}
                              </div>
                            )}
                          </div>
                        )}
                        {!!t.goalDoneness?.evidence?.length && (
                          <div>
                            <div style={{color: 'var(--ide-fg-bright)'}}>Evidence</div>
                            <ul style={{margin: '4px 0 0', paddingLeft: 18}}>
                              {t.goalDoneness.evidence.map((item, idx) => (
                                <li key={`${idx}:${item}`}>{item}</li>
                              ))}
                            </ul>
                          </div>
                        )}
                      </RunTechnicalDetails>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        )}

        {/* ── Logs ── */}
        {tab === 'Logs' &&
          (() => {
            // Drop the RUN_DETAIL dump events before rendering (founder report #4) so the
            // Logs tab shows readable lines, not the raw run-detail JSON. Mirrors the
            // live console's skip in hooks/useSse.ts.
            const visibleLog = eventLog?.filter((ev) => !isNoisyLogEvent(ev)) ?? null;
            return (
              <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
                <h1 className='ide-h1 ide-head-row'>
                  Activity log{visibleLog?.length ? ` · ${visibleLog.length}` : ''}{' '}
                  <span className='ide-mono ide-head-note'>
                    {eventReplay?.available && eventReplay.retainedUntil
                      ? `· replay until ${new Date(eventReplay.retainedUntil).toLocaleString()}`
                      : '· replay kept up to 24h'}
                  </span>
                  <span style={{flex: 1}} />
                  {/* RES-6 — the replay is a snapshot; let the user re-pull it. */}
                  <button
                    className='ide-btn ghost'
                    style={{padding: '3px 10px', fontSize: 'var(--ide-t-caption)'}}
                    onClick={() => void loadEventLog().catch(() => {})}
                  >
                    <RotateCw
                      className='rl-icon'
                      size='1em'
                      strokeWidth={1.75}
                      aria-hidden='true'
                    />
                    Refresh
                  </button>
                </h1>
                {visibleLog == null ? (
                  <IdeLoader label='Loading event log…' />
                ) : visibleLog.length === 0 ? (
                  <div className='ide-empty'>
                    {eventReplay?.reason === 'STORE_UNAVAILABLE'
                      ? 'Activity replay is temporarily unavailable. Refresh to try again.'
                      : 'No activity is retained for this run. Replay expires 24 hours after the last event.'}
                  </div>
                ) : (
                  <div
                    style={{
                      borderRadius: 'var(--ide-r-card)',
                      border: '1px solid var(--ide-border)',
                      background: 'var(--ide-bg-panel)',
                      padding: 8,
                    }}
                  >
                    {visibleLog.map((ev, i) => {
                      const label = logLabel(ev.type);
                      const t = (ev.type || 'log').toLowerCase();
                      const meta = logMeta(ev);
                      const color = t.includes('tool')
                        ? 'var(--ide-accent)'
                        : t.includes('llm') || t.includes('completion')
                          ? 'var(--ide-green)'
                          : t.includes('fail') || t.includes('error')
                            ? 'var(--ide-red)'
                            : t.includes('warn')
                              ? 'var(--ide-yellow)'
                              : 'var(--ide-fg-muted)';
                      return (
                        <div key={i} className='ide-log-row'>
                          {(() => {
                            const Glyph = logIcon(ev.type);
                            return (
                              <Glyph
                                size={14}
                                strokeWidth={1.75}
                                style={{flexShrink: 0, color}}
                                aria-hidden='true'
                              />
                            );
                          })()}
                          <span
                            className='ide-mono'
                            style={{
                              color,
                              fontSize: 'var(--ide-t-caption)',
                              paddingTop: 2,
                              overflow: 'hidden',
                              textOverflow: 'ellipsis',
                              whiteSpace: 'nowrap',
                            }}
                            title={ev.type || 'log'}
                          >
                            {label}
                          </span>
                          <span
                            className='ide-mono'
                            style={{
                              color: 'var(--ide-fg-muted)',
                              fontSize: 'var(--ide-t-caption)',
                              paddingTop: 2,
                            }}
                          >
                            {ev.timestamp != null
                              ? new Date(ev.timestamp as string | number).toLocaleTimeString()
                              : '—'}
                          </span>
                          <span style={{minWidth: 0}}>
                            <span style={{display: 'block', wordBreak: 'break-word'}}>
                              {logMessage(ev)}
                            </span>
                            {meta.length > 0 && (
                              <span
                                style={{
                                  display: 'flex',
                                  flexWrap: 'wrap',
                                  gap: 6,
                                  marginTop: 5,
                                }}
                              >
                                {meta.map((m) => (
                                  <span
                                    key={m}
                                    className='ide-mono'
                                    style={{
                                      border: '1px solid var(--ide-border)',
                                      borderRadius: 999,
                                      padding: '1px 6px',
                                      color: 'var(--ide-fg-muted)',
                                      fontSize: 'var(--ide-t-caption)',
                                      background:
                                        'color-mix(in srgb, var(--ide-bg-widget) 78%, transparent)',
                                    }}
                                  >
                                    {m}
                                  </span>
                                ))}
                              </span>
                            )}
                          </span>
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            );
          })()}

        {/* ── Timeline ── */}
        {tab === 'Timeline' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1'>Timeline</h1>
            {timeline && (timeline.tasks || []).length > 0 && (
              <div className='ide-card' style={{marginBottom: 12}}>
                <RunTimeline tasks={timeline.tasks} />
              </div>
            )}
            {timelineFailure ? (
              <LoadError failure={timelineFailure} what='timeline data' />
            ) : timeline == null ? (
              <IdeLoader label='Loading timeline…' />
            ) : (timeline.tasks || []).length === 0 ? (
              <div className='ide-empty'>No timeline data yet. Tasks populate as the run runs.</div>
            ) : (
              <div className='ide-card'>
                {(() => {
                  const allTasks = timeline.tasks || [];
                  const nowMs = Date.now();
                  const chartTasks = allTasks.flatMap((task) => {
                    const timing = timelineTiming(task, nowMs);
                    return timing ? [{task, timing}] : [];
                  });
                  if (chartTasks.length === 0) {
                    return (
                      <div className='ide-empty'>
                        Timing data is unavailable for these tasks. Their status is still shown
                        above.
                      </div>
                    );
                  }
                  const starts = chartTasks.map(({timing}) => timing.startMs);
                  const ends = chartTasks.map(({timing}) => timing.endMs);
                  const minT = Math.min(...starts);
                  const maxT = Math.max(...ends);
                  const span = Math.max(1, maxT - minT);
                  return chartTasks.map(({task: t, timing}, i) => {
                    const start = timing.startMs;
                    const end = timing.endMs;
                    const leftPct = ((start - minT) / span) * 100;
                    const widthPct = Math.max(2, ((end - start) / span) * 100);
                    const st = (t.status || '').toUpperCase();
                    const done = st === 'COMPLETED' || st === 'COMPLETE' || st === 'DONE';
                    const failed = st === 'FAILED';
                    return (
                      <div key={t.taskId || i} style={{marginBottom: 14}}>
                        <div
                          style={{
                            display: 'flex',
                            justifyContent: 'space-between',
                            gap: 8,
                            marginBottom: 5,
                          }}
                        >
                          <span
                            style={{
                              fontSize: 'var(--ide-t-body)',
                              color: 'var(--ide-fg-bright)',
                              flex: 1,
                              minWidth: 0,
                              whiteSpace: 'nowrap',
                              overflow: 'hidden',
                              textOverflow: 'ellipsis',
                            }}
                          >
                            {t.title || `Task ${i + 1}`}
                          </span>
                          <span
                            className='ide-mono'
                            style={{
                              fontSize: 'var(--ide-t-caption)',
                              color: 'var(--ide-fg-muted)',
                              flexShrink: 0,
                            }}
                          >
                            {fmtDur(timing.durationMs)}
                          </span>
                        </div>
                        <div
                          style={{
                            position: 'relative',
                            height: 8,
                            background: 'var(--ide-bg)',
                            borderRadius: 'var(--ide-r-control)',
                            overflow: 'hidden',
                          }}
                        >
                          <div
                            style={{
                              position: 'absolute',
                              left: `${leftPct}%`,
                              width: `${widthPct}%`,
                              top: 0,
                              bottom: 0,
                              borderRadius: 'var(--ide-r-control)',
                              background: failed
                                ? 'var(--ide-red)'
                                : done
                                  ? 'var(--ide-green)'
                                  : 'var(--ide-yellow)',
                            }}
                          />
                        </div>
                      </div>
                    );
                  });
                })()}
              </div>
            )}
          </div>
        )}

        {/* ── Validation ── */}
        {tab === 'Validation' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1' style={{display: 'flex', alignItems: 'center', gap: 10}}>
              Evidence
              {report && (
                <button
                  className='ide-btn ghost'
                  style={{marginLeft: 'auto', padding: '4px 10px'}}
                  onClick={() =>
                    action(
                      'pdf2',
                      () => api.downloadValidationReportPdf(runId),
                      () => 'Downloaded.',
                    )
                  }
                >
                  <Download className='rl-icon' size='1em' strokeWidth={1.75} aria-hidden='true' />
                  PDF
                </button>
              )}
            </h1>
            <div className='ide-h2'>Publication trust boundary</div>
            {publicationFailure && (
              <LoadError
                failure={publicationFailure}
                what='publication eligibility'
                onRetry={reloadPublicationEligibility}
              />
            )}
            <div className='ide-card' style={{padding: 0}}>
              {trustFacts.map((fact) => (
                <div key={fact.label} className='ide-trust-row'>
                  <span className='ide-trust-label'>{fact.label}</span>
                  {/* Verdict pill and value share a row; the pill is a fixed
                      column on wide viewports so every row's evidence text
                      starts at the same x, and the whole row stacks on phones
                      rather than squeezing the value into ~50px. */}
                  <div className='ide-trust-verdict'>
                    <IdeBadge kind={fact.kind === 'neutral' ? 'warn' : fact.kind}>
                      {fact.kind === 'ok'
                        ? 'PASS'
                        : fact.kind === 'bad'
                          ? 'BLOCK'
                          : fact.kind === 'warn'
                            ? 'UNKNOWN'
                            : 'INFO'}
                    </IdeBadge>
                    <span className='ide-mono ide-trust-value'>{fact.value}</span>
                  </div>
                </div>
              ))}
            </div>
            {correctionHistory.map((entry, index) => (
              <CorrectionEvidenceCard
                key={`${entry.taskId}:${entry.actionIndex}`}
                action={entry.action}
                taskTitle={entry.taskTitle}
                ordinal={index + 1}
                total={correctionHistory.length}
              />
            ))}
            {publication && !publication.eligible && (
              <div className='ide-card' role='alert'>
                <div style={{fontWeight: 600}}>{publication.reason}</div>
                {publication.remediation && (
                  <div
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      color: 'var(--ide-fg-muted)',
                      marginTop: 6,
                    }}
                  >
                    {publication.remediation}
                  </div>
                )}
                <div className='ide-mono' style={{fontSize: 'var(--ide-t-caption)', marginTop: 6}}>
                  {publication.retryable
                    ? 'Safe to retry after remediation'
                    : 'Direct retry blocked'}
                </div>
              </div>
            )}
            {reportFailure ? (
              <LoadError failure={reportFailure} what='evidence report' onRetry={reloadReport} />
            ) : storedReport && !report ? (
              <div className='ide-note warn'>
                {reportPipelineLabel(storedReport)}. This report does not provide current workspace
                evidence.
              </div>
            ) : !report ? (
              durableFailureEvidence ? (
                <div className='ide-card' role='alert'>
                  <div style={{fontWeight: 600}}>{durableFailureEvidence.title}</div>
                  <div
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      color:
                        durableFailureEvidence.kind === 'bad'
                          ? 'var(--ide-red)'
                          : 'var(--ide-fg-muted)',
                      marginTop: 6,
                    }}
                  >
                    {durableFailureEvidence.detail}
                  </div>
                  {durableFailureEvidence.nextAction && (
                    <div
                      style={{
                        fontSize: 'var(--ide-t-caption)',
                        color: 'var(--ide-fg-muted)',
                        marginTop: 8,
                      }}
                    >
                      Next: {durableFailureEvidence.nextAction}
                    </div>
                  )}
                  {durableFailureEvidence.supportCode && (
                    <div
                      style={{
                        fontSize: 'var(--ide-t-caption)',
                        color: 'var(--ide-fg-muted)',
                        marginTop: 8,
                      }}
                    >
                      Support code: {durableFailureEvidence.supportCode}
                    </div>
                  )}
                  <div
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      color: 'var(--ide-fg-muted)',
                      marginTop: 8,
                    }}
                  >
                    {missingValidationReportExplanation(run)}
                  </div>
                </div>
              ) : (
                <div className='ide-empty'>No evidence report.</div>
              )
            ) : (
              <>
                <div className='ide-card'>
                  <Kv k='Pipeline' v={reportPipelineLabel(report)} />
                  <Kv k='Model' v={reportModelDisplay(report)} />
                  <Kv k='Files generated' v={report.filesGenerated} />
                  <Kv k='Build breakers' v={report.buildBreakers} />
                  <Kv k='Review failures' v={report.reviewFailures} />
                  <Kv k='Issues caught' v={report.issuesCaught} />
                </div>
                {report.runGoalDecision && (
                  <>
                    <div className='ide-h2'>Final goal proof</div>
                    <div className='ide-card'>
                      <div style={{display: 'flex', alignItems: 'center', gap: 8}}>
                        <IdeBadge kind={goalEvidenceKind(report.runGoalDecision)}>
                          {goalEvidenceLabel(report.runGoalDecision)}
                        </IdeBadge>
                        {report.runGoalDecision.recommendedDecision && (
                          <span className='ide-mono' style={{fontSize: 'var(--ide-t-caption)'}}>
                            {goalDecisionLabel(report.runGoalDecision.recommendedDecision)}
                          </span>
                        )}
                      </div>
                      {/* Disclosure-only proof gap: informational copy, never warning styling. */}
                      {(independentProofGapNotice(report.runGoalDecision) ||
                        goalDecisionHelp(report.runGoalDecision.recommendedDecision)) && (
                        <div
                          style={{
                            fontSize: 'var(--ide-t-caption)',
                            marginTop: 8,
                            color: 'var(--ide-fg-muted)',
                          }}
                        >
                          {independentProofGapNotice(report.runGoalDecision) ??
                            goalDecisionHelp(report.runGoalDecision.recommendedDecision)}
                        </div>
                      )}
                      {report.runGoalDecision.goalSummary && (
                        <div style={{fontSize: 'var(--ide-t-caption)', marginTop: 8}}>
                          Goal: {report.runGoalDecision.goalSummary}
                        </div>
                      )}
                      {goalProofReferences.length > 0 ? (
                        <div style={{marginTop: 10}}>
                          <div
                            className='ide-mono'
                            style={{fontSize: 'var(--ide-t-caption)', color: 'var(--ide-fg-muted)'}}
                          >
                            Decision evidence
                          </div>
                          {goalProofReferences.map((reference) => (
                            <div
                              key={reference.evidenceId}
                              style={{
                                marginTop: 7,
                                paddingTop: 7,
                                borderTop: '1px solid var(--ide-border)',
                              }}
                            >
                              {/* Server-chosen evidence identifiers are long and exact; the row
                                  wraps rather than pushing them past the card edge at 375px. */}
                              <div className='rl-row' style={{gap: 8}}>
                                <span className='rl-status-col'>
                                  <IdeBadge kind={goalProofKind(reference.proofStatus)}>
                                    {goalProofLabel(reference.proofStatus)}
                                  </IdeBadge>
                                </span>
                                <span
                                  className='rl-row-title'
                                  style={{fontSize: 'var(--ide-t-caption)', fontWeight: 600}}
                                >
                                  {reference.label}
                                </span>
                                <span
                                  className='ide-mono rl-break'
                                  style={{
                                    fontSize: 'var(--ide-t-caption)',
                                    color: 'var(--ide-fg-muted)',
                                  }}
                                >
                                  {reference.observedStatus}
                                </span>
                              </div>
                              {(reference.source || reference.confidence) && (
                                <div
                                  className='ide-mono rl-break'
                                  style={{
                                    fontSize: 'var(--ide-t-caption)',
                                    color: 'var(--ide-fg-muted)',
                                    marginTop: 4,
                                  }}
                                >
                                  {[reference.source, reference.confidence]
                                    .filter(Boolean)
                                    .join(' · ')}
                                </div>
                              )}
                              {reference.artifact && (
                                <div
                                  className='ide-mono rl-break'
                                  style={{
                                    fontSize: 'var(--ide-t-caption)',
                                    color: 'var(--ide-fg-muted)',
                                    marginTop: 3,
                                  }}
                                >
                                  {reference.artifact}
                                  {reference.total != null && reference.observed != null
                                    ? ` · ${reference.observed}/${reference.total}`
                                    : ''}
                                </div>
                              )}
                            </div>
                          ))}
                        </div>
                      ) : (
                        <>
                          {report.runGoalDecision.reason && (
                            <div style={{fontSize: 'var(--ide-t-body)', marginTop: 8}}>
                              {report.runGoalDecision.reason}
                            </div>
                          )}
                          {report.runGoalDecision.recommendedNextStep && (
                            <div
                              style={{
                                fontSize: 'var(--ide-t-caption)',
                                marginTop: 8,
                                color: 'var(--ide-fg-muted)',
                              }}
                            >
                              Next: {report.runGoalDecision.recommendedNextStep}
                            </div>
                          )}
                        </>
                      )}
                      {goalProofReferences.length === 0 &&
                        report.runGoalDecision.incompleteItems &&
                        report.runGoalDecision.incompleteItems.length > 0 && (
                          <div style={{marginTop: 10}}>
                            <div
                              className='ide-mono'
                              style={{
                                fontSize: 'var(--ide-t-caption)',
                                color: 'var(--ide-fg-muted)',
                              }}
                            >
                              Remaining proof
                            </div>
                            <ul
                              style={{
                                margin: '6px 0 0 18px',
                                padding: 0,
                                fontSize: 'var(--ide-t-caption)',
                              }}
                            >
                              {report.runGoalDecision.incompleteItems.slice(0, 4).map((item, i) => (
                                <li key={i}>{item}</li>
                              ))}
                            </ul>
                          </div>
                        )}
                      {goalProofReferences.length === 0 &&
                        report.runGoalDecision.risks &&
                        report.runGoalDecision.risks.length > 0 && (
                          <div style={{marginTop: 10}}>
                            <div
                              className='ide-mono'
                              style={{
                                fontSize: 'var(--ide-t-caption)',
                                color: 'var(--ide-fg-muted)',
                              }}
                            >
                              Risks
                            </div>
                            <ul
                              style={{
                                margin: '6px 0 0 18px',
                                padding: 0,
                                fontSize: 'var(--ide-t-caption)',
                              }}
                            >
                              {report.runGoalDecision.risks.slice(0, 4).map((risk, i) => (
                                <li key={i}>{risk}</li>
                              ))}
                            </ul>
                          </div>
                        )}
                    </div>
                  </>
                )}
                {report.verificationLedger && report.verificationLedger.length > 0 && (
                  <>
                    <div className='ide-h2'>Evidence ledger</div>
                    <div className='ide-card' style={{padding: 0}}>
                      {report.verificationLedger.map((e, i) => (
                        <div
                          key={e.id || i}
                          style={{
                            padding: '11px 16px',
                            borderBottom:
                              i < (report.verificationLedger?.length ?? 0) - 1
                                ? '1px solid var(--ide-border)'
                                : 'none',
                          }}
                        >
                          {/* At 375px these rows measured 443px inside a 335px card with overflow
                              visible, so the confidence and the tail of the source identifier were
                              simply unreachable. An evidence identifier must stay exact, so it
                              wraps rather than truncating. */}
                          <div className='rl-row' style={{gap: 8}}>
                            <span className='rl-status-col'>
                              <IdeBadge kind={evidenceKind(e.status)}>{e.status}</IdeBadge>
                            </span>
                            <span className='rl-row-title' style={{fontWeight: 600}}>
                              {e.label}
                            </span>
                            <span
                              className='ide-mono rl-break'
                              style={{
                                fontSize: 'var(--ide-t-caption)',
                                color: 'var(--ide-fg-muted)',
                              }}
                            >
                              {e.source}
                            </span>
                            <span
                              className='ide-mono'
                              style={{
                                flex: '0 0 auto',
                                fontSize: 'var(--ide-t-caption)',
                                color: confidenceColor(e.confidence),
                                marginLeft: 'auto',
                              }}
                            >
                              {e.confidence}
                            </span>
                          </div>
                          <div style={{fontSize: 'var(--ide-t-body)', marginTop: 4}}>
                            {e.summary}
                          </div>
                          <div
                            className='ide-mono rl-break'
                            style={{
                              fontSize: 'var(--ide-t-caption)',
                              color: 'var(--ide-fg-muted)',
                              marginTop: 4,
                            }}
                          >
                            {e.artifact}
                            {e.total != null && e.observed != null
                              ? ` · ${e.observed}/${e.total}`
                              : ''}
                          </div>
                        </div>
                      ))}
                    </div>
                  </>
                )}
                <div className='ide-h2'>Issues · {issues.length}</div>
                {issues.length === 0 ? (
                  <div className='ide-empty'>No issues flagged.</div>
                ) : (
                  <div className='ide-card' style={{padding: 0}}>
                    {issues.map((is, i) => {
                      const sv = SEV[is.severity] ?? {l: is.severity, k: 'warn' as const};
                      return (
                        <div
                          key={i}
                          style={{
                            padding: '11px 16px',
                            borderBottom:
                              i < issues.length - 1 ? '1px solid var(--ide-border)' : 'none',
                          }}
                        >
                          <div className='rl-row' style={{gap: 8}}>
                            <span className='rl-status-col'>
                              <IdeBadge kind={sv.k}>{sv.l}</IdeBadge>
                            </span>
                            {is.filePath && (
                              <span
                                className='ide-mono rl-break'
                                style={{
                                  flex: '1 1 12ch',
                                  fontSize: 'var(--ide-t-caption)',
                                  color: 'var(--ide-fg-muted)',
                                }}
                              >
                                {is.filePath}
                              </span>
                            )}
                            <span
                              style={{
                                flex: '0 0 auto',
                                fontSize: 'var(--ide-t-caption)',
                                color: 'var(--ide-fg-muted)',
                                marginLeft: 'auto',
                              }}
                            >
                              {is.stage}
                            </span>
                          </div>
                          <div style={{fontSize: 'var(--ide-t-body)', marginTop: 4}}>
                            {is.description}
                          </div>
                          {is.fix && (
                            <div
                              style={{
                                fontSize: 'var(--ide-t-caption)',
                                color: 'var(--ide-green)',
                                marginTop: 3,
                              }}
                            >
                              Fix: {is.fix}
                            </div>
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </>
            )}
          </div>
        )}

        {/* ── Cost ── */}
        {tab === 'Cost' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1'>Cost</h1>
            <div className='ide-card'>
              <Kv k='AI credits used' v={run?.aiCreditsCharged ?? '—'} />
              <Kv k='Run credits reserved' v={creditsReservedDisplay(run)} />
              <Kv k='Input tokens' v={num(costEvidence?.inputTokens ?? run?.totalInputTokens)} />
              <Kv k='Output tokens' v={num(costEvidence?.outputTokens ?? run?.totalOutputTokens)} />
              <Kv k='Cache-read tokens' v={num(costEvidence?.cacheReadTokens)} />
              <Kv k='Cache-write tokens' v={num(costEvidence?.cacheWriteTokens)} />
              <Kv
                k='Reasoning tokens (included in output)'
                v={num(costEvidence?.reasoningTokens)}
              />
              {costEvidence && (
                <>
                  <Kv
                    k='Physical provider attempts'
                    v={num(costEvidence.physicalAttempts ?? costEvidence.stepCallsTotal)}
                  />
                  <Kv
                    k='Successful provider calls'
                    v={num(costEvidence.successfulCalls ?? costEvidence.calls)}
                  />
                  <Kv k='Failed provider attempts' v={num(costEvidence.failedAttempts)} />
                </>
              )}
              {isSuperAdmin && (
                <>
                  <Kv k='Actual cost' v={usd(costEvidence?.costUsd ?? run?.actualCostUsd)} />
                  <Kv k='Requested voluntary cap' v={usd(run?.userCostCapUsd)} />
                  <Kv k='Hard cap' v={usd(run?.hardCapUsd)} />
                  <Kv
                    k='Estimate range'
                    v={
                      run?.costEstimateLow != null
                        ? `${usd(run.costEstimateLow)} – ${usd(run.costEstimateHigh)}`
                        : '—'
                    }
                  />
                </>
              )}
            </div>
            {!hasCostEvidence && failedTerminal && (
              <div className='ide-note warn' style={{marginTop: 12}}>
                No token or AI-credit usage was recorded for this failed run. That usually means the
                run stopped before a billable provider response, for example provider authentication
                failure or tool setup failure.
              </div>
            )}
            {isSuperAdmin && (
              <>
                <div className='ide-h2'>Per phase</div>
                <div className='ide-card'>
                  {phaseCostRows(run, costEvidence).map(([label, cost]) => (
                    <Kv key={label} k={label} v={usd(cost)} />
                  ))}
                </div>
                <div className='ide-h2'>Pipeline agents</div>
                <div className='ide-card'>
                  {(run?.agentTokens ?? []).length === 0 ? (
                    <div className='ide-empty'>No persisted agent-token attribution.</div>
                  ) : (
                    run?.agentTokens?.map((agent, index) => (
                      <div
                        key={`${agent.role}-${index}`}
                        className='ide-kv'
                        style={{alignItems: 'start'}}
                      >
                        <span>{agent.role}</span>
                        <span
                          className='ide-mono'
                          style={{fontSize: 'var(--ide-t-caption)', textAlign: 'right'}}
                        >
                          {agent.provider || '—'} · {agent.model || '—'}
                          <br />
                          {agent.inputTokens.toLocaleString()} in ·{' '}
                          {agent.outputTokens.toLocaleString()} out
                        </span>
                      </div>
                    ))
                  )}
                </div>
                <div className='ide-h2'>Provider calls</div>
                <div className='ide-card' style={{overflowX: 'auto'}}>
                  {costEvidenceFailure ? (
                    <LoadError failure={costEvidenceFailure} what='per-call attribution' />
                  ) : stepCalls.kind === 'restricted' ? (
                    // RR-1552 — the ledger exposes per-attempt key source, routing and spend, so
                    // the backend restricts it to org admins. Saying "none available" here would
                    // be a claim about the run; this is a claim about the reader's access.
                    <div className='ide-empty'>
                      Per-call attribution is restricted to organization admins.
                      {stepCalls.total > 0
                        ? ` This run recorded ${stepCalls.total.toLocaleString()} provider ${
                            stepCalls.total === 1 ? 'call' : 'calls'
                          }; the totals above include them.`
                        : ' The totals above still reflect the full run.'}
                    </div>
                  ) : stepCalls.kind === 'unavailable' ? (
                    <div className='ide-empty'>Per-call attribution has not been loaded.</div>
                  ) : stepCalls.kind !== 'rows' ? (
                    <div className='ide-empty'>
                      No per-call attribution is available for this run.
                    </div>
                  ) : (
                    <table
                      style={{
                        width: '100%',
                        borderCollapse: 'collapse',
                        fontSize: 'var(--ide-t-caption)',
                      }}
                    >
                      <thead>
                        <tr style={{textAlign: 'left', color: 'var(--ide-fg-muted)'}}>
                          <th>Role / task</th>
                          <th>Provider / model</th>
                          <th>Tokens</th>
                          <th>Cache / reasoning</th>
                          <th>Attempt</th>
                          <th style={{textAlign: 'right'}}>Cost</th>
                        </tr>
                      </thead>
                      <tbody>
                        {stepCalls.rows.map((call) => (
                          <tr key={call.id} style={{borderTop: '1px solid var(--ide-border)'}}>
                            <td style={{padding: '7px 8px 7px 0'}}>
                              {call.agentRole || 'unattributed'}
                              <div style={{color: 'var(--ide-fg-muted)'}}>
                                {call.taskId || call.stepId || 'run-level'}
                              </div>
                            </td>
                            <td>
                              {call.provider || '—'}
                              <div className='ide-mono'>{call.model || '—'}</div>
                            </td>
                            <td>
                              {call.inputTokens.toLocaleString()} in ·{' '}
                              {call.outputTokens.toLocaleString()} out
                            </td>
                            <td>
                              {call.cacheReadTokens.toLocaleString()} read ·{' '}
                              {call.cacheWriteTokens.toLocaleString()} write
                              <div>{call.reasoningTokens.toLocaleString()} reasoning</div>
                            </td>
                            <td
                              title={[
                                call.physicalAttemptId && `physical: ${call.physicalAttemptId}`,
                                call.parentAttemptId && `parent: ${call.parentAttemptId}`,
                                call.logicalCallId && `logical: ${call.logicalCallId}`,
                                call.errorCode && `error: ${call.errorCode}`,
                                call.error,
                              ]
                                .filter(Boolean)
                                .join('\n')}
                            >
                              {attemptSummary(call)}
                              <div
                                style={{
                                  color:
                                    call.attemptStatus === 'SUCCESS'
                                      ? 'var(--ide-green)'
                                      : 'var(--ide-yellow)',
                                }}
                              >
                                {call.attemptStatus || 'status unavailable'}
                              </div>
                              {call.parentAttemptId && (
                                <div className='ide-mono' style={{color: 'var(--ide-fg-muted)'}}>
                                  parent …{call.parentAttemptId.slice(-10)}
                                </div>
                              )}
                            </td>
                            <td
                              style={{textAlign: 'right'}}
                              title={
                                knownCallCost(call) === null
                                  ? 'Provider spend was not reported or could not be projected.'
                                  : undefined
                              }
                            >
                              {knownCallCost(call) === null ? 'Unknown' : usd(knownCallCost(call))}
                            </td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  )}
                  {stepCalls.kind === 'rows' && stepCalls.hasMore && (
                    // RR-1558 paged the ledger newest-first. Without this the table silently
                    // looks like the complete history of the run.
                    <div
                      style={{
                        marginTop: 8,
                        fontSize: 'var(--ide-t-caption)',
                        color: 'var(--ide-fg-muted)',
                      }}
                    >
                      Showing the {stepCalls.rows.length.toLocaleString()} most recent of{' '}
                      {stepCalls.total.toLocaleString()} provider calls.
                    </div>
                  )}
                </div>
                {(() => {
                  const reconciliation = costReconciliation(costEvidence);
                  if (!reconciliation) return null;
                  return (
                    <div className='ide-card' style={{marginTop: 12}}>
                      <Kv k='Displayed run total' v={usd(reconciliation.total)} />
                      <Kv k='Attributed provider calls' v={usd(reconciliation.attributed)} />
                      <Kv
                        k={
                          reconciliation.reconciled
                            ? 'Unattributed remainder'
                            : 'Unattributed / pending attribution'
                        }
                        v={usd(reconciliation.remainder)}
                      />
                    </div>
                  );
                })()}
              </>
            )}
          </div>
        )}

        {/* ── PR ── */}
        {tab === 'PR' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1'>Pull request</h1>
            {/* RR-762 — consume the provider-neutral SCM PR URL (scmPrUrl || githubPrUrl) and label
                by the actual provider, so Bitbucket/provider-neutral runs are not shown as having no
                PR and prompted to configure GitHub. */}
            {prUrl ? (
              <>
                <div className='ide-card'>
                  <div
                    className='ide-mono'
                    style={{
                      fontSize: 'var(--ide-t-caption)',
                      wordBreak: 'break-all',
                      marginBottom: 10,
                    }}
                  >
                    {prUrl}
                  </div>
                  <a className='ide-btn' href={prUrl} target='_blank' rel='noreferrer'>
                    <ExternalLink
                      className='rl-icon'
                      size='1em'
                      strokeWidth={1.75}
                      aria-hidden='true'
                    />
                    Open on {scmProviderLabel(run?.scmProvider)}
                  </a>
                </div>
                <RunPrCiPanel runId={runId} />
                <PrCommentInbox runId={runId} variant='ide' />
              </>
            ) : (
              <div className='ide-card'>
                <div style={{marginBottom: 10, color: 'var(--ide-fg-muted)'}}>
                  {artifactActions.push
                    ? 'No pull request yet. Push the generated changes when you are ready to open one. Pushing requires a connected repository provider under Integrations.'
                    : `No pull request can be opened. ${artifactActions.publicationReason || artifactActions.workspaceReason}`}
                </div>
                <button
                  className='ide-btn'
                  disabled={busy === 'push' || !artifactActions.push}
                  title={
                    !artifactActions.push
                      ? artifactActions.publicationReason || artifactActions.workspaceReason
                      : undefined
                  }
                  onClick={() =>
                    action('push', () => api.pushToScm(runId), pushOutcomeMessage, reloadRun)
                  }
                >
                  {busy === 'push' ? (
                    'Pushing…'
                  ) : (
                    <>
                      <ArrowUpFromLine
                        className='rl-icon'
                        size='1em'
                        strokeWidth={1.75}
                        aria-hidden='true'
                      />
                      Push changes
                    </>
                  )}
                </button>
              </div>
            )}
          </div>
        )}

        {/* ── Screens ── static UI render; builds and deploys nothing. */}
        {tab === 'Screens' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1'>Screens</h1>
            <IdeRunScreens
              runId={runId}
              hasProducedWorkspace={artifactActions.preview}
              unavailableReason={artifactActions.workspaceReason}
            />
          </div>
        )}

        {/* ── Tests ── */}
        {tab === 'Tests' && (
          <div className='ide-pane' style={{position: 'absolute', inset: 0, overflowY: 'auto'}}>
            <h1 className='ide-h1' style={{display: 'flex', alignItems: 'center', gap: 10}}>
              Tests
              <button
                className='ide-btn ghost'
                style={{marginLeft: 'auto', padding: '4px 10px'}}
                disabled={busy === 'runtests' || testRunPending || !canRerunTests}
                title={
                  canRerunTests
                    ? 'Queue a test run for this workspace'
                    : 'No generated code or test plan is available to re-run'
                }
                onClick={() => void rerunTests()}
              >
                {testRunPending ? (
                  'Tests running…'
                ) : (
                  <>
                    <RotateCw
                      className='rl-icon'
                      size='1em'
                      strokeWidth={1.75}
                      aria-hidden='true'
                    />
                    Re-run tests
                  </>
                )}
              </button>
            </h1>
            {testRunPending && (
              <div className='ide-card' style={{marginBottom: 12, color: 'var(--ide-blue)'}}>
                Tests are running against the preview. This panel will refresh automatically.
              </div>
            )}
            {testsFailure ? (
              <LoadError failure={testsFailure} what='test results' />
            ) : !tests ? (
              <div className='ide-empty'>{noCodeTestMessage}</div>
            ) : (
              <>
                <div className='ide-card' style={{display: 'flex', gap: 18}}>
                  <div>
                    <div style={{fontSize: 'var(--ide-t-title)', fontWeight: 700}}>
                      {testsSummary?.headline}
                    </div>
                    <div style={{fontSize: 'var(--ide-t-caption)', color: 'var(--ide-fg-muted)'}}>
                      {testsSummary?.label}
                    </div>
                  </div>
                  {testsSummary?.measured && (
                    <>
                      <div>
                        <div
                          style={{
                            fontSize: 'var(--ide-t-title)',
                            fontWeight: 700,
                            color: 'var(--ide-red)',
                          }}
                        >
                          {tests.failed}
                        </div>
                        <div
                          style={{fontSize: 'var(--ide-t-caption)', color: 'var(--ide-fg-muted)'}}
                        >
                          failed
                        </div>
                      </div>
                      <div>
                        <div style={{fontSize: 'var(--ide-t-title)', fontWeight: 700}}>
                          {tests.errors}
                        </div>
                        <div
                          style={{fontSize: 'var(--ide-t-caption)', color: 'var(--ide-fg-muted)'}}
                        >
                          errors
                        </div>
                      </div>
                    </>
                  )}
                  <div
                    style={{
                      marginLeft: 'auto',
                      alignSelf: 'center',
                      fontSize: 'var(--ide-t-caption)',
                      color: 'var(--ide-fg-muted)',
                    }}
                  >
                    {fmtDur(tests.executionDurationMs)}
                  </div>
                </div>
                {testsSummary?.explanation && (
                  <div className='ide-card' style={{marginTop: 10, color: 'var(--ide-yellow)'}}>
                    {testsSummary.explanation}
                  </div>
                )}
                {testsSummary?.measured && !testProof.functional && (
                  <div className='ide-card' style={{marginTop: 10, color: 'var(--ide-yellow)'}}>
                    {testProof.workspaceOnly
                      ? 'Execution scope: workspace test suite. These fresh results are code-level evidence, not end-to-end proof of the deployed product.'
                      : 'Execution provenance is unverified. These counts cannot certify product quality or final-goal completion.'}
                  </div>
                )}

                {/* Test plan — generated test tasks + compile status. */}
                {(testPlan?.tasks?.length ?? 0) > 0 && (
                  <>
                    <div className='ide-h2'>Test plan · {testPlan?.tasks.length}</div>
                    <div className='ide-card' style={{padding: 0}}>
                      {(testPlan?.tasks ?? []).map((tk, i, arr) => (
                        <div
                          key={tk.id}
                          style={{
                            padding: '10px 16px',
                            borderBottom:
                              i < arr.length - 1 ? '1px solid var(--ide-border)' : 'none',
                          }}
                        >
                          <div style={{display: 'flex', alignItems: 'center', gap: 10}}>
                            <IdeBadge
                              kind={
                                tk.status === 'COMPILED'
                                  ? 'ok'
                                  : tk.status === 'FAILED'
                                    ? 'bad'
                                    : 'warn'
                              }
                            >
                              {tk.status}
                            </IdeBadge>
                            <span style={{flex: 1, fontSize: 'var(--ide-t-body)', fontWeight: 500}}>
                              {tk.taskName}
                            </span>
                            {tk.testCategory && (
                              <span
                                style={{
                                  fontSize: 'var(--ide-t-caption)',
                                  color: 'var(--ide-fg-muted)',
                                }}
                              >
                                {tk.testCategory}
                              </span>
                            )}
                          </div>
                          {tk.compilationError && (
                            <div
                              className='ide-mono'
                              style={{
                                fontSize: 'var(--ide-t-caption)',
                                color: 'var(--ide-red)',
                                marginTop: 4,
                              }}
                            >
                              {tk.compilationError}
                            </div>
                          )}
                        </div>
                      ))}
                    </div>
                  </>
                )}

                {/* Root-cause groups — each renders its suggestedFix via Markdown +
                    an "Apply fix as new run" affordance (mirrors Signal ResultPage). */}
                {tests.rootCauseGroups?.length > 0 && (
                  <>
                    <div className='ide-h2'>Root causes · {tests.rootCauseGroups.length}</div>
                    {tests.rootCauseGroups.map((g, i) => {
                      const gAny = g as unknown as {
                        signature?: string;
                        description?: string;
                        count?: number;
                        failureCount?: number;
                        suggestion?: string;
                        suggestedFix?: string;
                      };
                      const fix = gAny.suggestedFix || gAny.suggestion;
                      const affected = gAny.failureCount ?? gAny.count ?? 0;
                      return (
                        <div className='ide-card' key={i} style={{marginBottom: 10}}>
                          <div
                            style={{
                              fontSize: 'var(--ide-t-body)',
                              fontWeight: 600,
                              marginBottom: 4,
                            }}
                          >
                            {gAny.description || gAny.signature || `Root cause ${i + 1}`}
                          </div>
                          <div
                            style={{
                              fontSize: 'var(--ide-t-caption)',
                              color: 'var(--ide-fg-muted)',
                              marginBottom: fix ? 10 : 0,
                            }}
                          >
                            {affected} affected test{affected === 1 ? '' : 's'}
                          </div>
                          {fix && (
                            <div
                              style={{
                                background: 'var(--ide-bg-input)',
                                padding: '10px 12px',
                                borderRadius: 'var(--ide-r-control)',
                                fontSize: 'var(--ide-t-caption)',
                                lineHeight: 1.5,
                              }}
                            >
                              <Markdown>{fix}</Markdown>
                            </div>
                          )}
                          {gAny.signature && (
                            <button
                              className='ide-btn'
                              style={{marginTop: 10, padding: '4px 12px'}}
                              disabled={busy === `applyfix-${i}`}
                              onClick={() =>
                                action(
                                  `applyfix-${i}`,
                                  async () => {
                                    const r = (await api.applyTestFixes(
                                      runId,
                                      gAny.signature,
                                    )) as unknown as {runId?: string} | undefined;
                                    if (r?.runId) navigate(`/live/${r.runId}`);
                                    return r;
                                  },
                                  (r) => {
                                    const nid = (r as {runId?: string} | undefined)?.runId;
                                    return nid ? 'Fix run started.' : 'Test-fix run queued.';
                                  },
                                )
                              }
                            >
                              {busy === `applyfix-${i}` ? 'Applying…' : '⤳ Apply fix as new run'}
                            </button>
                          )}
                        </div>
                      );
                    })}
                  </>
                )}

                {/* Per-test result rows + mark-invalid on failed/error rows. */}
                {(tests.results?.length ?? 0) > 0 && (
                  <>
                    {/* RR-765 — the list renders at most 60 rows; do not claim "All tests" when the
                        set is larger, or failures beyond row 60 look like they do not exist. */}
                    <div className='ide-h2'>
                      {tests.results.length > 60
                        ? `Tests · showing first 60 of ${tests.results.length}`
                        : `All tests · ${tests.results.length}`}
                    </div>
                    <div className='ide-card' style={{padding: 0}}>
                      {tests.results.slice(0, 60).map((r, i) => {
                        const st = (r.status || 'UNKNOWN').toUpperCase();
                        const bad = st === 'FAILED' || st === 'ERROR';
                        return (
                          <div
                            key={r.testResultId ?? i}
                            style={{
                              padding: '10px 16px',
                              borderBottom:
                                i < Math.min(tests.results.length, 60) - 1
                                  ? '1px solid var(--ide-border)'
                                  : 'none',
                            }}
                          >
                            <div style={{display: 'flex', alignItems: 'center', gap: 10}}>
                              <IdeBadge kind={st === 'PASSED' ? 'ok' : bad ? 'bad' : 'warn'}>
                                {st}
                              </IdeBadge>
                              <span style={{flex: 1, fontSize: 'var(--ide-t-body)', minWidth: 0}}>
                                <span style={{fontWeight: 500}}>{r.testMethod}</span>{' '}
                                <span
                                  className='ide-mono'
                                  style={{
                                    fontSize: 'var(--ide-t-caption)',
                                    color: 'var(--ide-fg-muted)',
                                  }}
                                >
                                  {r.testClass}
                                </span>
                              </span>
                              <span
                                style={{
                                  fontSize: 'var(--ide-t-caption)',
                                  color: 'var(--ide-fg-muted)',
                                }}
                              >
                                {fmtDur(r.durationMs)}
                              </span>
                              {bad && r.testResultId != null && (
                                <button
                                  className='ide-btn ghost'
                                  style={{padding: '3px 8px'}}
                                  disabled={busy === `invalid-${r.testResultId}`}
                                  onClick={() =>
                                    setConfirm({
                                      title: 'Mark test invalid',
                                      body: 'Mark this test as invalid?',
                                      confirmLabel: 'Mark invalid',
                                      onConfirm: () =>
                                        action(
                                          `invalid-${r.testResultId}`,
                                          () => api.markTestInvalid(r.testResultId),
                                          () => 'Marked invalid.',
                                          reloadRun,
                                        ),
                                    })
                                  }
                                >
                                  Mark invalid
                                </button>
                              )}
                            </div>
                            {r.failureMessage && (
                              <div
                                className='ide-mono'
                                style={{
                                  fontSize: 'var(--ide-t-caption)',
                                  color: 'var(--ide-red)',
                                  marginTop: 4,
                                  whiteSpace: 'pre-wrap',
                                  wordBreak: 'break-word',
                                }}
                              >
                                {r.failureMessage}
                              </div>
                            )}
                          </div>
                        );
                      })}
                    </div>
                    {tests.results.length > 60 && (
                      <div
                        style={{
                          fontSize: 'var(--ide-t-caption)',
                          color: 'var(--ide-fg-muted)',
                          marginTop: 8,
                        }}
                      >
                        {tests.results.length - 60} more result
                        {tests.results.length - 60 === 1 ? '' : 's'} not shown. Download the full
                        test report to inspect every result.
                      </div>
                    )}
                  </>
                )}
              </>
            )}
          </div>
        )}

        {/* ── Chat ── */}
        {tab === 'Chat' && (
          <div
            className='ide-pane'
            style={{position: 'absolute', inset: 0, display: 'flex', flexDirection: 'column'}}
          >
            <h1 className='ide-h1'>Ask about this work</h1>
            <div
              style={{
                fontSize: 'var(--ide-t-caption)',
                color: 'var(--ide-fg-muted)',
                marginBottom: 12,
              }}
            >
              Ask the agent about its decisions, or describe a change and start a fresh iteration
              from this work&apos;s codebase.
            </div>
            <div
              style={{
                flex: 1,
                minHeight: 0,
                overflowY: 'auto',
                display: 'flex',
                flexDirection: 'column',
                gap: 10,
                marginBottom: 12,
              }}
            >
              {chatFailure ? (
                // RR-766 — an outage is not an empty conversation.
                <LoadError failure={chatFailure} what='chat history' onRetry={loadRunChat} />
              ) : chat == null ? (
                <IdeLoader label='Loading chat…' />
              ) : chat.length === 0 && !chatBusy ? (
                <div className='ide-empty'>
                  No messages yet. Ask the agent anything about this work.
                </div>
              ) : (
                chat.map((m, i) => {
                  const isUser = m.role === 'user';
                  return (
                    <div
                      key={i}
                      className='ide-card'
                      style={{
                        alignSelf: isUser ? 'flex-end' : 'flex-start',
                        maxWidth: '85%',
                        background: isUser ? 'var(--ide-blue)' : undefined,
                        color: isUser ? 'var(--ide-accent-fg)' : undefined,
                        padding: '10px 14px',
                      }}
                    >
                      <div
                        className='ide-mono'
                        style={{fontSize: 'var(--ide-t-caption)', opacity: 0.7, marginBottom: 4}}
                      >
                        {isUser ? 'YOU' : 'RUN COPILOT'}
                      </div>
                      {/* Both roles render through Markdown (all-chat-markdown rule). */}
                      <Markdown>{m.content || ''}</Markdown>
                    </div>
                  );
                })
              )}
              {chatBusy && (
                <div
                  style={{
                    alignSelf: 'flex-start',
                    fontSize: 'var(--ide-t-caption)',
                    color: 'var(--ide-fg-muted)',
                  }}
                >
                  Thinking…
                </div>
              )}
              <div ref={chatEndRef} />
            </div>
            <div className='ide-ask-composer'>
              <div style={{display: 'grid', gap: 6, flex: 1}}>
                <textarea
                  className='ide-input'
                  value={chatInput}
                  onChange={(e) => setChatInput(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !e.shiftKey) {
                      e.preventDefault();
                      void sendChat();
                    }
                  }}
                  placeholder='Ask anything about this work…'
                  rows={2}
                  disabled={chatBusy}
                  style={{resize: 'vertical', minHeight: 56, maxHeight: 200}}
                />
                {runSlashSuggestions.length > 0 && (
                  <div className='ide-card' style={{padding: 8, display: 'grid', gap: 4}}>
                    {runSlashSuggestions.map((s) => (
                      <button
                        key={s.command}
                        type='button'
                        onClick={() => setChatInput(s.args ? `${s.command} ` : s.command)}
                        style={{
                          border: 0,
                          background: 'transparent',
                          color: 'var(--ide-fg)',
                          display: 'flex',
                          justifyContent: 'space-between',
                          gap: 12,
                          textAlign: 'left',
                          cursor: 'pointer',
                        }}
                      >
                        <span className='ide-mono'>{uiSlashUsage(s)}</span>
                        <span style={{color: 'var(--ide-fg-muted)'}}>{s.description}</span>
                      </button>
                    ))}
                  </div>
                )}
              </div>
              <div className='ide-ask-composer-actions'>
                <button
                  className='ide-btn'
                  onClick={sendChat}
                  disabled={chatBusy || !chatInput.trim()}
                >
                  Send
                </button>
                <button
                  className='ide-btn ghost'
                  onClick={iterateAsNewRun}
                  disabled={chatBusy || !chatInput.trim()}
                  title='Start follow-up work from this result with your change applied'
                >
                  Start follow-up work
                </button>
              </div>
            </div>
          </div>
        )}
      </div>

      <ConfirmModal
        open={!!confirm}
        title={confirm?.title ?? ''}
        body={confirm ? `${confirm.body} Target run: ${runId}.` : ''}
        confirmLabel={confirm?.confirmLabel ?? 'Confirm'}
        danger={confirm?.danger}
        busy={confirmBusy}
        // RR-763 — a synchronous one-shot latch: the confirm callback (often a paid
        // or destructive mutation) runs at most once even under rapid double-click
        // or repeated keyboard activation, and the dialog stays disabled until it
        // settles.
        onConfirm={async () => {
          if (!scopeActive.current || confirmBusyRef.current) return;
          const c = confirm;
          if (!c || c.generation !== loadGen.current || exclusiveBusyRef.current) return;
          confirmBusyRef.current = true;
          setConfirmBusy(true);
          try {
            await c.onConfirm();
          } finally {
            confirmBusyRef.current = false;
            setConfirmBusy(false);
            setConfirm(null);
          }
        }}
        onClose={() => {
          if (!confirmBusyRef.current) setConfirm(null);
        }}
      />
    </div>
  );
}
