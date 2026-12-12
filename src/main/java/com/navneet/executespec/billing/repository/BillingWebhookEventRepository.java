package com.navneet.executespec.billing.repository;

import java.util.UUID;

import com.navneet.executespec.billing.entity.BillingWebhookEvent;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface BillingWebhookEventRepository extends JpaRepository<BillingWebhookEvent, UUID> {

  @org.springframework.transaction.annotation.Transactional(
      propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @org.springframework.data.jpa.repository.Modifying
  @org.springframework.data.jpa.repository.Query(
      value =
          """
          insert into billing_webhook_event(gateway,event_id,event_type,raw_payload,retry_after)
          values (?1,?2,?3,cast(?4 as jsonb),now()+interval '2 minutes')
          on conflict(gateway,event_id) do nothing
          """,
      nativeQuery = true)
  int admit(String gateway, String eventId, String type, String payload);

  @org.springframework.data.jpa.repository.Query(
      value =
          """
          select * from billing_webhook_event where gateway=?1 and event_id=?2
          and event_type=?3 and raw_payload=cast(?4 as jsonb) for update
          """,
      nativeQuery = true)
  java.util.Optional<BillingWebhookEvent> lockMatching(
      String gateway, String eventId, String type, String payload);

  @org.springframework.data.jpa.repository.Query(
      value =
          """
          select * from billing_webhook_event where id=?1 and not processed and retry_after<=now()
          and retry_count<8 for update skip locked
          """,
      nativeQuery = true)
  java.util.Optional<BillingWebhookEvent> lockDue(UUID id);
}
