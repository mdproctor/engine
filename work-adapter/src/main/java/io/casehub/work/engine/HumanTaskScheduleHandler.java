/*
 * Copyright 2026-Present The Case Hub Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.casehub.work.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.model.HumanTaskTarget;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.spi.routing.RetrievedExperience;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.spi.HumanTaskScheduleRequest;
import io.casehub.engine.common.spi.HumanTaskScheduler;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.work.api.Outcome;
import io.casehub.work.api.WorkItemCreateRequest;
import io.casehub.work.api.WorkItemRef;
import io.casehub.work.api.spi.WorkItemCreator;
import io.casehub.work.api.spi.WorkItemLifecycle;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

@SuppressWarnings("removal")
@ApplicationScoped
public class HumanTaskScheduleHandler implements HumanTaskScheduler {

  private static final Logger LOG = Logger.getLogger(HumanTaskScheduleHandler.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final int MAX_DISPATCH_ATTEMPTS = 3;

  private final BlackboardRegistry registry;
  private final WorkItemCreator workItemCreator;
  private final PlanModelStore planModelStore;
  private final WorkItemLifecycle workItemLifecycle;

  @Inject
  public HumanTaskScheduleHandler(
      BlackboardRegistry registry,
      WorkItemCreator workItemCreator,
      PlanModelStore planModelStore,
      WorkItemLifecycle workItemLifecycle) {
    this.registry = registry;
    this.workItemCreator = workItemCreator;
    this.planModelStore = planModelStore;
    this.workItemLifecycle = workItemLifecycle;
  }

  @Override
  @Transactional
  public void schedule(HumanTaskScheduleRequest request) {
    CasePlanModel plan = registry.get(request.caseId()).orElse(null);
    if (plan == null) {
      LOG.warnf(
          "No CasePlanModel for caseId=%s — case may not use blackboard or has completed",
          request.caseId());
      return;
    }

    PlanItem item = plan.getPlanItemByBindingName(request.bindingName()).orElse(null);
    if (item == null) {
      LOG.warnf(
          "PlanItem for binding '%s' not found in case %s",
          request.bindingName(), request.caseId());
      return;
    }

    if (item.getStatus() != TaskStatus.DISPATCHING) {
      LOG.warnf(
          "PlanItem for binding '%s' case %s is not DISPATCHING (status=%s) — skipping",
          request.bindingName(), request.caseId(), item.getStatus());
      return;
    }

    if (request.target().isTemplateMode()) {
      handleTemplateMode(item, request);
    } else {
      handleInlineMode(item, request);
    }
  }

  private void handleTemplateMode(PlanItem item, HumanTaskScheduleRequest request) {
    final HumanTaskTarget target = request.target();

    final UUID templateId;
    try {
      templateId = UUID.fromString(target.templateRef());
    } catch (IllegalArgumentException e) {
      LOG.warnf(
          "templateRef '%s' is not a valid UUID for binding '%s' case %s — reverting to PENDING",
          target.templateRef(), request.bindingName(), request.caseId());
      item.revertDispatching();
      return;
    }

    final String callerRef = PlanItemRef.encode(request.caseId(), item.getPlanItemId());
    final String payload =
        (request.inputData() != null && !request.inputData().isEmpty())
            ? serializePayload(request.inputData())
            : null;

    final WorkItemCreateRequest.Builder requestBuilder =
        WorkItemCreateRequest.builder()
            .templateId(templateId)
            .title(request.resolvedTitle() != null ? request.resolvedTitle() : target.title())
            .createdBy("casehub-engine")
            .tenancyId(request.tenancyId())
            .callerRef(callerRef)
            .scope(request.resolvedScope() != null ? request.resolvedScope() : target.scope())
            .payload(payload)
            .candidateGroups(toCsv(request.resolvedCandidateGroups()))
            .candidateUsers(toCsv(request.resolvedCandidateUsers()))
            .expiresAt(earliestOf(request.expiresAtDeadline(), request.caseBudgetDeadline()))
            .payloadTypeName(request.payloadTypeName())
            .resolutionTypeName(request.resolutionTypeName())
            .candidateScores(serializeScores(request.candidateScores()))
            .routingExperiences(serializeExperiences(request.experiences()))
            .claimDeadlineBusinessHours(target.claimDeadlineHours());
    if (target.outcomes() != null && !target.outcomes().isEmpty()) {
      requestBuilder.permittedOutcomes(toOutcomeList(target.outcomes()));
    }

    final WorkItemRef created;
    try {
      created = workItemCreator.create(requestBuilder.build());
    } catch (final Exception e) {
      handleCreateFailure(
          item,
          request,
          e,
          String.format(
              "Failed to create WorkItem from template '%s' binding '%s' case %s",
              target.templateRef(), request.bindingName(), request.caseId()));
      return;
    }

    saveAndMarkDelegated(item, request, created, callerRef);
    LOG.infof("WorkItem created (template) for binding callerRef=%s", callerRef);
  }

  private void handleInlineMode(PlanItem item, HumanTaskScheduleRequest request) {
    String callerRef = PlanItemRef.encode(request.caseId(), item.getPlanItemId());

    final WorkItemRef created;
    try {
      created =
          createInline(
              request.target(),
              request.inputData(),
              request.resolvedCandidateGroups(),
              request.resolvedCandidateUsers(),
              callerRef,
              request.expiresAtDeadline(),
              request.caseBudgetDeadline(),
              request.payloadTypeName(),
              request.resolutionTypeName(),
              request.candidateScores(),
              request.experiences(),
              request.resolvedTitle(),
              request.resolvedScope(),
              request.tenancyId());
    } catch (Exception e) {
      handleCreateFailure(
          item,
          request,
          e,
          String.format(
              "Failed to create inline WorkItem for binding '%s' case %s",
              request.bindingName(), request.caseId()));
      return;
    }

    saveAndMarkDelegated(item, request, created, callerRef);
  }

  private WorkItemRef createInline(
      HumanTaskTarget target,
      Map<String, Object> inputData,
      Set<String> resolvedGroups,
      Set<String> resolvedUsers,
      String callerRef,
      Instant expiresAtDeadline,
      Instant caseBudgetDeadline,
      String payloadTypeName,
      String resolutionTypeName,
      Map<String, Double> candidateScores,
      List<RetrievedExperience> experiences,
      String resolvedTitle,
      String resolvedScope,
      String tenancyId) {
    String payload = serializePayload(inputData);
    Instant taskDeadline =
        target.expiresIn() != null ? Instant.now().plus(target.expiresIn()) : null;
    Instant effectiveDeadline =
        earliestOf(earliestOf(taskDeadline, expiresAtDeadline), caseBudgetDeadline);

    WorkItemCreateRequest.Builder requestBuilder =
        WorkItemCreateRequest.builder()
            .title(resolvedTitle != null ? resolvedTitle : target.title())
            .candidateGroups(toCsv(resolvedGroups))
            .candidateUsers(toCsv(resolvedUsers))
            .createdBy("casehub-engine")
            .tenancyId(tenancyId)
            .payload(payload)
            .expiresAt(effectiveDeadline)
            .claimDeadlineBusinessHours(target.claimDeadlineHours())
            .callerRef(callerRef)
            .scope(resolvedScope != null ? resolvedScope : target.scope())
            .payloadTypeName(payloadTypeName)
            .resolutionTypeName(resolutionTypeName)
            .candidateScores(serializeScores(candidateScores))
            .routingExperiences(serializeExperiences(experiences));
    if (target.outcomes() != null && !target.outcomes().isEmpty()) {
      requestBuilder.permittedOutcomes(toOutcomeList(target.outcomes()));
    }

    WorkItemRef ref = workItemCreator.create(requestBuilder.build());
    LOG.infof(
        "WorkItem created (inline) for binding callerRef=%s title='%s' expiresAt=%s",
        callerRef, target.title(), effectiveDeadline);
    return ref;
  }

  private void handleCreateFailure(
      PlanItem item, HumanTaskScheduleRequest request, Exception e, String context) {
    int attempts =
        planModelStore.incrementDispatchAttempts(item.getPlanItemId(), request.tenancyId());
    if (attempts >= MAX_DISPATCH_ATTEMPTS) {
      planModelStore.updateStatus(item.getPlanItemId(), TaskStatus.FAULTED, request.tenancyId());
      item.markFaulted();
      LOG.errorf(
          e,
          "PlanItem %s faulted after %d dispatch attempts — %s",
          item.getPlanItemId(),
          attempts,
          context);
    } else {
      item.revertDispatching();
      LOG.warnf(
          "%s — attempt %d/%d, reverting to PENDING: %s",
          context, attempts, MAX_DISPATCH_ATTEMPTS, e.getMessage());
    }
  }

  private void saveAndMarkDelegated(
      PlanItem item, HumanTaskScheduleRequest request, WorkItemRef created, String callerRef) {
    try {
      planModelStore.save(
          PlanItemSaveRequest.primitive(
              request.caseId(),
              item.getPlanItemId(),
              item.getBindingName(),
              TaskStatus.DELEGATED,
              item.getCreatedAt(),
              TargetType.HUMAN_TASK,
              extractOutputMappingExpression(request.target()),
              request.tenancyId(),
              null,
              null,
              null),
          request.tenancyId());
    } catch (Exception e) {
      LOG.warnf(
          "Save failed after WorkItem created — compensating by cancelling WorkItem %s",
          created.id());
      try {
        workItemLifecycle.cancel(created.id(), "casehub-engine", "save-failure-compensation");
      } catch (Exception cancel) {
        LOG.errorf(cancel, "Failed to cancel orphaned WorkItem %s", created.id());
      }
      throw e;
    }
    item.markDelegated();
  }

  private static Instant earliestOf(Instant a, Instant b) {
    if (a == null) {
      return b;
    }
    if (b == null) {
      return a;
    }
    return a.isBefore(b) ? a : b;
  }

  private String serializePayload(Map<String, Object> inputData) {
    if (inputData == null || inputData.isEmpty()) {
      return null;
    }
    try {
      return MAPPER.writeValueAsString(inputData);
    } catch (JsonProcessingException e) {
      LOG.warnf(e, "Failed to serialize inputData to JSON payload — using null");
      return null;
    }
  }

  private String serializeScores(Map<String, Double> scores) {
    if (scores == null || scores.isEmpty()) {
      return null;
    }
    try {
      return MAPPER.writeValueAsString(scores);
    } catch (JsonProcessingException e) {
      LOG.warnf(e, "Failed to serialize candidateScores — using null");
      return null;
    }
  }

  private String serializeExperiences(List<RetrievedExperience> experiences) {
    if (experiences == null || experiences.isEmpty()) {
      return null;
    }
    try {
      return MAPPER.writeValueAsString(experiences);
    } catch (JsonProcessingException e) {
      LOG.warnf(e, "Failed to serialize routing experiences — using null");
      return null;
    }
  }

  private static List<Outcome> toOutcomeList(Set<String> outcomeNames) {
    return outcomeNames.stream().map(name -> new Outcome(name, null, null)).toList();
  }

  private static String toCsv(Set<String> values) {
    if (values == null || values.isEmpty()) {
      return null;
    }
    return String.join(",", values);
  }

  private static String extractOutputMappingExpression(HumanTaskTarget target) {
    if (target == null || target.outputMapping() == null) {
      return null;
    }
    if (target.outputMapping() instanceof JQExpressionEvaluator jq) {
      return jq.expression();
    }
    return null;
  }
}
