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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.engine.CaseHubRuntime;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.OnThresholdReached;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.GroupStatus;
import io.casehub.engine.common.internal.model.SubCaseGroup;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.SubCaseGroupRepository;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.engine.planning.event.SubCaseExecutionCompleted;
import io.casehub.engine.planning.handler.PlanItemTransitionService;
import io.casehub.engine.planning.handler.TransitionContext;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.runtime.work.CaseResumptionService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.jboss.logging.Logger;

/**
 * Business logic for sub-case completion handling. When a terminal {@link CaseLifecycleEvent}
 * arrives and the terminating case is a child (its UUID appears in a parent's SUBCASE_STARTED
 * EventLog entry), updates the parent context and resumes the parent if it was WAITING.
 *
 * <p>Grouped path: delegates to {@link SubCaseGroupRepository} and {@link SubCaseGroupPolicy} to
 * track threshold progress. Resumes parent only when the group reaches COMPLETED threshold.
 *
 * <p>After resuming the parent, publishes {@link SubCaseExecutionCompleted} on the event bus so
 * {@link io.casehub.engine.planning.handler.PlanItemCompletionHandler} can mark the SubCase
 * PlanItem COMPLETED and evaluate stage autocomplete.
 *
 * <p>See casehubio/engine#112, engine#252, engine#322.
 */
public class SubCaseCompletionService {

  private static final Logger LOG = Logger.getLogger(SubCaseCompletionService.class);
  private static final ObjectMapper OBJECT_MAPPER = EngineMappers.defaultMapper();
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private final EventLogRepository eventLogRepository;
  private final JQEvaluator jqEvaluator;
  private final CaseInstanceCache caseInstanceCache;
  private final CaseResumptionService caseResumptionService;
  private final SubCaseGroupRepository subCaseGroupRepository;
  private final CaseHubRuntime caseHubRuntime;
  private final EventDispatcher eventDispatcher;
  private final BlackboardRegistry registry;
  private final Consumer<SubCaseGroupLifecycleEvent> groupLifecycleEvents;
  private final io.casehub.engine.common.spi.CaseDefinitionRegistry caseDefinitionRegistry;
  private final io.casehub.api.engine.ExpressionEngineRegistry expressionEngineRegistry;
  private final PlanItemTransitionService transitionService;
  private final CaseInstanceRepository caseInstanceRepository;

  public SubCaseCompletionService(
      EventLogRepository eventLogRepository,
      JQEvaluator jqEvaluator,
      CaseInstanceCache caseInstanceCache,
      CaseInstanceRepository caseInstanceRepository,
      CaseResumptionService caseResumptionService,
      SubCaseGroupRepository subCaseGroupRepository,
      CaseHubRuntime caseHubRuntime,
      EventDispatcher eventDispatcher,
      BlackboardRegistry registry,
      Consumer<SubCaseGroupLifecycleEvent> groupLifecycleEvents,
      CaseDefinitionRegistry caseDefinitionRegistry,
      ExpressionEngineRegistry expressionEngineRegistry,
      PlanItemTransitionService transitionService) {
    this.eventLogRepository = eventLogRepository;
    this.jqEvaluator = jqEvaluator;
    this.caseInstanceCache = caseInstanceCache;
    this.caseInstanceRepository = caseInstanceRepository;
    this.caseResumptionService = caseResumptionService;
    this.subCaseGroupRepository = subCaseGroupRepository;
    this.caseHubRuntime = caseHubRuntime;
    this.eventDispatcher = eventDispatcher;
    this.registry = registry;
    this.groupLifecycleEvents = groupLifecycleEvents;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.expressionEngineRegistry = expressionEngineRegistry;
    this.transitionService = transitionService;
  }

