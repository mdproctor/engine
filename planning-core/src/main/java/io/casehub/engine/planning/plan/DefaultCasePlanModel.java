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
package io.casehub.engine.planning.plan;

import io.casehub.api.model.SubCase;
import io.casehub.api.model.coordination.TaskStatus;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

/**
 * Thread-safe in-memory {@link CasePlanModel} implementation. Plan state is durable — persisted via
 * {@link io.casehub.engine.common.spi.PlanModelStore} and hydrated by {@link
 * io.casehub.engine.planning.registry.BlackboardRegistry} on first access after a restart. See
 * casehubio/engine#1395.
 */
public class DefaultCasePlanModel implements CasePlanModel {
  private final java.util.Map<String, io.casehub.api.model.BindingRequires> requiresMetadata =
      new java.util.concurrent.ConcurrentHashMap<>();
  private final java.util.Set<String> requiresThresholdTriggered =
      java.util.concurrent.ConcurrentHashMap.newKeySet();

  private static final Logger LOG = Logger.getLogger(DefaultCasePlanModel.class);

  private final UUID caseId;
  private final PriorityBlockingQueue<PlanItem> agenda = new PriorityBlockingQueue<>();
  private final ConcurrentHashMap<String, PlanItem> itemsById = new ConcurrentHashMap<>();
  // bindingName → most recent PlanItem — fast O(1) lookup for strategies and duplicate prevention
  private final ConcurrentHashMap<String, PlanItem> latestByBinding = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, Object> state = new ConcurrentHashMap<>();
  private final CopyOnWriteArrayList<SubCase> subCases = new CopyOnWriteArrayList<>();
  private volatile Map<String, Object> resourceBudget = Map.of();
  private volatile String focus;
  private volatile String focusRationale;
  private final ConcurrentHashMap<String, PlanItemDefinition> definitions =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, PlanItemExecutionState> definitionStates =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, java.util.Set<String>> childrenIndex =
      new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, String> parentIndex = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
      adaptationGenerations = new ConcurrentHashMap<>();

  private final java.util.concurrent.locks.ReentrantReadWriteLock planLock =
      new java.util.concurrent.locks.ReentrantReadWriteLock();
  private io.casehub.engine.common.spi.PlanModelStore planModelStore;
  private String tenancyId;
  private volatile boolean configured;

  public void setPlanModelStore(
      io.casehub.engine.common.spi.PlanModelStore store, String tenancyId) {
    this.planModelStore = store;
    this.tenancyId = tenancyId;
  }

  public DefaultCasePlanModel(UUID caseId) {
    this.caseId = caseId;
  }

  @Override
  public UUID getCaseId() {
    return caseId;
  }

  @Override
  public void addPlanItem(PlanItem item) {
    agenda.add(item);
    itemsById.put(item.id(), item);
    latestByBinding.put(item.getBindingName(), item);
  }

  @Override
  public boolean addPlanItemIfAbsent(PlanItem item) {
    boolean[] added = {false};
    latestByBinding.compute(
        item.getBindingName(),
        (k, existing) -> {
          if (existing != null
              && (existing.getStatus().isActive()
                  || existing.getStatus() == TaskStatus.COMPLETED)) {
            return existing; // active or completed item present — reject
          }
          agenda.add(item);
          itemsById.put(item.id(), item);
          added[0] = true;
          return item;
        });
    return added[0];
  }

  @Override
  public void restorePlanItem(PlanItem item) {
    itemsById.put(item.id(), item);
    TaskStatus s = item.getStatus();
    if (s != TaskStatus.CANCELLED && s != TaskStatus.OBSOLETE) {
      latestByBinding.put(item.getBindingName(), item);
    }
    if (s == TaskStatus.PENDING) {
      agenda.add(item);
    }
  }

  @Override
  public void removePlanItem(String planItemId) {
    PlanItem item = itemsById.remove(planItemId);
    if (item != null) {
      agenda.remove(item);
      latestByBinding.remove(item.getBindingName(), item); // CAS: only removes if still this item
    }
  }

  @Override
  public Optional<PlanItem> getPlanItem(String planItemId) {
    return Optional.ofNullable(itemsById.get(planItemId));
  }

  @Override
  public Optional<PlanItem> getPlanItemByBindingName(String bindingName) {
    PlanItem item = latestByBinding.get(bindingName);
    if (item == null) return Optional.empty();
    return item.getStatus().isActive() ? Optional.of(item) : Optional.empty();
  }

