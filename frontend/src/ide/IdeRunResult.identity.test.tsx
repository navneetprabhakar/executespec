import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {MemoryRouter, Route, Routes, useNavigate} from 'react-router-dom';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';

const apiMocks = vi.hoisted(() => ({
  startPreview: vi.fn(),
  rebuildPreview: vi.fn(),
  getPreviewStatus: vi.fn(),
  getPreviewLogs: vi.fn(),
  getFilesWithStatus: vi.fn(),
  getFileDiff: vi.fn(),
  getFile: vi.fn(),
  getTestReport: vi.fn(),
  getTestPlan: vi.fn(),
  softDeleteRun: vi.fn(),
  syncRunToOriginal: vi.fn(),
  archiveRun: vi.fn(),
  runTests: vi.fn(),
  getPublicationEligibility: vi.fn(),
  getRun: vi.fn(),
  getValidationReport: vi.fn(),
}));

vi.mock('@/lib/api', () => apiMocks);

const authState = {
  user: {id: 'u1', email: 'demo@example.com', globalRole: 'USER'},
  permissions: {},
};

vi.mock('@/stores/useAuthStore', () => ({
  useAuthStore: (selector: (state: typeof authState) => unknown) => selector(authState),
  selectIsSuperAdmin: () => false,
}));

vi.mock('@/ide/useProviderReadiness', () => ({
  useProviderReadiness: () => ({supported: false, rows: [], loading: false, failure: null}),
}));

import IdeRunResult from '@/ide/IdeRunResult';

(globalThis as typeof globalThis & {IS_REACT_ACT_ENVIRONMENT?: boolean}).IS_REACT_ACT_ENVIRONMENT =
  true;
let host: HTMLDivElement, root: Root;
let navigate: (to: string) => void;
function Nav() {
  navigate = useNavigate();
  return null;
}
const click = async (label: string) => {
  const button = Array.from(host.querySelectorAll('button')).find(
    (b) => b.textContent?.trim() === label,
  );
  expect(button, `button ${label}`).toBeTruthy();
  if (!button) throw new Error(`Missing button: ${label}`);
  await act(async () => button.click());
};
async function mount() {
  await act(async () =>
    root.render(
      <MemoryRouter initialEntries={['/result/a']}>
        <Nav />
        <Routes>
          <Route path='/result/:runId' element={<IdeRunResult />} />
          <Route path='/live/:runId' element={<div>SYNTHETIC_LIVE</div>} />
        </Routes>
      </MemoryRouter>,
    ),
  );
}
beforeEach(() => {
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
  vi.clearAllMocks();
  apiMocks.getRun.mockImplementation(async (id: string) => ({
    runId: id,
    status: 'FAILED',
    runTitle: `Synthetic ${id}`,
    tasks: [],
  }));
  apiMocks.getValidationReport.mockResolvedValue(null);
  apiMocks.getPublicationEligibility.mockResolvedValue({eligible: false});
  apiMocks.getFilesWithStatus.mockResolvedValue([]);
  apiMocks.getTestPlan.mockResolvedValue(null);
  apiMocks.softDeleteRun.mockResolvedValue({});
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
});
it('FE11: Retry dispatches a replacement read', async () => {
  apiMocks.getFilesWithStatus.mockResolvedValue([{path: 'synthetic.ts', status: 'ADDED'}]);
  apiMocks.getFileDiff.mockRejectedValue(Error('synthetic offline'));
  apiMocks.getFile.mockRejectedValue(Error('synthetic offline'));
  await mount();
  await click('Files');
  expect(apiMocks.getFileDiff).toHaveBeenCalledTimes(1);
  await click('Retry');
  expect(apiMocks.getFileDiff).toHaveBeenCalledTimes(2);
  expect(apiMocks.getFile).toHaveBeenCalledTimes(2);
});
it('FE12: confirmation is invalidated when navigating to another run', async () => {
  await mount();
  await click('More');
  await click('Delete');
  await act(async () => navigate('/result/b'));
  expect(host.textContent).toContain('Synthetic b');
  expect(host.querySelector('[role=dialog]')).toBeNull();
  expect(apiMocks.softDeleteRun).not.toHaveBeenCalled();
});
it('FE12: delayed test report cannot populate another run', async () => {
  let resolve!: (v: unknown) => void;
  apiMocks.getTestReport
    .mockReturnValueOnce(new Promise((r) => (resolve = r)))
    .mockResolvedValue(null);
  await mount();
  await click('Tests');
  await act(async () => navigate('/result/b'));
  await act(async () =>
    resolve({
      status: 'COMPLETE',
      totalTests: 1,
      passed: 0,
      failed: 1,
      errors: 0,
      rootCauseGroups: [],
      results: [
        {
          testResultId: 'synthetic-a-test',
          status: 'FAILED',
          testMethod: 'A_ONLY_TEST',
          testClass: 'Synthetic',
          durationMs: 1,
        },
      ],
    }),
  );
  await click('Tests');
  expect(host.textContent).not.toContain('A_ONLY_TEST');
  expect(apiMocks.getTestReport).toHaveBeenCalledTimes(2);
});

