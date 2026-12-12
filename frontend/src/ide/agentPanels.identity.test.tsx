import type React from 'react';
import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {beforeEach, afterEach, it, expect, vi} from 'vitest';
const api = vi.hoisted(() => ({getFilesWithStatus: vi.fn(), getFileDiff: vi.fn()}));
vi.mock('@/lib/api', () => api);
vi.mock('@/stores/useAuthStore', () => ({
  useAuthStore: () => false,
  selectIsSuperAdmin: () => false,
}));
import {AgentConversation} from '@/ide/agentPanels';
(globalThis as typeof globalThis & {IS_REACT_ACT_ENVIRONMENT?: boolean}).IS_REACT_ACT_ENVIRONMENT =
  true;
let host: HTMLDivElement, root: Root;
const noop = () => {};
async function render(runId: string, acceptedWorkspaceGeneration = 'generation-a') {
  const props: React.ComponentProps<typeof AgentConversation> = {
    messages: [],
    streamEvents: [],
    streamText: '',
    isBusy: false,
    visibleAction: null,
    gates: [],
    runCard: {
      runId,
      acceptedWorkspaceGeneration,
      status: 'COMPLETE',
      tasks: [],
      runTitle: runId,
      userRequest: 'synthetic',
      plannerModel: '',
      workerModel: '',
      reviewerModel: '',
      totalInputTokens: 0,
      totalOutputTokens: 0,
      startedAt: '2026-12-10T00:00:00Z',
      completedAt: null,
      planJson: '',
      reviewJson: '',
      integrationSource: null,
    },
    runCost: null,
    input: '',
    attachments: [],
    uploading: false,
    endRef: {current: null},
    dispatch: noop,
    onScroll: noop,
    onSend: noop,
    onStop: noop,
    onAddFiles: noop,
    onRemoveAttachment: noop,
    onConfirmAction: noop,
    onApproveGate: noop,
    onRejectGate: noop,
    onOpenGate: noop,
    onOpenRun: noop,
    onStopRun: noop,
  };
  await act(async () => root.render(<AgentConversation {...props} />));
}
async function click(label: string) {
  const b = Array.from(host.querySelectorAll('button')).find(
    (x) => x.textContent?.trim() === label,
  );
  expect(b).toBeTruthy();
  if (!b) throw new Error(`Missing button: ${label}`);
  await act(async () => b.click());
}
beforeEach(() => {
  vi.clearAllMocks();
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  api.getFilesWithStatus.mockResolvedValue([{path: 'a.ts', status: 'MODIFIED'}]);
  api.getFileDiff.mockResolvedValue({
    path: 'a.ts',
    status: 'MODIFIED',
    base: 'OLD_ONLY',
    head: 'NEW_ONLY',
  });
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
});
it('FE15: inline diff discards prior-run file and proposal when run changes', async () => {
  await render('a');
  await click('Inspect changed files');
  await click('Revert hunk');
  await render('b');
  expect(host.querySelector('[data-run-status]')?.textContent).toContain('b');
  expect(host.textContent).not.toContain('OLD_ONLY');
  expect(host.textContent).not.toContain('Prepare a revert run?');
  expect(api.getFilesWithStatus.mock.calls).toEqual([['a']]);
});
it('FE16: Content tab renders only the head body', async () => {
  await render('a');
  await click('Inspect changed files');
  await click('Content');
  const text = host.querySelector('.ide-code-table')?.textContent;
  expect(text).not.toContain('OLD_ONLY');
  expect(text).toContain('NEW_ONLY');
});

it('invalidates diff consent when the accepted workspace generation changes', async () => {
  await render('same-run', 'generation-a');
  await click('Inspect changed files');
  await click('Revert hunk');
  await render('same-run', 'generation-b');
  expect(host.textContent).not.toContain('Prepare a revert run?');
  expect(host.textContent).not.toContain('OLD_ONLY');
});
