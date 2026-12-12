package com.navneet.executespec.project.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import com.navneet.executespec.agent.ApiKeyResolver;
import com.navneet.executespec.agent.ProviderDispatchAuthorization;
import com.navneet.executespec.agent.ResolvedKeys;
import com.navneet.executespec.agent.RunKeyContext;
import com.navneet.executespec.agentsession.repository.AgentSessionRepository;
import com.navneet.executespec.auth.entity.Org;
import com.navneet.executespec.auth.entity.Project;
import com.navneet.executespec.auth.repository.OrgRepository;
import com.navneet.executespec.auth.repository.ProjectRepository;
import com.navneet.executespec.billing.service.ManagedAiUsageService;
import com.navneet.executespec.cost.LlmUsageAttemptIntent;
import com.navneet.executespec.cost.LlmUsageAttributionResolver;
import com.navneet.executespec.cost.RunCostTracker;
import com.navneet.executespec.cost.RunStepUsageRecorder;
import com.navneet.executespec.executioncontext.LlmDispatchPolicyException;
import com.navneet.executespec.executioncontext.LlmExecutionContext;
import com.navneet.executespec.executioncontext.LlmExecutionContextService;
import com.navneet.executespec.executioncontext.LlmExecutionDispatchGuard;
import com.navneet.executespec.executioncontext.LlmExecutionOperationAdmissionPolicy;
import com.navneet.executespec.executioncontext.LlmExecutionOperationAdmissionService;
import com.navneet.executespec.executioncontext.LlmExecutionOperationAuthority;
import com.navneet.executespec.executioncontext.LlmExecutionOperationClaim;
import com.navneet.executespec.executioncontext.LlmExecutionOperationCoordinator;
import com.navneet.executespec.executioncontext.LlmExecutionOperationService;
import com.navneet.executespec.executioncontext.LlmExecutionPolicyFactory;
import com.navneet.executespec.executioncontext.LlmExecutionReference;
import com.navneet.executespec.executioncontext.LlmExecutionScope;
import com.navneet.executespec.executioncontext.PhysicalProviderAttemptAdmissionService;
import com.navneet.executespec.project.rag.entity.ProjectDocument;
import com.navneet.executespec.router.LlmProvider;
import com.navneet.executespec.router.ModelRegistry;
import com.navneet.executespec.state.repository.PipelineRunRepository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

class EmbeddingServiceTest {

  private final EmbeddingPolicyResolver policy = mock(EmbeddingPolicyResolver.class);
  private final LlmExecutionPolicyFactory contexts = mock(LlmExecutionPolicyFactory.class);
  private final LlmExecutionDispatchGuard guard = mock(LlmExecutionDispatchGuard.class);
  private final OpenAiEmbeddingTransport transport = mock(OpenAiEmbeddingTransport.class);
  private final RunStepUsageRecorder usage = mock(RunStepUsageRecorder.class);
  private final ManagedAiUsageService managedUsage = mock(ManagedAiUsageService.class);
  private LlmExecutionOperationAdmissionPolicy admissionPolicy;
  private final PhysicalProviderAttemptAdmissionService physicalAdmission =
      mock(PhysicalProviderAttemptAdmissionService.class);
  private final ProviderDispatchAuthorization providerAuthorization =
      mock(ProviderDispatchAuthorization.class);
  private final RunStepUsageRecorder.AttemptHandle attempt =
      new RunStepUsageRecorder.AttemptHandle(
          "attempt-1",
          "logical-1",
          null,
          "CAPABILITY",
          1,
          "openai",
          EmbeddingService.DEFAULT_MODEL,
          "EMBEDDING",
          "ORG",
          1,
          new LlmUsageAttributionResolver.Attribution(
              "ctx-1",
              "org-1",
              "user-1",
              "project-1",
              null,
              "ProjectCodeEmbedding",
              "PROJECT_REPOSITORY",
              "repo-1",
              "repo-1"));
  private final LlmExecutionReference reference =
      new LlmExecutionReference("ctx-1", LlmExecutionScope.customer("org-1"));
  private EmbeddingService service;

