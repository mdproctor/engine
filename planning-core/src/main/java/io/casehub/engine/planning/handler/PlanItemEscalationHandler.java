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
import io.casehub.engine.common.internal.event.AgentRoutingEscalationEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import org.jboss.logging.Logger;

public class PlanItemEscalationHandler {

  private static final Logger LOG = Logger.getLogger(PlanItemEscalationHandler.class);

  private final BlackboardRegistry registry;
  private final PlanItemTransitionService transitionService;

  public PlanItemEscalationHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    this.registry = registry;
    this.transitionService = transitionService;
  }

  public void onEscalation(AgentRoutingEscalationEvent event) {
    CasePlanModel plan = registry.get(event.caseId()).orElse(null);
    if (plan == null) {
      return;
    }

    plan.findPlanItemByBindingName(event.bindingName())
        .ifPresent(
            item -> {
              boolean transitioned =
                  transitionService.transition(
                      event.caseId(),
                      event.tenancyId(),
                      item,
                      TaskStatus.ESCALATED,
                      TransitionContext.standard());
              if (transitioned) {
                LOG.infof(
                    "PlanItem %s for binding '%s' in case %s marked ESCALATED",
                    item.id(), event.bindingName(), event.caseId());
              } else {
                LOG.debugf(
                    "PlanItem %s for binding '%s' in case %s — cannot escalate from %s",
                    item.id(), event.bindingName(), event.caseId(), item.getStatus());
              }
            });
  }
}
