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
package io.casehub.engine.planning.adaptation;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.model.AdaptationConfig;
import io.casehub.api.model.CapabilityTarget;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.ExecutorRef;
import io.casehub.api.model.SubCaseTarget;
import io.casehub.api.model.TaskStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.engine.common.internal.event.CompoundCompletedEvent;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.PlanItemType;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.PlanAdaptationEvaluator;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.CompletionSemantics;
import io.casehub.engine.planning.plan.DispatchMode;
import io.casehub.engine.planning.plan.PlanItemDefinition;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.platform.api.routing.StrategyResolver;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import org.jboss.logging.Logger;

public class DefaultPlanAdaptationEvaluator implements PlanAdaptationEvaluator {

  private static final Logger LOG = Logger.getLogger(DefaultPlanAdaptationEvaluator.class);
  private static final ObjectMapper OBJECT_MAPPER = EngineMappers.defaultMapper();

  private final BlackboardRegistry registry;
  private final PlanModelStore planModelStore;
  private final EventLogRepository eventLogRepository;
  private final CaseInstanceRepository caseInstanceRepository;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final StrategyResolver strategyResolver;
  private final Optional<Object> agentMemoryRetriever;
  private final Optional<io.casehub.engine.runtime.routing.CbrRetrievalService> cbrRetrievalService;
  private final io.casehub.engine.planning.handler.CompoundCompletionEvaluator
      compoundCompletionEvaluator;
  private final Semaphore semaphore;
  private final long timeoutMs;
  // Cleaned by onCompoundCompleted and cleanLocksForCase — entries leak only if events are missed
  private final ConcurrentHashMap<String, ReentrantLock> compoundLocks = new ConcurrentHashMap<>();

  public DefaultPlanAdaptationEvaluator(
      BlackboardRegistry registry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      CaseInstanceRepository caseInstanceRepository,
      CaseDefinitionRegistry caseDefinitionRegistry,
      StrategyResolver strategyResolver,
      Optional<Object> agentMemoryRetriever,
      Optional<io.casehub.engine.runtime.routing.CbrRetrievalService> cbrRetrievalService,
      io.casehub.engine.planning.handler.CompoundCompletionEvaluator compoundCompletionEvaluator,
      int maxConcurrent,
      long timeoutMs) {
    this.registry = registry;
    this.planModelStore = planModelStore;
    this.eventLogRepository = eventLogRepository;
    this.caseInstanceRepository = caseInstanceRepository;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.strategyResolver = strategyResolver;
    this.agentMemoryRetriever = agentMemoryRetriever;
    this.cbrRetrievalService = cbrRetrievalService;
    this.compoundCompletionEvaluator = compoundCompletionEvaluator;
    this.semaphore = new Semaphore(maxConcurrent);
    this.timeoutMs = timeoutMs;
  }

  @Override
  public void evaluateAdaptation(
      UUID caseId, String tenancyId, String completedBindingName, TaskStatus completedStatus) {
    Optional<CasePlanModel> planOpt = registry.get(caseId);
    if (planOpt.isEmpty()) return;

    CasePlanModel plan = planOpt.get();

    Optional<String> parentOpt = plan.getParentOf(completedBindingName);
    if (parentOpt.isEmpty()) {
      LOG.debugf(
          "Binding '%s' is not in a decomposed compound — skipping adaptation",
          completedBindingName);
      return;
    }

    String compoundId = parentOpt.get();

    if (plan.getDefinitionStatus(compoundId).isTerminal()) {
      LOG.debugf(
          "Compound '%s' is terminal — skipping adaptation for binding '%s'",
          compoundId, completedBindingName);
      return;
    }

    java.util.Optional<CaseInstance> instanceOpt =
        caseInstanceRepository.findByUuid(caseId, tenancyId);
    if (instanceOpt.isEmpty()) {
      LOG.warnf("CaseInstance not found for caseId=%s — skipping adaptation", caseId);
      return;
    }
    CaseInstance instance = instanceOpt.get();

    CaseDefinition definition =
        caseDefinitionRegistry.getCaseDefinition(instance.getCaseMetaModel());
    AdaptationConfig config = definition.getAdaptationConfig();
    if (config == null) {
      LOG.debugf("No adaptation config for case %s — skipping", caseId);
      return;
    }

    int generationAtEvent = plan.getAdaptationGeneration(compoundId);

    boolean acquired;
    try {
      acquired = semaphore.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      LOG.warnf("Adaptation interrupted while acquiring semaphore for case %s", caseId);
      return;
    }
    if (!acquired) {
      LOG.warnf(
          "Adaptation semaphore timeout for case %s compound %s — skipping", caseId, compoundId);
      return;
    }

    try {
      ReentrantLock lock =
          compoundLocks.computeIfAbsent(caseId + ":" + compoundId, k -> new ReentrantLock());
      lock.lock();
      try {
        int currentGeneration = plan.getAdaptationGeneration(compoundId);
        if (currentGeneration != generationAtEvent) {
          LOG.debugf(
              "Adaptation generation changed (%d → %d) for compound %s — concurrent adaptation already ran",
              generationAtEvent, currentGeneration, compoundId);
          return;
        }

        performAdaptation(
            caseId,
            tenancyId,
            completedBindingName,
            completedStatus,
            compoundId,
            plan,
            instance,
            definition,
            config,
            currentGeneration);
      } finally {
        lock.unlock();
      }
    } finally {
      semaphore.release();
    }
  }