  public void handleCompletion(CaseLifecycleEvent event) {
    if (!isTerminal(event.commandType())) return;

    UUID childCaseId = event.caseId();

    EventLog startedEntry =
        eventLogRepository
            .findByWorkerAndType(
                childCaseId.toString(), CaseHubEventType.SUBCASE_STARTED, event.tenancyId())
            .stream()
            .findFirst()
            .orElse(null);

    if (startedEntry == null) return;

    String groupId =
        startedEntry.getMetadata().has("groupId")
            ? startedEntry.getMetadata().get("groupId").asText(null)
            : null;

    if (groupId != null) {
      handleGroupedCompletion(childCaseId, event, startedEntry, groupId);
    } else {
      handleUngroupedCompletion(childCaseId, event, startedEntry);
    }
  }

  private CaseInstance loadParent(UUID parentCaseId, String tenancyId) {
    CaseInstance parent = caseInstanceCache.get(parentCaseId);
    if (parent != null) {
      return parent;
    }
    if (tenancyId == null) {
      LOG.warnf(
          "SubCaseCompletionService: parent %s not in cache and no tenancyId for repository fallback",
          parentCaseId);
      return null;
    }
    parent = caseInstanceRepository.findByUuid(parentCaseId, tenancyId).orElse(null);
    if (parent != null) {
      caseInstanceCache.put(parent);
      return parent;
    }
    LOG.errorf(
        "SubCaseCompletionService: parent %s not found in cache or repository", parentCaseId);
    return null;
  }

  private void handleGroupedCompletion(
      UUID childCaseId, CaseLifecycleEvent event, EventLog startedEntry, String groupId) {
    UUID parentCaseId = startedEntry.getCaseId();
    CaseStatus childStatus =
        event.caseStatus() != null ? CaseStatus.valueOf(event.caseStatus()) : CaseStatus.FAULTED;
    boolean childCompleted = childStatus == CaseStatus.COMPLETED;

    SubCaseGroup group;
    if (childCompleted) {
      group = subCaseGroupRepository.incrementCompleted(parentCaseId, groupId, event.tenancyId());
    } else {
      group = subCaseGroupRepository.incrementRejected(parentCaseId, groupId, event.tenancyId());
    }

    Map<String, Object> appliedData = null;
    if (childCompleted) {
      appliedData = applyOutputMapping(startedEntry, childCaseId, parentCaseId);
    }

    GroupStatus groupStatus = SubCaseGroupPolicy.evaluate(group);
    if (groupStatus == null) {
      return; // policyTriggered — already handled
    }

    groupLifecycleEvents.accept(SubCaseGroupPolicy.toEvent(group, groupStatus, event.tenancyId()));

    LOG.infof(
        "SubCaseGroup event: parentCaseId=%s groupId=%s status=%s completed=%d/%d",
        parentCaseId, groupId, groupStatus, group.getCompletedCount(), group.getRequiredCount());

    if (groupStatus == GroupStatus.COMPLETED || groupStatus == GroupStatus.REJECTED) {
      boolean won =
          subCaseGroupRepository.markPolicyTriggered(parentCaseId, groupId, event.tenancyId());

      if (!won) {
        return;
      }

      if (groupStatus == GroupStatus.COMPLETED) {
        if (group.getOnThresholdReached() == OnThresholdReached.CANCEL) {
          cancelRemainingChildren(group, childCaseId);
        }

        writeCompletedLog(
            parentCaseId,
            childCaseId,
            groupId,
            groupStatus,
            appliedData,
            childStatus,
            event.tenancyId());

        CaseInstance parent = loadParent(parentCaseId, event.tenancyId());
        if (parent == null) return;

        caseResumptionService.resumeIfWaiting(
            parent, groupId, childCaseId.toString(), Map.of(), CaseHubEventType.SUBCASE_COMPLETED);

        eventDispatcher.dispatch(
            new SubCaseExecutionCompleted(parentCaseId, childCaseId, event.tenancyId()));

      } else {
        failPlanItem(parentCaseId, event.tenancyId(), childCaseId, TaskStatus.CANCELLED);
        writeCompletedLog(
            parentCaseId, childCaseId, groupId, groupStatus, null, childStatus, event.tenancyId());
        LOG.warnf(
            "SubCaseGroup REJECTED: parentCaseId=%s groupId=%s — threshold unreachable. Cancelling parent case.",
            parentCaseId, groupId);
        try {
          caseHubRuntime.cancelCase(parentCaseId);
        } catch (Exception e) {
          LOG.errorf(
              "SubCaseCompletionService: failed to cancel parent %s after group rejection: %s",
              parentCaseId, e.getMessage());
        }
      }
    } else {
      writeCompletedLog(
          parentCaseId,
          childCaseId,
          groupId,
          groupStatus,
          appliedData,
          childStatus,
          event.tenancyId());
    }
  }

