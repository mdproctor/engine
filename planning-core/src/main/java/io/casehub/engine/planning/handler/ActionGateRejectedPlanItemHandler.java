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
import io.casehub.engine.common.internal.event.ActionGateWorkerFaultedEvent;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import org.jboss.logging.Logger;

public class ActionGateRejectedPlanItemHandler {

  private static final Logger LOG = Logger.getLogger(ActionGateRejectedPlanItemHandler.class);

  private final BlackboardRegistry registry;
  private final PlanItemTransitionService transitionService;

  public ActionGateRejectedPlanItemHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    this.registry = registry;
    this.transitionService = transitionService;
  }

  public void onActionGateWorkerFaulted(final ActionGateWorkerFaultedEvent event) {
    final String planItemId = registry.getPlanItemId(event.caseId(), event.workerId()).orElse(null);
    if (planItemId == null) {
      LOG.debugf(
          "No PlanItem indexed for worker '%s' in case %s — blackboard not active or already evicted",
          event.workerId(), event.caseId());
      return;
    }

    registry
        .get(event.caseId())
        .flatMap(plan -> plan.getPlanItem(planItemId))
        .ifPresent(
            item -> {
              if (item.getStatus().isTerminal()) {
                LOG.debugf(
                    "PlanItem %s for worker '%s' in case %s has status %s — already terminal,"
                        + " skipping",
                    planItemId, event.workerId(), event.caseId(), item.getStatus());
                return;
              }
              transitionService.transition(
                  event.caseId(),
                  event.tenancyId(),
                  item,
                  TaskStatus.FAULTED,
                  TransitionContext.standard());
              LOG.infof(
                  "PlanItem %s faulted (gate worker faulted): caseId=%s workerId=%s",
                  planItemId, event.caseId(), event.workerId());
            });
  }
}
