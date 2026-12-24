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
package io.casehub.engine.planning.subcase;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.engine.CaseHubRuntime;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.OnThresholdReached;
import io.casehub.api.model.SubCase;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.engine.common.internal.event.SubCaseScheduleEvent;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseMetaModel;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.SubCaseGroupRepository;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.engine.planning.handler.PlanItemTransitionService;
import io.casehub.engine.planning.handler.TransitionContext;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.runtime.work.CaseResumptionService;
import io.casehub.engine.runtime.work.PendingWorkRegistry;
import java.time.Instant;
import java.util.UUID;
import org.jboss.logging.Logger;

public class SubCaseExecutionHandler {

  private static final Logger LOG = Logger.getLogger(SubCaseExecutionHandler.class);
  private static final ObjectMapper OBJECT_MAPPER = EngineMappers.defaultMapper();

  private final CaseHubRuntime caseHubRuntime;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final CaseInstanceRepository caseInstanceRepository;
  private final EventLogRepository eventLogRepository;
  private final PendingWorkRegistry pendingWorkRegistry;
  private final SubCaseGroupRepository subCaseGroupRepository;
  private final BlackboardRegistry registry;
  private final CaseInstanceCache caseInstanceCache;
  private final PlanItemTransitionService transitionService;
  private final CaseResumptionService caseResumptionService;

  public SubCaseExecutionHandler(
      CaseHubRuntime caseHubRuntime,
      CaseDefinitionRegistry caseDefinitionRegistry,
      CaseInstanceRepository caseInstanceRepository,
      EventLogRepository eventLogRepository,
      PendingWorkRegistry pendingWorkRegistry,
      SubCaseGroupRepository subCaseGroupRepository,
      BlackboardRegistry registry,
      CaseInstanceCache caseInstanceCache,
      PlanItemTransitionService transitionService,
      CaseResumptionService caseResumptionService) {
    this.caseHubRuntime = caseHubRuntime;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.caseInstanceRepository = caseInstanceRepository;
    this.eventLogRepository = eventLogRepository;
    this.pendingWorkRegistry = pendingWorkRegistry;
    this.subCaseGroupRepository = subCaseGroupRepository;
    this.registry = registry;
    this.caseInstanceCache = caseInstanceCache;
    this.transitionService = transitionService;
    this.caseResumptionService = caseResumptionService;
  }

