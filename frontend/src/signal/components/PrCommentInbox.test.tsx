import {act} from 'react';
import {createRoot, type Root} from 'react-dom/client';
import {MemoryRouter} from 'react-router-dom';
import {afterEach, beforeEach, expect, it, vi} from 'vitest';
import {PrCommentInbox} from './PrCommentInbox';
import {beginSessionTransition} from '@/lib/authSession';
(globalThis as typeof globalThis & {IS_REACT_ACT_ENVIRONMENT?: boolean}).IS_REACT_ACT_ENVIRONMENT =
  true;
const api = vi.hoisted(() => ({
  getPrComments: vi.fn(),
  dismissPrComment: vi.fn(),
  applyPrComment: vi.fn(),
}));
vi.mock('@/lib/api', () => api);
let host: HTMLDivElement, root: Root;
const row = {
  id: 41,
  status: 'PENDING',
  author: 'synthetic',
  body: 'Original run comment',
  githubUrl: 'https://example.invalid',
};
beforeEach(() => {
  vi.resetAllMocks();
  host = document.createElement('div');
  document.body.append(host);
  root = createRoot(host);
});
afterEach(() => {
  act(() => root.unmount());
  host.remove();
  vi.unstubAllGlobals();
});
const show = (runId: string) => (
  <MemoryRouter>
    <PrCommentInbox runId={runId} variant='ide' />
  </MemoryRouter>
);
it('never combines old comments with a new run while loading', async () => {
  api.getPrComments.mockImplementation((id: string) =>
    id === 'run-a' ? Promise.resolve([row]) : new Promise(() => {}),
  );
  await act(async () => root.render(show('run-a')));
  expect(host.textContent).toContain(row.body);
  await act(async () => root.render(show('run-b')));
  expect(host.textContent).not.toContain(row.body);
  expect(host.querySelector('button')).toBeNull();
  expect(api.applyPrComment).not.toHaveBeenCalled();
});
it('clears actor-owned rows even when the run ID stays unchanged', async () => {
  vi.stubGlobal('localStorage', {removeItem: vi.fn()});
  api.getPrComments.mockResolvedValueOnce([row]).mockImplementation(() => new Promise(() => {}));
  await act(async () => root.render(show('run-a')));
  await act(async () => beginSessionTransition());
  expect(host.textContent).not.toContain(row.body);
});
it('uses the displayed row and run once despite double clicks', async () => {
  api.getPrComments.mockResolvedValue([row]);
  api.applyPrComment.mockImplementation(() => new Promise(() => {}));
  await act(async () => root.render(show('run-a')));
  const fix = Array.from(host.querySelectorAll('button')).find((b) => b.textContent === 'Fix');
  if (!fix) throw new Error('Missing Fix button');
  await act(async () => {
    fix.click();
    fix.click();
  });
  expect(api.applyPrComment).toHaveBeenCalledExactlyOnceWith('run-a', 41);
});
it('shows a load failure rather than claiming an empty inbox', async () => {
  api.getPrComments.mockRejectedValue(new Error('offline'));
  await act(async () => root.render(show('run-a')));
  expect(host.querySelector('[role=alert]')?.textContent).toContain('could not be loaded');
});
