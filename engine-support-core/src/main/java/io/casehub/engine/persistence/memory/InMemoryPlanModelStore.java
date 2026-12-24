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
package io.casehub.engine.persistence.memory;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.spi.CrossTenantPlanModelStore;
import io.casehub.engine.common.spi.PlanModelStore;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * In-memory {@link PlanModelStore} for use in engine unit tests. Activated via {@code
 * quarkus.arc.selected-alternatives} — never active in production.
 */
public class InMemoryPlanModelStore
    implements PlanModelStore, CrossTenantPlanModelStore, io.casehub.engine.common.spi.Resettable {

  private final ConcurrentHashMap<String, PlanItemRecord> records = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
      dispatchAttempts = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<
          String, io.casehub.engine.common.internal.model.CompoundDefinitionRecord>
      compounds = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<
          UUID, io.casehub.engine.common.internal.model.PlanModelStateRecord>
      planModelStates = new ConcurrentHashMap<>();

  /** Clear all records — useful for test teardown. */
  public void clear() {
    records.clear();
    dispatchAttempts.clear();
    compounds.clear();
    planModelStates.clear();
  }

  @Override
  public void save(PlanItemSaveRequest request, String tenancyId) {
    records.put(
        request.planItemId(),
        new PlanItemRecord(
            request.caseId(),
            request.planItemId(),
            request.bindingName(),
            request.status(),
            request.createdAt(),
            null,
            request.targetType(),
            request.outputMappingExpression(),
            tenancyId,
            request.description(),
            request.executorName(),
            request.executorDescription(),
            request.planItemType(),
            request.planningStrategy(),
            request.completionSemantics(),
            request.dispatchMode(),
            request.repeatable(),
            request.parentCompoundId(),
            request.lifecycleScope(),
            request.activationContext(),
            null,
            request.capabilityName(),
            request.compensation(),
            request.compensatesItemId(),
            request.priority()));
  }

  @Override
  public void updateStatus(String planItemId, TaskStatus status, String tenancyId) {
    records.computeIfPresent(
        planItemId,
        (k, r) ->
            new PlanItemRecord(
                r.caseId(),
                r.planItemId(),
                r.bindingName(),
                status,
                r.createdAt(),
                status.isTerminal() ? java.time.Instant.now() : r.completedAt(),
                r.targetType(),
                r.outputMappingExpression(),
                r.tenancyId(),
                r.description(),
                r.executorName(),
                r.executorDescription(),
                r.planItemType(),
                r.planningStrategy(),
                r.completionSemantics(),
                r.dispatchMode(),
                r.repeatable(),
                r.parentCompoundId(),
                r.lifecycleScope(),
                r.activationContext(),
                r.variantId(),
                r.capabilityName(),
                r.compensation(),
                r.compensatesItemId(),
                r.priority()));
  }

  @Override
  public List<PlanItemRecord> findByCaseId(UUID caseId, String tenancyId) {
    return records.values().stream()
        .filter(r -> caseId.equals(r.caseId()) && tenancyId.equals(r.tenancyId()))
        .map(InMemoryPlanModelStore::copyRecord)
        .collect(Collectors.toList());
  }

  @Override
  public List<PlanItemRecord> findDelegated(UUID caseId, String tenancyId) {
    return records.values().stream()
        .filter(
            r ->
                caseId.equals(r.caseId())
                    && tenancyId.equals(r.tenancyId())
                    && r.status() == TaskStatus.DELEGATED)
        .map(InMemoryPlanModelStore::copyRecord)
        .collect(Collectors.toList());
  }

  @Override
  public int incrementDispatchAttempts(String planItemId, String tenancyId) {
    return dispatchAttempts
        .computeIfAbsent(planItemId, k -> new java.util.concurrent.atomic.AtomicInteger(0))
        .incrementAndGet();
  }

  @Override
  public List<PlanItemRecord> findDelegatedCrossTenant(UUID caseId) {
    return records.values().stream()
        .filter(r -> caseId.equals(r.caseId()) && r.status() == TaskStatus.DELEGATED)
        .map(InMemoryPlanModelStore::copyRecord)
        .collect(Collectors.toList());
  }

  @Override
  public List<PlanItemRecord> findAllDelegated() {
    return records.values().stream()
        .filter(r -> r.status() == TaskStatus.DELEGATED)
        .map(InMemoryPlanModelStore::copyRecord)
        .collect(Collectors.toList());
  }

  @Override
  public void saveCompoundDefinition(
      io.casehub.engine.common.internal.model.CompoundDefinitionSaveRequest request,
      String tenancyId) {
    compounds.put(
        request.compoundId(),
        new io.casehub.engine.common.internal.model.CompoundDefinitionRecord(
            request.compoundId(),
            request.caseId(),
            request.name(),
            request.status(),
            request.generation(),
            request.parentCompoundId(),
            request.completionSemantics(),
            request.dispatchMode(),
            request.planningStrategy(),
            request.repeatable(),
            request.scopedBindings(),
            request.children(),
            tenancyId));
  }

  @Override
  public void updateCompoundState(
      String compoundId,
      UUID caseId,
      TaskStatus status,
      int generation,
      String tenancyId) {
    compounds.computeIfPresent(
        compoundId,
        (k, r) ->
            new io.casehub.engine.common.internal.model.CompoundDefinitionRecord(
                r.compoundId(),
                r.caseId(),
                r.name(),
                status,
                generation,
                r.parentCompoundId(),
                r.completionSemantics(),
                r.dispatchMode(),
                r.planningStrategy(),
                r.repeatable(),
                r.scopedBindings(),
                r.children(),
                r.tenancyId()));
  }

  @Override
  public List<io.casehub.engine.common.internal.model.CompoundDefinitionRecord>
      findCompoundsByCaseId(UUID caseId, String tenancyId) {
    return compounds.values().stream()
        .filter(r -> caseId.equals(r.caseId()) && tenancyId.equals(r.tenancyId()))
        .toList();
  }

  @Override
  public void deleteCompoundsByCaseId(UUID caseId, String tenancyId) {
    compounds.values().removeIf(r -> caseId.equals(r.caseId()) && tenancyId.equals(r.tenancyId()));
  }

  @Override
  public void savePlanModelState(
      io.casehub.engine.common.internal.model.PlanModelStateSaveRequest request, String tenancyId) {
    planModelStates.put(
        request.caseId(),
        new io.casehub.engine.common.internal.model.PlanModelStateRecord(
            request.caseId(),
            request.focus(),
            request.focusRationale(),
            request.resourceBudget(),
            request.requiresThresholdTriggered(),
            request.configured(),
            tenancyId));
  }

  @Override
  public java.util.Optional<io.casehub.engine.common.internal.model.PlanModelStateRecord>
      findPlanModelState(UUID caseId, String tenancyId) {
    var record = planModelStates.get(caseId);
    if (record == null || !tenancyId.equals(record.tenancyId())) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(record);
  }

  @Override
  public void deletePlanModelState(UUID caseId, String tenancyId) {
    planModelStates.remove(caseId);
  }

  private static PlanItemRecord copyRecord(PlanItemRecord r) {
    if (r.activationContext() == null) return r;
    return new PlanItemRecord(
        r.caseId(),
        r.planItemId(),
        r.bindingName(),
        r.status(),
        r.createdAt(),
        r.completedAt(),
        r.targetType(),
        r.outputMappingExpression(),
        r.tenancyId(),
        r.description(),
        r.executorName(),
        r.executorDescription(),
        r.planItemType(),
        r.planningStrategy(),
        r.completionSemantics(),
        r.dispatchMode(),
        r.repeatable(),
        r.parentCompoundId(),
        r.lifecycleScope(),
        r.activationContext().deepCopy(),
        r.variantId(),
        r.capabilityName(),
        r.compensation(),
        r.compensatesItemId(),
        r.priority());
  }

  @Override
  public void reset() {
    records.clear();
    dispatchAttempts.clear();
    compounds.clear();
    planModelStates.clear();
  }
}
