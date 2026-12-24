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
package io.casehub.engine.planning.decomposition;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.context.MutableCaseContext;
import io.casehub.api.model.BindingTarget;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.SubCaseTarget;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.api.spi.routing.RetrievedExperience;
import io.casehub.eidos.api.AgentGoal;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.PlanItemType;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.internal.routing.BindingExecutorResolver;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.plan.DagNode;
import io.casehub.engine.plan.DagPlan;
import io.casehub.engine.plan.DecompositionStrategy;
import io.casehub.engine.plan.TaskNode;
import io.casehub.engine.planning.plan.CompletionSemantics;
import io.casehub.engine.planning.plan.DispatchMode;
import io.casehub.engine.planning.plan.PlanItemDefinition;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.runtime.routing.CbrRetrievalService;
import io.casehub.engine.runtime.routing.GoalAbandonmentEvaluator;
import io.casehub.platform.api.routing.StrategyResolver;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.jboss.logging.Logger;

public class DefaultGoalDecomposer implements io.casehub.engine.common.spi.GoalDecomposer {

  private static final Logger LOG = Logger.getLogger(DefaultGoalDecomposer.class);
  private static final ObjectMapper OBJECT_MAPPER = EngineMappers.defaultMapper();

  private final StrategyResolver strategyResolver;
  private final GoalAbandonmentEvaluator abandonmentEvaluator;
  private final BlackboardRegistry blackboardRegistry;
  private final PlanModelStore planModelStore;
  private final EventLogRepository eventLogRepository;
  private final Optional<CbrRetrievalService> cbrRetrievalServiceInstance;
  private final long timeoutMs;

  public DefaultGoalDecomposer(
      StrategyResolver strategyResolver,
      GoalAbandonmentEvaluator abandonmentEvaluator,
      BlackboardRegistry blackboardRegistry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      Optional<CbrRetrievalService> cbrRetrievalServiceInstance,
      long timeoutMs) {
    this.strategyResolver = strategyResolver;
    this.abandonmentEvaluator = abandonmentEvaluator;
    this.blackboardRegistry = blackboardRegistry;
    this.planModelStore = planModelStore;
    this.eventLogRepository = eventLogRepository;
    this.cbrRetrievalServiceInstance = cbrRetrievalServiceInstance;
    this.timeoutMs = timeoutMs;
  }

  private record ResolvedStep(
      DagNode<TaskNode.LeafTask<JsonNode>> node,
      GoalStep step,
      io.casehub.api.model.Binding binding) {}

  @Override
  @SuppressWarnings("unchecked")
  public void decompose(
      CaseInstance instance, CaseDefinition definition, MutableCaseContext context) {
    if (definition.getDecompositionStrategy() == null) return;

    var existing = planModelStore.findByCaseId(instance.getUuid(), instance.tenancyId);
    boolean alreadyDecomposed = existing.stream().anyMatch(r -> r.parentCompoundId() != null);
    if (alreadyDecomposed) {
      LOG.debugf("Decomposition already materialized for caseId=%s — skipping", instance.getUuid());
      return;
    }

    var strategy =
        (DecompositionStrategy<JsonNode>)
            strategyResolver.resolve(
                DecompositionStrategy.class, definition.getDecompositionStrategy());

    var casePlanModel =
        blackboardRegistry.getOrCreate(instance.getUuid(), instance.tenancyId, definition);

    var scopedBindings = new ConcurrentHashMap<String, String>();

    for (var worker : definition.getWorkers()) {
      var descriptor = definition.agentDescriptorFor(worker.name()).orElse(null);
      if (descriptor == null) continue;

      var activeGoals = new ArrayList<>(abandonmentEvaluator.activeGoals(descriptor));
      if (activeGoals.isEmpty()) continue;

      activeGoals.sort(Comparator.comparing(AgentGoal::priority));

      for (var goal : activeGoals) {
        try {
          decomposeGoal(
              instance, definition, context, strategy, goal, casePlanModel, scopedBindings);
        } catch (Exception e) {
          LOG.warnf(
              e,
              "Goal decomposition failed for goal=%s caseId=%s — continuing",
              goal.name(),
              instance.getUuid());
        }
      }
    }
  }

