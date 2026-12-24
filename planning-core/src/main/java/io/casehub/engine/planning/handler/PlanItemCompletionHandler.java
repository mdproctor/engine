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
import io.casehub.engine.common.internal.event.WorkflowExecutionCompleted;
import io.casehub.engine.planning.event.SubCaseExecutionCompleted;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.worker.api.WorkerOutcome;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

public class PlanItemCompletionHandler {

  private static final Logger LOG = Logger.getLogger(PlanItemCompletionHandler.class);

  private static final Set<TaskStatus> COMPLETABLE =
      EnumSet.of(TaskStatus.RUNNING, TaskStatus.DELEGATED);

  private final BlackboardRegistry registry;
  private final PlanItemTransitionService transitionService;

  public PlanItemCompletionHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    this.registry = registry;
    this.transitionService = transitionService;
  }

  public void onWorkerFinished(WorkflowExecutionCompleted event) {
    if (!(event.outcome() instanceof WorkerOutcome.Success)
        && !(event.outcome() instanceof WorkerOutcome.Completed)) {
      return;
    }
    if (event.bindingName() != null) {
      completePlanItemByBindingName(
          event.caseInstance().getUuid(), event.bindingName(), event.caseInstance().tenancyId);
    } else {
      completePlanItemByKey(
          event.caseInstance().getUuid(), event.worker().name(), event.caseInstance().tenancyId);
    }
  }

  public void onSubCaseFinished(SubCaseExecutionCompleted event) {
    completePlanItemByKey(event.parentCaseId(), event.childCaseId().toString(), event.tenancyId());
  }

  private void completePlanItemByBindingName(UUID caseId, String bindingName, String tenancyId) {
    CasePlanModel plan = registry.get(caseId).orElse(null);
    if (plan == null) {
      return;
    }

    plan.getPlanItemByBindingName(bindingName)
        .ifPresentOrElse(
            item -> {
              if (!COMPLETABLE.contains(item.getStatus())) {
                LOG.debugf(
                    "PlanItem %s for binding '%s' in case %s has status %s — not completable, skipping",
                    item.id(), bindingName, caseId, item.getStatus());
                return;
              }
              transitionService.transition(
                  caseId, tenancyId, item, TaskStatus.COMPLETED, TransitionContext.standard());
            },
            () ->
                LOG.debugf(
                    "No PlanItem found for binding '%s' in case %s — pure choreography or already evicted",
                    bindingName, caseId));
  }

  private void completePlanItemByKey(UUID caseId, String trackingKey, String tenancyId) {
    CasePlanModel plan = registry.get(caseId).orElse(null);
    if (plan == null) {
      return;
    }

    String planItemId = registry.getPlanItemId(caseId, trackingKey).orElse(null);
    if (planItemId == null) {
      LOG.debugf(
          "No PlanItem indexed for key '%s' in case %s — pure choreography or already evicted",
          trackingKey, caseId);
      return;
    }

    plan.getPlanItem(planItemId)
        .ifPresent(
            item -> {
              if (!COMPLETABLE.contains(item.getStatus())) {
                LOG.debugf(
                    "PlanItem %s for key '%s' in case %s has status %s — not completable, skipping",
                    planItemId, trackingKey, caseId, item.getStatus());
                return;
              }
              transitionService.transition(
                  caseId, tenancyId, item, TaskStatus.COMPLETED, TransitionContext.standard());
            });
  }
}
