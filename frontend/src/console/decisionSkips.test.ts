import {beforeEach, expect, it, vi} from 'vitest';
import {loadSkips, skipDecision, unskipDecision} from './decisionSkips';

vi.hoisted(() => {
  const entries = new Map<string, string>();
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => entries.get(key) ?? null,
    setItem: (key: string, value: string) => entries.set(key, value),
    removeItem: (key: string) => entries.delete(key),
    clear: () => entries.clear(),
  });
});
beforeEach(() => localStorage.clear());
it('keeps hidden decisions scoped to the acting user across reload', () => {
  skipDecision('same-run', 100, 'actor-a');
  expect(loadSkips(101, 'actor-b')).toEqual([]);
  expect(loadSkips(101, 'actor-a')).toHaveLength(1);
  unskipDecision('same-run', 102, 'actor-b');
  expect(loadSkips(103, 'actor-a')).toHaveLength(1);
});
it('does not adopt legacy unowned or future-dated preferences', () => {
  localStorage.setItem('es:decisions:skipped:v1', JSON.stringify([{runId: 'legacy', at: 100}]));
  expect(loadSkips(101, 'actor-a')).toEqual([]);
  skipDecision('future', 1000, 'actor-a');
  expect(loadSkips(101, 'actor-a')).toEqual([]);
});
