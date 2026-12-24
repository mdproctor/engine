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
package io.casehub.engine.planning.completion;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.ContextBridge;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.ConflictResolver;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.context.BridgeResolver;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.jq.ValidationResult;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.event.PlanItemObsoleteEvent;
import io.casehub.engine.planning.handler.PlanItemTransitionService;
import io.casehub.engine.planning.handler.TransitionContext;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.platform.api.expression.ExpressionEvaluator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.jboss.logging.Logger;
import org.jspecify.annotations.Nullable;

public class PlanItemCompletionApplier {

  private static final Logger LOG = Logger.getLogger(PlanItemCompletionApplier.class);
  private static final ObjectMapper MAPPER = EngineMappers.defaultMapper();
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private final BlackboardRegistry registry;
  private final io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;
  private final EventDispatcher eventDispatcher;
  private final JQEvaluator jqEvaluator;
  private final BridgeResolver bridgeResolver;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final Consumer<PlanItemObsoleteEvent> planItemObsoleteEvents;
  private final PlanItemTransitionService transitionService;

  public PlanItemCompletionApplier(
      BlackboardRegistry registry,
      io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader,
      EventDispatcher eventDispatcher,
      JQEvaluator jqEvaluator,
      BridgeResolver bridgeResolver,
      CaseDefinitionRegistry caseDefinitionRegistry,
      Consumer<PlanItemObsoleteEvent> planItemObsoleteEvents,
      PlanItemTransitionService transitionService) {
    this.registry = registry;
    this.caseInstanceLoader = caseInstanceLoader;
    this.eventDispatcher = eventDispatcher;
    this.jqEvaluator = jqEvaluator;
    this.bridgeResolver = bridgeResolver;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.planItemObsoleteEvents = planItemObsoleteEvents;
    this.transitionService = transitionService;
  }

  public void apply(
      UUID caseId,
      String planItemId,
      TaskStatus status,
      @Nullable String resolution,
      @Nullable String resolutionTypeName) {

    PlanItem item = registry.get(caseId).flatMap(plan -> plan.getPlanItem(planItemId)).orElse(null);
    if (item == null) {
      LOG.warnf("PlanItem %s not found in case %s — completion not applied", planItemId, caseId);
      return;
    }

    CaseInstance instance = caseInstanceLoader.load(caseId, null);

    if (instance != null && instance.getState() != null && instance.getState().isTerminal()) {
      LOG.infof(
          "Case %s is terminal (%s) — ignoring completion for PlanItem %s",
          caseId, instance.getState(), planItemId);
      return;
    }

    if (instance != null
        && status != TaskStatus.FAULTED
        && resolutionTypeName != null
        && resolution != null) {
      try {
        ContextBridge<?> bridge = bridgeResolver.resolveByTypeNameStrict(resolutionTypeName);
        bridge.deserialise(MAPPER.readTree(resolution));
      } catch (Exception e) {
        LOG.warnf(
            e,
            "Resolution validation failed for PlanItem %s caseId=%s — resolution does not match resolutionType %s",
            planItemId,
            caseId,
            resolutionTypeName);
        if (instance.getCaseContext() != null) {
          instance
              .getCaseContext()
              .set(
                  "workItemValidationFailed",
                  Map.of(
                      "planItemId",
                      planItemId,
                      "bindingName",
                      item.getBindingName(),
                      "resolutionTypeName",
                      resolutionTypeName,
                      "error",
                      e.getMessage() != null ? e.getMessage() : e.getClass().getName()));
          eventDispatcher.dispatch(
              new CaseContextChangedEvent(
                  instance, instance.getCaseContext().snapshot(), "working"));
        }
        return;
      }
    }

    if (instance != null) {
      applyOutputMapping(item, resolution, instance);
    }

    String tenancyId = instance != null ? instance.tenancyId : null;
    boolean transitioned =
        transitionService.transition(caseId, tenancyId, item, status, TransitionContext.standard());
    if (!transitioned) {
      return;
    }

    if (status == TaskStatus.OBSOLETE) {
      planItemObsoleteEvents.accept(
          new PlanItemObsoleteEvent(caseId, planItemId, item.getBindingName(), tenancyId));
    }
  }

