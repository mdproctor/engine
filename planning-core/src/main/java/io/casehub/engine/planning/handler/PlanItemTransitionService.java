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
package io.casehub.engine.planning.handler;

import io.casehub.api.context.ContextLayer;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.event.OutcomeDisposition;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository;
import io.casehub.engine.common.spi.PlanAdaptationEvaluator;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.runtime.engine.QuiescenceTracker;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.jboss.logging.Logger;

/**
 * Owns the unified transition protocol for PlanItem outcome transitions. Every handler that
 * transitions a PlanItem's status delegates to this service. The protocol order is: CAS → persist →
 * state event → adaptation (try/catch) → compound eval → CONTEXT_CHANGED.
 *
 * <p>Which effects fire is determined by the transition type and {@link TransitionContext}, not by
 * the trigger. See the effect matrix in the planning robustness design spec.
 */
public class PlanItemTransitionService {

  private static final Logger LOG = Logger.getLogger(PlanItemTransitionService.class);

  private final PlanModelStore planModelStore;
  private final EventDispatcher eventDispatcher;
  private final Consumer<PlanItemStateChangedEvent> planItemStateChangedEvents;
  private final CompoundCompletionEvaluator completionEvaluator;
  private final Optional<PlanAdaptationEvaluator> adaptationEvaluator;
  private final BlackboardRegistry registry;
  private final CrossTenantCaseInstanceRepository caseInstanceRepository;
  private final Optional<QuiescenceTracker> quiescenceTracker;

  public PlanItemTransitionService(
      PlanModelStore planModelStore,
      EventDispatcher eventDispatcher,
      Consumer<PlanItemStateChangedEvent> planItemStateChangedEvents,
      CompoundCompletionEvaluator completionEvaluator,
      Optional<PlanAdaptationEvaluator> adaptationEvaluator,
      BlackboardRegistry registry,
      CrossTenantCaseInstanceRepository caseInstanceRepository,
      Optional<QuiescenceTracker> quiescenceTracker) {
    this.planModelStore = planModelStore;
    this.eventDispatcher = eventDispatcher;
    this.planItemStateChangedEvents = planItemStateChangedEvents;
    this.completionEvaluator = completionEvaluator;
    this.adaptationEvaluator = adaptationEvaluator;
    this.registry = registry;
    this.caseInstanceRepository = caseInstanceRepository;
    this.quiescenceTracker = quiescenceTracker;
  }

  /**
   * Transitions a PlanItem to the target status and executes the post-transition protocol. The
   * protocol effects are determined by the target status and the {@link TransitionContext}.
   *
   * @return true if the CAS succeeded and effects were applied, false if the CAS failed
   */
  public boolean transition(
      UUID caseId,
      String tenancyId,
      PlanItem item,
      TaskStatus targetStatus,
      TransitionContext context) {

    TaskStatus previousStatus = item.getStatus();

    // 1. CAS
    try {
      applyCas(item, targetStatus);
    } catch (IllegalStateException e) {
      LOG.debugf(
          "CAS failed for PlanItem %s (%s -> %s): %s",
          item.id(), previousStatus, targetStatus, e.getMessage());
      return false;
    }

    // 2. Persist (skip transient statuses — ESCALATED and SUSPENDED are in-memory only; PLAN-11)
    boolean shouldPersist =
        targetStatus != TaskStatus.ESCALATED && targetStatus != TaskStatus.SUSPENDED;
    if (shouldPersist) {
      planModelStore.updateStatus(item.id(), targetStatus, tenancyId);
    }

    // 3. State event
    planItemStateChangedEvents.accept(
        new PlanItemStateChangedEvent(
            caseId, item.id(), item.getBindingName(), previousStatus, targetStatus, tenancyId));

    // Determine which effects apply
    boolean isExecutionOutcome =
        targetStatus == TaskStatus.COMPLETED || targetStatus == TaskStatus.FAULTED;
    boolean isReroute =
        context.disposition().map(d -> d == OutcomeDisposition.REROUTE).orElse(false);
    boolean isFaultDisposition =
        context.disposition().map(d -> d == OutcomeDisposition.FAULT).orElse(false);

    boolean runAdaptation = isExecutionOutcome && !isReroute;
    boolean runCompoundEval =
        !context.isCascading()
            && !isReroute
            && targetStatus != TaskStatus.OBSOLETE
            && targetStatus.isTerminal();
    boolean dispatchContextChanged = !context.isCascading() && !isFaultDisposition;

    // 4. Adaptation (try/catch)
    if (runAdaptation && adaptationEvaluator.isPresent()) {
      try {
        adaptationEvaluator
            .get()
            .evaluateAdaptation(caseId, tenancyId, item.getBindingName(), targetStatus);
      } catch (Exception e) {
        LOG.warnf(
            e,
            "Adaptation failed for binding '%s' in case %s — continuing",
            item.getBindingName(),
            caseId);
      }
    }

    // 5. Compound eval
    if (runCompoundEval) {
      CasePlanModel plan = registry.get(caseId).orElse(null);
      if (plan != null) {
        completionEvaluator.evaluate(caseId, tenancyId, plan, item.getBindingName());
      }
    }

    // 6. CONTEXT_CHANGED
    if (dispatchContextChanged) {
      dispatchContextChanged(caseId);
    }

    return true;
  }

  private void applyCas(PlanItem item, TaskStatus targetStatus) {
    switch (targetStatus) {
      case COMPLETED -> item.markCompleted();
      case FAULTED -> item.markFaulted();
      case CANCELLED -> item.markCancelled();
      case REJECTED -> item.markRejected();
      case OBSOLETE -> item.markObsolete();
      case ESCALATED -> {
        if (!item.tryMarkEscalated()) {
          throw new IllegalStateException(
              "Cannot escalate PlanItem " + item.id() + " from " + item.getStatus());
        }
      }
      case SUSPENDED -> item.markSuspended();
      case PENDING -> {
        if (!item.revertEscalated()) {
          throw new IllegalStateException(
              "Cannot revert escalation for PlanItem " + item.id() + " from " + item.getStatus());
        }
      }
      default ->
          throw new IllegalArgumentException("Unsupported transition target: " + targetStatus);
    }
  }

  private void dispatchContextChanged(UUID caseId) {
    CaseInstance ci = caseInstanceRepository.findByUuid(caseId).orElse(null);
    if (ci == null || ci.getCaseContext() == null) {
      LOG.debugf(
          "Cannot dispatch CONTEXT_CHANGED for case %s — instance or context not found", caseId);
      return;
    }
    quiescenceTracker.ifPresent(qt -> qt.onContextChangePublished(caseId));
    eventDispatcher.dispatch(
        new CaseContextChangedEvent(ci, ci.getCaseContext().snapshot(), ContextLayer.WORKING));
  }
}