  private void decomposeGoal(
      CaseInstance instance,
      CaseDefinition definition,
      MutableCaseContext context,
      DecompositionStrategy<JsonNode> strategy,
      AgentGoal goal,
      io.casehub.engine.planning.plan.CasePlanModel casePlanModel,
      ConcurrentHashMap<String, String> scopedBindings) {

    var contextSnapshot = context.layer(ContextLayer.WORKING).asJsonNode();

    java.util.List<RetrievedExperience> experiences = java.util.List.of();
    if (cbrRetrievalServiceInstance.isPresent() && definition.getCbrConfig() != null) {
      try {
        experiences =
            cbrRetrievalServiceInstance.get().retrieve(definition, instance).experiences();
      } catch (Exception e) {
        LOG.debugf(e, "CBR retrieval for decomposition failed — proceeding without learned costs");
      }
    }

    var decompositionContext =
        new GoalDecompositionContext(
            contextSnapshot,
            0,
            List.copyOf(definition.getCapabilities()),
            definition.getPlanningConstraints(),
            definition,
            experiences);

    var compoundTask = new TaskNode.CompoundTask<JsonNode>(goal.name(), goal.name(), List.of());

    DagPlan<TaskNode.LeafTask<JsonNode>> plan;
    try {
      plan = strategy.decompose(compoundTask, decompositionContext);
    } catch (Exception e) {
      LOG.warnf(
          "Decomposition timed out or failed for goal=%s — graceful degradation", goal.name());
      return;
    }

    plan = attachYamlContingencies(plan, definition);

    var resolvedSteps = new ArrayList<ResolvedStep>();
    var skipped = new ArrayList<String>();
    for (var node : plan.nodes().values()) {
      if (!(node.task() instanceof GoalStep step)) continue;
      var bindings = definition.findBindingsByCapability(step.capabilityName());
      if (bindings.isEmpty()) {
        skipped.add(step.capabilityName());
        LOG.warnf(
            "Decomposition step references capability '%s' with no binding — skipped",
            step.capabilityName());
        continue;
      }
      if (bindings.size() > 1) {
        LOG.warnf(
            "Capability '%s' has %d bindings — using first ('%s'). "
                + "v1 limitation: one binding per capability in decomposed plans.",
            step.capabilityName(), bindings.size(), bindings.get(0).getName());
      }
      resolvedSteps.add(new ResolvedStep(node, step, bindings.get(0)));
    }

    if (resolvedSteps.isEmpty()) {
      if (definition.getPlanningConstraints() != null
          && definition.getPlanningConstraints().hasHardConstraints()) {
        var infeasibleLog = new EventLog();
        infeasibleLog.setCaseId(instance.getUuid());
        infeasibleLog.setEventType(CaseHubEventType.CONSTRAINTS_INFEASIBLE);
        infeasibleLog.setStreamType(EventStreamType.CASE);
        infeasibleLog.setTimestamp(Instant.now());
        var infeasibleMeta = OBJECT_MAPPER.createObjectNode();
        infeasibleMeta.put("goalName", goal.name());
        infeasibleMeta.put("strategyId", definition.getDecompositionStrategy());
        var pc = definition.getPlanningConstraints();
        if (pc.timeBudget() != null) {
          infeasibleMeta.put("timeBudget", pc.timeBudget().toString());
        }
        if (pc.resourceLimit() != null) {
          infeasibleMeta.put("resourceLimit", pc.resourceLimit());
        }
        if (!pc.costBudgets().isEmpty()) {
          infeasibleMeta.set("costBudgets", OBJECT_MAPPER.valueToTree(pc.costBudgets()));
        }
        infeasibleLog.setMetadata(infeasibleMeta);
        eventLogRepository.append(infeasibleLog, instance.tenancyId);
      }
      return;
    }

    var nodeList = resolvedSteps.stream().map(ResolvedStep::node).toList();
    if (!isLinearChain(nodeList)) {
      LOG.warnf(
          "Decomposition produced non-linear plan for goal=%s — v1 supports sequential only",
          goal.name());
      return;
    }

    var availableSteps = new ArrayList<ResolvedStep>();
    for (var resolved : resolvedSteps) {
      var existing = scopedBindings.putIfAbsent(resolved.binding().getName(), goal.name());
      if (existing != null && !existing.equals(goal.name())) {
        LOG.warnf(
            "Binding '%s' already scoped by goal '%s' — excluded from '%s'",
            resolved.binding().getName(), existing, goal.name());
      } else {
        availableSteps.add(resolved);
      }
    }

    if (availableSteps.isEmpty()) return;

    var compoundBuilder =
        PlanItemDefinition.Compound.builder(goal.name())
            .completion(CompletionSemantics.all())
            .dispatchMode(DispatchMode.CHOREOGRAPHED);

    for (int i = 0; i < availableSteps.size(); i++) {
      var resolved = availableSteps.get(i);
      var primitiveId = goal.name() + "-step-" + i;
      var executor = BindingExecutorResolver.resolve(resolved.binding(), definition);
      compoundBuilder.child(
          new PlanItemDefinition.Primitive(
              primitiveId, resolved.step().description(), executor, null));
      compoundBuilder.binding(resolved.binding().getName());
    }

    var compound = compoundBuilder.build();
    casePlanModel.registerDefinition(compound);

    for (var resolved : availableSteps) {
      BindingTarget target = resolved.binding().target();
      TargetType resolvedType =
          target instanceof SubCaseTarget ? TargetType.SUB_CASE : TargetType.CAPABILITY;
      String capName = target instanceof SubCaseTarget st ? st.subCase().name() : null;
      planModelStore.save(
          new PlanItemSaveRequest(
              instance.getUuid(),
              resolved.step().id(),
              resolved.binding().getName(),
              TaskStatus.PENDING,
              Instant.now(),
              resolvedType,
              null,
              instance.tenancyId,
              resolved.step().description(),
              null,
              null,
              PlanItemType.PRIMITIVE,
              null,
              null,
              null,
              false,
              null,
              null,
              null,
              capName,
              false,
              null,
              0),
          instance.tenancyId);
    }

    var eventLog = new EventLog();
    eventLog.setCaseId(instance.getUuid());
    eventLog.setEventType(CaseHubEventType.GOAL_DECOMPOSED);
    eventLog.setStreamType(EventStreamType.CASE);
    eventLog.setTimestamp(Instant.now());
    var meta = OBJECT_MAPPER.createObjectNode();
    meta.put("goalName", goal.name());
    meta.put("strategyId", definition.getDecompositionStrategy());
    meta.put("stepCount", availableSteps.size());
    if (!skipped.isEmpty()) {
      meta.set("skippedSteps", OBJECT_MAPPER.valueToTree(skipped));
    }
    eventLog.setMetadata(meta);
    eventLogRepository.append(eventLog, instance.tenancyId);
  }

