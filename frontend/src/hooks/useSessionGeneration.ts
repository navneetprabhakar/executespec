import {useSyncExternalStore} from 'react';
import {observeSession, sessionGeneration} from '@/lib/authSession';

/** A stable identity epoch; access-token rotation does not remount a scoped surface. */
export function useSessionGeneration(): number {
  return useSyncExternalStore(observeSession, sessionGeneration, sessionGeneration);
}
