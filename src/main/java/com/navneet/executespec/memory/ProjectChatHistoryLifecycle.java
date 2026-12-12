package com.navneet.executespec.memory;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.navneet.executespec.auth.entity.Project;
import com.navneet.executespec.auth.repository.ProjectRepository;
import com.navneet.executespec.auth.security.AppUserDetails;
import com.navneet.executespec.memory.entity.ProjectChatMessage;
import com.navneet.executespec.memory.repository.ProjectChatMessageRepository;
import com.navneet.executespec.project.security.ProjectAccessGuard;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import lombok.RequiredArgsConstructor;

/** Short project-locked history transactions. No provider or tool work belongs in this service. */
@Service
@RequiredArgsConstructor
public class ProjectChatHistoryLifecycle {
  private final ProjectRepository projects;
  private final ProjectChatMessageRepository messages;
  private final JdbcTemplate jdbc;
  private final ProjectAccessGuard access;

  public record Epoch(String projectId, UUID generation, long revision) {}

  public record Turn(Epoch epoch, String userMessageId) {}

  public record Snapshot(Epoch epoch, List<ProjectChatMessage> messages) {}

  @Transactional
  public Turn begin(ProjectChatMessage message, AppUserDetails principal) {
    Project project = lock(message.getProjectId(), principal);
    requireHost(project, message);
    Epoch epoch = epoch(project.getId());
    append(message);
    advance(project.getId());
    return new Turn(epoch, message.getId());
  }

  @Transactional
  public ProjectChatMessage finish(Turn turn, ProjectChatMessage reply, AppUserDetails principal) {
    Project project = lock(turn.epoch().projectId(), principal);
    requireGeneration(turn.epoch(), epoch(project.getId()));
    requireHost(project, reply);
    ProjectChatMessage user =
        messages
            .findById(turn.userMessageId())
            .orElseThrow(() -> new IllegalStateException("Chat history changed during this turn"));
    if (!Objects.equals(user.getProjectId(), project.getId())
        || !Objects.equals(user.getUserId(), reply.getUserId())
        || !"USER".equals(user.getRole()))
      throw new IllegalStateException("Chat turn identity changed");
    append(reply);
    advance(project.getId());
    return reply;
  }

  @Transactional
  public Snapshot prepareCompaction(String projectId, AppUserDetails principal) {
    lock(projectId, principal);
    return new Snapshot(
        epoch(projectId), List.copyOf(messages.findByProjectIdOrderByCreatedAtAsc(projectId)));
  }

  @Transactional
  public ProjectChatService.CompactResult publishCompaction(
      Snapshot snapshot, int keepTail, String summary, AppUserDetails principal) {
    if (summary == null || summary.isBlank() || summary.length() > 32_000)
      throw new IllegalStateException("Compaction did not produce a bounded non-empty summary");
    Project project = lock(snapshot.epoch().projectId(), principal);
    Epoch current = epoch(project.getId());
    requireGeneration(snapshot.epoch(), current);
    List<ProjectChatMessage> visible = messages.findByProjectIdOrderByCreatedAtAsc(project.getId());
    if (current.revision() != snapshot.epoch().revision()
        || !visible.stream()
            .map(ProjectChatMessage::getId)
            .toList()
            .equals(snapshot.messages().stream().map(ProjectChatMessage::getId).toList()))
      throw new IllegalStateException("Chat history changed; retry compaction");
    int count = visible.size() - keepTail;
    if (keepTail < 0 || count < 2) throw new IllegalStateException("Not enough history to compact");
    List<ProjectChatMessage> prefix = visible.subList(0, count);
    ProjectChatMessage replacement =
        ProjectChatMessage.builder()
            .id(UUID.randomUUID().toString())
            .projectId(project.getId())
            .orgId(project.getOrgId())
            .userId(prefix.getLast().getUserId())
            .role("ASSISTANT")
            .content(summary)
            // PostgreSQL timestamps retain microseconds. Place before every retained tail row,
            // including historical rows that share a timestamp.
            .createdAt(prefix.getFirst().getCreatedAt().minusNanos(1000))
            .build();
    messages.saveAndFlush(replacement);
    int archived =
        messages.markCompacted(
            project.getId(),
            prefix.stream().map(ProjectChatMessage::getId).toList(),
            replacement.getId());
    if (archived != count)
      throw new IllegalStateException("Compaction lost source history authority");
    advance(project.getId());
    return new ProjectChatService.CompactResult(count, keepTail, keepTail + 1);
  }

  @Transactional
  public int clear(String projectId, AppUserDetails principal) {
    lock(projectId, principal);
    epoch(projectId);
    // Preserve the public return value: the number of visible messages removed.
    int count = messages.findByProjectIdOrderByCreatedAtAsc(projectId).size();
    messages.deleteByProjectId(projectId);
    jdbc.update(
        "UPDATE project_chat_conversation SET generation=?,revision=revision+1 WHERE project_id=?",
        UUID.randomUUID(),
        projectId);
    return count;
  }

  private Project lock(String projectId, AppUserDetails principal) {
    Project project =
        projects
            .findByIdForQuotaUpdate(projectId)
            .orElseThrow(() -> new IllegalStateException("Project is unavailable"));
    access.assertCanWrite(projectId, principal);
    if (project.getDeletedAt() != null) throw new IllegalStateException("Project is unavailable");
    return project;
  }

  private Epoch epoch(String projectId) {
    jdbc.update(
        "INSERT INTO project_chat_conversation(project_id,generation) VALUES (?,?) ON CONFLICT DO"
            + " NOTHING",
        projectId,
        UUID.randomUUID());
    return jdbc.queryForObject(
        "SELECT generation,revision FROM project_chat_conversation WHERE project_id=?",
        (rs, row) -> new Epoch(projectId, rs.getObject(1, UUID.class), rs.getLong(2)),
        projectId);
  }

  private void advance(String projectId) {
    jdbc.update(
        "UPDATE project_chat_conversation SET revision=revision+1 WHERE project_id=?", projectId);
  }

  private void append(ProjectChatMessage message) {
    Instant latest = messages.latestCreatedAt(message.getProjectId());
    Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    message.setCreatedAt(latest != null && !latest.isBefore(now) ? latest.plusNanos(1000) : now);
    messages.saveAndFlush(message);
  }

  private static void requireHost(Project project, ProjectChatMessage message) {
    if (!Objects.equals(project.getId(), message.getProjectId())
        || !Objects.equals(project.getOrgId(), message.getOrgId()))
      throw new IllegalStateException("Chat message host changed");
  }

  private static void requireGeneration(Epoch expected, Epoch current) {
    if (!expected.generation().equals(current.generation()))
      throw new IllegalStateException("Chat history was cleared during this operation");
  }
}
