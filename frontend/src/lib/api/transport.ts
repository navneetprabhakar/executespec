import {sessionGeneration, writeSessionToken} from '../authSession';
import type {LoginResponse} from './core';
// Typed API client — all backend endpoints

export const BASE = '/api';

/** Returns the stored access token for authenticated requests. */
export function authHeader(): Record<string, string> {
  const token = localStorage.getItem('access_token');
  return token ? {Authorization: `Bearer ${token}`} : {};
}

/** Status code → human-readable fallback messages */
export const STATUS_MESSAGES: Record<number, string> = {
  400: 'Invalid request. Please check your input and try again.',
  401: 'Your session has expired. Please log in again.',
  402: "You've reached your plan limit. Please upgrade or purchase additional runs.",
  403: "You don't have permission to perform this action.",
  404: 'The requested resource was not found.',
  409: 'This action conflicts with the current state. Please refresh and try again.',
  410: 'This feature is not available in the current harness. It may be coming back — reach out if you need it.',
  422: 'The request could not be processed. Please check your input.',
  429: 'Too many requests. Please wait a moment and try again.',
  500: 'Something went wrong on our end. Please try again later.',
  502: 'The server is temporarily unavailable. Please try again shortly.',
  503: 'The service is temporarily unavailable. Please try again shortly.',
};

/**
 * R-311 (Wave 7) — typed API error so consumers can branch on status.
 *
 * The pre-existing pattern threw `new Error(friendlyMessage)` and lost
 * the HTTP status. AuditPage / AccessDenied both need to render a
 * specific "requires admin role" component on 403 instead of the
 * generic toast. This subclass preserves the status while keeping the
 * existing `errMsg(e)` shape for every existing call site.
 */
export class ApiError extends Error {
  status: number;
  constructor(status: number, message: string) {
    super(message);
    this.name = 'ApiError';
    this.status = status;
  }
}

/**
 * Extracts a human-readable error message from a backend response.
 * Tries to parse JSON body for 'message' or 'error' fields,
 * falls back to known status messages, then to the raw body.
 */
export function parseErrorMessage(status: number, raw: string): string {
  // Try to extract message from JSON body (Spring Boot error format)
  if (raw) {
    try {
      const json = JSON.parse(raw);
      // Spring's BillingException / ResponseStatusException include 'message'
      if (json.message && typeof json.message === 'string') return json.message;
      // Some endpoints return { error: "..." }
      if (
        json.error &&
        typeof json.error === 'string' &&
        json.error !== 'Payment Required' &&
        json.error !== 'Forbidden'
      )
        return json.error;
    } catch {
      // Not JSON — use raw text if it's short and readable
      if (raw.length < 200 && !raw.startsWith('<') && !raw.startsWith('{')) return raw;
    }
  }
  // Fall back to status-based friendly message
  return STATUS_MESSAGES[status] ?? `Request failed (${status}). Please try again.`;
}

/**
 * RR-169 — every shared request now carries a deadline. Before this, `fetchJson`/`fetchText`
 * issued `fetch` with no timeout signal, so a stalled connection left spinners and mutation
 * controls pending indefinitely, encouraged duplicate user actions, and retained request/response
 * resources across navigation. A single default total deadline turns a stall into a typed
 * timeout `ApiError` (status 0, same sentinel a network failure uses) that callers already branch
 * on via `isRetryableError`.
 */
export const DEFAULT_REQUEST_TIMEOUT_MS = 30_000;

/** Request options for operations whose server-side contract has a different bounded duration. */
export type ApiRequestInit = RequestInit & {timeoutMs?: number};

/**
 * Builds an `AbortSignal` that fires after `timeoutMs`, composed with an optional caller signal so
 * a component that unmounts can still cancel. Uses a manual `AbortController` rather than
 * `AbortSignal.timeout`/`AbortSignal.any` so it works in every runtime (including the jsdom test
 * env). Returns the signal plus a `clear()` to release the timer once the request settles.
 */
