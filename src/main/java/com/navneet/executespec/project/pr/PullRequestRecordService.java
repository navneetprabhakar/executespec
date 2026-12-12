package com.navneet.executespec.project.pr;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.navneet.executespec.activity.ActivityEventEmitter;
import com.navneet.executespec.activity.ActivityEventType;
import com.navneet.executespec.notification.InAppNotificationService;
import com.navneet.executespec.notification.NotificationRepository;
import com.navneet.executespec.state.entity.PipelineRun;
import com.navneet.executespec.state.repository.PipelineRunRepository;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@RequiredArgsConstructor
@Slf4j
public class PullRequestRecordService {

  private final PullRequestRecordRepository repo;
  // v2.5.12 — needed for PR-merged in-app notifications.
  private final InAppNotificationService notificationService;
  private final NotificationRepository notificationRepository;
  private final PipelineRunRepository pipelineRunRepo;
  // V169-companion (2026-05-02) — needed to flip folder_status on bootstrap-merge.
  private final com.navneet.executespec.project.repository.ProjectRepoRepository projectRepoRepo;

  /** Wave 2.1 — activation funnel PR_MERGED step. */
  private final com.navneet.executespec.analytics.EventTrackingService eventTracking;

  /** RL-2026-05-041 (audit #11) — project activity-feed emission for PR lifecycle. */
  private final ActivityEventEmitter activityEmitter;

  /**
   * V82 contract — record a PR opened by a per-run code push. Defaults kind to {@link
   * PullRequestRecord.Kind#RUN} and leaves projectId null (the run row carries it).
   */
  @Transactional
  public PullRequestRecord recordCreated(
      String runId,
      UUID repoId,
      String repoFullName,
      String prUrl,
      String headBranch,
      String baseBranch) {
    return recordCreated(
        runId,
        null,
        repoId,
        repoFullName,
        prUrl,
        headBranch,
        baseBranch,
        PullRequestRecord.Kind.RUN);
  }

  /**
   * V169 (2026-05-02) — full constructor, used by system flows that aren't tied to a single run
   * (BootstrapService, ProjectArchitectureService, contract writers, project-chat tools). Pass
   * {@code runId=null} for system PRs and a non-null {@code projectId} so the project dashboard
   * surfaces the PR.
   */
  @Transactional
  public PullRequestRecord recordCreated(
      String runId,
      String projectId,
      UUID repoId,
      String repoFullName,
      String prUrl,
      String headBranch,
      String baseBranch,
      PullRequestRecord.Kind kind) {
    Integer number = extractPrNumber(prUrl);
    if (number == null) {
      log.warn("Cannot extract PR number from URL {} — skipping record", prUrl);
      return null;
    }
    Optional<PullRequestRecord> existing = repo.findByRepoFullNameAndPrNumber(repoFullName, number);
    if (existing.isPresent()) {
      log.debug("PullRequestRecord already exists for {}#{}", repoFullName, number);
      return existing.get();
    }
    PullRequestRecord record =
        PullRequestRecord.builder()
            .runId(runId)
            .projectId(projectId)
            .kind(kind == null ? PullRequestRecord.Kind.RUN : kind)
            .repoId(repoId)
            .repoFullName(repoFullName)
            .prNumber(number)
            .prUrl(prUrl)
            .headBranch(headBranch)
            .baseBranch(baseBranch)
            .status(PullRequestRecord.Status.OPEN)
            .build();
    PullRequestRecord saved = repo.save(record);
    emitPrActivity(
        saved, ActivityEventType.PR_OPENED, "PR #" + number + " opened in " + repoFullName);
    return saved;
  }

