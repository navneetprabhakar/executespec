package com.navneet.executespec.harness;

import com.navneet.executespec.state.repository.AgentTaskRepository;

import lombok.extern.slf4j.Slf4j;

/** Captures recovery evidence identity and routes writes through the transactional boundary. */
@Slf4j
final class TaskDecisionPersistence {
  private TaskDecisionPersistence() {}

  static int captureRecoveryAttempt(AgentTaskRepository tasks, String runId, String taskId) {
    if (tasks == null || runId == null || runId.length() < 8 || taskId == null) return -1;
    try {
      return tasks
          .findById(runId.substring(0, 8) + "_" + taskId)
          .map(row -> row.getRecoveryAttempt() == null ? 0 : row.getRecoveryAttempt())
          .orElse(-1);
    } catch (RuntimeException unavailable) {
      log.warn(
          "Recovery identity unavailable; evidence writes refused run={} task={}",
          runId,
          taskId,
          unavailable);
      return -1;
    }
  }

  static void persist(
      AgentTaskRepository tasks,
      TaskStatusPersistenceService persistence,
      String runId,
      String taskId,
      int expectedRecovery,
      String goalJson,
      String continuationJson) {
    if (tasks == null
        || runId == null
        || runId.length() < 8
        || taskId == null
        || expectedRecovery < 0) return;
    String key = runId.substring(0, 8) + "_" + taskId;
    try {
      if (persistence != null) {
        persistence.persistGoalDecisionJson(
            runId, taskId, goalJson, continuationJson, expectedRecovery);
        return;
      }
      // Compatibility constructor fixtures only; a real repository still requires a transaction.
      var existing = tasks.findByIdForUpdate(key);
      if (existing.isEmpty()) return;
      var task = existing.get();
      if (!SequentialExecutor.recoveryAttemptMatches(expectedRecovery, task.getRecoveryAttempt())
          || "CANCELLED".equals(task.getStatus())
          || "ABORTED".equals(task.getStatus())) return;
      task.setGoalDonenessJson(goalJson);
      task.setContinuationDecisionJson(continuationJson);
      tasks.saveAndFlush(task);
    } catch (RuntimeException failure) {
      log.warn("Task decision persistence failed run={} task={}", runId, taskId, failure);
    }
  }
}