  @Override
  public boolean hasActivePlanItem(String bindingName) {
    PlanItem item = latestByBinding.get(bindingName);
    return item != null && item.getStatus().isActive();
  }

  @Override
  public Optional<PlanItem> findPlanItemByBindingName(String bindingName) {
    return Optional.ofNullable(latestByBinding.get(bindingName));
  }

  @Override
  public List<PlanItem> getAgenda() {
    // PriorityBlockingQueue.stream() is NOT guaranteed to return elements in priority order —
    // the explicit sort is required. RUNNING items remain in the queue (for observability via
    // itemsById) but are filtered here so only PENDING items appear on the returned agenda.
    return agenda.stream()
        .filter(p -> p.getStatus() == TaskStatus.PENDING)
        .sorted()
        .collect(Collectors.toUnmodifiableList());
  }

  @Override
  public List<PlanItem> getTopPlanItems(int maxCount) {
    List<PlanItem> all = getAgenda();
    return Collections.unmodifiableList(all.size() <= maxCount ? all : all.subList(0, maxCount));
  }

  @Override
  public List<PlanItem> getAllPlanItems() {
    return List.copyOf(itemsById.values());
  }

  @Override
  public void setFocus(String f) {
    this.focus = f;
    persistPlanModelState();
  }

  @Override
  public Optional<String> getFocus() {
    return Optional.ofNullable(focus);
  }

  @Override
  public void setFocusRationale(String r) {
    this.focusRationale = r;
    persistPlanModelState();
  }

  @Override
  public Optional<String> getFocusRationale() {
    return Optional.ofNullable(focusRationale);
  }

  @Override
  public void setResourceBudget(Map<String, Object> budget) {
    this.resourceBudget = Map.copyOf(budget);
    persistPlanModelState();
  }

  @Override
  public Map<String, Object> getResourceBudget() {
    return resourceBudget;
  }

  @Override
  public void put(String key, Object value) {
    state.put(key, value);
  }

  @SuppressWarnings("unchecked")
  @Override
  public <T> Optional<T> get(String key, Class<T> type) {
    Object v = state.get(key);
    return (v != null && type.isInstance(v)) ? Optional.of((T) v) : Optional.empty();
  }

  @Override
  public void addSubCase(SubCase s) {
    subCases.add(java.util.Objects.requireNonNull(s));
  }

  @Override
  public List<SubCase> getSubCases() {
    return List.copyOf(subCases);
  }

  @Override
  public void registerDefinition(PlanItemDefinition definition) {
    definitions.put(definition.id(), definition);
    definitionStates.put(definition.id(), new PlanItemExecutionState(definition.id()));
    if (definition instanceof PlanItemDefinition.Compound compound) {
      var childIds = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
      for (PlanItemDefinition child : compound.children()) {
        childIds.add(child.id());
        parentIndex.put(child.id(), compound.id());
        registerDefinition(child);
      }
      childrenIndex.put(compound.id(), childIds);
      for (String bindingName : compound.scopedBindings().keySet()) {
        parentIndex.put(bindingName, compound.id());
      }
      persistCompound(compound, 0);
    }
  }

  @Override
  public TaskStatus getDefinitionStatus(String planItemId) {
    PlanItemExecutionState state = definitionStates.get(planItemId);
    if (state == null) {
      throw new IllegalArgumentException("Unknown planItemId: " + planItemId);
    }
    return state.getStatus();
  }

  @Override
  public boolean tryDefinitionTransition(String planItemId, TaskStatus from, TaskStatus to) {
    PlanItemExecutionState state = definitionStates.get(planItemId);
    if (state == null) {
      throw new IllegalArgumentException("Unknown planItemId: " + planItemId);
    }
    return state.tryTransition(from, to);
  }

  @Override
  public java.util.Set<String> getChildrenOf(String compoundId) {
    java.util.Set<String> children = childrenIndex.get(compoundId);
    return children != null ? java.util.Collections.unmodifiableSet(children) : java.util.Set.of();
  }

  @Override
  public Optional<String> getParentOf(String planItemId) {
    return Optional.ofNullable(parentIndex.get(planItemId));
  }

  @Override
  public void addChild(String compoundId, PlanItemDefinition child) {
    java.util.Set<String> children = childrenIndex.get(compoundId);
    if (children == null) {
      throw new IllegalArgumentException("Unknown compound: " + compoundId);
    }
    children.add(child.id());
    parentIndex.put(child.id(), compoundId);
    registerDefinition(child);
  }