  public void onSubCaseSchedule(SubCaseScheduleEvent event) {
    CaseInstance parent = event.parentInstance();
    SubCase subCase = event.subCase();
    String bindingName = event.bindingName();
    String tenancyId = parent.tenancyId;

    // --- Validation ---
    CaseMetaModel parentMeta = parent.getCaseMetaModel();
    boolean selfReference =
        parentMeta != null
            && subCase.namespace().equals(parentMeta.getNamespace())
            && subCase.name().equals(parentMeta.getName())
            && subCase.version().equals(parentMeta.getVersion());

    if (selfReference) {
      int maxDepth = subCase.maxRecursionDepth();
      int depth = computeSameDefinitionDepth(parent, subCase, maxDepth);
      if (depth >= maxDepth) {
        LOG.warnf(
            "SubCase recursion depth %d reached limit %d for case %s (%s/%s/%s)",
            depth,
            maxDepth,
            parent.getUuid(),
            subCase.namespace(),
            subCase.name(),
            subCase.version());
        faultPlanItem(parent.getUuid(), tenancyId, bindingName);
        return;
      }
    }

    CaseMetaModel childMeta = new CaseMetaModel();
    childMeta.setNamespace(subCase.namespace());
    childMeta.setName(subCase.name());
    childMeta.setVersion(subCase.version());

    var childDefinition = caseDefinitionRegistry.getCaseDefinition(childMeta);
    if (childDefinition == null) {
      LOG.errorf(
          "SubCaseExecutionHandler: no CaseDefinition for %s/%s/%s",
          subCase.namespace(), subCase.name(), subCase.version());
      faultPlanItem(parent.getUuid(), tenancyId, bindingName);
      return;
    }

    if (subCase.groupId() != null && subCase.totalInGroup() <= 0) {
      LOG.errorf(
          "SubCaseExecutionHandler: grouped SubCase binding '%s' has invalid totalInGroup=%d",
          bindingName, subCase.totalInGroup());
      faultPlanItem(parent.getUuid(), tenancyId, bindingName);
      return;
    }

    // --- Pre-generate child UUID ---
    UUID childCaseId = UUID.randomUUID();

    LOG.infof(
        "SubCase spawning: parentCaseId=%s childCaseId=%s binding=%s grouped=%s",
        parent.getUuid(), childCaseId, bindingName, subCase.groupId() != null);

    // --- Index PlanItem for completion (must exist before child can complete) ---
    delegatePlanItem(parent.getUuid(), tenancyId, bindingName, childCaseId);

    // --- Write SUBCASE_STARTED + set parent WAITING (before starting child) ---
    if (subCase.groupId() != null) {
      handleGrouped(parent, subCase, childCaseId, bindingName);
    } else {
      handleUngrouped(parent, subCase, childCaseId, bindingName);
    }

    // --- Start the child case with pre-allocated UUID ---
    try {
      caseHubRuntime.startCase(
          childDefinition,
          event.childInitialContext(),
          childCaseId,
          parent.getUuid(),
          parent.getPropagationContext());
    } catch (Exception e) {
      LOG.errorf(
          e,
          "SubCaseExecutionHandler: startCase failed for binding '%s' on case %s",
          bindingName,
          parent.getUuid());
      faultPlanItem(parent.getUuid(), tenancyId, bindingName);
      resumeParentOnStartFailure(parent, childCaseId);
      return;
    }

    if (!subCase.waitForCompletion()) {
      completePlanItemFireAndForget(parent.getUuid(), tenancyId, bindingName);
    }
  }

  private void delegatePlanItem(
      UUID parentCaseId, String tenancyId, String bindingName, UUID childCaseId) {
    registry
        .get(parentCaseId)
        .flatMap(plan -> plan.getPlanItemByBindingName(bindingName))
        .ifPresent(
            pi -> {
              if (pi.getStatus() == TaskStatus.DISPATCHING) {
                pi.markDelegated();
              }
              registry.indexForCompletion(parentCaseId, childCaseId.toString(), pi.id());
            });
  }

  private void completePlanItemFireAndForget(
      UUID parentCaseId, String tenancyId, String bindingName) {
    registry
        .get(parentCaseId)
        .flatMap(plan -> plan.getPlanItemByBindingName(bindingName))
        .filter(pi -> pi.getStatus() == TaskStatus.DELEGATED)
        .ifPresent(
            pi ->
                transitionService.transition(
                    parentCaseId,
                    tenancyId,
                    pi,
                    TaskStatus.COMPLETED,
                    TransitionContext.standard()));
  }

  private void faultPlanItem(UUID parentCaseId, String tenancyId, String bindingName) {
    registry
        .get(parentCaseId)
        .flatMap(plan -> plan.getPlanItemByBindingName(bindingName))
        .ifPresent(
            item ->
                transitionService.transition(
                    parentCaseId,
                    tenancyId,
                    item,
                    TaskStatus.FAULTED,
                    TransitionContext.standard()));
  }

  private void resumeParentOnStartFailure(CaseInstance parent, UUID childCaseId) {
    if (parent.getState() == CaseStatus.WAITING) {
      caseResumptionService.resumeIfWaiting(
          parent,
          childCaseId.toString(),
          childCaseId.toString(),
          java.util.Map.of(),
          CaseHubEventType.SUBCASE_COMPLETED);
    }
  }