  /**
   * Flip a stored PR to CLOSED or MERGED in response to a GitHub webhook. No-op when no matching
   * record exists (PR was not created by ExecuteSpec).
   *
   * <p>v2.5.12 — also creates an in-app notification for the run owner when the PR is merged.
   * Closes the deep-dive-audit gap where PR-merged events silently happened on GitHub but the user
   * only learned about them by refreshing the project dashboard.
   */
  @Transactional
  public void applyWebhookUpdate(
      String repoFullName, Integer prNumber, boolean merged, Instant timestamp) {
    Optional<PullRequestRecord> found = repo.findByRepoFullNameAndPrNumber(repoFullName, prNumber);
    if (found.isEmpty()) {
      log.debug("Webhook for untracked PR {}#{} — ignoring", repoFullName, prNumber);
      return;
    }
    PullRequestRecord r = found.get();
    // RR-911 (2026-07-22) — a delayed or duplicate non-merged `closed` webhook must not downgrade a
    // PR that GitHub already recorded as MERGED. Merge is a terminal, monotonic transition; a later
    // "closed" delivery for the same PR is stale and is ignored rather than overwriting MERGED with
    // CLOSED (which loses mergedAt and breaks branch-cleanup / merge-cascade eligibility).
    if (!merged && r.getStatus() == PullRequestRecord.Status.MERGED) {
      log.debug("Ignoring stale close webhook for already-merged PR {}#{}", repoFullName, prNumber);
      return;
    }
    boolean wasNotMerged = r.getStatus() != PullRequestRecord.Status.MERGED;
    boolean wasOpen = r.getStatus() == PullRequestRecord.Status.OPEN;
    if (merged) {
      r.setStatus(PullRequestRecord.Status.MERGED);
      r.setMergedAt(timestamp != null ? timestamp : Instant.now());
    } else {
      r.setStatus(PullRequestRecord.Status.CLOSED);
      r.setClosedAt(timestamp != null ? timestamp : Instant.now());
    }
    r.setUpdatedAt(Instant.now());
    repo.save(r);
    log.info("PR {}#{} updated via webhook -> {}", repoFullName, prNumber, r.getStatus());

    final boolean mergedTransition = merged && wasNotMerged;
    final boolean closedTransition = !merged && wasOpen;
    final boolean bootstrapMerge =
        mergedTransition && r.getKind() == PullRequestRecord.Kind.BOOTSTRAP;
    final PullRequestRecord record = r;

    // RR-910 (2026-07-22) — best-effort side effects below each perform their own database writes
    // (folder_status flip, run-owner notification, activation tracking). Previously they ran inside
    // this authoritative transaction, so a caught JPA failure in any of them could still mark the
    // transaction rollback-only and undo the PR status update on commit (the UnexpectedRollback
    // class also seen in PrRefreshService). Run them AFTER the authoritative status commit so an
    // isolated side-effect failure can no longer roll back the durable PR state.
    runAfterCommit(
        () -> {
          // RL-2026-05-041 (audit #11) — emit the PR lifecycle to the project activity feed. Only
          // on a
          // real state transition (merge once; close once from OPEN) so a repeated webhook doesn't
          // spam.
          // Emission is @Async so it never participates in this transaction.
          if (mergedTransition) {
            emitPrActivity(
                record,
                ActivityEventType.PR_MERGED,
                "PR #" + prNumber + " merged in " + repoFullName);
          } else if (closedTransition) {
            emitPrActivity(
                record,
                ActivityEventType.PR_CLOSED,
                "PR #" + prNumber + " closed in " + repoFullName);
          }

          // V169-companion (2026-05-02) — when a BOOTSTRAP PR merges, flip the corresponding repo's
          // folder_status from BOOTSTRAP_PR_OPEN to BOOTSTRAPPED so the dashboard badge isn't
          // stuck.
          if (bootstrapMerge) {
            try {
              flipFolderStatusToBootstrapped(record);
            } catch (Exception e) {
              log.warn(
                  "Could not flip folder_status to BOOTSTRAPPED for PR {}#{}: {}",
                  repoFullName,
                  prNumber,
                  e.getMessage());
            }
          }

          // v2.5.12 — fire a notification for the run owner on the merged transition.
          if (mergedTransition && record.getRunId() != null) {
            try {
              notifyMerged(record);
            } catch (Exception e) {
              log.warn(
                  "Failed to create PR_MERGED notification for run {} PR {}#{}: {}",
                  record.getRunId(),
                  repoFullName,
                  prNumber,
                  e.getMessage());
            }
            // Wave 2.1 — activation funnel step 6. The run owner's first-ever merged PR is the
            // clearest "the AI shipped my code" signal.
            try {
              PipelineRun run = pipelineRunRepo.findById(record.getRunId()).orElse(null);
              if (run != null && run.getCreatedByUserId() != null) {
                eventTracking.track(
                    run.getCreatedByUserId(),
                    com.navneet.executespec.analytics.EventName.PR_MERGED,
                    java.util.Map.of(
                        "repoFullName",
                        repoFullName,
                        "runId",
                        record.getRunId() == null ? "" : record.getRunId()));
              }
            } catch (Exception e) {
              log.warn(
                  "Activation track PR_MERGED failed for PR {}#{}: {}",
                  repoFullName,
                  prNumber,
                  e.getMessage());
            }
          }
        });
  }

