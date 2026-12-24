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
package io.casehub.engine.planning.registry;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.spi.CrossTenantPlanModelStore;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.DefaultCasePlanModel;
import io.casehub.engine.planning.store.NoOpPlanModelStore;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jboss.logging.Logger;

/**
 * Shared registry of per-case {@link CasePlanModel} instances and the worker-name-to-PlanItemId
 * completion index.
 *
 * <p>All per-case state is co-located in a single {@link CaseEntry}, making eviction atomic — one
 * map removal instead of three. See casehubio/engine#292.
 *
 * <p>Plan model state is durable — hydrated from {@link PlanModelStore} on first {@link
 * #getOrCreate} access after a restart, following the CaseInstanceLoader pattern (hydrate
 * externally, putIfAbsent atomically). See casehubio/engine#1395.
 */
public class BlackboardRegistry implements io.casehub.engine.common.spi.Resettable {

  private static final Logger LOG = Logger.getLogger(BlackboardRegistry.class);

  static final class CaseEntry {
    final String tenancyId;
    final CasePlanModel planModel;
    final ConcurrentHashMap<String, String> completionIndex = new ConcurrentHashMap<>();
    final AtomicBoolean configured = new AtomicBoolean(false);

    CaseEntry(UUID caseId, String tenancyId) {
      this.tenancyId = tenancyId;
      this.planModel = new DefaultCasePlanModel(caseId);
    }
  }

  private final ConcurrentHashMap<UUID, CaseEntry> entries = new ConcurrentHashMap<>();
  private final PlanItemRestorer restorer = new PlanItemRestorer();

  private final PlanModelStore planModelStore;
  private final CrossTenantPlanModelStore crossTenantPlanModelStore;
  private final io.casehub.engine.common.spi.EventLogRepository eventLogRepository;

  public BlackboardRegistry(
      PlanModelStore planModelStore,
      io.casehub.engine.common.spi.EventLogRepository eventLogRepository) {
    this.planModelStore = planModelStore;
    this.crossTenantPlanModelStore =
        planModelStore instanceof CrossTenantPlanModelStore ct ? ct : null;
    this.eventLogRepository = eventLogRepository;
  }

  public BlackboardRegistry(PlanModelStore planModelStore) {
    this(planModelStore, null);
  }

  public BlackboardRegistry() {
    this(new NoOpPlanModelStore(), null);
  }