  @Override
  public PlanItemDefinition getDefinition(String planItemId) {
    return definitions.get(planItemId);
  }

  @Override
  public boolean evaluateCompletion(String compoundId) {
    planLock.readLock().lock();
    try {
      PlanItemDefinition def = definitions.get(compoundId);
      if (!(def instanceof PlanItemDefinition.Compound compound)) {
        return false;
      }
      java.util.Set<String> children = getChildrenOf(compoundId);
      java.util.Map<String, io.casehub.api.model.Participation> scoped = compound.scopedBindings();

      java.util.Set<String> participantBindings =
          scoped.entrySet().stream()
              .filter(e -> e.getValue() == io.casehub.api.model.Participation.PARTICIPANT)
              .map(java.util.Map.Entry::getKey)
              .collect(java.util.stream.Collectors.toSet());

      java.util.List<String> compoundChildren =
          children.stream()
              .filter(childId -> definitions.get(childId) instanceof PlanItemDefinition.Compound)
              .toList();

      if (compoundChildren.isEmpty() && participantBindings.isEmpty()) {
        return false;
      }

      long structuralCompleted =
          compoundChildren.stream()
              .map(this::getDefinitionStatus)
              .filter(s -> s == TaskStatus.COMPLETED)
              .count();

      long scopedCompleted =
          participantBindings.stream()
              .map(
                  bindingName -> {
                    PlanItem pi = latestByBinding.get(bindingName);
                    return pi != null ? pi.getStatus() : TaskStatus.PENDING;
                  })
              .filter(s -> s == TaskStatus.COMPLETED)
              .count();

      long totalCompleted = structuralCompleted + scopedCompleted;
      long totalCount = compoundChildren.size() + participantBindings.size();

      return switch (compound.completion()) {
        case CompletionSemantics.All ignored -> totalCompleted == totalCount;
        case CompletionSemantics.MOfN mOfN -> totalCompleted >= mOfN.m();
        case CompletionSemantics.FirstWins ignored -> totalCompleted >= 1;
      };
    } finally {
      planLock.readLock().unlock();
    }
  }

  @Override
  public boolean evaluateUnreachability(String compoundId) {
    planLock.readLock().lock();
    try {
      PlanItemDefinition def = definitions.get(compoundId);
      if (!(def instanceof PlanItemDefinition.Compound compound)) {
        return false;
      }
      java.util.Set<String> children = getChildrenOf(compoundId);
      java.util.Map<String, io.casehub.api.model.Participation> scoped = compound.scopedBindings();

      java.util.Set<String> participantBindings =
          scoped.entrySet().stream()
              .filter(e -> e.getValue() == io.casehub.api.model.Participation.PARTICIPANT)
              .map(java.util.Map.Entry::getKey)
              .collect(java.util.stream.Collectors.toSet());

      java.util.List<String> compoundChildren =
          children.stream()
              .filter(childId -> definitions.get(childId) instanceof PlanItemDefinition.Compound)
              .toList();

      long structuralCompleted = 0;
      long structuralLive = 0;
      for (String childId : compoundChildren) {
        TaskStatus status = getDefinitionStatus(childId);
        if (status == TaskStatus.COMPLETED) {
          structuralCompleted++;
        } else if (!status.isTerminal()) {
          structuralLive++;
        }
      }

      long scopedCompleted = 0;
      long scopedLive = 0;
      for (String bindingName : participantBindings) {
        PlanItem pi = latestByBinding.get(bindingName);
        TaskStatus status = pi != null ? pi.getStatus() : TaskStatus.PENDING;
        if (status == TaskStatus.COMPLETED) {
          scopedCompleted++;
        } else if (!status.isTerminal()) {
          scopedLive++;
        }
      }

      long totalCompleted = structuralCompleted + scopedCompleted;
      long totalLive = structuralLive + scopedLive;
      long totalCount = compoundChildren.size() + participantBindings.size();

      return switch (compound.completion()) {
        case CompletionSemantics.All ignored -> (totalCompleted + totalLive) < totalCount;
        case CompletionSemantics.MOfN mOfN -> (totalCompleted + totalLive) < mOfN.m();
        case CompletionSemantics.FirstWins ignored -> totalLive == 0 && totalCompleted == 0;
      };
    } finally {
      planLock.readLock().unlock();
    }
  }

