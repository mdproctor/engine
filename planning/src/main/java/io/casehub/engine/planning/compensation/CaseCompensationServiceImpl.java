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
package io.casehub.engine.planning.compensation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.engine.CaseCompensationService;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CapabilityTarget;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.JudgmentTarget;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.engine.common.internal.event.CaseStatusChanged;
import io.casehub.engine.common.internal.event.WorkerScheduleEvent;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.PlanItemType;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.internal.routing.BindingExecutorResolver;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.JudgmentPayload;
import io.casehub.engine.common.spi.JudgmentRequest;
import io.casehub.engine.common.spi.JudgmentScheduler;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.worker.api.Worker;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.ObservesAsync;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

@ApplicationScoped
public class CaseCompensationServiceImpl implements CaseCompensationService {

  private static final Logger LOG = Logger.getLogger(CaseCompensationServiceImpl.class);
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private final CaseInstanceCache caseInstanceCache;
  private final io.casehub.api.spi.event.EventDispatcher eventDispatcher;
  private final BlackboardRegistry blackboardRegistry;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final EventLogRepository eventLogRepository;
  private final Instance<JudgmentScheduler> judgmentScheduler;
  private final PlanModelStore planModelStore;

  @Inject
  public CaseCompensationServiceImpl(
      CaseInstanceCache caseInstanceCache,
      io.casehub.api.spi.event.EventDispatcher eventDispatcher,
      BlackboardRegistry blackboardRegistry,
      CaseDefinitionRegistry caseDefinitionRegistry,
      EventLogRepository eventLogRepository,
      Instance<JudgmentScheduler> judgmentScheduler,
      PlanModelStore planModelStore) {
    this.caseInstanceCache = caseInstanceCache;
    this.eventDispatcher = eventDispatcher;
    this.blackboardRegistry = blackboardRegistry;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.eventLogRepository = eventLogRepository;
    this.judgmentScheduler = judgmentScheduler;
    this.planModelStore = planModelStore;
  }

  @Override
  public void compensate(UUID caseId, String triggeredBy, String reason) {
    CaseInstance instance = caseInstanceCache.get(caseId);
    if (instance == null) {
      throw new IllegalArgumentException("Case not found: " + caseId);
    }

    CaseStatus current = instance.getState();
    if (current != CaseStatus.COMPLETED && current != CaseStatus.COMPENSATION_FAULTED) {
      throw new IllegalStateException(
          "Cannot compensate case in state "
              + current
              + ": caseId="
              + caseId
              + ". Valid entry points: COMPLETED, COMPENSATION_FAULTED");
    }

    LOG.infof("Compensation triggered for caseId=%s by %s: %s", caseId, triggeredBy, reason);

    eventDispatcher.dispatch(
        new CaseStatusChanged(instance, current.name(), CaseStatus.COMPENSATING.name()));

    appendCompensationEvent(instance, CaseHubEventType.COMPENSATION_STARTED, triggeredBy, reason);

    fireNextCompensationStep(instance);
  }