  /**
   * Returns the {@link CasePlanModel} for the given case, hydrating from the store on first access.
   * Follows the CaseInstanceLoader pattern: build fully-hydrated entry externally, then atomically
   * insert via putIfAbsent.
   */
  public CasePlanModel getOrCreate(
      UUID caseId, String tenancyId, io.casehub.api.model.CaseDefinition definition) {
    CaseEntry existing = entries.get(caseId);
    if (existing != null) {
      return existing.planModel;
    }

    List<PlanItemRecord> itemRecords = planModelStore.findByCaseId(caseId, tenancyId);
    List<io.casehub.engine.common.internal.model.CompoundDefinitionRecord> compoundRecords =
        planModelStore.findCompoundsByCaseId(caseId, tenancyId);
    java.util.Optional<io.casehub.engine.common.internal.model.PlanModelStateRecord> stateRecord =
        planModelStore.findPlanModelState(caseId, tenancyId);

    CaseEntry entry = new CaseEntry(caseId, tenancyId);
    if (entry.planModel instanceof DefaultCasePlanModel dcpm) {
      dcpm.setPlanModelStore(planModelStore, tenancyId);
    }

    if (!itemRecords.isEmpty() || !compoundRecords.isEmpty() || stateRecord.isPresent()) {
      List<PlanItemRecord> sorted =
          itemRecords.stream()
              .sorted(java.util.Comparator.comparing(PlanItemRecord::createdAt))
              .toList();

      for (PlanItemRecord r : sorted) {
        io.casehub.engine.planning.plan.PlanItem item = restorer.restore(r);
        entry.planModel.restorePlanItem(item);
        if (r.executorName() != null && isIndexable(r.status())) {
          entry.completionIndex.put(r.executorName(), r.planItemId());
        }
      }

      if (eventLogRepository != null) {
        try {
          List<io.casehub.engine.common.internal.history.EventLog> subcaseEvents =
              eventLogRepository.findByCaseAndTypes(
                  caseId,
                  List.of(io.casehub.api.model.event.CaseHubEventType.SUBCASE_STARTED),
                  tenancyId);
          for (var evt : subcaseEvents) {
            String childCaseId = evt.getWorkerId();
            com.fasterxml.jackson.databind.JsonNode meta = evt.getMetadata();
            if (childCaseId != null && meta != null && meta.has("bindingName")) {
              String bindingName = meta.get("bindingName").asText();
              entry
                  .planModel
                  .getPlanItemByBindingName(bindingName)
                  .ifPresent(pi -> entry.completionIndex.put(childCaseId, pi.id()));
            }
          }
        } catch (Exception ex) {
          LOG.warnf(
              "Failed to rebuild subcase completionIndex for case %s: %s", caseId, ex.getMessage());
        }
      }

      if (!compoundRecords.isEmpty()
          && entry.planModel instanceof DefaultCasePlanModel dcpmCompound) {
        for (var cr : compoundRecords) {
          try {
            io.casehub.engine.planning.plan.CompletionSemantics cs =
                parseCompletionSemantics(cr.completionSemantics());
            io.casehub.engine.planning.plan.DispatchMode dm =
                cr.dispatchMode() != null
                    ? io.casehub.engine.planning.plan.DispatchMode.valueOf(cr.dispatchMode())
                    : io.casehub.engine.planning.plan.DispatchMode.CHOREOGRAPHED;
            io.casehub.engine.planning.plan.PlanItemDefinition.Compound compound =
                io.casehub.engine.planning.plan.PlanItemDefinition.Compound.builder(
                        cr.name() != null ? cr.name() : cr.compoundId())
                    .id(cr.compoundId())
                    .planningStrategy(cr.planningStrategy())
                    .completion(cs)
                    .dispatchMode(dm)
                    .repeatable(cr.repeatable())
                    .build();
            dcpmCompound.registerDefinition(compound);
            dcpmCompound.restoreCompoundState(cr.compoundId(), cr.status(), cr.generation());
          } catch (Exception ex) {
            LOG.warnf(
                "Failed to restore compound %s for case %s: %s",
                cr.compoundId(), caseId, ex.getMessage());
          }
        }
      }

      if (stateRecord.isPresent()) {
        io.casehub.engine.common.internal.model.PlanModelStateRecord state = stateRecord.get();
        if (entry.planModel instanceof DefaultCasePlanModel dcpmState) {
          if (state.focus() != null) dcpmState.setFocus(state.focus());
          if (state.focusRationale() != null) dcpmState.setFocusRationale(state.focusRationale());
          if (state.resourceBudget() != null) {
            try {
              var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
              @SuppressWarnings("unchecked")
              java.util.Map<String, Object> budget =
                  mapper.readValue(state.resourceBudget(), java.util.Map.class);
              dcpmState.setResourceBudget(budget);
            } catch (Exception ex) {
              LOG.warnf("Failed to parse resourceBudget for case %s: %s", caseId, ex.getMessage());
            }
          }
          if (state.requiresThresholdTriggered() != null) {
            try {
              var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
              java.util.List<?> triggered =
                  mapper.readValue(state.requiresThresholdTriggered(), java.util.List.class);
              for (Object t : triggered) {
                dcpmState.markRequiresThresholdTriggered(t.toString());
              }
            } catch (Exception ex) {
              LOG.warnf(
                  "Failed to parse requiresThresholdTriggered for case %s: %s",
                  caseId, ex.getMessage());
            }
          }
          if (state.configured()) {
            dcpmState.setConfigured(true);
          }
        }
        if (state.configured()) {
          entry.configured.set(true);
        }
      }
    }

    CaseEntry winner = entries.putIfAbsent(caseId, entry);
    return (winner != null ? winner : entry).planModel;
  }

  /** Backward-compatible overload for callers without a CaseDefinition. */
  public CasePlanModel getOrCreate(UUID caseId, String tenancyId) {
    return getOrCreate(caseId, tenancyId, null);
  }

