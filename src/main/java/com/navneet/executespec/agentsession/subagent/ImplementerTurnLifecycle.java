package com.navneet.executespec.agentsession.subagent;

import java.util.concurrent.CancellationException;

import com.navneet.executespec.agentsession.entity.*;
import com.navneet.executespec.agentsession.repository.*;
import com.navneet.executespec.cost.RunCostTracker;

import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/** Owns the implementer turn and its FK-bound checkpoint as one durable transition. */
@Service
@RequiredArgsConstructor
public class ImplementerTurnLifecycle {
  private final AgentSessionRepository sessions;
  private final AgentTurnRepository turns;
  private final AgentActionEventRepository events;

  @Transactional
  public void begin(
      AgentSession expected, String turnId, String objective, AgentActionEvent prepared) {
    AgentSession current =
        sessions
            .findByIdForUpdate(expected.getId())
            .orElseThrow(() -> new CancellationException("session disappeared"));
    if (!"ACTIVE".equals(current.getStatus())
        || !java.util.Objects.equals(current.getUserId(), expected.getUserId())
        || !java.util.Objects.equals(current.getOrgId(), expected.getOrgId())) {
      throw new CancellationException("session no longer admits implementer work");
    }
    int sequence =
        turns.findBySessionIdOrderBySequenceDesc(current.getId(), PageRequest.of(0, 1)).stream()
            .findFirst()
            .map(t -> Math.addExact(t.getSequence(), 1))
            .orElse(1);
    turns.saveAndFlush(
        AgentTurn.builder()
            .id(turnId)
            .sessionId(current.getId())
            .orgId(current.getOrgId())
            .userId(current.getUserId())
            .sequence(sequence)
            .userMessage(objective)
            .intentType("IMPLEMENTER_V1")
            .intentConfidence(1.0)
            .actionType("WRITE_SINGLE_WRITER")
            .status("STREAMING")
            .build());
    events.saveAndFlush(prepared);
  }

  @Transactional
  public boolean finish(
      String turnId,
      String status,
      String summary,
      RunCostTracker.Snapshot usage,
      AgentActionEvent checkpoint) {
    if (!"COMPLETED".equals(status) && !"FAILED".equals(status))
      throw new IllegalArgumentException("Invalid implementer terminal state");
    AgentTurn turn = turns.findByIdForUpdate(turnId).orElse(null);
    if (turn == null || !"STREAMING".equals(turn.getStatus())) return false;
    turn.setStatus(status);
    turn.setAssistantSummary(summary);
    turn.setInputTokens(usage.inputTokens());
    turn.setOutputTokens(usage.outputTokens());
    turn.setReasoningTokens(usage.reasoningTokens());
    turn.setCostUsd(usage.costUsd());
    turns.saveAndFlush(turn);
    events.saveAndFlush(checkpoint);
    return true;
  }
}