  void fireNextCompensationStep(CaseInstance instance) {
    UUID caseId = instance.getUuid();
    CaseDefinition definition = resolveDefinition(instance);
    if (definition == null) {
      LOG.errorf("No definition found for caseId=%s — cannot proceed with compensation", caseId);
      transitionToFaulted(instance, "No case definition found");
      return;
    }

    Map<String, Binding> bindingsByName = new LinkedHashMap<>();
    for (Binding b : definition.getBindings()) {
      bindingsByName.put(b.getName(), b);
    }

    List<PlanItemRecord> storeRecords = planModelStore.findByCaseId(caseId, instance.tenancyId);

    List<PlanItemRecord> completedRecords =
        storeRecords.stream()
            .filter(r -> r.status() == TaskStatus.COMPLETED)
            .filter(
                r -> {
                  Binding b = bindingsByName.get(r.bindingName());
                  return b != null && b.getCompensatedBy() != null;
                })
            .toList();

    if (completedRecords.isEmpty()) {
      LOG.infof("No compensable PlanItems for caseId=%s — marking COMPENSATED", caseId);
      transitionToCompensated(instance);
      return;
    }

    Set<String> compensatingBindingNames = new HashSet<>();
    for (PlanItemRecord r : completedRecords) {
      Binding b = bindingsByName.get(r.bindingName());
      if (b != null && b.getCompensatedBy() != null) {
        compensatingBindingNames.add(b.getCompensatedBy());
      }
    }

    Set<String> alreadyCompensatedBindings =
        storeRecords.stream()
            .filter(r -> r.status() == TaskStatus.COMPLETED)
            .filter(r -> compensatingBindingNames.contains(r.bindingName()))
            .map(PlanItemRecord::bindingName)
            .collect(java.util.stream.Collectors.toSet());

    CasePlanModel plan = blackboardRegistry.getOrCreate(caseId, instance.tenancyId, definition);
    for (PlanItem pi : plan.getAllPlanItems()) {
      if (pi.isCompensation()
          && pi.getStatus() == TaskStatus.COMPLETED
          && pi.getCompensatesItemId() != null) {
        PlanItem original = plan.getPlanItem(pi.getCompensatesItemId()).orElse(null);
        if (original != null) {
          Binding ob = bindingsByName.get(original.getBindingName());
          if (ob != null && ob.getCompensatedBy() != null) {
            alreadyCompensatedBindings.add(ob.getCompensatedBy());
          }
        }
      }
    }

    List<PlanItemRecord> remaining =
        completedRecords.stream()
            .filter(
                r -> {
                  Binding b = bindingsByName.get(r.bindingName());
                  return b != null && !alreadyCompensatedBindings.contains(b.getCompensatedBy());
                })
            .toList();

    if (remaining.isEmpty()) {
      LOG.infof("All compensable PlanItems already compensated for caseId=%s", caseId);
      transitionToCompensated(instance);
      return;
    }

    List<PlanItemRecord> ordered = buildReverseTopologicalOrder(remaining, bindingsByName);

    PlanItemRecord next = ordered.get(0);
    Binding originalBinding = bindingsByName.get(next.bindingName());
    String compensatedBy = originalBinding.getCompensatedBy();
    Binding compensatingBinding = bindingsByName.get(compensatedBy);

    if (compensatingBinding == null) {
      LOG.errorf("Compensating binding '%s' not found for caseId=%s", compensatedBy, caseId);
      transitionToFaulted(instance, "Compensating binding '" + compensatedBy + "' not found");
      return;
    }

    ExecutorRef executor = BindingExecutorResolver.resolve(compensatingBinding, definition);
    PlanItem compensatingItem =
        PlanItem.create(compensatingBinding.getName(), executor, 0, compensatingBinding.target());
    compensatingItem.setCompensation(true);
    compensatingItem.setCompensatesItemId(next.planItemId());
    plan.addPlanItem(compensatingItem);

    appendStepEvent(
        instance,
        CaseHubEventType.COMPENSATION_STEP_STARTED,
        next.bindingName(),
        compensatingBinding.getName());

    LOG.infof(
        "Fired compensating binding '%s' for original '%s' (caseId=%s)",
        compensatingBinding.getName(), next.bindingName(), caseId);

    dispatchCompensatingBinding(instance, definition, compensatingBinding, compensatingItem);
  }