function timeoutSignal(
  callerSignal: AbortSignal | undefined,
  timeoutMs: number,
): {signal: AbortSignal; clear: () => void; timedOut: () => boolean} {
  const controller = new AbortController();
  let didTimeout = false;
  const timer = setTimeout(() => {
    didTimeout = true;
    controller.abort();
  }, timeoutMs);
  const onAbort = () => controller.abort();
  if (callerSignal) {
    if (callerSignal.aborted) controller.abort();
    else callerSignal.addEventListener('abort', onAbort, {once: true});
  }
  return {
    signal: controller.signal,
    clear: () => {
      clearTimeout(timer);
      if (callerSignal) callerSignal.removeEventListener('abort', onAbort);
    },
    timedOut: () => didTimeout,
  };
}

/** A body reader or test transport may not observe fetch's signal itself. */
async function withinDeadline<T>(signal: AbortSignal, operation: () => Promise<T>): Promise<T> {
  if (signal.aborted) throw new DOMException('The request was cancelled.', 'AbortError');
  let onAbort: () => void = () => {};
  const aborted = new Promise<never>((_resolve, reject) => {
    onAbort = () => reject(new DOMException('The request was cancelled.', 'AbortError'));
    signal.addEventListener('abort', onAbort, {once: true});
  });
  try {
    return await Promise.race([operation(), aborted]);
  } finally {
    signal.removeEventListener('abort', onAbort);
  }
}

let refreshInFlight: {generation: number; promise: Promise<LoginResponse>} | null = null;

function shouldAttemptRefresh(url: string): boolean {
  return (
    !!localStorage.getItem('access_token') &&
    !url.startsWith('/auth/login') &&
    !url.startsWith('/auth/register') &&
    !url.startsWith('/auth/refresh') &&
    !url.startsWith('/auth/logout')
  );
}

/** All cookie-refresh callers share one flight for the current session identity. */
export function refreshSession(): Promise<LoginResponse> {
  const generation = sessionGeneration();
  if (localStorage.getItem('es:logout_unconfirmed')) {
    return Promise.reject(new ApiError(401, 'Please sign in again.'));
  }
  if (refreshInFlight?.generation === generation) return refreshInFlight.promise;
  const deadline = timeoutSignal(undefined, DEFAULT_REQUEST_TIMEOUT_MS);
  const promise = withinDeadline(deadline.signal, async () => {
    const res = await fetch(BASE + '/auth/refresh', {
      method: 'POST',
      credentials: 'include',
      headers: {'Content-Type': 'application/json'},
      signal: deadline.signal,
    });
    const text = await withinDeadline(deadline.signal, () => res.text());
    if (!res.ok) throw new ApiError(res.status, parseErrorMessage(res.status, text));
    const response = JSON.parse(text) as LoginResponse;
    if (!response.accessToken) throw new ApiError(0, 'Invalid refresh response.');
    if (generation !== sessionGeneration())
      throw new DOMException('Session changed.', 'AbortError');
    writeSessionToken(response.accessToken);
    return response;
  }).finally(() => {
    deadline.clear();
    if (refreshInFlight?.promise === promise) refreshInFlight = null;
  });
  refreshInFlight = {generation, promise};
  return promise;
}

/**
 * The refresh token is also dead, so this session cannot be recovered.
 *
 * Without this the app soft-bricks: `isAuthenticated` is derived from localStorage, so leaving the
 * stale access_token in place keeps ProtectedRoute satisfied while every request 401s. The user is
 * told "Please log in again" by an error banner but the app refuses to take them anywhere, and only
 * a manual reload recovers.
 *
 * Clear the dead token and bounce to /login, preserving the current path in `?redirect=` so the
 * login page returns the user to where they were (it already honours that parameter).
 */