  @Override
  public String findCompoundForBinding(UUID caseId, String bindingName) {
    return registry.get(caseId).flatMap(plan -> plan.getParentOf(bindingName)).orElse(null);
  }

  private void performAdaptation(
      UUID caseId,
      String tenancyId,
      String completedBindingName,
      TaskStatus completedStatus,
      String compoundId,
      CasePlanModel plan,
      CaseInstance instance,
      CaseDefinition definition,
      AdaptationConfig config,
      int currentGeneration) {

    List<CompletedStep> completedSteps = buildCompletedSteps(plan, compoundId, definition);
    List<PlanStepDescriptor> pendingSteps =
        buildStepDescriptors(plan, compoundId, TaskStatus.PENDING, definition);
    List<PlanStepDescriptor> runningSteps =
        buildStepDescriptors(plan, compoundId, TaskStatus.RUNNING, definition);

    var currentContext =
        instance.getCaseContext() != null
            ? instance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode()
            : com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();

    var adaptationContext =
        new AdaptationContext(
            caseId,
            tenancyId,
            compoundId,
            compoundId,
            completedSteps,
            pendingSteps,
            runningSteps,
            currentContext,
            definition,
            completedStatus,
            completedBindingName,
            currentGeneration);

    AdaptationTrigger trigger = strategyResolver.resolve(AdaptationTrigger.class, config.trigger());
    AdaptationSignal signal = trigger.evaluate(adaptationContext);
    if (signal == AdaptationSignal.SKIP) {
      LOG.debugf(
          "Trigger '%s' returned SKIP for compound %s — no adaptation",
          config.trigger(), compoundId);
      return;
    }

    io.casehub.api.model.FailureCategory latestCategory =
        resolveLatestFailureCategory(instance, completedBindingName);

    int completed = completedSteps.size();
    int pending = pendingSteps.size();
    int total = completed + pending + runningSteps.size();

    var metaContext =
        new MetaReasoningContext(
            adaptationContext, currentGeneration, completed, pending, total, latestCategory);

    AdaptationMetaReasoner metaReasoner =
        strategyResolver.resolve(
            AdaptationMetaReasoner.class,
            config.effectiveMetaReasoner());
    AdaptationDecision decision =
        metaReasoner.evaluate(metaContext);

    switch (decision) {
      case AdaptationDecision.Persist p -> {
        LOG.debugf("Meta-reasoner: Persist for compound %s — %s", compoundId, p.reason());
        return;
      }
      case AdaptationDecision.Concede c -> {
        LOG.infof("Meta-reasoner: Concede for compound %s — %s", compoundId, c.reason());
        applyConcession(caseId, tenancyId, compoundId, plan, c, config);
        return;
      }
      case AdaptationDecision.Refine r -> {
        LOG.infof(
            "Meta-reasoner: Refine(%s) for compound %s — %s", r.scope(), compoundId, r.reason());
      }
    }

    AdaptationCause cause = buildCause(completedBindingName, completedStatus);

    List<io.casehub.api.spi.routing.RetrievedExperience> experiences =
        retrieveExperiences(definition, instance);

    var revisionContext =
        new RevisionContext(
            adaptationContext,
            cause,
            definition.getCapabilities() != null ? definition.getCapabilities() : List.of(),
            List.of(),
            experiences);

    AdaptationDecision.Refine refineDecision =
        (AdaptationDecision.Refine) decision;
    PlanRevisionStrategy revision =
        switch (refineDecision.scope()) {
          case LOCAL ->
              strategyResolver.resolve(
                  RepairStrategy.class,
                  config.effectiveRepair(definition));
          case COMPOUND ->
              strategyResolver.resolve(
                  OptimizationStrategy.class,
                  config.optimization());
        };

    RevisedPlan revisedPlan;
    try {
      revisedPlan = revision.revise(revisionContext);
    } catch (Exception e) {
      LOG.warnf(
          e,
          "Plan revision failed for compound %s in case %s — existing plan continues",
          compoundId,
          caseId);
      return;
    }

    if (revisedPlan == null || revisedPlan.steps().isEmpty()) {
      LOG.warnf(
          "Plan revision returned empty steps for compound %s — existing plan continues",
          compoundId);
      return;
    }

    applyRevision(
        caseId,
        tenancyId,
        compoundId,
        plan,
        definition,
        config,
        currentGeneration,
        revisedPlan,
        pendingSteps,
        runningSteps,
        completedSteps,
        refineDecision.scope(),
        revision.id());
  }