  /**
   * RR-910 — run a best-effort side effect only after the surrounding transaction commits, so its
   * own (possibly failing) database writes cannot mark the authoritative transaction rollback-only.
   * When no synchronization is active (a non-transactional caller) the action runs inline.
   */
  private void runAfterCommit(Runnable action) {
    if (org.springframework.transaction.support.TransactionSynchronizationManager
        .isSynchronizationActive()) {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .registerSynchronization(
              new org.springframework.transaction.support.TransactionSynchronization() {
                @Override
                public void afterCommit() {
                  action.run();
                }
              });
    } else {
      action.run();
    }
  }

  /**
   * V169-companion (2026-05-02) — flips a repo's {@code executespec_folder_status} from {@code
   * BOOTSTRAP_PR_OPEN} to {@code BOOTSTRAPPED} when its bootstrap PR merges. Looked up by {@link
   * PullRequestRecord#getRepoId()} (set by BootstrapService when the PR was opened).
   *
   * <p>Idempotent — only writes when the status actually changes. Doesn't downgrade {@code
   * BOOTSTRAP_FAILED} (operator may need to investigate) or overwrite a status that's already
   * {@code BOOTSTRAPPED} (race-safe).
   */
  private void flipFolderStatusToBootstrapped(PullRequestRecord r) {
    if (r.getRepoId() == null) return;
    var found = projectRepoRepo.findById(r.getRepoId());
    if (found.isEmpty()) return;
    var repoRow = found.get();
    String current = repoRow.getExecutespecFolderStatus();
    if (current != null
        && current.equals(
            com.navneet.executespec.project.entity.ProjectRepo.FolderStatus.BOOTSTRAPPED.name())) {
      return; // already there — nothing to do
    }
    if (current != null
        && current.equals(
            com.navneet.executespec.project.entity.ProjectRepo.FolderStatus.BOOTSTRAP_FAILED
                .name())) {
      return; // operator-attention state; don't auto-recover from a webhook
    }
    repoRow.setExecutespecFolderStatus(
        com.navneet.executespec.project.entity.ProjectRepo.FolderStatus.BOOTSTRAPPED.name());
    repoRow.setExecutespecLastSyncedAt(Instant.now());
    repoRow.setUpdatedAt(Instant.now());
    projectRepoRepo.save(repoRow);
    log.info(
        "Bootstrap PR {} #{} merged — folder_status flipped {} -> BOOTSTRAPPED",
        r.getRepoFullName(),
        r.getPrNumber(),
        current);
  }

  private void notifyMerged(PullRequestRecord r) {
    // Look up the run owner from the PipelineRun row. PullRequestRecord
    // doesn't carry userId so this is a single SELECT keyed on runId.
    PipelineRun run = pipelineRunRepo.findById(r.getRunId()).orElse(null);
    if (run == null || run.getCreatedByUserId() == null) return;
    String type = "PR_MERGED";
    String link = "/runs/" + r.getRunId();
    // Dedup: at most one PR_MERGED notification per (run, repo, prNumber).
    String dedupTitle = "PR merged: " + r.getRepoFullName() + " #" + r.getPrNumber();
    if (notificationRepository.existsByLinkAndType(link, type)) {
      // Loose dedup; if the user already got a PR_MERGED for this run it's fine.
      log.debug("Skipping duplicate PR_MERGED notification for run {}", r.getRunId());
      return;
    }
    String body = "Your pull request was merged. View the run for the full code + report.";
    notificationService.create(run.getCreatedByUserId(), type, dedupTitle, body, link);
  }

