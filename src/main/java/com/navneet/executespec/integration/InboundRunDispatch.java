package com.navneet.executespec.integration;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/** The initial inbound worker and recovery compete for the same durable pre-planning handoff. */
@Component
@RequiredArgsConstructor
@Slf4j
public class InboundRunDispatch {
  public static final String PENDING = "inbound-pending";
  private final JdbcTemplate jdbc;
  private final PipelineExecutorPool pool;
  private final ActiveRunRegistry registry;
  private final ObjectProvider<RunControlPort> control;
  private final IntegrationProperties settings;
  private final Set<String> queued = ConcurrentHashMap.newKeySet();

  @Scheduled(
      fixedDelayString = "${execution.recovery.scan-interval-ms:60000}",
      initialDelayString = "${execution.recovery.scan-initial-delay-ms:60000}")
  void recover() {
    if (!automaticRecovery || !settings.isEnabled()) return;
    String cursor = "";
    while (true) {
      var page =
          jdbc.queryForList(
              """
              select run_id from pipeline_run where status='PLANNING' and executing_instance=?
              and execution_heartbeat < now()-interval '2 minutes'
              and run_id>? order by run_id limit 100
              """,
              String.class,
              PENDING,
              cursor);
      if (page.isEmpty()) return;
      cursor = page.getLast();
      for (String id : page) {
        try {
          enqueue(id);
        } catch (RuntimeException failure) {
          log.warn("Inbound recovery enqueue failed for {}", id, failure);
        }
      }
    }
  }

  @Value("${agent.recovery.auto-resume-on-startup:false}")
  private boolean automaticRecovery;

  void retryPending(String id) {
    if (Boolean.TRUE.equals(
        jdbc.queryForObject(
            "select exists(select 1 from pipeline_run where run_id=? and status='PLANNING' and"
                + " executing_instance=?)",
            Boolean.class,
            id,
            PENDING))) enqueue(id);
  }

  void enqueue(String id) {
    if (!queued.add(id)) return;
    var handle = new AtomicReference<FutureTask<Void>>();
    Runnable operation =
        io.micrometer.context.ContextSnapshotFactory.builder()
            .build()
            .captureAll()
            .wrap(
                () -> {
                  try {
                    var request = claim(id);
                    if (request == null) return;
                    registry.putExternallyHeartbeated(id, handle.get());
                    if (!registry.adoptRuntimeHeartbeat(id, handle.get())) return;
                    if (Boolean.TRUE.equals(
                        jdbc.queryForObject(
                            "select exists(select 1 from pipeline_run where run_id=? and"
                                + " status='PLANNING' and executing_instance=?)",
                            Boolean.class,
                            id,
                            registry.executionOwner())))
                      control.getObject().runPipelineForResume(request);
                  } catch (RuntimeException failure) {
                    log.error("Inbound pipeline handoff failed for {}", id, failure);
                    throw failure;
                  } finally {
                    registry.remove(id, handle.get());
                    queued.remove(id);
                  }
                });
    handle.set(new FutureTask<>(operation, null));
    try {
      pool.executor().execute(handle.get());
    } catch (RuntimeException failure) {
      queued.remove(id);
      throw failure;
    }
  }

  RunOrchestrator.RunPipelineRequest claim(String id) {
    String actor = settings.getRunOnBehalfOfUserId();
    if (!settings.isEnabled() || actor == null || actor.isBlank()) return null;
    var rows =
        jdbc.queryForList(
            "select source_type from pipeline_run where run_id=? and executing_instance=? and"
                + " status='PLANNING'",
            String.class,
            id,
            PENDING);
    if (rows.isEmpty()) return null;
    String source = rows.getFirst();
    var policy =
        switch (source) {
          case "JIRA" ->
              new Policy(settings.getJira().isEnabled(), settings.getJira().isSkipApproval());
          case "CONFLUENCE" ->
              new Policy(
                  settings.getConfluence().isEnabled(), settings.getConfluence().isSkipApproval());
          case "PAGERDUTY" ->
              new Policy(
                  settings.getPagerduty().isEnabled(), settings.getPagerduty().isSkipApproval());
          case "SERVICENOW" ->
              new Policy(
                  settings.getServicenow().isEnabled(), settings.getServicenow().isSkipApproval());
          case "BITBUCKET" ->
              new Policy(
                  settings.getBitbucket().isEnabled(), settings.getBitbucket().isSkipApproval());
          default -> new Policy(false, false);
        };
    if (!policy.enabled()) return null;
    var claimed =
        jdbc.query(
            """
update pipeline_run r set executing_instance=?,execution_heartbeat=now()
from app_user u, integration_event_log e, integration_run i
where r.run_id=? and r.executing_instance=? and r.status='PLANNING'
  and r.run_mode='BUILD' and r.execution_mode='PROTOTYPE' and r.project_id is null
  and r.source_type=? and r.created_by_user_id=? and r.org_id=u.org_id
  and u.id=r.created_by_user_id and u.status='ACTIVE' and u.deleted_at is null
  and e.run_id=r.run_id and e.source_type=r.source_type
  and i.run_id=r.run_id and i.org_id=r.org_id and i.created_by_user_id=u.id
  and i.source_type=r.source_type and (not r.skip_approval or ?)
returning r.user_request,r.ai_provider,r.worker_model,r.execution_mode,r.skip_approval,r.tdd_mode
""",
            (rs, n) ->
                new RunOrchestrator.RunPipelineRequest(
                    id,
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getBoolean(5),
                    null,
                    java.util.List.of(),
                    null,
                    rs.getBoolean(6),
                    null),
            registry.executionOwner(),
            id,
            PENDING,
            source,
            actor.strip(),
            policy.skipApproval());
    if (claimed.isEmpty()) log.warn("Inbound run {} no longer pending or authorized", id);
    return claimed.isEmpty() ? null : claimed.getFirst();
  }

  private record Policy(boolean enabled, boolean skipApproval) {}
}
