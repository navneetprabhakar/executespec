package com.navneet.executespec.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;

import jakarta.persistence.EntityManager;

import com.navneet.executespec.state.entity.PipelineRun;

import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

class ReservedPipelineRunStoreTest {

  @Test
  void assignedIdentityUsesPersistAndFlushInsteadOfMerge() {
    EntityManager entityManager = mock(EntityManager.class);
    ReservedPipelineRunStore store = new ReservedPipelineRunStore(entityManager);
    PipelineRun candidate = PipelineRun.builder().runId("reserved-run").build();

    assertThat(store.insert(candidate)).isSameAs(candidate);

    InOrder order = inOrder(entityManager);
    order.verify(entityManager).persist(candidate);
    order.verify(entityManager).flush();
  }

  @Test
  void linkedRunBindsReceiptBeforeReturnAndClearsAfterFailure() {
    var manager = mock(EntityManager.class);
    var store = new ReservedPipelineRunStore(manager);
    var id = java.util.UUID.randomUUID().toString();
    var run = PipelineRun.builder().runId(id).build();
    var link = mock(Runnable.class);
    store.withLinkedRun(id, link, () -> store.insert(run));
    var order = inOrder(manager, link);
    order.verify(manager).persist(run);
    order.verify(manager).flush();
    order.verify(link).run();
    order.verify(manager).flush();
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                store.withLinkedRun(
                    id,
                    link,
                    () -> {
                      throw new IllegalStateException();
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(store.hasReservation()).isFalse();
    store.insert(run);
    org.mockito.Mockito.verify(link).run();
  }
}