  @Override
  public java.util.List<PlanItemDefinition.Compound> getAllCompounds() {
    planLock.readLock().lock();
    try {
      return definitions.values().stream()
          .filter(d -> d instanceof PlanItemDefinition.Compound)
          .map(d -> (PlanItemDefinition.Compound) d)
          .collect(java.util.stream.Collectors.toUnmodifiableList());
    } finally {
      planLock.readLock().unlock();
    }
  }

  @Override
  public java.util.List<PlanItemDefinition.Compound> getCompoundsByStatus(TaskStatus status) {
    planLock.readLock().lock();
    try {
      return definitions.values().stream()
          .filter(d -> d instanceof PlanItemDefinition.Compound)
          .map(d -> (PlanItemDefinition.Compound) d)
          .filter(c -> getDefinitionStatus(c.id()) == status)
          .collect(java.util.stream.Collectors.toUnmodifiableList());
    } finally {
      planLock.readLock().unlock();
    }
  }

  private void removeChildDefinitionsRecursively(String compoundId) {
    java.util.Set<String> childIds = childrenIndex.getOrDefault(compoundId, java.util.Set.of());
    for (String childId : new java.util.ArrayList<>(childIds)) {
      PlanItemDefinition childDef = definitions.get(childId);
      if (childDef instanceof PlanItemDefinition.Compound childCompound) {
        removeChildDefinitionsRecursively(childId);
        childrenIndex.remove(childId);
        for (String binding : childCompound.scopedBindings().keySet()) {
          parentIndex.remove(binding);
        }
      }
      definitions.remove(childId);
      definitionStates.remove(childId);
      parentIndex.remove(childId);
    }
  }

  @Override
  public void replaceCompound(
      String compoundId, PlanItemDefinition.Compound newCompound, int newGeneration) {
    planLock.writeLock().lock();
    try {
      PlanItemDefinition existing = definitions.get(compoundId);
      if (existing == null) {
        throw new IllegalArgumentException("Unknown compound: " + compoundId);
      }
      if (!(existing instanceof PlanItemDefinition.Compound oldCompound)) {
        throw new IllegalArgumentException("Not a compound: " + compoundId);
      }

      // 1. Save compound's current execution state
      PlanItemExecutionState savedState = definitionStates.get(compoundId);

      // 2. Recursively remove old children's definitions
      removeChildDefinitionsRecursively(compoundId);

      // 3. Obsolete all non-terminal PlanItems for displaced scoped bindings
      for (String bindingName : oldCompound.scopedBindings().keySet()) {
        PlanItem item = latestByBinding.get(bindingName);
        if (item != null && !item.getStatus().isTerminal()) {
          item.markObsolete();
        }
        parentIndex.remove(bindingName);
      }

      // 4. Remove old compound definition
      definitions.remove(compoundId);
      definitionStates.remove(compoundId);
      childrenIndex.remove(compoundId);

      // 5. Register new compound (populates all index structures)
      registerDefinition(newCompound);

      // 6. Restore saved execution state to preserve compound's RUNNING status
      if (savedState != null) {
        definitionStates.put(compoundId, savedState);
      }

      // 7. Update generation
      adaptationGenerations
          .computeIfAbsent(compoundId, k -> new java.util.concurrent.atomic.AtomicInteger())
          .set(newGeneration);

      persistCompound(newCompound, newGeneration);

      LOG.debugf(
          "Compound '%s' replaced with %d children (generation %d)",
          compoundId, newCompound.children().size(), newGeneration);
    } finally {
      planLock.writeLock().unlock();
    }
  }

  @Override
  public int getAdaptationGeneration(String compoundId) {
    java.util.concurrent.atomic.AtomicInteger gen = adaptationGenerations.get(compoundId);
    return gen != null ? gen.get() : 0;
  }

