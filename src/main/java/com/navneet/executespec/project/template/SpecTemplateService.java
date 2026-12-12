package com.navneet.executespec.project.template;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.navneet.executespec.auth.entity.AppUser;
import com.navneet.executespec.auth.entity.Project;
import com.navneet.executespec.auth.security.AppUserDetails;
import com.navneet.executespec.project.security.ProjectAccessGuard;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * v2.5.2 — CRUD for {@link ProjectSpecTemplate}. Project list merges project-scoped + org-scoped
 * templates so the UX-2.3 picker shows both sources with one call.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SpecTemplateService {

  private final ProjectSpecTemplateRepository repo;
  private final ProjectAccessGuard projectAccessGuard;

  public record CreateRequest(String name, String description, String requirementTemplate) {}

  public record TemplateDto(
      String id,
      String ownerType,
      String ownerId,
      String name,
      String description,
      String requirementTemplate,
      Instant createdAt) {
    public static TemplateDto from(ProjectSpecTemplate t) {
      return new TemplateDto(
          t.getId().toString(),
          t.getOwnerType().name(),
          t.getOwnerId(),
          t.getName(),
          t.getDescription(),
          t.getRequirementTemplate(),
          t.getCreatedAt());
    }
  }

  /** Project-scoped list; auto-includes any org templates the project belongs to. */
  public List<TemplateDto> listForProject(String projectId, AppUserDetails caller) {
    Project project = projectAccessGuard.assertCanRead(projectId, caller);
    List<TemplateDto> out = new ArrayList<>();
    repo.findByOwnerTypeAndOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(
            ProjectSpecTemplate.OwnerType.PROJECT, projectId)
        .forEach(t -> out.add(TemplateDto.from(t)));
    if (project.getOrgId() != null) {
      repo.findByOwnerTypeAndOwnerIdAndDeletedAtIsNullOrderByCreatedAtDesc(
              ProjectSpecTemplate.OwnerType.ORG, project.getOrgId())
          .forEach(t -> out.add(TemplateDto.from(t)));
    }
    return out;
  }

  @Transactional
  public TemplateDto createForProject(String projectId, AppUserDetails caller, CreateRequest req) {
    projectAccessGuard.assertCanWrite(projectId, caller);
    validate(req);
    ProjectSpecTemplate t =
        ProjectSpecTemplate.builder()
            .ownerType(ProjectSpecTemplate.OwnerType.PROJECT)
            .ownerId(projectId)
            .name(req.name().trim())
            .description(req.description() == null ? null : req.description().trim())
            .requirementTemplate(req.requirementTemplate())
            .createdBy(caller.getUser().getId())
            .build();
    return TemplateDto.from(repo.save(t));
  }

  @Transactional
  public TemplateDto createForOrg(String orgId, AppUser caller, CreateRequest req) {
    if (orgId == null || !orgId.equals(caller.getOrgId())) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Caller does not belong to org " + orgId);
    }
    validate(req);
    ProjectSpecTemplate t =
        ProjectSpecTemplate.builder()
            .ownerType(ProjectSpecTemplate.OwnerType.ORG)
            .ownerId(orgId)
            .name(req.name().trim())
            .description(req.description() == null ? null : req.description().trim())
            .requirementTemplate(req.requirementTemplate())
            .createdBy(caller.getId())
            .build();
    return TemplateDto.from(repo.save(t));
  }

  @Transactional
  public void delete(String projectId, String templateId, AppUserDetails caller) {
    Project project = projectAccessGuard.assertCanWrite(projectId, caller);
    ProjectSpecTemplate t =
        repo.findById(UUID.fromString(templateId))
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Template not found"));
    // Authorization: PROJECT-scoped → project access. ORG-scoped → org match.
    if (t.getOwnerType() == ProjectSpecTemplate.OwnerType.PROJECT) {
      if (!projectId.equals(t.getOwnerId())) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Template not found");
      }
    } else if (!t.getOwnerId().equals(project.getOrgId())
        || !t.getOwnerId().equals(caller.getUser().getOrgId())) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Cannot delete this template");
    }
    t.setDeletedAt(Instant.now());
    repo.save(t);
  }

  private void validate(CreateRequest req) {
    if (req == null || req.name() == null || req.name().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name required");
    }
    if (req.requirementTemplate() == null || req.requirementTemplate().isBlank()) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "requirementTemplate required");
    }
    if (req.name().length() > 255) {
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "name too long (max 255)");
    }
  }
}
