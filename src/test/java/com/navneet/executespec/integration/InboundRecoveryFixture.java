package com.navneet.executespec.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.util.UUID;
import java.util.concurrent.*;

import com.navneet.executespec.state.entity.PipelineRun;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

public final class InboundRecoveryFixture {
  private InboundRecoveryFixture() {}

  @SuppressWarnings("unchecked")
  public static void verify(ApplicationContext app, JdbcTemplate jdbc) throws Exception {
    String id = UUID.randomUUID().toString();
    var settings = new IntegrationProperties();
    settings.setEnabled(true);
    settings.getJira().setEnabled(true);
    settings.setRunOnBehalfOfUserId(id);
    jdbc.update(
        "insert into app_user(id,email,first_name,last_name,password_hash,status,org_id)"
            + " values(?,?,'Test','Fixture','synthetic','ACTIVE',?)",
        id,
        id + "@example.test",
        id);
    var store = app.getBean(ReservedPipelineRunStore.class);
    var row =
        PipelineRun.builder()
            .runId(id)
            .userRequest("fixture")
            .createdByUserId(id)
            .orgId(id)
            .sourceType("JIRA")
            .status("PLANNING")
            .runMode("BUILD")
            .executionMode("PROTOTYPE")
            .skipApproval(false)
            .executionHeartbeat(java.time.Instant.now().minusSeconds(180))
            .build();
    store.withInboundRun(
        id,
        () -> {
          jdbc.update(
              "insert into integration_event_log(source_type,event_id,run_id,created_at)"
                  + " values('JIRA',?,?,now())",
              id,
              id);
          jdbc.update(
              "insert into"
                  + " integration_run(source_type,source_id,run_id,created_at,org_id,created_by_user_id)"
                  + " values('JIRA',?,?,now(),?,?)",
              id,
              id,
              id,
              id);
        },
        () -> store.insert(row));
    var port = mock(RunControlPort.class);
    ObjectProvider<RunControlPort> provider = mock(ObjectProvider.class);
    when(provider.getObject()).thenReturn(port);
    var pool = mock(PipelineExecutorPool.class);
    var active = app.getBean(ActiveRunRegistry.class);
    var first = new InboundRunDispatch(jdbc, pool, active, provider, settings);
    var second = new InboundRunDispatch(jdbc, pool, active, provider, settings);
    org.springframework.test.util.ReflectionTestUtils.setField(second, "automaticRecovery", true);
    jdbc.update("update app_user set org_id='other' where id=?", id);
    assertThat(first.claim(id)).isNull();
    jdbc.update("update app_user set org_id=? where id=?", id, id);
    jdbc.update("update pipeline_run set status='CANCELLED' where run_id=?", id);
    assertThat(first.claim(id)).isNull();
    jdbc.update("update pipeline_run set status='PLANNING' where run_id=?", id);
    try (var executor = Executors.newFixedThreadPool(2)) {
      when(pool.executor()).thenReturn(executor);
      second.recover();
      first.enqueue(id);
    }
    var captor = org.mockito.ArgumentCaptor.forClass(RunOrchestrator.RunPipelineRequest.class);
    org.mockito.Mockito.verify(port, times(1)).runPipelineForResume(captor.capture());
    var request = captor.getValue();
    assertThat(request.runId()).isEqualTo(id);
    assertThat(request.skipApproval()).isFalse();
    assertThat(request.executionMode()).isEqualTo("PROTOTYPE");
    assertThat(first.claim(id)).isNull();
  }
}