  private int computeSameDefinitionDepth(CaseInstance parent, SubCase subCase, int maxDepth) {
    int depth = 0;
    UUID ancestorId = parent.getParentCaseId();
    while (ancestorId != null && depth < maxDepth) {
      CaseInstance ancestor = caseInstanceCache.get(ancestorId);
      if (ancestor == null) {
        break;
      }
      CaseMetaModel meta = ancestor.getCaseMetaModel();
      if (meta != null
          && subCase.namespace().equals(meta.getNamespace())
          && subCase.name().equals(meta.getName())
          && subCase.version().equals(meta.getVersion())) {
        depth++;
      }
      ancestorId = ancestor.getParentCaseId();
    }
    return depth;
  }

  private void handleGrouped(
      CaseInstance parent, SubCase subCase, UUID childCaseId, String bindingName) {
    String groupId = subCase.groupId();

    subCaseGroupRepository.getOrCreate(
        parent.getUuid(),
        groupId,
        subCase.totalInGroup(),
        subCase.requiredCount(),
        subCase.onThresholdReached(),
        parent.tenancyId,
        bindingName);
    subCaseGroupRepository.registerChild(parent.getUuid(), groupId, childCaseId, parent.tenancyId);

    EventLog log = new EventLog();
    log.setCaseId(parent.getUuid());
    log.setWorkerId(childCaseId.toString());
    log.setEventType(CaseHubEventType.SUBCASE_STARTED);
    log.setStreamType(EventStreamType.CASE);
    log.setTimestamp(Instant.now());
    ObjectNode meta = OBJECT_MAPPER.createObjectNode();
    meta.put("childCaseId", childCaseId.toString());
    meta.put("groupId", groupId);
    meta.put("waitForCompletion", true);
    meta.put("bindingName", bindingName);
    if (subCase.outputMapping() instanceof io.casehub.api.model.SubCaseMapping.Expression expr) {
      if (expr.evaluator() instanceof JQExpressionEvaluator jq) {
        meta.put("outputMapping", jq.expression());
      }
      meta.put("outputMappingType", expr.evaluator().type());
    }
    log.setMetadata(meta);

    boolean alreadyWaiting =
        parent.getState() == CaseStatus.WAITING && groupId.equals(parent.getWaitingForWorkId());
    if (!alreadyWaiting) {
      parent.setState(CaseStatus.WAITING);
      parent.setWaitingForWorkId(groupId);
      caseInstanceRepository.updateStateAndAppendEvent(parent, log, parent.tenancyId);
    } else {
      eventLogRepository.append(log, parent.tenancyId);
    }
  }

  private void handleUngrouped(
      CaseInstance parent, SubCase subCase, UUID childCaseId, String bindingName) {
    subCaseGroupRepository.getOrCreate(
        parent.getUuid(),
        bindingName,
        1,
        1,
        OnThresholdReached.KEEP,
        parent.tenancyId,
        bindingName);
    subCaseGroupRepository.registerChild(
        parent.getUuid(), bindingName, childCaseId, parent.tenancyId);

    EventLog log = new EventLog();
    log.setCaseId(parent.getUuid());
    log.setWorkerId(childCaseId.toString());
    log.setEventType(CaseHubEventType.SUBCASE_STARTED);
    log.setStreamType(EventStreamType.CASE);
    log.setTimestamp(Instant.now());
    ObjectNode meta = OBJECT_MAPPER.createObjectNode();
    meta.put("childCaseId", childCaseId.toString());
    meta.put("waitForCompletion", subCase.waitForCompletion());
    meta.put("bindingName", bindingName);
    if (subCase.outputMapping() instanceof io.casehub.api.model.SubCaseMapping.Expression expr) {
      if (expr.evaluator() instanceof JQExpressionEvaluator jq) {
        meta.put("outputMapping", jq.expression());
      }
      meta.put("outputMappingType", expr.evaluator().type());
    }
    log.setMetadata(meta);

    if (subCase.waitForCompletion()) {
      pendingWorkRegistry.register(childCaseId.toString());
      parent.setState(CaseStatus.WAITING);
      parent.setWaitingForWorkId(childCaseId.toString());
      caseInstanceRepository.updateStateAndAppendEvent(parent, log, parent.tenancyId);
    } else {
      eventLogRepository.append(log, parent.tenancyId);
    }
  }
}