  /**
   * Returns the {@link CasePlanModel} for the given case with tenancy defense-in-depth. No
   * hydration — returns only what is already in memory.
   */
  public Optional<CasePlanModel> get(UUID caseId, String tenancyId) {
    CaseEntry e = entries.get(caseId);
    if (e == null) {
      return Optional.empty();
    }
    if (!e.tenancyId.equals(tenancyId)) {
      LOG.warnf(
          "Tenant mismatch for caseId=%s (stored=%s, requested=%s)",
          caseId, e.tenancyId, tenancyId);
      return Optional.empty();
    }
    return Optional.of(e.planModel);
  }

  /**
   * UUID-only get for completion and recovery paths that have no tenancyId or CaseDefinition
   * (work-item, judgment and subcase completions, schedulers, handlers).
   *
   * <p>Returns the in-memory entry when present. After a restart the entry is absent, so a case
   * with DELEGATED plan items — work still outstanding outside the engine — is hydrated through
   * {@link #getOrCreate(UUID, String, io.casehub.api.model.CaseDefinition)}, using the tenancyId
   * recorded on those items. Cases without DELEGATED items are not hydrated here; they are hydrated
   * by the planning loop on their next evaluation.
   */
  public Optional<CasePlanModel> get(UUID caseId) {
    CaseEntry e = entries.get(caseId);
    if (e != null) {
      return Optional.of(e.planModel);
    }
    if (crossTenantPlanModelStore == null) {
      return Optional.empty();
    }
    List<PlanItemRecord> delegated = crossTenantPlanModelStore.findDelegatedCrossTenant(caseId);
    if (delegated.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(getOrCreate(caseId, delegated.get(0).tenancyId(), null));
  }

  public void indexForCompletion(UUID caseId, String workerName, String planItemId) {
    CaseEntry e = entries.get(caseId);
    if (e != null) {
      e.completionIndex.put(workerName, planItemId);
    }
  }

  public Optional<String> getPlanItemId(UUID caseId, String workerName) {
    CaseEntry e = entries.get(caseId);
    return e == null ? Optional.empty() : Optional.ofNullable(e.completionIndex.get(workerName));
  }

  /** Atomically marks a case as configured. Returns {@code true} only the first time per case. */
  public boolean markConfigured(UUID caseId) {
    CaseEntry e = entries.get(caseId);
    if (e == null) {
      return false;
    }
    if (e.planModel instanceof DefaultCasePlanModel dcpm) {
      return dcpm.markConfigured();
    }
    return e.configured.compareAndSet(false, true);
  }

  /**
   * Evicts the in-memory plan model and deletes compound/state rows from the store (best-effort).
   * PlanItem rows are NOT deleted — they serve as the audit trail.
   */
  public void evict(UUID caseId) {
    CaseEntry e = entries.remove(caseId);
    if (e != null) {
      try {
        planModelStore.deleteCompoundsByCaseId(caseId, e.tenancyId);
      } catch (Exception ex) {
        LOG.warnf("Failed to delete compounds for case %s: %s", caseId, ex.getMessage());
      }
      try {
        planModelStore.deletePlanModelState(caseId, e.tenancyId);
      } catch (Exception ex) {
        LOG.warnf("Failed to delete plan model state for case %s: %s", caseId, ex.getMessage());
      }
    }
  }

  @Override
  public void reset() {
    entries.clear();
    LOG.info("BlackboardRegistry reset — all case plan models cleared");
  }

  private static boolean isIndexable(TaskStatus status) {
    return status == TaskStatus.COMPLETED
        || status == TaskStatus.RUNNING
        || status == TaskStatus.DELEGATED
        || status == TaskStatus.DISPATCHING;
  }

  private static io.casehub.engine.planning.plan.CompletionSemantics parseCompletionSemantics(
      String s) {
    if (s == null || s.equals("ALL")) {
      return io.casehub.engine.planning.plan.CompletionSemantics.all();
    }
    if (s.equals("FIRST_WINS")) {
      return io.casehub.engine.planning.plan.CompletionSemantics.firstWins();
    }
    if (s.startsWith("M_OF_N:")) {
      int m = Integer.parseInt(s.substring(7));
      return io.casehub.engine.planning.plan.CompletionSemantics.mOfN(m);
    }
    return io.casehub.engine.planning.plan.CompletionSemantics.all();
  }
}
