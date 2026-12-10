export interface AgentProjectHandoff {
  id: string;
  sourceSessionId: string | null;
  draft: string;
  provider: string | null;
  model: string | null;
  returnPath: string;
  createdAt: number;
}

const PREFIX = 'es:agent:project-handoff:v2:';
const MAX_AGE_MS = 30 * 60 * 1000;

function mintId(): string {
  if (globalThis.crypto && typeof globalThis.crypto.randomUUID === 'function') {
    return globalThis.crypto.randomUUID();
  }
  return `handoff-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`;
}

export function createAgentProjectHandoff(
  input: Omit<AgentProjectHandoff, 'id' | 'createdAt'>,
  actorKey = 'anonymous',
): AgentProjectHandoff {
  const handoff = {...input, id: mintId(), createdAt: Date.now()};
  try {
    sessionStorage.setItem(`${PREFIX}${actorKey}:${handoff.id}`, JSON.stringify(handoff));
  } catch {
    /* Optional persistence must not break creation. */
  }
  return handoff;
}

export function readAgentProjectHandoff(
  id: string | null,
  actorKey = 'anonymous',
): AgentProjectHandoff | null {
  if (!id) return null;
  const key = `${PREFIX}${actorKey}:${id}`;
  try {
    const raw = sessionStorage.getItem(key);
    if (!raw) return null;
    const handoff = JSON.parse(raw) as AgentProjectHandoff;
    if (
      handoff.id !== id ||
      typeof handoff.returnPath !== 'string' ||
      !handoff.returnPath.startsWith('/') ||
      handoff.returnPath.startsWith('//') ||
      ![handoff.sourceSessionId, handoff.provider, handoff.model].every(
        (value) => value === null || typeof value === 'string',
      ) ||
      typeof handoff.draft !== 'string' ||
      typeof handoff.createdAt !== 'number' ||
      !Number.isFinite(handoff.createdAt) ||
      handoff.createdAt > Date.now() ||
      Date.now() - handoff.createdAt > MAX_AGE_MS
    ) {
      sessionStorage.removeItem(key);
      return null;
    }
    return handoff;
  } catch {
    try {
      sessionStorage.removeItem(key);
    } catch {
      /* Storage unavailable. */
    }
    return null;
  }
}

export function consumeAgentProjectHandoff(
  id: string | null,
  actorKey = 'anonymous',
): AgentProjectHandoff | null {
  const handoff = readAgentProjectHandoff(id, actorKey);
  try {
    if (id) sessionStorage.removeItem(`${PREFIX}${actorKey}:${id}`);
  } catch {
    /* Storage unavailable. */
  }
  return handoff;
}