  private void handleUngroupedCompletion(
      UUID childCaseId, CaseLifecycleEvent event, EventLog startedEntry) {
    UUID parentCaseId = startedEntry.getCaseId();

    CaseStatus childStatus =
        event.caseStatus() != null ? CaseStatus.valueOf(event.caseStatus()) : CaseStatus.FAULTED;
    boolean childCompleted = childStatus == CaseStatus.COMPLETED;

    CaseInstance parent = loadParent(parentCaseId, event.tenancyId());
    if (parent == null) {
      return;
    }

    Map<String, Object> appliedData = null;
    if (childCompleted) {
      io.casehub.api.model.SubCaseMapping mapping =
          resolveOutputMapping(startedEntry, parentCaseId);
      if (mapping != null) {
        appliedData = applyMappingToParent(childCaseId, parent, mapping);
      }
    }

    LOG.infof(
        "SubCaseCompletionService (ungrouped): child %s (%s) → parent %s",
        childCaseId, childStatus, parentCaseId);

    writeCompletedLog(
        parentCaseId, childCaseId, null, null, appliedData, childStatus, event.tenancyId());

    caseResumptionService.resumeIfWaiting(
        parent,
        childCaseId.toString(),
        childCaseId.toString(),
        Map.of(),
        CaseHubEventType.SUBCASE_COMPLETED);

    if (childCompleted) {
      eventDispatcher.dispatch(
          new SubCaseExecutionCompleted(parentCaseId, childCaseId, event.tenancyId()));
    } else {
      TaskStatus targetStatus =
          childStatus == CaseStatus.FAULTED ? TaskStatus.FAULTED : TaskStatus.CANCELLED;
      failPlanItem(parentCaseId, event.tenancyId(), childCaseId, targetStatus);
    }
  }

  void failPlanItem(
      UUID parentCaseId, String tenancyId, UUID childCaseId, TaskStatus targetStatus) {
    registry
        .getPlanItemId(parentCaseId, childCaseId.toString())
        .flatMap(
            planItemId -> registry.get(parentCaseId).flatMap(plan -> plan.getPlanItem(planItemId)))
        .filter(
            pi ->
                pi.getStatus() != TaskStatus.COMPLETED
                    && pi.getStatus() != TaskStatus.FAULTED
                    && pi.getStatus() != TaskStatus.REJECTED
                    && pi.getStatus() != TaskStatus.CANCELLED)
        .ifPresent(
            pi ->
                transitionService.transition(
                    parentCaseId, tenancyId, pi, targetStatus, TransitionContext.standard()));
  }

  private Map<String, Object> applyOutputMapping(
      EventLog startedEntry, UUID childCaseId, UUID parentCaseId) {
    io.casehub.api.model.SubCaseMapping mapping = resolveOutputMapping(startedEntry, parentCaseId);
    if (mapping == null) return null;
    CaseInstance parent = loadParent(parentCaseId, null);
    if (parent == null) return null;
    return applyMappingToParent(childCaseId, parent, mapping);
  }

