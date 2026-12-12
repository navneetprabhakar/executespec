package com.navneet.executespec.project.template;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.*;

import com.navneet.executespec.auth.entity.*;
import com.navneet.executespec.auth.repository.*;
import com.navneet.executespec.auth.security.AppUserDetails;
import com.navneet.executespec.project.security.ProjectAccessGuard;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class SpecTemplateAccessTest {
  final ProjectSpecTemplateRepository templates = mock(ProjectSpecTemplateRepository.class);
  final ProjectRepository projects = mock(ProjectRepository.class);
  final ProjectMemberRepository members = mock(ProjectMemberRepository.class);
  final SpecTemplateService service =
      new SpecTemplateService(templates, new ProjectAccessGuard(projects, members));
  final AppUserDetails actor =
      new AppUserDetails(
          AppUser.builder().id("synthetic-actor").orgId("guest").globalRole("USER").build(), null);
  final String project = "synthetic-project";

  void allow(String role) {
    when(projects.findById(project))
        .thenReturn(Optional.of(Project.builder().id(project).orgId("host").build()));
    when(members.existsByProjectIdAndUserId(project, actor.getUser().getId())).thenReturn(true);
    when(members.findByProjectIdAndUserId(project, actor.getUser().getId()))
        .thenReturn(
            Optional.of(
                ProjectMember.builder()
                    .projectId(project)
                    .userId(actor.getUser().getId())
                    .projectRole(role)
                    .build()));
  }

  ProjectSpecTemplate template(ProjectSpecTemplate.OwnerType type, String owner) {
    var value =
        ProjectSpecTemplate.builder().id(UUID.randomUUID()).ownerType(type).ownerId(owner).build();
    when(templates.findById(value.getId())).thenReturn(Optional.of(value));
    return value;
  }

  @Test
  void mismatchedProjectOwnerCannotBeDeletedThroughAnAuthorizedRoute() {
    allow("PROJECT_DEVELOPER");
    var value = template(ProjectSpecTemplate.OwnerType.PROJECT, "another-project");
    assertThatThrownBy(() -> service.delete(project, value.getId().toString(), actor))
        .isInstanceOf(ResponseStatusException.class);
    verify(templates, never()).save(any());
  }

  @Test
  void viewerCannotDeleteOrCreateProjectTemplates() {
    allow("PROJECT_VIEWER");
    assertThatThrownBy(() -> service.delete(project, UUID.randomUUID().toString(), actor))
        .isInstanceOf(ResponseStatusException.class);
    assertThatThrownBy(
            () ->
                service.createForProject(
                    project, actor, new SpecTemplateService.CreateRequest("name", null, "body")))
        .isInstanceOf(ResponseStatusException.class);
    verifyNoInteractions(templates);
  }

  @Test
  void authorizedExternalMemberCanReadAndCreateProjectTemplates() {
    allow("PROJECT_DEVELOPER");
    when(templates.save(any()))
        .thenAnswer(
            call -> {
              ProjectSpecTemplate value = call.getArgument(0);
              value.setId(UUID.randomUUID());
              return value;
            });
    assertThat(service.listForProject(project, actor)).isEmpty();
    var result =
        service.createForProject(
            project, actor, new SpecTemplateService.CreateRequest("name", null, "body"));
    assertThat(result.ownerId()).isEqualTo(project);
    assertThat(result.requirementTemplate()).isEqualTo("body");
  }

  @Test
  void authorizedOwnerRouteSoftDeletesProjectTemplate() {
    allow("PROJECT_DEVELOPER");
    var value = template(ProjectSpecTemplate.OwnerType.PROJECT, project);
    service.delete(project, value.getId().toString(), actor);
    assertThat(value.getDeletedAt()).isNotNull();
    verify(templates).save(value);
  }

  @Test
  void projectAccessDoesNotGrantMutationOfAnotherOrganizationTemplate() {
    allow("PROJECT_ADMIN");
    var value = template(ProjectSpecTemplate.OwnerType.ORG, "guest");
    assertThatThrownBy(() -> service.delete(project, value.getId().toString(), actor))
        .isInstanceOf(ResponseStatusException.class);
    verify(templates, never()).save(any());
  }
}
