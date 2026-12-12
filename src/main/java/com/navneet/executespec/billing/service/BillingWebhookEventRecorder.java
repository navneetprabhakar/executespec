package com.navneet.executespec.billing.service;

import java.time.Instant;
import java.util.Optional;

import com.navneet.executespec.billing.entity.BillingWebhookEvent;
import com.navneet.executespec.billing.repository.BillingWebhookEventRepository;

import org.springframework.stereotype.Service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class BillingWebhookEventRecorder {

  private final BillingWebhookEventRepository webhookRepo;

  @org.springframework.transaction.annotation.Transactional(
      propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public Optional<BillingWebhookEvent> recordStart(
      String gateway, String eventId, String eventType, String rawPayload) {
    // The receipt survives a rollback. The caller holds the row lock through business commit.
    webhookRepo.admit(gateway, eventId, eventType, rawPayload);
    var event =
        webhookRepo
            .lockMatching(gateway, eventId, eventType, rawPayload)
            .orElseThrow(() -> new IllegalStateException("Missing or conflicting webhook receipt"));
    return event.isProcessed() ? Optional.empty() : Optional.of(event);
  }

  public void markProcessed(BillingWebhookEvent event) {
    event.setErrorMessage(null);
    event.setProcessed(true);
    event.setProcessedAt(Instant.now());
    webhookRepo.save(event);
  }
}
