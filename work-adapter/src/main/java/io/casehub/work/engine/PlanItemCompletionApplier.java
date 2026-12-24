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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.model.AgentTaskTarget;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.ConflictResolver;
import io.casehub.api.model.HumanTaskTarget;
import io.casehub.api.model.JudgmentTarget;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.jq.ValidationResult;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.event.PlanItemObsoleteEvent;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.work.api.WorkItemRef;
import io.casehub.work.api.WorkItemStatus;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jboss.logging.Logger;

@ApplicationScoped
public class PlanItemCompletionApplier {

  private static final Logger LOG = Logger.getLogger(PlanItemCompletionApplier.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private final BlackboardRegistry registry;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;
  private final EventDispatcher eventDispatcher;
  private final JQEvaluator jqEvaluator;
  private final io.casehub.engine.common.internal.context.BridgeResolver bridgeResolver;
  private final Event<PlanItemStateChangedEvent> planItemStateChangedEvents;
  private final Event<PlanItemObsoleteEvent> planItemObsoleteEvents;
  private final PlanModelStore planModelStore;

  @Inject
  public PlanItemCompletionApplier(
      BlackboardRegistry registry,
      CaseDefinitionRegistry caseDefinitionRegistry,
      io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader,
      EventDispatcher eventDispatcher,
      JQEvaluator jqEvaluator,
      io.casehub.engine.common.internal.context.BridgeResolver bridgeResolver,
      Event<PlanItemStateChangedEvent> planItemStateChangedEvents,
      Event<PlanItemObsoleteEvent> planItemObsoleteEvents,
      PlanModelStore planModelStore) {
    this.registry = registry;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.caseInstanceLoader = caseInstanceLoader;
    this.eventDispatcher = eventDispatcher;
    this.jqEvaluator = jqEvaluator;
    this.bridgeResolver = bridgeResolver;
    this.planItemStateChangedEvents = planItemStateChangedEvents;
    this.planItemObsoleteEvents = planItemObsoleteEvents;
    this.planModelStore = planModelStore;
  }

  @Transactional
  public CompletionResult apply(
      UUID caseId,
      String planItemId,
      WorkItemStatus status,
      WorkItemRef ref,
      UUID workLedgerEntryId) {
    LOG.debugf("PlanItem %s completion: workLedgerEntryId=%s", planItemId, workLedgerEntryId);
    PlanItem item = registry.get(caseId).flatMap(plan -> plan.getPlanItem(planItemId)).orElse(null);

    if (item == null) {
      LOG.warnf("PlanItem %s not found in case %s — completion not applied", planItemId, caseId);
      return CompletionResult.NOT_FOUND;
    }

    CaseInstance instance = caseInstanceLoader.load(caseId, null);
    if (instance == null) {
      LOG.warnf("CaseInstance not found for caseId=%s — CONTEXT_CHANGED not fired", caseId);
      return CompletionResult.NOT_FOUND;
    }

    if (instance.getState() != null && instance.getState().isTerminal()) {
      LOG.infof(
          "Case %s is terminal (%s) — ignoring completion for PlanItem %s",
          caseId, instance.getState(), planItemId);
      return CompletionResult.CASE_TERMINAL;
    }

    if (status != WorkItemStatus.ESCALATED
        && ref != null
        && ref.resolutionTypeName() != null
        && ref.resolution() != null) {
      try {
        var bridge = bridgeResolver.resolveByTypeNameStrict(ref.resolutionTypeName());
        bridge.deserialise(MAPPER.readTree(ref.resolution()));
      } catch (Exception e) {
        LOG.warnf(
            e,
            "Resolution validation failed for PlanItem %s caseId=%s — "
                + "resolution does not match resolutionType %s",
            planItemId,
            caseId,
            ref.resolutionTypeName());
        writeValidationFailedSignal(instance, item, ref, e);
        return CompletionResult.VALIDATION_FAILED;
      }
    }

    TaskStatus previousStatus = item.getStatus();
    if (!applyStatus(item, status)) {
      return CompletionResult.ALREADY_TERMINAL;
    }
    planModelStore.updateStatus(planItemId, item.getStatus(), instance.tenancyId);

    if (status == WorkItemStatus.ESCALATED) {
      writeEscalationSignal(instance, item, ref);
    }

    applyOutputMapping(item, ref, instance);

    final String bindingName = item.getBindingName();
    if (status == WorkItemStatus.COMPLETED) {
      planItemStateChangedEvents.fireAsync(
          new PlanItemStateChangedEvent(
              caseId,
              planItemId,
              bindingName,
              previousStatus,
              TaskStatus.COMPLETED,
              instance.tenancyId));
    }
    if (status == WorkItemStatus.REJECTED) {
      planItemStateChangedEvents.fireAsync(
          new PlanItemStateChangedEvent(
              caseId,
              planItemId,
              bindingName,
              previousStatus,
              TaskStatus.REJECTED,
              instance.tenancyId));
    }
    if (status == WorkItemStatus.FAULTED
        || status == WorkItemStatus.EXPIRED
        || status == WorkItemStatus.ESCALATED) {
      planItemStateChangedEvents.fireAsync(
          new PlanItemStateChangedEvent(
              caseId,
              planItemId,
              bindingName,
              previousStatus,
              TaskStatus.FAULTED,
              instance.tenancyId));
    }
    if (status == WorkItemStatus.OBSOLETE) {
      planItemObsoleteEvents.fireAsync(
          new PlanItemObsoleteEvent(caseId, planItemId, bindingName, instance.tenancyId));
    }

    eventDispatcher.dispatch(
        new CaseContextChangedEvent(
            instance, instance.getCaseContext().snapshot(), ContextLayer.WORKING));
    return CompletionResult.APPLIED;
  }

  private boolean applyStatus(PlanItem item, WorkItemStatus status) {
    try {
      switch (status) {
        case COMPLETED -> item.markCompleted();
        case REJECTED -> item.markRejected();
        case FAULTED -> item.markFaulted();
        case EXPIRED -> item.markFaulted();
        case ESCALATED -> item.markFaulted();
        case OBSOLETE -> item.markObsolete();
        case CANCELLED -> item.markCancelled();
        default -> {
          LOG.warnf(
              "Unhandled WorkItemStatus %s for PlanItem %s — no transition applied",
              status, item.getPlanItemId());
          return false;
        }
      }
      return true;
    } catch (IllegalStateException e) {
      LOG.debugf(
          "PlanItem %s already terminal (status=%s) — skipping for WorkItemStatus %s",
          item.getPlanItemId(), item.getStatus(), status);
      return false;
    }
  }

  private void applyOutputMapping(PlanItem item, WorkItemRef ref, CaseInstance instance) {
    if (instance.getCaseContext() == null) {
      return;
    }
    if (item.getTarget() == null) {
      return;
    }
    io.casehub.platform.api.expression.ExpressionEvaluator outputMapping = null;
    if (item.getTarget() instanceof JudgmentTarget jt) {
      outputMapping = jt.outputMapping();
    } else if (item.getTarget() instanceof HumanTaskTarget ht) {
      outputMapping = ht.outputMapping();
    } else if (item.getTarget() instanceof AgentTaskTarget at) {
      outputMapping = at.outputMapping();
    }
    if (outputMapping == null) {
      return;
    }
    if (ref == null) {
      return;
    }

    if (!(outputMapping instanceof JQExpressionEvaluator jq)) {
      LOG.warnf(
          "Unsupported outputMapping evaluator type '%s' for PlanItem %s — skipping",
          outputMapping.getClass().getName(), item.getPlanItemId());
      return;
    }

    try {
      JsonNode resolutionNode =
          ref.resolution() != null ? MAPPER.readTree(ref.resolution()) : MAPPER.createObjectNode();
      ValidationResult vr = jqEvaluator.eval(jq.expression(), resolutionNode);
      if (!vr.ok() || vr.output() == null || vr.output().isEmpty()) {
        LOG.warnf(
            "outputMapping jq expression returned no result for PlanItem %s: %s",
            item.getPlanItemId(), vr.error());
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
          item.getPlanItemId());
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

  private void writeEscalationSignal(CaseInstance instance, PlanItem item, WorkItemRef ref) {
    final List<String> lastGroups =
        ref.candidateGroups() != null
            ? List.of(ref.candidateGroups().split("\\s*,\\s*"))
            : List.of();
    instance
        .getCaseContext()
        .set(
            "workItemEscalated",
            Map.of(
                "workItemId", ref.id().toString(),
                "lastCandidateGroups", lastGroups,
                "bindingName", item.getBindingName()));
  }

  private void writeValidationFailedSignal(
      CaseInstance instance, PlanItem item, WorkItemRef ref, Exception cause) {
    instance
        .getCaseContext()
        .set(
            "workItemValidationFailed",
            Map.of(
                "workItemId",
                ref.id().toString(),
                "bindingName",
                item.getBindingName(),
                "resolutionTypeName",
                ref.resolutionTypeName(),
                "error",
                cause.getMessage() != null ? cause.getMessage() : cause.getClass().getName()));
    eventDispatcher.dispatch(
        new CaseContextChangedEvent(
            instance, instance.getCaseContext().snapshot(), ContextLayer.WORKING));
  }
}
