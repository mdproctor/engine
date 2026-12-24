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

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.event.WorkerRetriesExhaustedEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import org.jboss.logging.Logger;

public class WorkerRetryExhaustionHandler {

  private static final Logger LOG = Logger.getLogger(WorkerRetryExhaustionHandler.class);

  private final BlackboardRegistry registry;
  private final PlanItemTransitionService transitionService;

  public WorkerRetryExhaustionHandler(
      final BlackboardRegistry registry, final PlanItemTransitionService transitionService) {
    this.registry = registry;
    this.transitionService = transitionService;
  }

  public void onWorkerRetriesExhausted(final WorkerRetriesExhaustedEvent event) {
    final CasePlanModel plan = registry.get(event.caseId()).orElse(null);
    if (plan == null) {
      return;
    }

    final String planItemId;
    if (event.bindingName() != null) {
      planItemId =
          plan.getPlanItemByBindingName(event.bindingName())
              .map(PlanItem::getPlanItemId)
              .orElse(null);
    } else {
      planItemId = registry.getPlanItemId(event.caseId(), event.workerId()).orElse(null);
    }
    if (planItemId == null) {
      LOG.debugf(
          "No PlanItem found for binding='%s' worker='%s' in case %s — guard-blocked or already evicted",
          event.bindingName(), event.workerId(), event.caseId());
      return;
    }

    plan.getPlanItem(planItemId)
        .ifPresent(
            item -> {
              if (item.getStatus() != TaskStatus.RUNNING) {
                LOG.debugf(
                    "PlanItem %s for worker '%s' in case %s has status %s — not RUNNING, skipping",
                    planItemId, event.workerId(), event.caseId(), item.getStatus());
                return;
              }
              boolean transitioned =
                  transitionService.transition(
                      event.caseId(),
                      event.tenancyId(),
                      item,
                      TaskStatus.FAULTED,
                      TransitionContext.standard());
              if (transitioned) {
                LOG.warnf(
                    "PlanItem %s marked FAULTED — worker '%s' retries exhausted in case %s",
                    planItemId, event.workerId(), event.caseId());
              }
            });
  }
}