  private void applyRevision(
      UUID caseId,
      String tenancyId,
      String compoundId,
      CasePlanModel plan,
      CaseDefinition definition,
      AdaptationConfig config,
      int currentGeneration,
      RevisedPlan revisedPlan,
      List<PlanStepDescriptor> pendingSteps,
      List<PlanStepDescriptor> runningSteps,
      List<CompletedStep> completedSteps,
      RefineScope revisionScope,
      String resolvedStrategyId) {

    var obsoletedPlanItemIds = new ArrayList<String>();
    for (var pending : pendingSteps) {
      plan.getPlanItemByBindingName(pending.id())
          .ifPresent(
              item -> {
                planModelStore.updateStatus(item.id(), TaskStatus.OBSOLETE, tenancyId);
                obsoletedPlanItemIds.add(item.id());
              });
    }

    var compoundBuilder =
        PlanItemDefinition.Compound.builder(compoundId)
            .id(compoundId)
            .completion(CompletionSemantics.all())
            .dispatchMode(DispatchMode.CHOREOGRAPHED);

    for (var completed : completedSteps) {
      compoundBuilder.binding(completed.stepId());
    }
    for (var running : runningSteps) {
      compoundBuilder.binding(running.id());
    }

    var materializedIds = new ArrayList<String>();
    for (int i = 0; i < revisedPlan.steps().size(); i++) {
      var step = revisedPlan.steps().get(i);
      String resolvedBindingName = resolveBindingName(step.capabilityName(), definition);
      var primitiveId = compoundId + "-adapted-" + i;
      compoundBuilder.child(
          new PlanItemDefinition.Primitive(
              primitiveId, step.description(), ExecutorRef.of(step.capabilityName(), null), null));
      compoundBuilder.binding(resolvedBindingName);
      materializedIds.add(step.id());
    }

    int newGeneration = currentGeneration + 1;
    var newCompound = compoundBuilder.build();
    plan.replaceCompound(compoundId, newCompound, newGeneration);

    for (int i = 0; i < revisedPlan.steps().size(); i++) {
      var step = revisedPlan.steps().get(i);
      String resolvedBindingName = resolveBindingName(step.capabilityName(), definition);
      TargetType resolvedType = TargetType.CAPABILITY;
      String capName = null;
      if (definition.getBindings() != null) {
        for (var b : definition.getBindings()) {
          if (resolvedBindingName.equals(b.getName()) && b.target() instanceof SubCaseTarget st) {
            resolvedType = TargetType.SUB_CASE;
            capName = st.subCase().name();
            break;
          }
        }
      }
      planModelStore.save(
          new PlanItemSaveRequest(
              caseId,
              step.id(),
              resolvedBindingName,
              TaskStatus.PENDING,
              Instant.now(),
              resolvedType,
              null,
              tenancyId,
              step.description(),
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
          tenancyId);
    }

    writeEventLog(
        caseId,
        tenancyId,
        compoundId,
        config,
        revisedPlan,
        pendingSteps.size(),
        obsoletedPlanItemIds,
        materializedIds,
        newGeneration,
        revisionScope,
        resolvedStrategyId);
  }

  private AdaptationCause buildCause(String bindingName, TaskStatus status) {
    if (status == TaskStatus.COMPLETED) {
      return new AdaptationCause.StepCompleted(bindingName, bindingName, Map.of());
    } else {
      return new AdaptationCause.StepFailed(bindingName, status.name());
    }
  }

  private io.casehub.api.model.FailureCategory resolveLatestFailureCategory(
      CaseInstance instance, String bindingName) {
    com.fasterxml.jackson.databind.JsonNode working =
        instance.getCaseContext() != null
            ? instance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode()
            : null;
    if (working == null || !working.has("_diagnostics")) {
      return null;
    }
    com.fasterxml.jackson.databind.JsonNode diag = working.get("_diagnostics");
    if (!diag.has(bindingName)) {
      return null;
    }
    com.fasterxml.jackson.databind.JsonNode binding = diag.get(bindingName);
    if (!binding.has("latestDiagnosis")) {
      return null;
    }
    com.fasterxml.jackson.databind.JsonNode latest = binding.get("latestDiagnosis");
    if (!latest.has("category")) {
      return null;
    }
    String category = latest.get("category").asText();
    String reason = latest.has("reason") ? latest.get("reason").asText() : "";
    return switch (category) {
      case "transient" -> new io.casehub.api.model.FailureCategory.Transient(reason);
      case "knowledge" -> {
        String missing =
            latest.has("missingContext") ? latest.get("missingContext").asText() : null;
        yield new io.casehub.api.model.FailureCategory.Knowledge(reason, missing);
      }
      case "infeasible" -> new io.casehub.api.model.FailureCategory.Infeasible(reason);
      default -> null;
    };
  }

  private void applyConcession(
      UUID caseId,
      String tenancyId,
      String compoundId,
      CasePlanModel plan,
      AdaptationDecision.Concede decision,
      AdaptationConfig config) {
    var eventLog = new EventLog();
    eventLog.setCaseId(caseId);
    eventLog.setEventType(CaseHubEventType.PLAN_CONCEDED);
    eventLog.setStreamType(io.casehub.api.model.event.EventStreamType.CASE);
    eventLog.setTimestamp(Instant.now());
    var meta = OBJECT_MAPPER.createObjectNode();
    meta.put("compoundId", compoundId);
    meta.put("reason", decision.reason());
    meta.put("adaptationCount", plan.getAdaptationGeneration(compoundId));
    meta.put("triggerStrategy", config.trigger());
    meta.put("metaReasoner", config.effectiveMetaReasoner());
    eventLog.setMetadata(meta);
    eventLogRepository.append(eventLog, tenancyId);

    if (compoundCompletionEvaluator != null) {
      compoundCompletionEvaluator.terminateCompound(
          caseId, tenancyId, plan, compoundId, TaskStatus.FAULTED);
    }
  }

  private List<CompletedStep> buildCompletedSteps(
      CasePlanModel plan, String compoundId, CaseDefinition definition) {
    var steps = new ArrayList<CompletedStep>();
    PlanItemDefinition def = plan.getDefinition(compoundId);
    if (!(def instanceof PlanItemDefinition.Compound compound)) return steps;

    for (String bindingName : compound.scopedBindings().keySet()) {
      plan.findPlanItemByBindingName(bindingName)
          .ifPresent(
              item -> {
                if (item.getStatus() == TaskStatus.COMPLETED) {
                  String capabilityName = resolveCapabilityName(bindingName, definition);
                  steps.add(
                      new CompletedStep(
                          bindingName,
                          capabilityName,
                          item.getDescription() != null ? item.getDescription() : bindingName,
                          Map.of(),
                          Instant.now()));
                }
              });
    }
    return steps;
  }

  private List<PlanStepDescriptor> buildStepDescriptors(
      CasePlanModel plan, String compoundId, TaskStatus filterStatus, CaseDefinition definition) {
    var steps = new ArrayList<PlanStepDescriptor>();
    PlanItemDefinition def = plan.getDefinition(compoundId);
    if (!(def instanceof PlanItemDefinition.Compound compound)) return steps;

    for (String bindingName : compound.scopedBindings().keySet()) {
      plan.findPlanItemByBindingName(bindingName)
          .ifPresent(
              item -> {
                if (item.getStatus() == filterStatus) {
                  String capabilityName = resolveCapabilityName(bindingName, definition);
                  steps.add(
                      new PlanStepDescriptor(
                          bindingName,
                          item.getDescription() != null ? item.getDescription() : bindingName,
                          capabilityName));
                }
              });
    }
    return steps;
  }

  private static String resolveCapabilityName(String bindingName, CaseDefinition definition) {
    if (definition.getBindings() == null) {
      return bindingName;
    }
    for (var b : definition.getBindings()) {
      if (b.getName().equals(bindingName) && b.target() instanceof CapabilityTarget ct) {
        return ct.capability().name();
      }
    }
    return bindingName;
  }

  private static String resolveBindingName(String capabilityName, CaseDefinition definition) {
    var bindings = definition.findBindingsByCapability(capabilityName);
    return bindings.isEmpty() ? capabilityName : bindings.get(0).getName();
  }

  private void writeEventLog(
      UUID caseId,
      String tenancyId,
      String compoundId,
      AdaptationConfig config,
      RevisedPlan revisedPlan,
      int previousStepCount,
      List<String> obsoletedPlanItemIds,
      List<String> materializedIds,
      int newGeneration,
      RefineScope revisionScope,
      String resolvedStrategyId) {
    var eventLog = new EventLog();
    eventLog.setCaseId(caseId);
    eventLog.setEventType(CaseHubEventType.PLAN_ADAPTED);
    eventLog.setStreamType(EventStreamType.CASE);
    eventLog.setTimestamp(Instant.now());

    var meta = OBJECT_MAPPER.createObjectNode();
    meta.put("goalName", compoundId);
    meta.put("compoundId", compoundId);
    meta.put("triggerStrategy", config.trigger());
    meta.put("revisionStrategy", config.optimization());
    meta.put("revisionScope", revisionScope.name());
    meta.put("resolvedStrategy", resolvedStrategyId);
    meta.put("previousStepCount", previousStepCount);
    meta.put("newStepCount", revisedPlan.steps().size());
    meta.set("obsoletedSteps", OBJECT_MAPPER.valueToTree(obsoletedPlanItemIds));
    meta.set("materializedSteps", OBJECT_MAPPER.valueToTree(materializedIds));
    meta.put("adaptationGeneration", newGeneration);
    if (revisedPlan.rationale() != null) {
      meta.put("rationale", revisedPlan.rationale());
    }
    eventLog.setMetadata(meta);

    eventLogRepository.append(eventLog, tenancyId);
  }

  private List<io.casehub.api.spi.routing.RetrievedExperience> retrieveExperiences(
      CaseDefinition definition, CaseInstance instance) {
    if (!cbrRetrievalService.isPresent()) {
      return List.of();
    }
    if (definition.getCbrConfig() == null) {
      return List.of();
    }
    try {
      return cbrRetrievalService.get().retrieve(definition, instance).experiences();
    } catch (Exception e) {
      LOG.debugf(e, "CBR retrieval failed during adaptation — continuing without experiences");
      return List.of();
    }
  }

  public void onCompoundCompleted(CompoundCompletedEvent event) {
    String key = event.caseId() + ":" + event.compoundId();
    compoundLocks.remove(key);
  }

  public void cleanLocksForCase(UUID caseId) {
    compoundLocks.keySet().removeIf(k -> k.startsWith(caseId + ":"));
  }
}
