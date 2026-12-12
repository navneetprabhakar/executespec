package com.navneet.executespec.integration;

import static java.util.stream.Collectors.toMap;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.navneet.executespec.auth.entity.AppUser;
import com.navneet.executespec.auth.repository.AppUserRepository;
import com.navneet.executespec.state.StateStore;
import com.navneet.executespec.state.entity.IntegrationEventLog;
import com.navneet.executespec.state.entity.IntegrationRun;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.IntegrationEventLogRepository;
import com.navneet.executespec.state.repository.IntegrationRunRepository;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

/**
 * Inbound integration hub — routes webhooks from external source systems into the pipeline.
 *
 * <p>Handles webhook verification, idempotency (via {@code IntegrationEventLog}), event parsing,
 * and run submission. Has no outbound concerns.
 *
 * <p>Outbound notifications are handled by {@link IntegrationOutboundListener} which listens to
 * Spring events independently of this class.
 */
@Service
@Slf4j
public class IntegrationManager {

  private final Map<String, InboundAdapter> inboundAdapters;
  private final IntegrationRunRepository integrationRunRepo;
  private final IntegrationEventLogRepository eventLogRepo;
  private final StateStore stateStore;
  private final RunOrchestrator v2Orchestrator;
  private final IntegrationProperties integrationProperties;
  private final AppUserRepository userRepo;
  private final ReservedPipelineRunStore reservations;
  private final InboundRunDispatch dispatch;

  public IntegrationManager(
      List<InboundAdapter> inbound,
      IntegrationRunRepository integrationRunRepo,
      IntegrationEventLogRepository eventLogRepo,
      StateStore stateStore,
      RunOrchestrator v2Orchestrator,
      IntegrationProperties integrationProperties,
      AppUserRepository userRepo,
      ReservedPipelineRunStore reservations,
      InboundRunDispatch dispatch) {
    this.dispatch = dispatch;
    this.reservations = reservations;
    this.inboundAdapters = inbound.stream().collect(toMap(InboundAdapter::sourceType, a -> a));
    this.integrationRunRepo = integrationRunRepo;
    this.eventLogRepo = eventLogRepo;
    this.stateStore = stateStore;
    this.v2Orchestrator = v2Orchestrator;
    this.integrationProperties = integrationProperties;
    this.userRepo = userRepo;
  }

  /**
   * Submit an integration-triggered run. Integration runs bypass the plan- approval gate
   * (skipApproval=true when signalled) and have no repo/github config — they're webhook-driven.
   */
  /**
   * Submits a pipeline run on behalf of an inbound webhook event.
   *
   * <p><strong>Audit 2026-05-12 review item E #36:</strong> historically passed null for userId /
   * orgId / projectId because webhook context didn't carry an authenticated user. That bypasses
   * credit gating, tenant attribution, and project memory. The new contract: when {@link
   * IntegrationProperties.GenericConfig#getRunOnBehalfOfUserId()} or matching per-source config
   * returns a non-blank value, that user (and their org) is stamped on the run so billing +
   * multi-tenant audit work. Falls back to the legacy null-attribution behaviour only when no
   * integration-runner identity is configured (single-tenant dev mode).
   */
  private PipelineRun submitIntegrationRun(
      String userRequest, String sourceType, boolean skipApproval, IntegrationActor actor) {
    String runnerUserId = actor.userId();
    String runnerOrgId = actor.orgId();
    // C8 — fail CLOSED: a webhook-triggered run with null user/org attribution bypasses credit
    // gating + tenant attribution + project memory. Refuse it rather than submit an orphaned run.
    // Configure agent.integrations.run-on-behalf-of-user-id (a real user whose org owns webhook
    // runs) before enabling inbound integrations. audit 2026-05-29 (closes the E #36 TODO).
    if (runnerUserId == null || runnerOrgId == null) {
      throw new IllegalStateException(
          "Integration run for source '"
              + sourceType
              + "' refused: set agent.integrations.run-on-behalf-of-user-id to a real user (whose"
              + " org owns webhook-triggered runs). Webhook runs must not be submitted with null"
              + " user/org attribution.");
    }
    return v2Orchestrator.submitRun(
        userRequest,
        sourceType,
        /* repoUrl */ null,
        /* repoMode */ "NONE",
        /* githubPat */ null,
        /* githubOwner */ null,
        skipApproval,
        /* autoMerge */ true,
        /* modelName */ null,
        /* aiProvider */ null,
        runnerUserId,
        runnerOrgId,
        /* projectId */ null,
        "PROTOTYPE",
        /* selectedRepoIds */ List.of());
  }

  /**
   * The identity a run is submitted under. Signed automation (verified inbound webhooks) uses the
   * configured service runner; interactive triggers MUST use the authenticated caller so quota,
   * credits, tenant attribution and audit land on whoever actually caused the spend (RR-340).
   */
  public record IntegrationActor(String userId, String orgId) {}

