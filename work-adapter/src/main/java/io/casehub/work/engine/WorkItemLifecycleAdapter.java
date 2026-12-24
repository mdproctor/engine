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

import io.casehub.api.context.ContextLayer;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.work.api.GroupStatus;
import io.casehub.work.api.WorkItemEvent;
import io.casehub.work.api.WorkItemGroupLifecycleEvent;
import io.casehub.work.api.WorkItemRef;
import io.casehub.work.api.WorkItemStatus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

@ApplicationScoped
public class WorkItemLifecycleAdapter {

  private static final Logger LOG = Logger.getLogger(WorkItemLifecycleAdapter.class);

  private final BlackboardRegistry registry;
  private final io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;
  private final EventDispatcher eventDispatcher;
  private final PlanItemCompletionApplier applier;
  private final ActionGateCompletionApplier gateApplier;

  @Inject
  public WorkItemLifecycleAdapter(
      BlackboardRegistry registry,
      io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader,
      EventDispatcher eventDispatcher,
      PlanItemCompletionApplier applier,
      ActionGateCompletionApplier gateApplier) {
    this.registry = registry;
    this.caseInstanceLoader = caseInstanceLoader;
    this.eventDispatcher = eventDispatcher;
    this.applier = applier;
    this.gateApplier = gateApplier;
  }

  public void onWorkItemLifecycle(WorkItemEvent wie) {

    final WorkItemStatus status = wie.status();

    if (status == WorkItemStatus.SUSPENDED) {
      handleSuspension(wie);
      return;
    }

    if (!status.isTerminal()) {
      handlePossibleResume(wie);
      return;
    }

    final CallerRef ref = CallerRef.parse(wie.callerRef());
    if (ref == null) {
      return;
    }

    if (ref instanceof GateRef gateRef) {
      routeGate(gateRef, status, wie.ref(), wie.tenancyId(), wie.ledgerEntryId());
      return;
    }

    if (!(ref instanceof PlanItemRef piRef)) {
      return;
    }

    if (registry.get(piRef.caseId()).isEmpty()) {
      LOG.debugf(
          "No CasePlanModel for caseId=%s — case may have completed or not use blackboard",
          piRef.caseId());
      return;
    }

    applier.apply(piRef.caseId(), piRef.planItemId(), status, wie.ref(), wie.ledgerEntryId());
  }

  public void onWorkItemGroupLifecycle(WorkItemGroupLifecycleEvent event) {
    GroupStatus status = event.groupStatus();
    if (!status.isTerminal()) {
      return;
    }

    CallerRef ref = CallerRef.parse(event.callerRef());
    if (ref instanceof GateRef gateRef) {
      gateApplier.applyGroupCompletion(gateRef, status, null, null, event.tenancyId());
      return;
    }
    if (!(ref instanceof PlanItemRef piRef)) {
      return;
    }

    CasePlanModel plan = registry.get(piRef.caseId()).orElse(null);
    if (plan == null) {
      LOG.debugf("No CasePlanModel for caseId=%s — group outcome ignored", piRef.caseId());
      return;
    }

    PlanItem item = plan.getPlanItem(piRef.planItemId()).orElse(null);
    if (item == null) {
      LOG.warnf(
          "PlanItem %s not found in case %s for group outcome", piRef.planItemId(), piRef.caseId());
      return;
    }

    if (!applyGroupStatus(item, status)) {
      return;
    }

    CaseInstance instance = caseInstanceLoader.load(piRef.caseId(), null);
    if (instance == null) {
      LOG.warnf(
          "CaseInstance not found for caseId=%s — cannot fire CONTEXT_CHANGED", piRef.caseId());
      return;
    }

    eventDispatcher.dispatch(
        new CaseContextChangedEvent(
            instance, instance.getCaseContext().snapshot(), ContextLayer.WORKING));
  }

  private boolean applyGroupStatus(PlanItem item, GroupStatus status) {
    try {
      switch (status) {
        case COMPLETED -> item.markCompleted();
        case REJECTED -> item.markRejected();
        default -> {
          return false;
        }
      }
      return true;
    } catch (IllegalStateException e) {
      LOG.warnf(
          "Cannot transition PlanItem %s (current=%s) for GroupStatus %s: %s",
          item.getPlanItemId(), item.getStatus(), status, e.getMessage());
      return false;
    }
  }

  private void handleSuspension(final WorkItemEvent event) {
    final CallerRef ref = CallerRef.parse(event.callerRef());
    if (!(ref instanceof PlanItemRef piRef)) {
      return;
    }

    final CasePlanModel plan = registry.get(piRef.caseId()).orElse(null);
    if (plan == null) {
      return;
    }

    plan.getPlanItem(piRef.planItemId())
        .ifPresent(
            item -> {
              try {
                item.markSuspended();
                LOG.infof("PlanItem %s suspended: caseId=%s", piRef.planItemId(), piRef.caseId());
              } catch (IllegalStateException e) {
                LOG.debugf(
                    "Cannot suspend PlanItem %s (status=%s): %s",
                    piRef.planItemId(), item.getStatus(), e.getMessage());
              }
            });
  }

  private void handlePossibleResume(final WorkItemEvent event) {
    final CallerRef ref = CallerRef.parse(event.callerRef());
    if (!(ref instanceof PlanItemRef piRef)) {
      return;
    }

    final CasePlanModel plan = registry.get(piRef.caseId()).orElse(null);
    if (plan == null) {
      return;
    }

    plan.getPlanItem(piRef.planItemId())
        .ifPresent(
            item -> {
              if (item.getStatus() == TaskStatus.SUSPENDED) {
                item.markResumed();
                LOG.infof("PlanItem %s resumed: caseId=%s", piRef.planItemId(), piRef.caseId());
              }
            });
  }

  private void routeGate(
      final GateRef gateRef,
      final WorkItemStatus status,
      final WorkItemRef ref,
      final String tenancyId,
      final java.util.UUID workLedgerEntryId) {
    gateApplier.apply(gateRef, status, ref, tenancyId, workLedgerEntryId);
  }
}
