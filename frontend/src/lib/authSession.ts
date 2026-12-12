/** Session identity changes invalidate asynchronous work; token rotation keeps the same identity. */
let generation = 0;
type SessionListener = (token: string | null, identityChanged: boolean) => void;
const listeners = new Set<SessionListener>();

export function sessionGeneration(): number {
  return generation;
}

export function observeSession(listener: SessionListener): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function writeSessionToken(token: string | null, identityChanged = false): number {
  if (identityChanged) generation++;
  if (token) localStorage.setItem('access_token', token);
  else localStorage.removeItem('access_token');
  for (const listener of listeners) listener(token, identityChanged);
  return generation;
}

/** Begin an explicit identity transition before dispatching login/logout requests. */
export function beginSessionTransition(): number {
  return writeSessionToken(null, true);
}