  private void dispatchCompensatingBinding(
      CaseInstance instance,
      CaseDefinition definition,
      Binding compensatingBinding,
      PlanItem compensatingItem) {
    switch (compensatingBinding.target()) {
      case CapabilityTarget ct -> {
        String executorName = compensatingItem.executorName();
        Worker worker =
            definition.getWorkers().stream()
                .filter(w -> w.name().equals(executorName))
                .findFirst()
                .orElse(null);
        if (worker == null) {
          LOG.errorf(
              "Worker '%s' not found for compensation dispatch, caseId=%s",
              executorName, instance.getUuid());
          transitionToFaulted(instance, "Worker '" + executorName + "' not found");
          return;
        }
        compensatingItem.markRunning();
        eventDispatcher.dispatch(
            new WorkerScheduleEvent(
                instance, worker, ct.capability(), compensatingBinding.getName()));
      }
      case JudgmentTarget jt -> {
        if (!judgmentScheduler.isResolvable()) {
          LOG.errorf(
              "No JudgmentScheduler on classpath for compensation binding '%s', caseId=%s",
              compensatingBinding.getName(), instance.getUuid());
          transitionToFaulted(instance, "No JudgmentScheduler available");
          return;
        }
        compensatingItem.tryMarkDispatching();
        judgmentScheduler
            .get()
            .schedule(
                new JudgmentRequest(
                    instance.getUuid(),
                    instance.tenancyId,
                    compensatingBinding.getName(),
                    new JudgmentPayload.BindingPayload(jt, Map.of(), null, null)));
        compensatingItem.markDelegated();
      }
      default -> {
        String targetType =
            compensatingBinding.target() != null
                ? compensatingBinding.target().getClass().getSimpleName()
                : "null";
        LOG.errorf(
            "Unsupported target type '%s' for compensation binding '%s', caseId=%s",
            targetType, compensatingBinding.getName(), instance.getUuid());
        transitionToFaulted(instance, "Unsupported compensation target type: " + targetType);
        return;
      }
    }

    TargetType targetType =
        switch (compensatingBinding.target()) {
          case CapabilityTarget ignored -> TargetType.CAPABILITY;
          case JudgmentTarget ignored -> TargetType.JUDGMENT;
          default -> TargetType.CAPABILITY;
        };
    String capabilityName =
        compensatingBinding.target() instanceof CapabilityTarget ct ? ct.capability().name() : null;
    planModelStore.save(
        new PlanItemSaveRequest(
            instance.getUuid(),
            compensatingItem.getPlanItemId(),
            compensatingItem.getBindingName(),
            compensatingItem.getStatus(),
            compensatingItem.getCreatedAt(),
            targetType,
            null,
            instance.tenancyId,
            compensatingItem.getDescription(),
            compensatingItem.executorName(),
            null,
            PlanItemType.PRIMITIVE,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            capabilityName,
            compensatingItem.isCompensation(),
            compensatingItem.getCompensatesItemId(),
            compensatingItem.getPriority()),
        instance.tenancyId);
  }

  void onCompensationPlanItemStateChanged(@ObservesAsync PlanItemStateChangedEvent event) {
    if (event.newStatus() != TaskStatus.COMPLETED && event.newStatus() != TaskStatus.FAULTED) {
      return;
    }

    CasePlanModel plan = blackboardRegistry.get(event.caseId()).orElse(null);
    if (plan == null) {
      return;
    }

    PlanItem item = plan.getPlanItem(event.planItemId()).orElse(null);
    if (item == null || !item.isCompensation()) {
      return;
    }

    CaseInstance instance = caseInstanceCache.get(event.caseId());
    if (instance == null || instance.getState() != CaseStatus.COMPENSATING) {
      return;
    }

    if (event.newStatus() == TaskStatus.COMPLETED) {
      if (item.getCompensatesItemId() != null) {
        PlanItem originalItem = plan.getPlanItem(item.getCompensatesItemId()).orElse(null);
        String originalBindingName =
            originalItem != null ? originalItem.getBindingName() : "unknown";
        appendStepEvent(
            instance,
            CaseHubEventType.COMPENSATION_STEP_COMPLETED,
            originalBindingName,
            event.bindingName());
      }
      fireNextCompensationStep(instance);
    } else {
      transitionToFaulted(instance, "Compensating binding '" + event.bindingName() + "' faulted");
    }
  }