  /**
   * P2 activity-feed gap (2026-08-05) — emit the PR lifecycle transition detected by the POLLING
   * refresh path ({@link PrRefreshService}), which flips OPEN→MERGED/CLOSED directly and never
   * crossed {@link #applyWebhookUpdate}, so poll-detected merges emitted a notification but no
   * PR_MERGED activity event. Callers MUST invoke this only on a real state transition (the refresh
   * loop's {@code stateChanged && wasOpen} guard); the guard-on-transition contract is what keeps a
   * re-delivered webhook or repeated refresh from appending duplicates.
   */
  public void emitPrTransitionActivity(PullRequestRecord r, boolean merged) {
    if (r == null) return;
    if (merged) {
      emitPrActivity(
          r,
          ActivityEventType.PR_MERGED,
          "PR #" + r.getPrNumber() + " merged in " + r.getRepoFullName());
    } else {
      emitPrActivity(
          r,
          ActivityEventType.PR_CLOSED,
          "PR #" + r.getPrNumber() + " closed in " + r.getRepoFullName());
    }
  }

  /**
   * Webhook-onboarding surfacing (2026-08-05, P1 backend half) — whether the repo backing a PR
   * record has the ExecuteSpec pull_request webhook installed ({@code
   * project_repo.webhook_installed}, flipped true by {@code POST /api/repos/{repoId}/webhook}).
   * Returns null when the record carries no repoId or the repo row is gone — "unknown" must not be
   * presented as "not installed".
   */
  public Boolean webhookInstalled(UUID repoId) {
    if (repoId == null) return null;
    return projectRepoRepo
        .findById(repoId)
        .map(com.navneet.executespec.project.entity.ProjectRepo::isWebhookInstalled)
        .orElse(null);
  }

  /**
   * RL-2026-05-041 (audit #11) — emit a PR lifecycle event to the project activity feed. Resolves
   * the project from the record directly (project/system PRs) or via the linked run (run PRs, where
   * projectId is null on the record but the PipelineRun carries it). No-op for standalone runs with
   * no project. Best-effort: the emitter is @Async + swallows its own failures. The payload carries
   * the run linkage ({@code runId}) so feed consumers can navigate from a PR event to its run.
   */
  private void emitPrActivity(PullRequestRecord r, ActivityEventType type, String summary) {
    if (r == null) return;
    String projectId = r.getProjectId();
    if ((projectId == null || projectId.isBlank()) && r.getRunId() != null) {
      PipelineRun run = pipelineRunRepo.findById(r.getRunId()).orElse(null);
      if (run != null) projectId = run.getProjectId();
    }
    if (projectId == null || projectId.isBlank()) return; // standalone run — feed is project-scoped
    UUID projectUuid;
    try {
      projectUuid = UUID.fromString(projectId);
    } catch (IllegalArgumentException e) {
      return;
    }
    activityEmitter.emit(
        projectUuid,
        type,
        null, // SYSTEM — PR lifecycle is driven by the pipeline / GitHub webhook, not a UI actor
        "PR",
        r.getPrUrl(),
        summary,
        Map.of(
            "repo", r.getRepoFullName() == null ? "" : r.getRepoFullName(),
            "prNumber", r.getPrNumber() == null ? 0 : r.getPrNumber(),
            "prUrl", r.getPrUrl() == null ? "" : r.getPrUrl(),
            "runId", r.getRunId() == null ? "" : r.getRunId()));
  }

  public List<PullRequestRecord> listForRun(String runId) {
    List<PullRequestRecord> direct = repo.findByRunIdOrderByCreatedAtAsc(runId);
    if (!direct.isEmpty()) return direct;
    // Existing-PR correction runs deliberately reuse the globally unique PR record owned by the
    // original run. Their immutable publication tuple is the run-to-PR association, so expose the
    // same live PR/CI record to Web and CLI without reassigning it or losing original-run webhook
    // attribution.
    return pipelineRunRepo
        .findById(runId)
        .filter(
            run -> run.getPublicationRepoFullName() != null && run.getPublicationPrNumber() != null)
        .flatMap(
            run ->
                repo.findByRepoFullNameAndPrNumber(
                    run.getPublicationRepoFullName(), run.getPublicationPrNumber()))
        .map(List::of)
        .orElseGet(List::of);
  }

  /** Extracts N from URLs like {@code https://github.com/owner/repo/pull/42}. */
  public static Integer extractPrNumber(String prUrl) {
    if (prUrl == null) return null;
    int idx = prUrl.lastIndexOf("/pull/");
    if (idx < 0) return null;
    String tail = prUrl.substring(idx + 6);
    int slash = tail.indexOf('/');
    String num = slash > 0 ? tail.substring(0, slash) : tail;
    try {
      return Integer.parseInt(num);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
