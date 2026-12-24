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
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CompoundCompletedEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import java.util.Optional;
import java.util.UUID;
import org.jboss.logging.Logger;

public class CompoundCompletionEvaluator {

  private static final Logger LOG = Logger.getLogger(CompoundCompletionEvaluator.class);

  private final EventDispatcher eventDispatcher;
  private volatile PlanItemTransitionService transitionService;

  public void setTransitionService(PlanItemTransitionService transitionService) {
    this.transitionService = transitionService;
  }

  public CompoundCompletionEvaluator(EventDispatcher eventDispatcher) {
    this.eventDispatcher = eventDispatcher;
  }

  public void evaluate(UUID caseId, String tenancyId, CasePlanModel plan, String changedItemId) {
    Optional<String> parentOpt = plan.getParentOf(changedItemId);
    while (parentOpt.isPresent()) {
      String parentId = parentOpt.get();
      if (plan.getDefinitionStatus(parentId).isTerminal()) {
        return;
      }

      TaskStatus targetStatus;
      if (plan.evaluateCompletion(parentId)) {
          targetStatus = TaskStatus.COMPLETED;
      } else if (plan.evaluateUnreachability(parentId)) {
          targetStatus = TaskStatus.FAULTED;
      } else {
        return;
      }

      io.casehub.engine.planning.plan.PlanItemDefinition def = plan.getDefinition(parentId);
      plan.tryDefinitionTransition(parentId, plan.getDefinitionStatus(parentId), targetStatus);

      String name = def != null ? def.name() : parentId;
      java.util.Set<String> scopedBindings =
          (def instanceof io.casehub.engine.planning.plan.PlanItemDefinition.Compound c)
              ? c.scopedBindings().keySet()
              : java.util.Set.of();

      eventDispatcher.dispatch(
          new CompoundCompletedEvent(caseId, tenancyId, parentId, name, scopedBindings));

      LOG.debugf(
          "Compound '%s' %s for case %s",
          parentId,
          targetStatus == TaskStatus.FAULTED ? "faulted" : "completed",
          caseId);
      parentOpt = plan.getParentOf(parentId);
    }
  }

  public void terminateCompound(
      UUID caseId,
      String tenancyId,
      CasePlanModel plan,
      String compoundId,
      TaskStatus targetStatus) {
    plan.tryDefinitionTransition(compoundId, plan.getDefinitionStatus(compoundId), targetStatus);

    io.casehub.engine.planning.plan.PlanItemDefinition def = plan.getDefinition(compoundId);
    if (def instanceof io.casehub.engine.planning.plan.PlanItemDefinition.Compound compound) {
      for (String bindingName : compound.scopedBindings().keySet()) {
        plan.findPlanItemByBindingName(bindingName)
            .ifPresent(
                item -> {
                  if (!item.getStatus().isTerminal()) {
                    if (transitionService == null) {
                      throw new IllegalStateException(
                          "PlanItemTransitionService not initialized — cannot cascade termination");
                    }
                    transitionService.transition(
                            caseId,
                            tenancyId,
                            item,
                            TaskStatus.CANCELLED,
                            TransitionContext.withinCascade(compoundId));
                  }
                });
      }

      for (String childId : plan.getChildrenOf(compoundId)) {
        io.casehub.engine.planning.plan.PlanItemDefinition childDef = plan.getDefinition(childId);
        if (childDef instanceof io.casehub.engine.planning.plan.PlanItemDefinition.Compound
            && !plan.getDefinitionStatus(childId).isTerminal()) {
          terminateCompound(
                  caseId, tenancyId, plan, childId, TaskStatus.CANCELLED);
        }
      }
    }

    String name = def != null ? def.name() : compoundId;
    java.util.Set<String> scopedBindings =
        (def instanceof io.casehub.engine.planning.plan.PlanItemDefinition.Compound c)
            ? c.scopedBindings().keySet()
            : java.util.Set.of();
    eventDispatcher.dispatch(
        new CompoundCompletedEvent(caseId, tenancyId, compoundId, name, scopedBindings));

    LOG.debugf("Compound '%s' terminated as %s for case %s", compoundId, targetStatus, caseId);

    plan.getParentOf(compoundId)
        .ifPresent(parentId -> evaluate(caseId, tenancyId, plan, compoundId));
  }
}