  @BeforeEach
  void setUp() {
    useAdmissionMode("LEGACY");
    when(policy.resolve("project-1")).thenReturn(semantic());
    when(contexts.forProjectEmbedding(
            eq("project-1"),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            eq("openai"),
            nullable(String.class)))
        .thenReturn(reference);
    when(usage.prepareProviderCapabilityAttempt(
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            eq(1)))
        .thenReturn(attempt);
    when(usage.recordProviderCapabilitySuccess(
            eq(attempt), anyString(), anyString(), anyString(), anyString(), anyLong(), any()))
        .thenReturn("usage-event-1");
  }

  @Test
  void ownKeyDispatchNeverPassesTheConfiguredGlobalKeyToTransportAndIsAttributed() {
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "customer-openai-key", RunKeyContext.Source.ORG, null));
    when(transport.embed(
            eq("customer-openai-key"), eq(EmbeddingService.DEFAULT_MODEL), eq(List.of("hello"))))
        .thenReturn(new OpenAiEmbeddingTransport.Result(List.of(new float[] {0.1f}), 7));

    assertThat(
            service.embedForProject(
                "project-1",
                List.of("hello"),
                "ProjectCodeEmbedding",
                "PROJECT_REPOSITORY",
                "repo-1"))
        .hasSize(1);

    verify(transport, never()).embed(eq("global-key-must-not-win"), anyString(), any());
    verify(usage)
        .prepareProviderCapabilityAttempt(
            eq(reference),
            eq("embedding:repo-1"),
            eq("embedding.batch.1"),
            eq("EmbeddingService"),
            eq("embedding.batch"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("ORG"),
            eq(1));
    verify(usage)
        .recordProviderCapabilitySuccess(
            eq(attempt),
            eq("embedding:repo-1"),
            eq("embedding.batch.1"),
            eq("EmbeddingService"),
            eq("embedding.batch"),
            anyLong(),
            any());
    verify(managedUsage)
        .authorizeFixedCapabilityCall(
            eq("embedding:repo-1"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("ProjectCodeEmbedding"),
            nullable(RunKeyContext.class),
            eq(RunKeyContext.Source.ORG));
    verify(managedUsage)
        .recordSuccessfulCall(
            eq("usage-event-1"),
            eq("embedding:repo-1"),
            eq("ProjectCodeEmbedding"),
            eq("ProjectCodeEmbedding"),
            eq("embedding.batch"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            any(RunCostTracker.CallUsage.class),
            nullable(RunKeyContext.class),
            eq(RunKeyContext.Source.ORG));
  }

  /**
   * RR-1525: a managed-key (FREE/PRO) project resolves PLATFORM as its exact key source. The guard
   * must hand back a usable key — a PLATFORM dispatch with a withheld key made semantic indexing
   * dead for every such project while readiness still reported it as available.
   */
  @Test
  void platformKeyDispatchReachesTheTransportAndIsAttributedAsPlatform() {
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "platform-openai-key", RunKeyContext.Source.PLATFORM, null));
    when(transport.embed(
            eq("platform-openai-key"), eq(EmbeddingService.DEFAULT_MODEL), eq(List.of("hello"))))
        .thenReturn(new OpenAiEmbeddingTransport.Result(List.of(new float[] {0.4f}), 5));

    assertThat(
            service.embedForProject(
                "project-1",
                List.of("hello"),
                "ProjectDocumentEmbedding",
                "PROJECT_DOCUMENT",
                "doc-1"))
        .hasSize(1);

    verify(transport)
        .embed(eq("platform-openai-key"), eq(EmbeddingService.DEFAULT_MODEL), eq(List.of("hello")));
    verify(usage)
        .prepareProviderCapabilityAttempt(
            eq(reference),
            eq("embedding:doc-1"),
            eq("embedding.batch.1"),
            eq("EmbeddingService"),
            eq("embedding.batch"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("PLATFORM"),
            eq(1));
  }

  /** RR-1525: a withheld key must fail loudly, never degrade silently to an empty vector set. */
  @Test
  void aPlatformDispatchWithoutAUsableKeyFailsLoudly() {
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                null, RunKeyContext.Source.PLATFORM, null));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1",
                    List.of("hello"),
                    "ProjectDocumentEmbedding",
                    "PROJECT_DOCUMENT",
                    "doc-1"))
        .isInstanceOf(EmbeddingUnavailableException.class)
        .extracting(error -> ((EmbeddingUnavailableException) error).reason())
        .isEqualTo("AUTHORIZED_OPENAI_CREDENTIAL_UNAVAILABLE");
    verify(transport, never()).embed(nullable(String.class), anyString(), any());
  }

  @Test
  void lexicalPolicyFailsBeforeContextCreationOrTransport() {
    when(policy.resolve("project-1"))
        .thenReturn(
            new EmbeddingPolicyResolver.Availability(
                EmbeddingPolicyResolver.Mode.LEXICAL,
                false,
                true,
                "deepseek",
                null,
                "SELECTED_PROVIDER_HAS_NO_COMPATIBLE_EMBEDDING_MODEL"));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1", List.of("hello"), "Feature", "PROJECT", "source"))
        .isInstanceOf(EmbeddingUnavailableException.class)
        .extracting(error -> ((EmbeddingUnavailableException) error).reason())
        .isEqualTo("SELECTED_PROVIDER_HAS_NO_COMPATIBLE_EMBEDDING_MODEL");
    verify(contexts, never())
        .forProjectEmbedding(
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            nullable(String.class));
    verify(transport, never()).embed(anyString(), anyString(), any());
  }

  @Test
  void durableProviderRejectionFailsBeforeTransport() {
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenThrow(
            new LlmDispatchPolicyException(
                LlmDispatchPolicyException.Reason.PROVIDER_NOT_ALLOWED, "not allowed"));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1", List.of("hello"), "Feature", "PROJECT", "source"))
        .isInstanceOf(EmbeddingUnavailableException.class)
        .extracting(error -> ((EmbeddingUnavailableException) error).reason())
        .isEqualTo("PROVIDER_NOT_ALLOWED");
    verify(transport, never()).embed(anyString(), anyString(), any());
  }

  @Test
  void failedPhysicalAttemptIsRecordedWithoutResponseOrSecretMaterial() {
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "customer-openai-key", RunKeyContext.Source.USER, null));
    when(transport.embed(anyString(), anyString(), any()))
        .thenThrow(new IllegalStateException("provider down"));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1", List.of("hello"), "Feature", "PROJECT", "source"))
        .isInstanceOf(IllegalStateException.class);
    verify(usage)
        .recordProviderCapabilityFailure(
            eq(attempt),
            eq("embedding:source"),
            eq("embedding.batch.1"),
            eq("EmbeddingService"),
            eq("embedding.batch"),
            anyLong(),
            any(IllegalStateException.class));
  }

  @Test
  void documentClaimAndPhysicalBatchShareTheAttemptSpecificAuthority() {
    var doc =
        ProjectDocument.builder()
            .projectId("project-1")
            .id(UUID.randomUUID().toString())
            .uploadedBy("user-1")
            .sha256("c".repeat(64))
            .processingAttempt(3)
            .build();
    var request = ProjectDocumentService.documentOperation(doc);
    var source = EmbeddingOperationIdentity.document(doc.getId(), doc.getSha256(), 3);
    assertThat(request.sourceId()).isEqualTo(source).isNotEqualTo(doc.getId());

    LlmExecutionContextService contexts = mock(LlmExecutionContextService.class);
    ProjectRepository projects = mock(ProjectRepository.class);
    OrgRepository orgs = mock(OrgRepository.class);
    ApiKeyResolver keys = mock(ApiKeyResolver.class);
    ModelRegistry registry = mock(ModelRegistry.class);
    Project project =
        Project.builder()
            .id("project-1")
            .orgId("org-1")
            .createdBy("owner-1")
            .aiProvider(LlmProvider.ANTHROPIC)
            .build();
    Org organization =
        Org.builder()
            .id("org-1")
            .tier("ENTERPRISE")
            .keySourceMode("OWN_KEYS")
            .enabledProviders("openai")
            .build();
    when(projects.findById("project-1")).thenReturn(java.util.Optional.of(project));
    when(orgs.findById("org-1")).thenReturn(java.util.Optional.of(organization));
    when(keys.resolveWithProvenance("owner-1"))
        .thenReturn(
            new ApiKeyResolver.CredentialResolution(
                new ResolvedKeys(
                    null, "synthetic", null, null, null, null, "OWN_KEYS", Set.of("openai")),
                "org-1",
                Map.of("openai", ApiKeyResolver.CredentialOrigin.ORG)));
    when(registry.allModels()).thenReturn(Map.of());
    LlmExecutionContext saved = mock(LlmExecutionContext.class);
    when(saved.getId()).thenReturn("ctx-1");
    when(contexts.create(any()))
        .thenAnswer(
            inv -> {
              com.navneet.executespec.executioncontext.LlmExecutionContextCreateRequest input =
                  inv.getArgument(0);
              assertThat(input.sourceId()).isEqualTo(source);
              assertThat(input.correlationId()).isEqualTo(source);
              assertThat(input.userId()).isEqualTo("user-1");
              return saved;
            });
    LlmExecutionPolicyFactory factory =
        org.mockito.Mockito.spy(
            new LlmExecutionPolicyFactory(
                contexts,
                mock(PipelineRunRepository.class),
                mock(AgentSessionRepository.class),
                projects,
                orgs,
                keys,
                registry));

    var operations = mock(LlmExecutionOperationService.class);
    var root =
        new EmbeddingOperationRoot(factory, new LlmExecutionOperationCoordinator(operations));
    var claim = new LlmExecutionOperationClaim(reference, "llmop-fixture", 1, 1, UUID.randomUUID());
    when(operations.claimOrResume(eq(reference), any(), eq("fixture"), any()))
        .thenReturn(java.util.Optional.of(claim));
    var active = root.claim(request, "fixture", Duration.ofMinutes(5)).orElseThrow();
    var admission = mock(LlmExecutionOperationAdmissionService.class);
    var physical = new PhysicalProviderAttemptAdmissionService(guard, usage, admission);
    var governed =
        new EmbeddingService(
            policy,
            factory,
            guard,
            transport,
            usage,
            managedUsage,
            new LlmExecutionOperationAdmissionPolicy("ENFORCED"),
            physical,
            providerAuthorization);
    var durable = mock(LlmExecutionContext.class);
    when(durable.getKeySubjectUserId()).thenReturn("user-1");
    when(durable.getOrgId()).thenReturn("org-1");
    when(guard.reauthorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "synthetic", RunKeyContext.Source.ORG, durable));
    var intent =
        LlmUsageAttemptIntent.builder()
            .physicalAttemptId(attempt.physicalAttemptId())
            .logicalCallId(attempt.logicalCallId())
            .attemptKind(attempt.attemptKind())
            .attemptOrdinal(1)
            .build();
    when(usage.draftCapabilityAttempt(
            eq(reference),
            anyString(),
            any(),
            anyString(),
            anyString(),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("ORG"),
            eq(1)))
        .thenReturn(new RunStepUsageRecorder.AttemptDraft(attempt, intent));
    when(admission.admit(
            eq(reference),
            eq(active.authority()),
            eq(intent),
            eq(0),
            any(Duration.class),
            any(Duration.class)))
        .thenReturn(
            new LlmExecutionOperationAdmissionService.AdmittedAttempt(
                intent, Instant.now().plusSeconds(100)));
    when(transport.embed("synthetic", EmbeddingService.DEFAULT_MODEL, List.of("fixture")))
        .thenReturn(new OpenAiEmbeddingTransport.Result(List.of(new float[] {.2f}), 1));
    assertThat(
            governed.embedForProject(
                request.projectId(),
                List.of("fixture"),
                request.feature(),
                request.sourceType(),
                request.sourceId(),
                request.actorUserId(),
                null,
                active.authority()))
        .hasSize(1);
    verify(factory, times(2))
        .forProjectEmbedding(
            request.projectId(),
            request.feature(),
            request.sourceType(),
            source,
            source,
            "openai",
            request.actorUserId());
    verify(transport).embed("synthetic", EmbeddingService.DEFAULT_MODEL, List.of("fixture"));
  }

  @Test
  void atomicBatchUsesFreshAdmittedCredentialZeroOutputCapAndPairedTerminalHandle() {
    useAdmissionMode("SHADOW");
    LlmExecutionOperationAuthority authority = authority();
    LlmExecutionContext durable = mock(LlmExecutionContext.class);
    when(durable.getKeySubjectUserId()).thenReturn("user-1");
    when(durable.getOrgId()).thenReturn("org-1");
    when(guard.reauthorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "preflight-key", RunKeyContext.Source.ORG, durable));
    LlmUsageAttemptIntent intent =
        LlmUsageAttemptIntent.builder()
            .physicalAttemptId(attempt.physicalAttemptId())
            .logicalCallId(attempt.logicalCallId())
            .attemptKind(attempt.attemptKind())
            .attemptOrdinal(attempt.attemptOrdinal())
            .build();
    when(physicalAdmission.admitCapabilityAttempt(any()))
        .thenReturn(
            new PhysicalProviderAttemptAdmissionService.AdmittedPhysicalAttempt(
                attempt,
                intent,
                "fresh-admitted-key",
                RunKeyContext.Source.ORG,
                Instant.parse("2026-07-28T10:00:00Z")));
    when(transport.embed(
            eq("fresh-admitted-key"), eq(EmbeddingService.DEFAULT_MODEL), eq(List.of("hello"))))
        .thenReturn(new OpenAiEmbeddingTransport.Result(List.of(new float[] {0.2f}), 5));

    assertThat(
            service.embedForProject(
                "project-1",
                List.of("hello"),
                "ProjectDocumentEmbedding",
                "PROJECT_DOCUMENT",
                "doc-1",
                "user-1",
                null,
                authority))
        .hasSize(1);

    ArgumentCaptor<PhysicalProviderAttemptAdmissionService.CapabilityAttempt> request =
        ArgumentCaptor.forClass(PhysicalProviderAttemptAdmissionService.CapabilityAttempt.class);
    var order = inOrder(providerAuthorization, guard, managedUsage, physicalAdmission, transport);
    order
        .verify(providerAuthorization)
        .authorize("openai", EmbeddingService.DEFAULT_MODEL, "embedding:doc-1");
    order.verify(guard).reauthorizeProviderCapability(reference, "openai");
    order
        .verify(managedUsage)
        .authorizeFixedCapabilityCall(
            eq("embedding:doc-1"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("ProjectDocumentEmbedding"),
            any(RunKeyContext.class),
            eq(RunKeyContext.Source.ORG));
    order.verify(physicalAdmission).admitCapabilityAttempt(request.capture());
    order
        .verify(transport)
        .embed(eq("fresh-admitted-key"), eq(EmbeddingService.DEFAULT_MODEL), eq(List.of("hello")));
    assertThat(request.getValue().reference()).isEqualTo(reference);
    assertThat(request.getValue().authority()).isSameAs(authority);
    assertThat(request.getValue().requestedMaxOutputTokens()).isZero();
    assertThat(request.getValue().transportTimeout()).isEqualTo(Duration.ofSeconds(65));
    assertThat(request.getValue().safetyMargin()).isEqualTo(Duration.ofSeconds(15));
    verify(guard, never()).authorizeProviderCapability(reference, "openai");
    verify(usage, never())
        .prepareProviderCapabilityAttempt(
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyInt());
    verify(usage)
        .recordProviderCapabilitySuccess(
            eq(attempt),
            eq("embedding:doc-1"),
            eq("embedding.batch.1"),
            eq("EmbeddingService"),
            eq("embedding.batch"),
            anyLong(),
            any());
  }

  @Test
  void atomicProviderFailureUsesTheAdmittedHandleForTerminalFailure() {
    useAdmissionMode("SHADOW");
    LlmExecutionOperationAuthority authority = authority();
    LlmExecutionContext durable = mock(LlmExecutionContext.class);
    when(durable.getKeySubjectUserId()).thenReturn("user-1");
    when(durable.getOrgId()).thenReturn("org-1");
    when(guard.reauthorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "preflight-key", RunKeyContext.Source.ORG, durable));
    LlmUsageAttemptIntent intent =
        LlmUsageAttemptIntent.builder()
            .physicalAttemptId(attempt.physicalAttemptId())
            .logicalCallId(attempt.logicalCallId())
            .attemptKind(attempt.attemptKind())
            .attemptOrdinal(attempt.attemptOrdinal())
            .build();
    when(physicalAdmission.admitCapabilityAttempt(any()))
        .thenReturn(
            new PhysicalProviderAttemptAdmissionService.AdmittedPhysicalAttempt(
                attempt,
                intent,
                "fresh-admitted-key",
                RunKeyContext.Source.ORG,
                Instant.parse("2026-07-28T10:00:00Z")));
    when(transport.embed(anyString(), anyString(), any()))
        .thenThrow(new IllegalStateException("provider down"));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1",
                    List.of("hello"),
                    "ProjectDocumentEmbedding",
                    "PROJECT_DOCUMENT",
                    "doc-1",
                    "user-1",
                    null,
                    authority))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("provider down");

    verify(usage)
        .recordProviderCapabilityFailure(
            eq(attempt),
            eq("embedding:doc-1"),
            eq("embedding.batch.1"),
            eq("EmbeddingService"),
            eq("embedding.batch"),
            anyLong(),
            any(IllegalStateException.class));
  }

  @Test
  void enforcedModeWithoutAuthorityRejectsBeforeAnyAttemptSideEffect() {
    useAdmissionMode("ENFORCED");

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1",
                    List.of("hello"),
                    "ProjectDocumentEmbedding",
                    "PROJECT_DOCUMENT",
                    "doc-1"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("MISSING_AUTHORITY_ENFORCED");

    verifyNoInteractions(guard, physicalAdmission, providerAuthorization, managedUsage, transport);
    verify(usage, never())
        .prepareProviderCapabilityAttempt(
            any(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyString(),
            anyInt());
  }

  @Test
  void reauthorizesImmediatelyBeforeEveryPhysicalBatch() {
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "customer-openai-key", RunKeyContext.Source.ORG, null));
    List<String> texts = IntStream.range(0, 101).mapToObj(i -> "chunk-" + i).toList();
    List<float[]> firstBatchVectors =
        IntStream.range(0, 100).mapToObj(i -> new float[] {0.1f}).toList();
    when(transport.embed(
            eq("customer-openai-key"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq(texts.subList(0, 100))))
        .thenReturn(new OpenAiEmbeddingTransport.Result(firstBatchVectors, 100));
    org.mockito.Mockito.doNothing()
        .doThrow(new IllegalStateException("managed budget exhausted"))
        .when(managedUsage)
        .authorizeFixedCapabilityCall(
            eq("embedding:repo-1"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("ProjectCodeEmbedding"),
            nullable(RunKeyContext.class),
            eq(RunKeyContext.Source.ORG));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1", texts, "ProjectCodeEmbedding", "PROJECT_REPOSITORY", "repo-1"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("managed budget exhausted");

    verify(managedUsage, times(2))
        .authorizeFixedCapabilityCall(
            eq("embedding:repo-1"),
            eq("openai"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq("ProjectCodeEmbedding"),
            nullable(RunKeyContext.class),
            eq(RunKeyContext.Source.ORG));
    verify(transport, times(1)).embed(anyString(), anyString(), any());
  }

  @Test
  void reresolvesDispatchAuthorizationBeforeEveryBatchSoRevocationStopsLaterCalls() { // RR-915
    // First batch authorizes; authority is revoked between batches, so re-resolving the durable
    // dispatch guard per batch must fail closed on the second batch instead of continuing under the
    // stale first-batch authorization and cached key.
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "customer-openai-key", RunKeyContext.Source.ORG, null))
        .thenThrow(
            new LlmDispatchPolicyException(
                LlmDispatchPolicyException.Reason.PROVIDER_NOT_ALLOWED, "revoked mid-document"));
    List<String> texts = IntStream.range(0, 101).mapToObj(i -> "chunk-" + i).toList();
    List<float[]> firstBatchVectors =
        IntStream.range(0, 100).mapToObj(i -> new float[] {0.1f}).toList();
    when(transport.embed(
            eq("customer-openai-key"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq(texts.subList(0, 100))))
        .thenReturn(new OpenAiEmbeddingTransport.Result(firstBatchVectors, 100));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1", texts, "ProjectCodeEmbedding", "PROJECT_REPOSITORY", "repo-1"))
        .isInstanceOf(EmbeddingUnavailableException.class)
        .extracting(error -> ((EmbeddingUnavailableException) error).reason())
        .isEqualTo("PROVIDER_NOT_ALLOWED");

    verify(guard, times(2)).authorizeProviderCapability(reference, "openai");
    verify(transport, times(1)).embed(anyString(), anyString(), any());
  }

  @Test
  void invokesProgressCallbackAfterEachBatch() { // RR-676
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "customer-openai-key", RunKeyContext.Source.PLATFORM, null));
    when(transport.embed(
            eq("customer-openai-key"), eq(EmbeddingService.DEFAULT_MODEL), eq(List.of("hello"))))
        .thenReturn(new OpenAiEmbeddingTransport.Result(List.of(new float[] {0.1f}), 5));
    java.util.concurrent.atomic.AtomicInteger heartbeats =
        new java.util.concurrent.atomic.AtomicInteger();

    List<float[]> out =
        service.embedForProject(
            "project-1",
            List.of("hello"),
            "ProjectDocumentEmbedding",
            "PROJECT_DOCUMENT",
            "doc-1",
            null,
            (completed, total) -> {
              heartbeats.incrementAndGet();
              return true;
            });

    assertThat(out).hasSize(1);
    assertThat(heartbeats.get()).isEqualTo(1);
  }

  @Test
  void progressCallbackReturningFalseAbortsBeforeSpendingNextBatch() { // RR-676
    when(guard.authorizeProviderCapability(reference, "openai"))
        .thenReturn(
            new LlmExecutionDispatchGuard.ResolvedDispatch(
                "customer-openai-key", RunKeyContext.Source.ORG, null));
    List<String> texts = IntStream.range(0, 150).mapToObj(i -> "chunk-" + i).toList();
    when(transport.embed(
            eq("customer-openai-key"),
            eq(EmbeddingService.DEFAULT_MODEL),
            eq(texts.subList(0, 100))))
        .thenReturn(
            new OpenAiEmbeddingTransport.Result(
                IntStream.range(0, 100).mapToObj(i -> new float[] {0.1f}).toList(), 100));

    assertThatThrownBy(
            () ->
                service.embedForProject(
                    "project-1",
                    texts,
                    "ProjectCodeEmbedding",
                    "PROJECT_REPOSITORY",
                    "repo-1",
                    null,
                    (completed, total) -> false))
        .isInstanceOf(EmbeddingOwnershipLostException.class);

    // Only the first batch was dispatched; ownership loss stopped the second batch's provider
    // spend.
    verify(transport, times(1)).embed(anyString(), anyString(), any());
  }

  @Test
  void rejectsConfiguredModelOrDimensionDriftBeforeServingVectors() {
    ReflectionTestUtils.setField(service, "model", "text-embedding-4-experimental");
    assertThatThrownBy(service::validateVectorContract)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("migrate persisted vector provenance");

    ReflectionTestUtils.setField(service, "model", EmbeddingService.DEFAULT_MODEL);
    ReflectionTestUtils.setField(service, "dimensions", 3072);
    assertThatThrownBy(service::validateVectorContract)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("1536");
  }

  private static EmbeddingPolicyResolver.Availability semantic() {
    return new EmbeddingPolicyResolver.Availability(
        EmbeddingPolicyResolver.Mode.SEMANTIC,
        true,
        true,
        "openai",
        EmbeddingService.DEFAULT_MODEL,
        "AVAILABLE");
  }

  private LlmExecutionOperationAuthority authority() {
    return LlmExecutionOperationAuthority.issue(
        new LlmExecutionOperationClaim(reference, "llmop-embedding", 1, 1, UUID.randomUUID()),
        "embedding-owner");
  }

  private void useAdmissionMode(String mode) {
    admissionPolicy = new LlmExecutionOperationAdmissionPolicy(mode);
    service =
        new EmbeddingService(
            policy,
            contexts,
            guard,
            transport,
            usage,
            managedUsage,
            admissionPolicy,
            physicalAdmission,
            providerAuthorization);
  }
}