function endDeadSession(): void {
  if (typeof window === 'undefined') return;
  if (!localStorage.getItem('access_token')) return; // already handled by a concurrent request
  writeSessionToken(null, true);
  const here = window.location.pathname + window.location.search + window.location.hash;
  const onAuthPage = window.location.pathname.startsWith('/login');
  window.location.replace(onAuthPage ? '/login' : `/login?redirect=${encodeURIComponent(here)}`);
}

/** One operation budget includes headers, shared-refresh wait, retry and body consumption. */
async function requestBody(
  url: string,
  opts: ApiRequestInit | undefined,
  json: boolean,
): Promise<string | undefined> {
  const {timeoutMs = DEFAULT_REQUEST_TIMEOUT_MS, ...requestInit} = opts ?? {};
  const deadline = timeoutSignal(requestInit.signal ?? undefined, timeoutMs);
  const generation = sessionGeneration();
  let sessionEndedHere = false;
  const send = () =>
    withinDeadline(deadline.signal, () =>
      fetch(BASE + url, {
        ...requestInit,
        headers: {
          ...(json ? {'Content-Type': 'application/json'} : {}),
          ...authHeader(),
          ...requestInit.headers,
        },
        credentials: 'include',
        signal: deadline.signal,
      }),
    );
  try {
    let res = await send();
    if (generation !== sessionGeneration())
      throw new DOMException('Session changed.', 'AbortError');
    if (res.status === 401 && shouldAttemptRefresh(url)) {
      try {
        await withinDeadline(deadline.signal, refreshSession);
      } catch (error) {
        if (generation !== sessionGeneration() || deadline.signal.aborted) throw error;
        // Network/server failures do not prove the cookie session is dead.
        if (error instanceof ApiError && (error.status === 401 || error.status === 403)) {
          sessionEndedHere = true;
          endDeadSession();
        }
        throw error;
      }
      if (generation !== sessionGeneration())
        throw new DOMException('Session changed.', 'AbortError');
      res = await send();
    }
    if (!res.ok) {
      const raw = await withinDeadline(deadline.signal, () => res.text()).catch(
        (error: unknown) => {
          if (deadline.signal.aborted) throw error;
          return '';
        },
      );
      throw new ApiError(res.status, parseErrorMessage(res.status, raw));
    }
    if (res.status === 204) return undefined;
    const body = await withinDeadline(deadline.signal, () => res.text());
    if (generation !== sessionGeneration())
      throw new DOMException('Session changed.', 'AbortError');
    return body;
  } catch (error) {
    if (deadline.timedOut()) {
      throw new ApiError(0, 'The request timed out. Please check your connection and try again.');
    }
    if (requestInit.signal?.aborted || (!sessionEndedHere && generation !== sessionGeneration())) {
      throw new DOMException('The request was cancelled.', 'AbortError');
    }
    if (error instanceof ApiError) throw error;
    const reason = error instanceof Error ? error.message : 'unknown';
    throw new ApiError(
      0,
      `Can't reach the server (${reason}). Check your connection and try again.`,
    );
  } finally {
    deadline.clear();
  }
}

export async function req<T>(url: string, opts?: ApiRequestInit): Promise<T> {
  const text = await requestBody(url, opts, true);
  if (!text?.trim()) return undefined as T;
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new ApiError(
      0,
      'The server response was incomplete or invalid. The operation outcome is unknown.',
    );
  }
}

/**
 * Retryable HTTP statuses — callers can use this to decide whether to
 * surface a "Retry" affordance instead of asking the user to reload the
 * page. Audit r5 (P0-2).
 */
export function isRetryableError(e: unknown): boolean {
  if (!(e instanceof ApiError)) return false;
  // 0 = network error (backend unreachable). 5xx = transient server error.
  return e.status === 0 || e.status >= 500;
}

/** Fetch a plain-text endpoint (e.g. file content served as text/plain). */
export async function reqText(url: string, opts?: ApiRequestInit): Promise<string> {
  return (await requestBody(url, opts, false)) ?? '';
}
