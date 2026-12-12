package com.navneet.executespec.agentsession;

import com.navneet.executespec.agentsession.entity.AgentSession;

/** Tenant rule for owned session reads and idempotent creation replay. */
final class AgentSessionTenantPolicy {
  private AgentSessionTenantPolicy() {}

  static boolean belongsToTenant(AgentSession session, String orgId) {
    // Legacy pre-org sessions still require the caller's separate ownership check.
    return session.getOrgId() == null || (orgId != null && orgId.equals(session.getOrgId()));
  }
}