  /** The configured service-runner identity used for signature-verified inbound webhooks. */
  private IntegrationActor resolveWebhookRunner(String sourceType) {
    String userId = resolveIntegrationRunnerUserId(sourceType);
    return new IntegrationActor(userId, resolveIntegrationRunnerOrgId(userId));
  }

  /**
   * Hook for org-scoped integration-runner identity. Today returns null (preserves legacy
   * behaviour); when teams add per-source-type runner identity config the field is read here.
   * Documented so the follow-up wire-up is a one-place edit.
   */
  private String resolveIntegrationRunnerUserId(String sourceType) {
    // E #36 — global integration-runner identity (a per-source override can layer on later).
    String configured = integrationProperties.getRunOnBehalfOfUserId();
    return (configured != null && !configured.isBlank()) ? configured.strip() : null;
  }

  private String resolveIntegrationRunnerOrgId(String runnerUserId) {
    if (runnerUserId == null) return null;
    return userRepo.findById(runnerUserId).map(AppUser::getOrgId).orElse(null);
  }

  /**
   * Called by IntegrationController for every inbound webhook. Returns runId or sentinel string.
   */
  public String handleWebhook(String sourceType, Map<String, String> headers, String rawBody) {
    InboundAdapter adapter = inboundAdapters.get(sourceType);
    if (adapter == null)
      throw new IllegalArgumentException("Unknown integration source: " + sourceType);

    adapter.verifySignature(headers, rawBody);

    // RR-638 — pass normalized headers into id extraction + parsing so an adapter can consult the
    // provider's authoritative event type / delivery id (Bitbucket carries both only in headers).
    String eventId = adapter.extractEventId(headers, rawBody);
    var previous = eventLogRepo.findBySourceTypeAndEventId(sourceType, eventId);
    if (previous.isPresent()) {
      previous.map(IntegrationEventLog::getRunId).ifPresent(dispatch::retryPending);
      log.info("[Integration] Duplicate event {} from {} — no new run", eventId, sourceType);
      return "duplicate";
    }

    Optional<IntegrationEvent> maybeEvent = adapter.parseEvent(headers, rawBody);
    if (maybeEvent.isEmpty()) {
      log.info(
          "[Integration] Event {} from {} is ignorable (wrong type/status)", eventId, sourceType);
      saveEventLog(sourceType, eventId);
      return "ignored";
    }

    IntegrationEvent event = maybeEvent.get();
    String userRequest = buildUserRequest(event);
    IntegrationActor runner = resolveWebhookRunner(sourceType);
    String id = java.util.UUID.randomUUID().toString();
    PipelineRun run;
    try {
      run =
          reservations.withInboundRun(
              id,
              () -> {
                eventLogRepo.save(
                    IntegrationEventLog.builder()
                        .sourceType(sourceType)
                        .eventId(eventId)
                        .runId(id)
                        .createdAt(Instant.now())
                        .build());
                integrationRunRepo.save(
                    IntegrationRun.builder()
                        .runId(id)
                        .sourceType(sourceType)
                        .sourceId(event.sourceId())
                        .sourceUrl(event.sourceUrl())
                        .createdAt(Instant.now())
                        .orgId(runner.orgId())
                        .createdByUserId(runner.userId())
                        .build());
              },
              () -> submitIntegrationRun(userRequest, sourceType, event.skipApproval(), runner));
    } catch (org.springframework.dao.DataIntegrityViolationException conflict) {
      if (eventLogRepo.existsBySourceTypeAndEventId(sourceType, eventId)) return "duplicate";
      throw conflict;
    }
    log.info(
        "[Integration] Run {} submitted for {} event {}",
        run.getRunId(),
        sourceType,
        event.sourceId());
    return run.getRunId();
  }

  /**
   * Directly submit an event from an interactive (manual) trigger. Returns the new runId.
   *
   * <p>RR-340 — this path has no signature to authenticate, so it must NOT borrow the service
   * runner identity. The run is submitted under the authenticated {@code actor}, whose org owns the
   * quota, credits, audit trail and project memory. The adapter's configured {@code skipApproval}
   * is also ignored: a human-initiated run always stops at the plan gate, because approval bypass
   * is a property of trusted signed automation, not of an interactive caller.
   */
  public String submitEvent(IntegrationEvent event, IntegrationActor actor) {
    if (actor == null
        || actor.userId() == null
        || actor.userId().isBlank()
        || actor.orgId() == null
        || actor.orgId().isBlank()) {
      throw new IllegalArgumentException(
          "Manual integration trigger requires an authenticated actor with an owning org");
    }
    String userRequest = buildUserRequest(event);
    PipelineRun run =
        submitIntegrationRun(userRequest, event.sourceType(), /* skipApproval */ false, actor);

    IntegrationRun ir =
        IntegrationRun.builder()
            .runId(run.getRunId())
            .sourceType(event.sourceType())
            .sourceId(event.sourceId())
            .sourceUrl(event.sourceUrl())
            .createdAt(Instant.now())
            .orgId(actor.orgId())
            .createdByUserId(actor.userId())
            .build();
    integrationRunRepo.save(ir);

    log.info(
        "[Integration] Manual run {} submitted for {} source {}",
        run.getRunId(),
        event.sourceType(),
        event.sourceId());
    return run.getRunId();
  }

