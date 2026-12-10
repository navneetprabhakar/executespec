import {useEffect, useRef, useState} from 'react';
import * as api from '@/lib/api';
import {IdeCodeViewer, type DiffLine} from '@/ide/IdeKit';
import {boundedInlineDiff} from '@/ide/agentDiff';
import {executeRunMutation} from '@/lib/runMutationAttempt';

/**
 * Bounded diff inspection for the chat-first run card.
 *
 * The viewer remains read-only for the current run. A requested hunk revert is
 * sent through the existing fork endpoint only after explicit confirmation,
 * then the user is taken to the normal plan gate for review and approval.
 */
export function InlineRunDiff({runId, onOpen}: {runId: string; onOpen: (path: string) => void}) {
  const active = useRef(false);
  const reverting = useRef(false);
  useEffect(() => {
    active.current = true;
    return () => {
      active.current = false;
    };
  }, []);
  const panelId = `agent-inline-diff-${runId}`;
  const headingId = `${panelId}-heading`;
  const [expanded, setExpanded] = useState(false);
  const [files, setFiles] = useState<api.FileWithStatus[]>([]);
  const [selected, setSelected] = useState<string | null>(null);
  // RR-624 — the rendered diff carries the path it was fetched for, so a slower
  // earlier response can never be shown (and reverted) under a later selection.
  const [diff, setDiff] = useState<{path: string; lines: DiffLine[]; content: string} | null>(null);
  // Monotonic request generation; only the newest `open()` may commit its result.
  const openGenRef = useRef(0);
  const [status, setStatus] = useState<'idle' | 'loading' | 'ready' | 'error'>('idle');
  const [message, setMessage] = useState('');
  const [pendingRevert, setPendingRevert] = useState<{
    filePath: string;
    hunkIndex: number;
    request: string;
  } | null>(null);
  const [revertBusy, setRevertBusy] = useState(false);

  async function toggle() {
    if (expanded) {
      setExpanded(false);
      return;
    }
    setExpanded(true);
    if (status !== 'idle') return;
    setStatus('loading');
    try {
      const rows = await api.getFilesWithStatus(runId);
      if (!active.current) return;
      const changed = (rows ?? [])
        .filter((row) => row.status === 'ADDED' || row.status === 'MODIFIED')
        .slice(0, 20);
      setFiles(changed);
      setStatus('ready');
      if (changed.length) {
        void open(changed[0].path);
      } else {
        setSelected(null);
        setMessage('No changed files were reported.');
      }
    } catch {
      setStatus('error');
      setMessage('Changed files are unavailable in this run snapshot.');
    }
  }

  async function open(path: string) {
    const gen = ++openGenRef.current;
    setSelected(path);
    setDiff(null);
    setMessage('Loading diff…');
    try {
      const payload = await api.getFileDiff(runId, path);
      // RR-624 — a superseded request (the user clicked another file, or an
      // earlier fetch resolved after a later one) must not publish its result.
      if (!active.current || gen !== openGenRef.current) return;
      // Keep the chat surface responsive even if a backend returns a very large file.
      const shaped = boundedInlineDiff(payload);
      setDiff({path, lines: shaped.lines, content: shaped.content});
      // RR-1494 — surface the exact clip bound (source lines/chars or post-diff lines).
      setMessage(shaped.truncated ? shaped.note : '');
    } catch {
      if (!active.current || gen !== openGenRef.current) return;
      setDiff(null);
      setMessage('This file diff is unavailable. Open Changed files for the full result.');
    }
  }

  async function confirmRevert() {
    if (!active.current || !pendingRevert || reverting.current) return;
    reverting.current = true;
    setRevertBusy(true);
    setMessage('Creating a reviewable revert run…');
    try {
      const overrides = {userRequest: pendingRevert.request};
      const fork = await executeRunMutation(`fork:revert:${runId}`, overrides, (idempotencyKey) =>
        api.forkRun(runId, overrides, idempotencyKey),
      );
      if (!active.current) return;
      setPendingRevert(null);
      onOpen(`/plan/${fork.runId}`);
    } catch (error: unknown) {
      setMessage(error instanceof Error ? error.message : 'Could not create the revert run.');
    } finally {
      reverting.current = false;
      setRevertBusy(false);
    }
  }

  return (
    <div className='agent-inline-diff' data-agent-region='inline-diff'>
      <button
        className='ide-btn ghost'
        type='button'
        onClick={() => void toggle()}
        aria-expanded={expanded}
        aria-controls={panelId}
      >
        {expanded ? 'Hide inline diff' : 'Inspect changed files'}
      </button>
      {expanded && (
        <div
          className='agent-inline-diff-panel'
          id={panelId}
          role='region'
          aria-labelledby={headingId}
        >
          <div className='agent-inline-diff-head'>
            <strong id={headingId}>Read-only diff</strong>
            <span>20 files · 2,500 lines max</span>
          </div>
          {status === 'loading' && (
            <div className='agent-inline-diff-note' role='status' aria-live='polite'>
              Loading changed files…
            </div>
          )}
          {files.length > 0 && (
            <div className='agent-inline-diff-grid'>
              <div className='agent-inline-diff-files' role='listbox' aria-label='Changed files'>
                {files.map((file) => (
                  <button
                    key={file.path}
                    type='button'
                    role='option'
                    aria-selected={selected === file.path}
                    className={selected === file.path ? 'active' : ''}
                    onClick={() => void open(file.path)}
                  >
                    <code>{file.path}</code>
                    <span>{file.status}</span>
                  </button>
                ))}
              </div>
              <div className='agent-inline-diff-view'>
                {/* RR-624 — render only when the loaded diff matches the current
                    selection, and bind the viewer + revert target to the diff's
                    own path so a hunk revert can never capture the wrong file. */}
                {diff && diff.path === selected ? (
                  <IdeCodeViewer
                    filename={diff.path}
                    content={diff.content}
                    diff={diff.lines}
                    onRevertHunk={(hunkIndex, request) =>
                      setPendingRevert({filePath: diff.path, hunkIndex, request})
                    }
                  />
                ) : (
                  <div className='agent-inline-diff-note'>Select a file to inspect its diff.</div>
                )}
              </div>
            </div>
          )}
          {message && (
            <div className='agent-inline-diff-note' role='status' aria-live='polite'>
              {message}
            </div>
          )}
          {pendingRevert && (
            <div
              className='agent-inline-diff-confirm'
              role='alertdialog'
              aria-label='Confirm hunk revert'
            >
              <strong>Prepare a revert run?</strong>
              <span>
                New plan for hunk {pendingRevert.hunkIndex + 1} in{' '}
                <code>{pendingRevert.filePath}</code>. This run and repository are not mutated.
              </span>
              <div className='agent-inline-diff-confirm-actions'>
                <button
                  className='ide-btn ghost'
                  type='button'
                  onClick={() => setPendingRevert(null)}
                  disabled={revertBusy}
                >
                  Cancel
                </button>
                <button
                  className='ide-btn'
                  type='button'
                  onClick={() => void confirmRevert()}
                  disabled={revertBusy}
                >
                  {revertBusy ? 'Creating…' : 'Create revert plan'}
                </button>
              </div>
            </div>
          )}
          <div className='agent-inline-diff-foot'>
            Revert creates a new plan; this run is never mutated directly.
          </div>
        </div>
      )}
    </div>
  );
}