  private boolean isLinearChain(List<DagNode<TaskNode.LeafTask<JsonNode>>> nodes) {
    if (nodes.size() <= 1) return true;
    long entryCount = nodes.stream().filter(n -> n.dependsOn().isEmpty()).count();
    if (entryCount != 1) return false;
    for (var node : nodes) {
      if (node.dependsOn().size() > 1) return false;
    }
    return true;
  }

  private DagPlan<TaskNode.LeafTask<JsonNode>> attachYamlContingencies(
      DagPlan<TaskNode.LeafTask<JsonNode>> plan, CaseDefinition definition) {
    var updatedNodes = new java.util.LinkedHashMap<String, DagNode<TaskNode.LeafTask<JsonNode>>>();
    boolean changed = false;

    for (var entry : plan.nodes().entrySet()) {
      DagNode<TaskNode.LeafTask<JsonNode>> node = entry.getValue();

      if (node.contingency() != null) {
        updatedNodes.put(entry.getKey(), node);
        continue;
      }

      String capabilityName = (node.task() instanceof GoalStep step) ? step.capabilityName() : null;
      if (capabilityName == null) {
        updatedNodes.put(entry.getKey(), node);
        continue;
      }

      var bindings = definition.findBindingsByCapability(capabilityName);
      if (!bindings.isEmpty()
          && bindings.get(0).getContingency() != null
          && !bindings.get(0).getContingency().isEmpty()) {
        DagPlan<TaskNode.LeafTask<JsonNode>> contingencyPlan =
            buildContingencyFromCapabilities(bindings.get(0).getContingency());
        updatedNodes.put(
            entry.getKey(),
            new DagNode<>(
                node.id(), node.task(), node.dependsOn(), node.joinType(), contingencyPlan));
        changed = true;
      } else {
        updatedNodes.put(entry.getKey(), node);
      }
    }

    return changed ? new DagPlan<>(updatedNodes) : plan;
  }

  private DagPlan<TaskNode.LeafTask<JsonNode>> buildContingencyFromCapabilities(
      java.util.List<String> capabilityNames) {
    java.util.List<TaskNode.LeafTask<JsonNode>> steps =
        capabilityNames.stream()
            .map(
                name ->
                    (TaskNode.LeafTask<JsonNode>)
                        new GoalStep(
                            java.util.UUID.randomUUID(), name, name, java.time.Instant.now()))
            .toList();
    return DagPlan.sequence(steps);
  }
}