  /** Returns which source types currently have registered adapters (enabled integrations). */
  public List<String> getEnabledSources() {
    return List.copyOf(inboundAdapters.keySet());
  }

  /** Returns the InboundAdapter for a given source type, if registered. */
  public Optional<InboundAdapter> getInboundAdapter(String sourceType) {
    return Optional.ofNullable(inboundAdapters.get(sourceType));
  }

  /**
   * Returns integration runs owned by {@code orgId}, optionally filtered by source.
   *
   * <p>RR-339 — an unscoped listing let any authenticated user enumerate every organization's
   * external issue/page/incident identifiers and source URLs. {@code orgId} is required; the
   * global-scope variant is {@link #listAllIntegrationRuns(String)} and is SUPER_ADMIN-only at the
   * controller boundary. Legacy rows carry a NULL {@code org_id} and therefore match no org.
   */
  public List<IntegrationRun> listIntegrationRuns(String source, String orgId) {
    if (orgId == null || orgId.isBlank()) {
      // Fail closed: no owning org means no visibility, never "everything".
      return List.of();
    }
    if (source != null && !source.isBlank()) {
      return integrationRunRepo.findByOrgIdAndSourceTypeOrderByCreatedAtDesc(
          orgId, source.toUpperCase());
    }
    return integrationRunRepo.findByOrgIdOrderByCreatedAtDesc(orgId);
  }

  /** Cross-tenant listing. Callers MUST have already asserted SUPER_ADMIN. */
  public List<IntegrationRun> listAllIntegrationRuns(String source) {
    if (source != null && !source.isBlank()) {
      return integrationRunRepo.findBySourceTypeOrderByCreatedAtDesc(source.toUpperCase());
    }
    return integrationRunRepo.findAllByOrderByCreatedAtDesc();
  }

  private void saveEventLog(String sourceType, String eventId) {
    IntegrationEventLog entry =
        IntegrationEventLog.builder()
            .sourceType(sourceType)
            .eventId(eventId)
            .createdAt(Instant.now())
            .build();
    eventLogRepo.save(entry);
  }

  /** Per-field length cap when stitching external-issue content into the planner prompt. */
  private static final int FIELD_CAP_CHARS = 4_000;

  private String buildUserRequest(IntegrationEvent event) {
    // Audit 2026-05-12 review item D #31 — Jira / Confluence issue bodies are external,
    // attacker-influenceable content. Sanitize before they hit the planner prompt:
    //  1) Strip prompt-control sequences (lines starting with "SYSTEM:", "===", "<|...|>" etc.)
    //  2) Length-cap every field so a giant issue can't blow the planner's context window.
    StringBuilder sb = new StringBuilder(sanitizeAndCap(event.goal()));
    if (event.contextMarkdown() != null && !event.contextMarkdown().isBlank()) {
      sb.append("\n\n## Additional Context\n").append(sanitizeAndCap(event.contextMarkdown()));
    }
    if (event.acceptanceCriteria() != null && !event.acceptanceCriteria().isBlank()) {
      sb.append("\n\n## Acceptance Criteria\n").append(sanitizeAndCap(event.acceptanceCriteria()));
    }
    return sb.toString();
  }

  /**
   * Strip prompt-injection patterns + cap length. Conservative — only removes lines that look like
   * the LLM-control sequences the planner could mistake for system instructions.
   */
  static String sanitizeAndCap(String raw) {
    if (raw == null) return "";
    String trimmed = raw.length() > FIELD_CAP_CHARS ? raw.substring(0, FIELD_CAP_CHARS) + "…" : raw;
    // Strip obvious injection seeds: "SYSTEM:", "<|im_start|>", "###system", etc.
    // Conservative: only removes the offending TOKENS, leaves surrounding text intact.
    return trimmed
        .replaceAll("(?im)^\\s*(SYSTEM|ASSISTANT|TOOL|USER)\\s*:\\s*$", "")
        .replaceAll("<\\|[^|]{1,32}\\|>", "")
        .replaceAll("(?m)^###\\s*system\\b.*$", "");
  }
}
