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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.spi.routing.RetrievedExperience;
import io.casehub.api.model.JudgmentTarget;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.spi.JudgmentRequest;
import io.casehub.engine.common.spi.JudgmentScheduleRequest;
import io.casehub.engine.common.spi.JudgmentScheduler;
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
import java.util.Set;
import org.jboss.logging.Logger;

@SuppressWarnings("removal")
@ApplicationScoped
public class JudgmentWorkItemScheduler implements JudgmentScheduler {

  private static final Logger LOG = Logger.getLogger(JudgmentWorkItemScheduler.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final int MAX_DISPATCH_ATTEMPTS = 3;

  private final BlackboardRegistry registry;
  private final WorkItemCreator workItemCreator;
  private final PlanModelStore planModelStore;
  private final WorkItemLifecycle workItemLifecycle;

  @Inject
  public JudgmentWorkItemScheduler(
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
  public void schedule(JudgmentScheduleRequest request) {
    CasePlanModel plan = registry.get(request.caseId()).orElse(null);
    PlanItem item = null;
    PlanItemRecord fallbackRecord = null;

    if (plan != null) {
      item = plan.getPlanItemByBindingName(request.bindingName()).orElse(null);
    }

    if (item == null) {
      List<PlanItemRecord> records =
          planModelStore.findByCaseId(request.caseId(), request.tenancyId());
      fallbackRecord =
          records.stream()
              .filter(r -> request.bindingName().equals(r.bindingName()))
              .findFirst()
              .orElse(null);
      if (fallbackRecord == null) {
        LOG.warnf(
            "PlanItem for binding '%s' not found in registry or store for caseId=%s",
            request.bindingName(), request.caseId());
        return;
      }
      if (fallbackRecord.status() != TaskStatus.DISPATCHING) {
        LOG.warnf(
            "PlanItem for binding '%s' case %s is not DISPATCHING (status=%s) — skipping",
            request.bindingName(), request.caseId(), fallbackRecord.status());
        return;
      }
    } else {
      if (item.getStatus() != TaskStatus.DISPATCHING) {
        LOG.warnf(
            "PlanItem for binding '%s' case %s is not DISPATCHING (status=%s) — skipping",
            request.bindingName(), request.caseId(), item.getStatus());
        return;
      }
    }

    String planItemId = item != null ? item.getPlanItemId() : fallbackRecord.planItemId();
    Instant createdAt = item != null ? item.getCreatedAt() : fallbackRecord.createdAt();
    String bindingName = item != null ? item.getBindingName() : fallbackRecord.bindingName();

    String callerRef = PlanItemRef.encode(request.caseId(), planItemId);
    JudgmentTarget target = request.target();

    String payload = null;
    if (request.inputData() != null && !request.inputData().isEmpty()) {
      try {
        payload = MAPPER.writeValueAsString(request.inputData());
      } catch (Exception e) {
        LOG.warnf(
            e,
            "Failed to serialize inputData for judgment binding '%s' caseId=%s",
            request.bindingName(),
            request.caseId());
      }
    }

    WorkItemCreateRequest.Builder builder =
        WorkItemCreateRequest.builder()
            .title(request.resolvedTitle() != null ? request.resolvedTitle() : target.title())
            .createdBy("casehub-engine")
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
            .tenancyId(request.tenancyId())
            .originRef(item != null ? resolveOriginRef(request, item, plan) : null);

    if (target.outcomes() != null && !target.outcomes().isEmpty()) {
      builder.permittedOutcomes(toOutcomeList(target.outcomes()));
    }

    final WorkItemRef created;
    try {
      created = workItemCreator.create(builder.build());
    } catch (Exception e) {
      String context =
          String.format(
              "Failed to create WorkItem for judgment binding '%s' case %s",
              request.bindingName(), request.caseId());
      int attempts = planModelStore.incrementDispatchAttempts(planItemId, request.tenancyId());
      if (attempts >= MAX_DISPATCH_ATTEMPTS) {
        planModelStore.updateStatus(planItemId, TaskStatus.FAULTED, request.tenancyId());
        if (item != null) {
          item.markFaulted();
        }
        LOG.errorf(
            e,
            "PlanItem %s faulted after %d dispatch attempts — %s",
            planItemId,
            attempts,
            context);
      } else {
        if (item != null) {
          item.revertDispatching();
        } else {
          planModelStore.updateStatus(planItemId, TaskStatus.PENDING, request.tenancyId());
        }
        LOG.warnf(
            "%s — attempt %d/%d, reverting to PENDING: %s",
            context, attempts, MAX_DISPATCH_ATTEMPTS, e.getMessage());
      }
      return;
    }

    try {
      planModelStore.save(
          PlanItemSaveRequest.primitive(
              request.caseId(),
              planItemId,
              bindingName,
              TaskStatus.DELEGATED,
              createdAt,
              TargetType.JUDGMENT,
              extractOutputMappingExpression(target),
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
    if (item != null) {
      item.markDelegated();
    }
    LOG.infof("WorkItem created (judgment) for binding callerRef=%s", callerRef);
  }

  @Override
  public void schedule(JudgmentRequest request) {
    JudgmentScheduler.super.schedule(request);
  }

  private String resolveOriginRef(
      JudgmentScheduleRequest request, PlanItem item, CasePlanModel plan) {
    return null;
  }

  private static String extractOutputMappingExpression(JudgmentTarget target) {
    if (target == null || target.outputMapping() == null) {
      return null;
    }
    if (target.outputMapping() instanceof JQExpressionEvaluator jq) {
      return jq.expression();
    }
    return null;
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

  private static String toCsv(Set<String> values) {
    if (values == null || values.isEmpty()) {
      return null;
    }
    return String.join(",", values);
  }

  private static List<Outcome> toOutcomeList(Set<String> outcomeNames) {
    return outcomeNames.stream().map(n -> new Outcome(n, null, null)).toList();
  }

  private String serializeScores(java.util.Map<String, Double> scores) {
    if (scores == null || scores.isEmpty()) {
      return null;
    }
    try {
      return MAPPER.writeValueAsString(scores);
    } catch (Exception e) {
      LOG.warnf(e, "Failed to serialize candidateScores");
      return null;
    }
  }

  private String serializeExperiences(
      java.util.List<RetrievedExperience> experiences) {
    if (experiences == null || experiences.isEmpty()) {
      return null;
    }
    try {
      return MAPPER.writeValueAsString(experiences);
    } catch (Exception e) {
      LOG.warnf(e, "Failed to serialize routingExperiences");
      return null;
    }
  }
}
