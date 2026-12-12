package com.navneet.executespec.execution.service;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import com.navneet.executespec.execution.entity.ExecutionRun;
import com.navneet.executespec.execution.repository.ExecutionRunRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/** Owns short launch phase transactions; callbacks must only perform database publication. */
@Service
@RequiredArgsConstructor
public class ExecutionLaunchPhaseStore {
  private final ExecutionRunRepository runs;

  public enum Phase {
    ANALYSING,
    PLANNING
  }

  public record Claim(String runId, UUID token, Phase phase, ExecutionRun snapshot) {
    public Claim {
      Objects.requireNonNull(runId);
      Objects.requireNonNull(token);
      Objects.requireNonNull(phase);
    }
  }

  @Transactional
  public Optional<Claim> begin(String id, Phase phase) {
    ExecutionRun row = runs.findForPhaseUpdate(id).orElse(null);
    if (row == null
        || row.getDeletedAt() != null
        || !Set.of("SETUP", "ARCH_REVIEW").contains(row.getStatus())
        || row.getPlanApprovedAt() != null
        || row.getPipelineRunId() != null) return Optional.empty();
    UUID token = UUID.randomUUID();
    row.setPhaseAttemptId(token);
    row.setStatus(phase.name());
    if (phase == Phase.ANALYSING) row.setArchApprovedAt(null);
    runs.saveAndFlush(row);
    return Optional.of(new Claim(id, token, phase, row));
  }

  @Transactional(readOnly = true)
  public boolean isCurrent(Claim claim) {
    return runs.findById(claim.runId())
        .filter(
            row ->
                row.getDeletedAt() == null
                    && claim.phase().name().equals(row.getStatus())
                    && claim.token().equals(row.getPhaseAttemptId()))
        .isPresent();
  }

  @Transactional
  public boolean update(Claim claim, Consumer<ExecutionRun> mutation) {
    return mutate(claim, mutation, false);
  }

  @Transactional
  public boolean complete(Claim claim, Consumer<ExecutionRun> mutation) {
    return mutate(claim, mutation, true);
  }

  private boolean mutate(Claim claim, Consumer<ExecutionRun> mutation, boolean complete) {
    ExecutionRun row = runs.findForPhaseUpdate(claim.runId()).orElse(null);
    if (row == null
        || row.getDeletedAt() != null
        || !claim.phase().name().equals(row.getStatus())
        || !Objects.equals(claim.token(), row.getPhaseAttemptId())) return false;
    mutation.accept(row);
    if (complete) row.setPhaseAttemptId(null);
    runs.saveAndFlush(row);
    return true;
  }

  @Transactional
  public boolean approveArchitecture(String id, String annotations) {
    ExecutionRun row = runs.findForPhaseUpdate(id).orElse(null);
    if (row == null || row.getDeletedAt() != null || !"ARCH_REVIEW".equals(row.getStatus()))
      return false;
    row.setArchApprovedAt(Instant.now());
    if (annotations != null && !annotations.isBlank()) {
      row.setUnifiedArchDoc(
          Objects.toString(row.getUnifiedArchDoc(), "")
              + "\n\n---\n## User annotations\n"
              + annotations);
    }
    runs.saveAndFlush(row);
    return true;
  }
}