  public void applySuspend(UUID caseId, String planItemId) {
    registry
        .get(caseId)
        .flatMap(plan -> plan.getPlanItem(planItemId))
        .ifPresent(
            item -> {
              try {
                item.markSuspended();
                LOG.infof("PlanItem %s suspended: caseId=%s", planItemId, caseId);
              } catch (IllegalStateException e) {
                LOG.debugf(
                    "Cannot suspend PlanItem %s (status=%s): %s",
                    planItemId, item.getStatus(), e.getMessage());
              }
            });
  }

  public void applyResume(UUID caseId, String planItemId) {
    registry
        .get(caseId)
        .flatMap(plan -> plan.getPlanItem(planItemId))
        .ifPresent(
            item -> {
              if (item.getStatus() == TaskStatus.SUSPENDED) {
                item.markResumed();
                LOG.infof("PlanItem %s resumed: caseId=%s", planItemId, caseId);
              }
            });
  }

  private void applyOutputMapping(
      PlanItem item, @Nullable String resolution, CaseInstance instance) {
    if (instance.getCaseContext() == null || item.getTarget() == null) {
      return;
    }
    ExpressionEvaluator evaluator = null;
    if (item.getTarget() instanceof io.casehub.api.model.JudgmentTarget jt) {
      evaluator = jt.outputMapping();
    } else if (item.getTarget() instanceof io.casehub.api.model.HumanTaskTarget ht) {
      evaluator = ht.outputMapping();
    } else if (item.getTarget() instanceof io.casehub.api.model.AgentTaskTarget at) {
      evaluator = at.outputMapping();
    }
    if (evaluator == null) {
      return;
    }
    if (!(evaluator instanceof JQExpressionEvaluator jq)) {
      LOG.warnf(
          "Unsupported outputMapping evaluator type '%s' for PlanItem %s — skipping",
          evaluator.getClass().getName(), item.id());
      return;
    }
    try {
      JsonNode resolutionNode =
          resolution != null ? MAPPER.readTree(resolution) : MAPPER.createObjectNode();
      ValidationResult vr = jqEvaluator.eval(jq.expression(), resolutionNode);
      if (!vr.ok() || vr.output() == null || vr.output().isEmpty()) {
        LOG.warnf(
            "outputMapping jq expression returned no result for PlanItem %s: %s",
            item.id(), vr.error());
        return;
      }
      List<JsonNode> output = vr.output();
      Map<String, Object> updates = MAPPER.convertValue(output.get(0), MAP_TYPE);
      String strategy = resolveStrategy(item.getBindingName(), instance);
      for (Map.Entry<String, Object> entry : updates.entrySet()) {
        Object existing = instance.getCaseContext().get(entry.getKey());
        Object resolved =
            ConflictResolver.resolve(strategy, entry.getKey(), existing, entry.getValue());
        instance.getCaseContext().set(entry.getKey(), resolved);
      }
    } catch (Exception e) {
      LOG.warnf(
          e,
          "outputMapping failed for PlanItem %s — CONTEXT_CHANGED fires without output update",
          item.id());
    }
  }

  private String resolveStrategy(String bindingName, CaseInstance instance) {
    if (bindingName == null || instance.getCaseMetaModel() == null) {
      return null;
    }
    CaseDefinition def = caseDefinitionRegistry.getCaseDefinition(instance.getCaseMetaModel());
    if (def == null || def.getBindings() == null) {
      return null;
    }
    return def.getBindings().stream()
        .filter(b -> b.getName().equals(bindingName))
        .findFirst()
        .map(Binding::getConflictResolverStrategy)
        .orElse(null);
  }
}
