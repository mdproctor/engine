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
package io.casehub.engine.work.cloudevent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.spi.CallerRefParser;
import io.casehub.engine.planning.completion.GateCompletionApplier;
import io.casehub.engine.planning.completion.PlanItemCompletionApplier;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.work.api.WorkCloudEventTypes;
import io.cloudevents.CloudEvent;
import org.jboss.logging.Logger;

public class WorkItemLifecycleCloudEventConsumer {

  private static final Logger LOG = Logger.getLogger(WorkItemLifecycleCloudEventConsumer.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final int MAX_RETRY_ATTEMPTS = 3;

  private final PlanItemCompletionApplier planItemApplier;
  private final GateCompletionApplier gateApplier;
  private final BlackboardRegistry blackboardRegistry;
  private final io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository
      caseInstanceRepository;

  public WorkItemLifecycleCloudEventConsumer(
      PlanItemCompletionApplier planItemApplier,
      GateCompletionApplier gateApplier,
      BlackboardRegistry blackboardRegistry,
      io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository caseInstanceRepository) {
    this.planItemApplier = planItemApplier;
    this.gateApplier = gateApplier;
    this.blackboardRegistry = blackboardRegistry;
    this.caseInstanceRepository = caseInstanceRepository;
  }

  public void onLifecycleCloudEvent(CloudEvent ce) {
    String type = ce.getType();
    if (!type.startsWith(WorkCloudEventTypes.PREFIX)) {
      return;
    }

    if (isNonLifecycleType(type)) {
      return;
    }

    String tenancyId = (String) ce.getExtension(WorkCloudEventTypes.EXT_TENANCY_ID);
    if (tenancyId == null) {
      LOG.errorf("Missing tenancyid extension on CloudEvent id=%s type=%s", ce.getId(), type);
      return;
    }

    if (ce.getData() == null) {
      LOG.errorf("Null data on lifecycle CloudEvent id=%s type=%s", ce.getId(), type);
      return;
    }

    JsonNode data;
    try {
      data = MAPPER.readTree(ce.getData().toBytes());
    } catch (Exception e) {
      LOG.errorf(e, "Failed to parse CloudEvent data id=%s", ce.getId());
      return;
    }

    String callerRefStr = data.has("callerRef") ? data.get("callerRef").asText() : null;
    CallerRefParser.CallerRef ref = CallerRefParser.parse(callerRefStr);
    if (ref == null) {
      LOG.warnf("Invalid or missing callerRef in CloudEvent id=%s: %s", ce.getId(), callerRefStr);
      return;
    }

    String resolution = data.has("resolution") ? data.get("resolution").asText() : null;
    String resolutionTypeName =
        data.has("resolutionTypeName") ? data.get("resolutionTypeName").asText() : null;
    String actorId = data.has("actorId") ? data.get("actorId").asText() : null;

    switch (ref) {
      case CallerRefParser.PlanItemRef pi ->
          handlePlanItem(pi, tenancyId, type, resolution, resolutionTypeName);
      case CallerRefParser.GateRef gate -> handleGate(gate, tenancyId, type, resolution, actorId);
      case CallerRefParser.JudgmentRef jr ->
          handleJudgment(jr, tenancyId, type, resolution, resolutionTypeName, actorId);
    }
  }

  private void handlePlanItem(
      CallerRefParser.PlanItemRef pi,
      String tenancyId,
      String ceType,
      String resolution,
      String resolutionTypeName) {

    if (!verifyTenant(pi.caseId(), tenancyId)) {
      return;
    }

    if (ceType.equals(WorkCloudEventTypes.SUSPENDED)) {
      withRetry(
          () -> planItemApplier.applySuspend(pi.caseId(), pi.planItemId()),
          "suspend PlanItem " + pi.planItemId());
      return;
    }
    if (ceType.equals(WorkCloudEventTypes.RESUMED)) {
      withRetry(
          () -> planItemApplier.applyResume(pi.caseId(), pi.planItemId()),
          "resume PlanItem " + pi.planItemId());
      return;
    }

    TaskStatus status = mapToTaskStatus(ceType);
    if (status == null) {
      return;
    }

    withRetry(
        () ->
            planItemApplier.apply(
                pi.caseId(), pi.planItemId(), status, resolution, resolutionTypeName),
        "apply " + status + " to PlanItem " + pi.planItemId());
  }

  private void handleGate(
      CallerRefParser.GateRef gate,
      String tenancyId,
      String ceType,
      String resolution,
      String actorId) {

    if (!verifyTenant(gate.caseId(), tenancyId)) {
      return;
    }

    TaskStatus status = mapToTaskStatus(ceType);
    if (status == null) {
      return;
    }

    withRetry(
        () ->
            gateApplier.apply(gate.caseId(), tenancyId, gate.gateId(), status, resolution, actorId),
        "apply " + status + " to Gate " + gate.gateId());
  }

  private void handleJudgment(
      CallerRefParser.JudgmentRef jr,
      String tenancyId,
      String ceType,
      String resolution,
      String resolutionTypeName,
      String actorId) {

    if (!verifyTenant(jr.caseId(), tenancyId)) {
      return;
    }

    TaskStatus status = mapToTaskStatus(ceType);
    if (status == null) {
      return;
    }

    PlanItem item =
        blackboardRegistry
            .get(jr.caseId())
            .flatMap(plan -> plan.getPlanItemByBindingName(jr.bindingName()))
            .orElse(null);
    if (item == null) {
      LOG.warnf(
          "PlanItem for judgment binding '%s' not found in case %s", jr.bindingName(), jr.caseId());
      return;
    }

    withRetry(
        () -> planItemApplier.apply(jr.caseId(), item.id(), status, resolution, resolutionTypeName),
        "apply " + status + " to Judgment " + jr.bindingName());
  }

  private static TaskStatus mapToTaskStatus(String ceType) {
    return switch (ceType) {
      case WorkCloudEventTypes.COMPLETED -> TaskStatus.COMPLETED;
      case WorkCloudEventTypes.REJECTED -> TaskStatus.REJECTED;
      case WorkCloudEventTypes.FAULTED -> TaskStatus.FAULTED;
      case WorkCloudEventTypes.EXPIRED -> TaskStatus.FAULTED;
      case WorkCloudEventTypes.ESCALATED -> TaskStatus.FAULTED;
      case WorkCloudEventTypes.OBSOLETE -> TaskStatus.OBSOLETE;
      case WorkCloudEventTypes.CANCELLED -> TaskStatus.CANCELLED;
      default -> null;
    };
  }

  private static boolean isNonLifecycleType(String type) {
    return type.equals(WorkCloudEventTypes.CREATE)
        || type.equals(WorkCloudEventTypes.REQUESTED)
        || type.equals(WorkCloudEventTypes.CREATED)
        || type.equals(WorkCloudEventTypes.ASSIGNED)
        || type.equals(WorkCloudEventTypes.STARTED)
        || type.equals(WorkCloudEventTypes.DELEGATED)
        || type.equals(WorkCloudEventTypes.RELEASED)
        || type.equals(WorkCloudEventTypes.SPAWNED);
  }

  private boolean verifyTenant(java.util.UUID caseId, String eventTenancyId) {
    var instance = caseInstanceRepository.findByUuid(caseId).orElse(null);
    if (instance == null) {
      LOG.warnf("Case %s not found — cannot verify tenant", caseId);
      return true;
    }
    if (!eventTenancyId.equals(instance.tenancyId)) {
      LOG.errorf(
          "Tenant mismatch: event=%s case=%s — rejecting completion for case %s",
          eventTenancyId, instance.tenancyId, caseId);
      return false;
    }
    return true;
  }

  private void withRetry(Runnable action, String context) {
    for (int attempt = 1; attempt <= MAX_RETRY_ATTEMPTS; attempt++) {
      try {
        action.run();
        return;
      } catch (Exception e) {
        if (attempt == MAX_RETRY_ATTEMPTS) {
          LOG.errorf(e, "Exhausted %d retries for %s", MAX_RETRY_ATTEMPTS, context);
        } else {
          LOG.warnf(
              e, "Attempt %d/%d failed for %s — retrying", attempt, MAX_RETRY_ATTEMPTS, context);
          try {
            Thread.sleep(100L * attempt);
          } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return;
          }
        }
      }
    }
  }
}
