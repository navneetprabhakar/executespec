/** Browser data ownership only; backend authorization remains authoritative. */
export function actorStorageKey(
  actor: {id: string; orgId?: string | null} | null | undefined,
): string {
  return actor?.id
    ? encodeURIComponent(JSON.stringify([actor.orgId ?? null, actor.id]))
    : 'anonymous';
}
