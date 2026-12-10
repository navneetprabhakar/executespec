import {afterEach, beforeEach, describe, expect, it, vi} from 'vitest';

import {
  consumeAgentProjectHandoff,
  createAgentProjectHandoff,
  readAgentProjectHandoff,
} from './agentProjectHandoff';

beforeEach(() => {
  const values = new Map<string, string>();
  vi.stubGlobal('sessionStorage', {
    getItem: (key: string) => values.get(key) ?? null,
    setItem: (key: string, value: string) => values.set(key, value),
    removeItem: (key: string) => values.delete(key),
    clear: () => values.clear(),
  });
});
afterEach(() => vi.unstubAllGlobals());

describe('agent project handoff', () => {
  it('preserves the source session, draft, and return route until consumed once', () => {
    const handoff = createAgentProjectHandoff({
      sourceSessionId: 'session-1',
      draft: 'Finish the repository audit',
      provider: 'OPENAI',
      model: 'gpt-5.4',
      returnPath: '/agent',
    });

    expect(readAgentProjectHandoff(handoff.id)).toMatchObject({
      sourceSessionId: 'session-1',
      draft: 'Finish the repository audit',
      provider: 'OPENAI',
      model: 'gpt-5.4',
      returnPath: '/agent',
    });
    expect(consumeAgentProjectHandoff(handoff.id)?.id).toBe(handoff.id);
    expect(readAgentProjectHandoff(handoff.id)).toBeNull();
  });
});

it('binds project handoffs to the actor and rejects unmeasured timestamps', () => {
  const handoff = createAgentProjectHandoff(
    {sourceSessionId: null, draft: 'private', provider: null, model: null, returnPath: '/agent'},
    'actor-a',
  );
  expect(readAgentProjectHandoff(handoff.id, 'actor-b')).toBeNull();
  expect(readAgentProjectHandoff(handoff.id, 'actor-a')?.draft).toBe('private');
  for (const createdAt of [undefined, null, Date.now() + 60000]) {
    sessionStorage.setItem(
      `es:agent:project-handoff:v2:actor-a:${handoff.id}`,
      JSON.stringify({...handoff, createdAt}),
    );
    expect(readAgentProjectHandoff(handoff.id, 'actor-a')).toBeNull();
  }
});

it('storage failure cannot escape the handoff interface', () => {
  vi.stubGlobal('sessionStorage', {
    getItem: () => {
      throw Error('disabled');
    },
    setItem: () => {
      throw Error('disabled');
    },
    removeItem: () => {
      throw Error('disabled');
    },
  });
  const handoff = createAgentProjectHandoff(
    {sourceSessionId: null, draft: 'private', provider: null, model: null, returnPath: '/agent'},
    'actor-a',
  );
  expect(readAgentProjectHandoff(handoff.id, 'actor-a')).toBeNull();
  expect(consumeAgentProjectHandoff(handoff.id, 'actor-a')).toBeNull();
});