it('FE14: stale report scores and artifact totals are not shown as current evidence', async () => {
  apiMocks.getValidationReport.mockResolvedValue({
    reportStatus: 'STALE',
    verifiedScore: 99,
    filesGenerated: 9876,
    pipelineResult: 'PASSED',
    buildBreakers: 0,
  });
  await mount();
  expect(host.textContent).not.toContain('9876');
  expect(host.textContent).not.toContain('99/100');
  await click('Evidence');
  expect(host.textContent).toContain('does not provide current workspace evidence');
});

it('FE12: workspace reconciliation replaces files and rejects an older pending file read', async () => {
  apiMocks.getRun.mockResolvedValue({
    runId: 'a',
    status: 'FAILED',
    tasks: [{id: 'T1', status: 'COMPLETE', startedAt: '2026-12-10T00:00:00Z'}],
  });
  apiMocks.getFilesWithStatus.mockResolvedValue([{path: 'synthetic.ts', status: 'MODIFIED'}]);
  let resolveOld!: (v: unknown) => void;
  apiMocks.getFileDiff
    .mockReturnValueOnce(
      new Promise((resolve) => {
        resolveOld = resolve;
      }),
    )
    .mockResolvedValue({status: 'MODIFIED', head: 'NEW_WORKSPACE', base: ''});
  apiMocks.syncRunToOriginal.mockResolvedValue({status: 'success', reposSynced: 1});
  await mount();
  await click('Revert workspace');
  const confirm = Array.from(host.querySelectorAll('[role=dialog] button')).find(
    (button) => button.textContent === 'Revert workspace',
  ) as HTMLButtonElement;
  expect(confirm).toBeTruthy();
  await act(async () => confirm.click());
  expect(apiMocks.getFilesWithStatus).toHaveBeenCalledTimes(2);
  expect(apiMocks.getFileDiff).toHaveBeenCalledTimes(2);
  await act(async () => resolveOld({status: 'MODIFIED', head: 'OLD_WORKSPACE', base: ''}));
  await click('Files');
  expect(host.textContent).toContain('NEW_WORKSPACE');
  expect(host.textContent).not.toContain('OLD_WORKSPACE');
});

it('FE12: rebuilding a settled preview restarts status polling', async () => {
  apiMocks.getRun.mockResolvedValue({
    runId: 'a',
    status: 'FAILED',
    tasks: [{id: 'T1', startedAt: '2026-12-10T00:00:00Z'}],
  });
  apiMocks.getFilesWithStatus.mockResolvedValue([{path: 'synthetic.ts', status: 'MODIFIED'}]);
  apiMocks.getFileDiff.mockResolvedValue({status: 'MODIFIED', head: 'new', base: 'old'});
  apiMocks.startPreview.mockResolvedValue({status: 'BUILDING'});
  apiMocks.rebuildPreview.mockResolvedValue({status: 'BUILDING'});
  apiMocks.getPreviewStatus.mockResolvedValue({
    status: 'RUNNING',
    url: 'https://preview.example.invalid',
  });
  apiMocks.getPreviewLogs.mockResolvedValue({lines: []});
  await mount();
  await click('Preview');
  expect(apiMocks.getPreviewStatus).toHaveBeenCalledTimes(1);
  await click('Rebuild');
  expect(apiMocks.rebuildPreview).toHaveBeenCalledTimes(1);
  expect(apiMocks.getPreviewStatus).toHaveBeenCalledTimes(2);
});
it('FE12: repeated confirmation dispatches only one mutation', async () => {
  let complete!: (value: unknown) => void;
  apiMocks.softDeleteRun.mockReturnValue(
    new Promise((resolve) => {
      complete = resolve;
    }),
  );
  await mount();
  await click('More');
  await click('Delete');
  const button = Array.from(host.querySelectorAll('[role=dialog] button')).find(
    (b) => b.textContent === 'Delete',
  ) as HTMLButtonElement;
  expect(button).toBeTruthy();
  await act(async () => {
    button.click();
    button.click();
  });
  expect(apiMocks.softDeleteRun).toHaveBeenCalledTimes(1);
  await act(async () => complete({}));
});