  List<PlanItemRecord> buildReverseTopologicalOrder(
      List<PlanItemRecord> items, Map<String, Binding> bindingsByName) {
    Map<String, PlanItemRecord> byId = new LinkedHashMap<>();
    for (PlanItemRecord r : items) {
      byId.put(r.planItemId(), r);
    }

    Map<String, Set<String>> dependsOn = new HashMap<>();
    for (PlanItemRecord r : items) {
      Binding b = bindingsByName.get(r.bindingName());
      if (b == null) {
        continue;
      }
      Set<String> deps = new HashSet<>();
      if (b.getConsumes() != null) {
        for (PlanItemRecord other : items) {
          if (other == r) {
            continue;
          }
          Binding ob = bindingsByName.get(other.bindingName());
          if (ob != null && b.getConsumes().equals(ob.getProduces())) {
            deps.add(other.planItemId());
          }
        }
      }
      dependsOn.put(r.planItemId(), deps);
    }

    List<PlanItemRecord> sorted = new ArrayList<>();
    Set<String> visited = new HashSet<>();
    for (PlanItemRecord r : items) {
      topoVisit(r.planItemId(), byId, dependsOn, visited, sorted);
    }
    java.util.Collections.reverse(sorted);
    return sorted;
  }

  private void topoVisit(
      String id,
      Map<String, PlanItemRecord> byId,
      Map<String, Set<String>> dependsOn,
      Set<String> visited,
      List<PlanItemRecord> sorted) {
    if (!visited.add(id)) {
      return;
    }
    for (String dep : dependsOn.getOrDefault(id, Set.of())) {
      topoVisit(dep, byId, dependsOn, visited, sorted);
    }
    PlanItemRecord r = byId.get(id);
    if (r != null) {
      sorted.add(r);
    }
  }

  private void transitionToCompensated(CaseInstance instance) {
    eventDispatcher.dispatch(
        new CaseStatusChanged(
            instance, CaseStatus.COMPENSATING.name(), CaseStatus.COMPENSATED.name()));
    appendCompensationEvent(instance, CaseHubEventType.COMPENSATION_COMPLETED, null, null);
  }

  void transitionToFaulted(CaseInstance instance, String errorDetail) {
    eventDispatcher.dispatch(
        new CaseStatusChanged(
            instance, CaseStatus.COMPENSATING.name(), CaseStatus.COMPENSATION_FAULTED.name()));
    appendCompensationEvent(instance, CaseHubEventType.COMPENSATION_FAULTED, null, errorDetail);
  }

  private void appendCompensationEvent(
      CaseInstance instance, CaseHubEventType type, String triggeredBy, String reason) {
    EventLog log = new EventLog();
    log.setCaseId(instance.getUuid());
    log.setEventType(type);
    log.setStreamType(EventStreamType.CASE);
    log.setTimestamp(Instant.now());
    ObjectNode metadata = OBJECT_MAPPER.createObjectNode();
    if (triggeredBy != null) metadata.put("triggeredBy", triggeredBy);
    if (reason != null) metadata.put("reason", reason);
    log.setMetadata(metadata);
    eventLogRepository.append(log, instance.tenancyId);
  }

  private void appendStepEvent(
      CaseInstance instance,
      CaseHubEventType type,
      String originalBindingName,
      String compensatingBindingName) {
    EventLog log = new EventLog();
    log.setCaseId(instance.getUuid());
    log.setEventType(type);
    log.setStreamType(EventStreamType.CASE);
    log.setTimestamp(Instant.now());
    ObjectNode metadata = OBJECT_MAPPER.createObjectNode();
    metadata.put("originalBinding", originalBindingName);
    metadata.put("compensatingBinding", compensatingBindingName);
    log.setMetadata(metadata);
    eventLogRepository.append(log, instance.tenancyId);
  }

  private CaseDefinition resolveDefinition(CaseInstance instance) {
    if (instance.getCaseMetaModel() == null) return null;
    return caseDefinitionRegistry.getCaseDefinition(instance.getCaseMetaModel());
  }
}