  @Override
  public void promoteToCompound(String bindingName, PlanItemDefinition.Compound newCompound) {
    planLock.writeLock().lock();
    try {
      String parentId = parentIndex.get(bindingName);
      if (parentId == null) {
        throw new IllegalArgumentException("No parent compound for: " + bindingName);
      }

      PlanItemDefinition existing = definitions.get(bindingName);
      if (existing instanceof PlanItemDefinition.Compound) {
        throw new IllegalArgumentException("Definition is already a Compound: " + bindingName);
      }

      if (existing != null) {
        // Primitive ID == binding name: remove the Primitive from all indices
        definitions.remove(bindingName);
        definitionStates.remove(bindingName);
        var parentChildren = childrenIndex.get(parentId);
        if (parentChildren != null) {
          parentChildren.remove(bindingName);
        }
      }
      parentIndex.remove(bindingName);

      // Register new Compound — populates definitions, definitionStates, childrenIndex, parentIndex
      registerDefinition(newCompound);

      // Re-establish parent link
      childrenIndex
          .computeIfAbsent(parentId, k -> ConcurrentHashMap.newKeySet())
          .add(newCompound.id());
      parentIndex.put(newCompound.id(), parentId);
      persistCompound(newCompound, 0);

      // Mark old PlanItem OBSOLETE if present and not already terminal
      getPlanItemByBindingName(bindingName)
          .ifPresent(
              item -> {
                if (!item.getStatus().isTerminal()) {
                  item.markObsolete();
                }
              });
    } finally {
      planLock.writeLock().unlock();
    }
  }

  @Override
  public void registerRequiresMetadata(
      String bindingName, io.casehub.api.model.BindingRequires requires) {
    requiresMetadata.put(bindingName, requires);
  }

  @Override
  public java.util.Map<String, io.casehub.api.model.BindingRequires> getRequiresMetadata() {
    return java.util.Collections.unmodifiableMap(requiresMetadata);
  }

  @Override
  public boolean isRequiresThresholdTriggered(String bindingName) {
    return requiresThresholdTriggered.contains(bindingName);
  }

  @Override
  public void markRequiresThresholdTriggered(String bindingName) {
    requiresThresholdTriggered.add(bindingName);
    persistPlanModelState();
  }

  public boolean markConfigured() {
    if (configured) {
      return false;
    }
    configured = true;
    persistPlanModelState();
    return true;
  }

  public boolean isConfigured() {
    return configured;
  }

  public void setConfigured(boolean value) {
    this.configured = value;
  }

  public void restoreCompoundState(String compoundId, TaskStatus status, int generation) {
    PlanItemExecutionState state = definitionStates.get(compoundId);
    if (state != null) {
      state.forceTransition(status);
    }
    if (generation > 0) {
      adaptationGenerations
          .computeIfAbsent(compoundId, k -> new java.util.concurrent.atomic.AtomicInteger())
          .set(generation);
    }
  }

  private void persistCompound(PlanItemDefinition.Compound compound, int generation) {
    if (planModelStore == null) {
      return;
    }
    try {
      var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
      var scopedBindingsJson =
          compound.scopedBindings().isEmpty()
              ? null
              : mapper.writeValueAsString(compound.scopedBindings().keySet());
      var childrenJson =
          compound.children().isEmpty()
              ? null
              : mapper.writeValueAsString(
                  compound.children().stream().map(PlanItemDefinition::id).toList());
      PlanItemExecutionState state = definitionStates.get(compound.id());
      planModelStore.saveCompoundDefinition(
          new io.casehub.engine.common.internal.model.CompoundDefinitionSaveRequest(
              compound.id(),
              caseId,
              compound.name(),
              state != null ? state.getStatus() : TaskStatus.PENDING,
              generation,
              parentIndex.get(compound.id()),
              compound.completion() != null ? compound.completion().toString() : null,
              compound.dispatchMode() != null ? compound.dispatchMode().name() : null,
              compound.planningStrategy(),
              compound.repeatable(),
              scopedBindingsJson,
              childrenJson,
              tenancyId),
          tenancyId);
    } catch (Exception e) {
      LOG.warnf("Failed to persist compound %s: %s", compound.id(), e.getMessage());
    }
  }

  private void persistPlanModelState() {
    if (planModelStore == null) {
      return;
    }
    try {
      var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
      String budgetJson =
          resourceBudget.isEmpty() ? null : mapper.writeValueAsString(resourceBudget);
      String triggeredJson =
          requiresThresholdTriggered.isEmpty()
              ? null
              : mapper.writeValueAsString(requiresThresholdTriggered);
      planModelStore.savePlanModelState(
          new io.casehub.engine.common.internal.model.PlanModelStateSaveRequest(
              caseId, focus, focusRationale, budgetJson, triggeredJson, configured, tenancyId),
          tenancyId);
    } catch (Exception e) {
      LOG.warnf("Failed to persist plan model state for case %s: %s", caseId, e.getMessage());
    }
  }
}
