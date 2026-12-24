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

import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.spi.CrossTenantPlanModelStore;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.work.api.spi.WorkItemCreator;
import io.casehub.work.api.spi.WorkItemLifecycle;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.List;
import org.jboss.logging.Logger;

@ApplicationScoped
public class TerminalCaseWorkItemCanceller {

  private static final Logger LOG = Logger.getLogger(TerminalCaseWorkItemCanceller.class);

  private final CrossTenantPlanModelStore crossTenantStore;
  private final PlanModelStore planModelStore;
  private final WorkItemCreator workItemCreator;
  private final WorkItemLifecycle workItemLifecycle;

  @Inject
  public TerminalCaseWorkItemCanceller(
      CrossTenantPlanModelStore crossTenantStore,
      PlanModelStore planModelStore,
      WorkItemCreator workItemCreator,
      WorkItemLifecycle workItemLifecycle) {
    this.crossTenantStore = crossTenantStore;
    this.planModelStore = planModelStore;
    this.workItemCreator = workItemCreator;
    this.workItemLifecycle = workItemLifecycle;
  }

  public void onCaseLifecycle(CaseLifecycleEvent event) {
    CaseStatus status;
    try {
      status = CaseStatus.valueOf(event.caseStatus());
    } catch (IllegalArgumentException e) {
      return;
    }
    if (!status.isTerminal()) {
      return;
    }

    List<PlanItemRecord> delegated = crossTenantStore.findDelegatedCrossTenant(event.caseId());
    if (delegated.isEmpty()) {
      return;
    }

    LOG.infof(
        "Case %s reached %s — cancelling %d delegated WorkItem(s)",
        event.caseId(), status, delegated.size());

    for (PlanItemRecord r : delegated) {
      try {
        String callerRef = PlanItemRef.encode(r.caseId(), r.planItemId());
        workItemCreator
            .findActiveByCallerRef(callerRef)
            .ifPresent(
                ref -> {
                  workItemLifecycle.cancel(ref.id(), "casehub-engine", "case terminal: " + status);
                  LOG.debugf("Cancelled WorkItem %s for PlanItem %s", ref.id(), r.planItemId());
                });
        planModelStore.updateStatus(r.planItemId(), TaskStatus.CANCELLED, r.tenancyId());
      } catch (Exception e) {
        LOG.warnf(
            e, "Failed to cancel WorkItem for PlanItem %s case %s", r.planItemId(), r.caseId());
      }
    }
  }
}
