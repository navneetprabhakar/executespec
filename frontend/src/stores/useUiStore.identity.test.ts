import {expect, it, vi} from 'vitest';
vi.hoisted(() => {
  const entries = new Map<string, string>();
  vi.stubGlobal('localStorage', {
    getItem: (key: string) => entries.get(key) ?? null,
    setItem: (key: string, value: string) => entries.set(key, value),
    removeItem: (key: string) => entries.delete(key),
    clear: () => entries.clear(),
  });
});
import {useUiStore} from './useUiStore';
import {writeSessionToken} from '@/lib/authSession';

it('clears actor content on identity transition but retains appearance and rotation state', () => {
  useUiStore.setState({
    toasts: [{id: 'synthetic', type: 'info', message: 'actor-a content'}],
    pendingNewRunConfig: {goal: 'private goal'},
    currentProjectName: 'private project',
  });
  const theme = useUiStore.getState().theme;
  writeSessionToken('synthetic-rotated-token');
  expect(useUiStore.getState().currentProjectName).toBe('private project');
  writeSessionToken('synthetic-new-actor-token', true);
  expect(useUiStore.getState()).toMatchObject({
    toasts: [],
    pendingNewRunConfig: null,
    currentProjectName: null,
    theme,
  });
});