  private io.casehub.api.model.SubCaseMapping resolveOutputMapping(
      EventLog startedEntry, UUID parentCaseId) {
    String outputMappingExpr =
        startedEntry.getMetadata().has("outputMapping")
            ? startedEntry.getMetadata().get("outputMapping").asText()
            : null;
    if (outputMappingExpr != null) {
      return io.casehub.api.model.SubCaseMapping.of(outputMappingExpr);
    }
    String bindingName =
        startedEntry.getMetadata().has("bindingName")
            ? startedEntry.getMetadata().get("bindingName").asText()
            : null;
    if (bindingName != null) {
      CaseInstance parent = caseInstanceCache.get(parentCaseId);
      if (parent != null && parent.getCaseMetaModel() != null) {
        var definition = caseDefinitionRegistry.getCaseDefinition(parent.getCaseMetaModel());
        if (definition != null) {
          return definition.getBindings().stream()
              .filter(b -> bindingName.equals(b.getName()))
              .findFirst()
              .map(
                  b ->
                      b.target() instanceof io.casehub.api.model.SubCaseTarget st
                          ? st.subCase().outputMapping()
                          : null)
              .orElse(null);
        }
      }
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> applyMappingToParent(
      UUID childCaseId, CaseInstance parent, io.casehub.api.model.SubCaseMapping mapping) {
    CaseInstance child = caseInstanceCache.get(childCaseId);
    if (child == null) {
      LOG.warnf(
          "SubCaseCompletionService: child %s not in cache — outputMapping skipped", childCaseId);
      return null;
    }
    try {
      Object result;
      switch (mapping) {
        case io.casehub.api.model.SubCaseMapping.Expression expr -> {
          List<JsonNode> transformed =
              expressionEngineRegistry.transform(
                  expr.evaluator(),
                  child.getCaseContext().layer(ContextLayer.WORKING).asJsonNode());
          if (transformed.isEmpty()) return null;
          result = OBJECT_MAPPER.convertValue(transformed.get(0), MAP_TYPE);
        }
        case io.casehub.api.model.SubCaseMapping.Lambda lambda -> {
          result = lambda.fn().apply(child.getCaseContext());
        }
      }
      Map<String, Object> mapped;
      if (result instanceof Map) {
        mapped = (Map<String, Object>) result;
      } else {
        mapped = OBJECT_MAPPER.convertValue(result, MAP_TYPE);
      }
      mapped.forEach((k, v) -> parent.getCaseContext().set(k, v));
      return mapped;
    } catch (Exception e) {
      LOG.warnf(e, "outputMapping evaluation failed for child case %s", childCaseId);
      return null;
    }
  }

  private void cancelRemainingChildren(SubCaseGroup group, UUID justCompletedChildId) {
    group.getChildCaseIds().stream()
        .filter(id -> !id.equals(justCompletedChildId))
        .forEach(
            id -> {
              try {
                caseHubRuntime.cancelCase(id);
              } catch (Exception e) {
                LOG.warnf(
                    "SubCaseCompletionService: could not cancel child %s: %s", id, e.getMessage());
              }
            });
  }

  private void writeCompletedLog(
      UUID parentCaseId,
      UUID childCaseId,
      String groupId,
      GroupStatus groupStatus,
      Map<String, Object> appliedData,
      CaseStatus childStatus,
      String tenancyId) {
    EventLog log = new EventLog();
    log.setCaseId(parentCaseId);
    log.setWorkerId(childCaseId.toString());
    log.setEventType(CaseHubEventType.SUBCASE_COMPLETED);
    log.setStreamType(EventStreamType.CASE);
    log.setTimestamp(Instant.now());
    ObjectNode meta = OBJECT_MAPPER.createObjectNode();
    meta.put("childCaseId", childCaseId.toString());
    if (groupId != null) {
      meta.put("groupId", groupId);
    }
    if (groupStatus != null) {
      meta.put("groupStatus", groupStatus.name());
    }
    if (childStatus != null) {
      meta.put("childStatus", childStatus.name());
    }
    meta.put("origin", io.casehub.api.model.event.ExecutionOrigin.SUBCASE_COMPLETION.name());
    log.setMetadata(meta);
    if (appliedData != null && !appliedData.isEmpty()) {
      log.setPayload(OBJECT_MAPPER.valueToTree(appliedData));
    }
    eventLogRepository.append(log, tenancyId);
  }

  private static boolean isTerminal(String commandType) {
    return "CompleteCase".equals(commandType)
        || "FaultCase".equals(commandType)
        || "CancelCase".equals(commandType);
  }
}
