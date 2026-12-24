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
package io.casehub.engine.runtime.engine.handler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.context.CaseContext;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.context.PropagationContext;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.engine.LoopControl;
import io.casehub.api.engine.PlanExecutionContext;
import io.casehub.api.engine.routing.HumanTaskCandidates;
import io.casehub.api.engine.routing.HumanTaskRoutingContext;
import io.casehub.api.engine.routing.HumanTaskRoutingResult;
import io.casehub.api.engine.routing.HumanTaskRoutingStrategy;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CapabilityTarget;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.ContextChangeTrigger;
import io.casehub.api.model.ExtensionTarget;
import io.casehub.api.model.Goal;
import io.casehub.api.model.ProvisionContext;
import io.casehub.api.model.SubCaseTarget;
import io.casehub.api.model.WorkRequest;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.model.event.ExecutionOrigin;
import io.casehub.api.spi.ProvisioningException;
import io.casehub.api.spi.WorkerContextProvider;
import io.casehub.api.spi.WorkerProvisioner;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.api.spi.routing.AgentCandidate;
import io.casehub.api.spi.routing.AgentRoutingContext;
import io.casehub.api.spi.routing.AgentRoutingStrategy;
import io.casehub.api.spi.routing.CandidateSetContext;
import io.casehub.api.spi.routing.CandidateSetSpec;
import io.casehub.api.spi.routing.CandidateSetStrategy;
import io.casehub.api.spi.routing.CbrRetrievalResult;
import io.casehub.api.spi.routing.RetrievedExperience;
import io.casehub.api.spi.routing.RoutingResult;
import io.casehub.api.spi.routing.RoutingSelection;
import io.casehub.eidos.api.CapabilityHealth;
import io.casehub.engine.common.internal.context.BridgeResolver;
import io.casehub.engine.common.internal.event.AgentRoutingEscalationEvent;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.event.GoalReachedEvent;
import io.casehub.engine.common.internal.event.OutcomeDisposition;
import io.casehub.engine.common.internal.event.SubCaseScheduleEvent;
import io.casehub.engine.common.internal.event.WorkerOutcomeResolvedEvent;
import io.casehub.engine.common.internal.event.WorkerScheduleEvent;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseMetaModel;
import io.casehub.engine.common.internal.routing.SyntheticAgentTaskWorker;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.internal.worker.scope.ScopedWorkerRegistry;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.event.CaseContextUpdatedEvent;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.engine.common.spi.event.SelectionContext;
import io.casehub.engine.common.spi.scheduler.WorkerExecutionManager;
import io.casehub.engine.runtime.acl.WorkerGrantOrchestrator;
import io.casehub.engine.runtime.engine.CaseEvaluationSerializer;
import io.casehub.engine.runtime.engine.QuiescenceTracker;
import io.casehub.engine.runtime.engine.SignalSettlementTracker;
import io.casehub.engine.runtime.improvement.EvolutionTicker;
import io.casehub.engine.runtime.routing.AgentCandidateFactory;
import io.casehub.engine.runtime.routing.CbrRetrievalService;
import io.casehub.engine.runtime.routing.SelectionContextStore;
import io.casehub.ledger.api.spi.LedgerTraceIdProvider;
import io.casehub.platform.api.expression.ExpressionEvaluator;
import io.casehub.platform.api.routing.StrategyResolver;
import io.casehub.worker.api.Capability;
import io.casehub.worker.api.Worker;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import org.jboss.logging.Logger;

public class CaseContextChangedEventHandler {

  private static final Logger LOG = Logger.getLogger(CaseContextChangedEventHandler.class);
  private static final ObjectMapper MAPPER = EngineMappers.defaultMapper();
  private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

  private final EventDispatcher eventDispatcher;
  private final JQEvaluator jqEvaluator;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final ExpressionEngineRegistry expressionEngineRegistry;
  private final LoopControl loopControl;
  private final StrategyResolver strategyResolver;
  private final AgentCandidateFactory agentCandidateFactory;
  private final WorkerExecutionManager executionManager;
  private final CapabilityHealth capabilityHealth;
  private final WorkerContextProvider workerContextProvider;
  private final WorkerProvisioner workerProvisioner;
  private final Consumer<CaseLifecycleEvent> lifecycleEventConsumer;
  private final LedgerTraceIdProvider traceIdProvider;
  private final CbrRetrievalService cbrRetrievalService;
  private final BridgeResolver bridgeResolver;
  private final SignalSettlementTracker settlementTracker;
  private final WorkerGrantOrchestrator workerGrantOrchestrator;
  private final ExecutorService virtualThreads;
  private final CaseEvaluationSerializer evaluationSerializer;
  private final QuiescenceTracker quiescenceTracker;
  private final ScopedWorkerRegistry scopedWorkerRegistry;
  private final SelectionContextStore selectionContextStore;
  private final io.casehub.api.spi.DispatchBudget dispatchBudget;
  private final PlanModelStore planModelStore;
  private final Consumer<CaseContextUpdatedEvent> caseContextUpdatedEventConsumer;
  private final Optional<io.casehub.engine.common.spi.JudgmentScheduler> judgmentScheduler;
  private final io.casehub.engine.common.internal.observation.ObservationRegistry
      observationRegistry;
  private final io.casehub.engine.common.internal.observation.ContextHistoryBuffer
      contextHistoryBuffer;
  private final io.casehub.engine.common.internal.signal.SignalRegistry signalRegistry;
  private final io.casehub.engine.common.internal.observation.RuleRegistry ruleRegistry;
  private final io.casehub.engine.common.internal.convergence.ActivityTracker activityTracker;
  private final io.casehub.engine.runtime.convergence.ConvergenceDetector convergenceDetector;
  private final io.casehub.engine.runtime.convergence.BudgetEnforcer budgetEnforcer;
  private final java.util.Optional<io.casehub.engine.runtime.stigmergy.StigmergyCoordinator>
      stigmergyCoordinator;
  private final java.util.Optional<io.casehub.engine.runtime.stigmergy.RoleTracker>
      roleTrackerInstance;
  private final java.util.Optional<io.casehub.engine.runtime.stigmergy.TeamDetector>
      teamDetectorInstance;
  private final java.util.Optional<io.casehub.engine.runtime.stigmergy.SwarmProgressTracker>
      swarmProgressTrackerInstance;
  private final java.util.Optional<io.casehub.engine.runtime.stigmergy.SwarmProvisioner>
      swarmProvisionerInstance;
  private final EvolutionTicker evolutionTicker;
  private final io.casehub.engine.runtime.improvement.EvolutionTimerBackstop evolutionTimerBackstop;

  public CaseContextChangedEventHandler(
      EventDispatcher eventDispatcher,
      JQEvaluator jqEvaluator,
      CaseDefinitionRegistry caseDefinitionRegistry,
      ExpressionEngineRegistry expressionEngineRegistry,
      LoopControl loopControl,
      StrategyResolver strategyResolver,
      AgentCandidateFactory agentCandidateFactory,
      WorkerExecutionManager executionManager,
      CapabilityHealth capabilityHealth,
      WorkerContextProvider workerContextProvider,
      WorkerProvisioner workerProvisioner,
      Consumer<CaseLifecycleEvent> lifecycleEventConsumer,
      LedgerTraceIdProvider traceIdProvider,
      CbrRetrievalService cbrRetrievalService,
      BridgeResolver bridgeResolver,
      SignalSettlementTracker settlementTracker,
      WorkerGrantOrchestrator workerGrantOrchestrator,
      ExecutorService virtualThreads,
      CaseEvaluationSerializer evaluationSerializer,
      QuiescenceTracker quiescenceTracker,
      ScopedWorkerRegistry scopedWorkerRegistry,
      SelectionContextStore selectionContextStore,
      io.casehub.api.spi.DispatchBudget dispatchBudget,
      PlanModelStore planModelStore,
      Consumer<CaseContextUpdatedEvent> caseContextUpdatedEventConsumer,
      Optional<io.casehub.engine.common.spi.JudgmentScheduler> judgmentScheduler,
      io.casehub.engine.common.internal.observation.ObservationRegistry observationRegistry,
      io.casehub.engine.common.internal.observation.ContextHistoryBuffer contextHistoryBuffer,
      io.casehub.engine.common.internal.signal.SignalRegistry signalRegistry,
      io.casehub.engine.common.internal.observation.RuleRegistry ruleRegistry,
      io.casehub.engine.common.internal.convergence.ActivityTracker activityTracker,
      io.casehub.engine.runtime.convergence.ConvergenceDetector convergenceDetector,
      io.casehub.engine.runtime.convergence.BudgetEnforcer budgetEnforcer,
      java.util.Optional<io.casehub.engine.runtime.stigmergy.StigmergyCoordinator>
          stigmergyCoordinator,
      java.util.Optional<io.casehub.engine.runtime.stigmergy.RoleTracker> roleTrackerInstance,
      java.util.Optional<io.casehub.engine.runtime.stigmergy.TeamDetector> teamDetectorInstance,
      java.util.Optional<io.casehub.engine.runtime.stigmergy.SwarmProgressTracker>
          swarmProgressTrackerInstance,
      java.util.Optional<io.casehub.engine.runtime.stigmergy.SwarmProvisioner>
          swarmProvisionerInstance,
      EvolutionTicker evolutionTicker,
      io.casehub.engine.runtime.improvement.EvolutionTimerBackstop evolutionTimerBackstop) {
    this.eventDispatcher = eventDispatcher;
    this.jqEvaluator = jqEvaluator;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.expressionEngineRegistry = expressionEngineRegistry;
    this.loopControl = loopControl;
    this.strategyResolver = strategyResolver;
    this.agentCandidateFactory = agentCandidateFactory;
    this.executionManager = executionManager;
    this.capabilityHealth = capabilityHealth;
    this.workerContextProvider = workerContextProvider;
    this.workerProvisioner = workerProvisioner;
    this.lifecycleEventConsumer = lifecycleEventConsumer;
    this.traceIdProvider = traceIdProvider;
    this.cbrRetrievalService = cbrRetrievalService;
    this.bridgeResolver = bridgeResolver;
    this.settlementTracker = settlementTracker;
    this.workerGrantOrchestrator = workerGrantOrchestrator;
    this.virtualThreads = virtualThreads;
    this.evaluationSerializer = evaluationSerializer;
    this.quiescenceTracker = quiescenceTracker;
    this.scopedWorkerRegistry = scopedWorkerRegistry;
    this.selectionContextStore = selectionContextStore;
    this.dispatchBudget = dispatchBudget;
    this.planModelStore = planModelStore;
    this.caseContextUpdatedEventConsumer = caseContextUpdatedEventConsumer;
    this.judgmentScheduler = judgmentScheduler;
    this.observationRegistry = observationRegistry;
    this.contextHistoryBuffer = contextHistoryBuffer;
    this.signalRegistry = signalRegistry;
    this.ruleRegistry = ruleRegistry;
    this.activityTracker = activityTracker;
    this.convergenceDetector = convergenceDetector;
    this.budgetEnforcer = budgetEnforcer;
    this.stigmergyCoordinator = stigmergyCoordinator;
    this.roleTrackerInstance = roleTrackerInstance;
    this.teamDetectorInstance = teamDetectorInstance;
    this.swarmProgressTrackerInstance = swarmProgressTrackerInstance;
    this.swarmProvisionerInstance = swarmProvisionerInstance;
    this.evolutionTicker = evolutionTicker;
    this.evolutionTimerBackstop = evolutionTimerBackstop;
  }

  public void handle(final CaseContextChangedEvent event) {
    final CaseInstance caseInstance = event.instance();
    final CaseStatus state = caseInstance.getState();

    if (state != CaseStatus.RUNNING && state != CaseStatus.WAITING) {
      return;
    }

    final CaseContext contextSnapshot = event.contextSnapshot();
    final String changedLayer = event.changedLayer();

    if (ContextLayer.EPISODIC.equals(changedLayer)) {
      return;
    }

    long submitStart = System.nanoTime();
    quiescenceTracker.onEvaluationStarting(caseInstance.getUuid());
    quiescenceTracker.onContextChangeConsumed(caseInstance.getUuid());
    evaluationSerializer.submit(
        new io.casehub.engine.common.internal.event.CaseMutation.Evaluation(
            caseInstance.getUuid(),
            caseInstance.tenancyId,
            ci -> {
              long waitMs = (System.nanoTime() - submitStart) / 1_000_000;
              if (waitMs > 50) {
                LOG.infof(
                    "EVAL-WAIT caseId=%s serializer-wait=%dms thread=%s",
                    caseInstance.getUuid(), waitMs, Thread.currentThread().getName());
              }
              evaluateAndDispatch(event, ci);
            },
            event.signalId()));
  }

  private void evaluateAndDispatch(
      final CaseContextChangedEvent event, final CaseInstance caseInstance) {
    final CaseContext contextSnapshot = event.contextSnapshot();
    final String changedLayer = event.changedLayer();

    final CaseMetaModel caseMetaModel = caseInstance.getCaseMetaModel();
    final CaseDefinition caseDefinition =
        caseMetaModel != null ? caseDefinitionRegistry.getCaseDefinition(caseMetaModel) : null;

    if (caseDefinition == null) {
      throw new RuntimeException("Case definition not found for caseId: " + caseInstance.getUuid());
    }

    LOG.infof("Handling CaseStateContextChangedEvent for caseId: %s", caseInstance.getUuid());

    activityTracker.recordEvaluationCycle(caseInstance.getUuid());
    activityTracker.recordContextMutation(caseInstance.getUuid(), 1);

    if (changedLayer != null) {
      caseContextUpdatedEventConsumer.accept(
          new CaseContextUpdatedEvent(
              caseInstance.getUuid(), changedLayer, caseInstance.tenancyId));
    }

    final String triggerChannelId = event.triggerChannelId();
    final String triggerCorrelationId = event.triggerCorrelationId();
    final java.util.UUID signalId = event.signalId();
    final String traceId = traceIdProvider.currentTraceId().orElse(null);

    final com.fasterxml.jackson.databind.JsonNode workingSnapshot =
        contextSnapshot.layer(io.casehub.api.context.ContextLayer.WORKING) != null
            ? contextSnapshot.layer(io.casehub.api.context.ContextLayer.WORKING).asJsonNode()
            : null;
    final java.util.Set<String> changedKeys =
        workingSnapshot != null
            ? contextHistoryBuffer.computeChangedKeys(caseInstance.getUuid(), workingSnapshot)
            : java.util.Set.of();
    final java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> changedValues =
        workingSnapshot != null
            ? contextHistoryBuffer.extractChangedValues(workingSnapshot, changedKeys)
            : java.util.Map.of();

    long evalStart = System.nanoTime();
    try {
      long stepStart = System.nanoTime();
      rules(
          caseInstance,
          contextSnapshot,
          caseDefinition,
          changedLayer,
          triggerChannelId,
          triggerCorrelationId,
          signalId,
          traceId);
      long rulesMs = (System.nanoTime() - stepStart) / 1_000_000;

      stepStart = System.nanoTime();
      goals(caseInstance, contextSnapshot, caseDefinition);
      long goalsMs = (System.nanoTime() - stepStart) / 1_000_000;

      stepStart = System.nanoTime();
      completionCheck(caseInstance, contextSnapshot, caseDefinition);
      long completionMs = (System.nanoTime() - stepStart) / 1_000_000;

      stepStart = System.nanoTime();
      observations(
          caseInstance,
          contextSnapshot,
          caseDefinition,
          changedKeys,
          changedValues,
          workingSnapshot);
      long observationsMs = (System.nanoTime() - stepStart) / 1_000_000;

      stepStart = System.nanoTime();
      localRules(caseInstance, contextSnapshot, caseDefinition, changedKeys, workingSnapshot);
      long localRulesMs = (System.nanoTime() - stepStart) / 1_000_000;

      stepStart = System.nanoTime();
      convergenceDetection(caseInstance, caseDefinition);
      long convergenceMs = (System.nanoTime() - stepStart) / 1_000_000;

      long totalMs = (System.nanoTime() - evalStart) / 1_000_000;
      if (totalMs > 50) {
        LOG.infof(
            "EVAL-TIMING caseId=%s total=%dms rules=%dms goals=%dms completion=%dms observations=%dms localRules=%dms convergence=%dms",
            caseInstance.getUuid(),
            totalMs,
            rulesMs,
            goalsMs,
            completionMs,
            observationsMs,
            localRulesMs,
            convergenceMs);
      }
    } catch (Exception t) {
      LOG.errorf(t, "Failed handling context changed for caseId: %s", caseInstance.getUuid());
    }
  }

  private void rules(
      final CaseInstance caseInstance,
      final CaseContext contextSnapshot,
      final CaseDefinition definition,
      final String changedLayer,
      final String triggerChannelId,
      final String triggerCorrelationId,
      final java.util.UUID signalId,
      final String traceId) {
    final List<Binding> bindings = definition.getBindings();
    if (bindings == null || bindings.isEmpty()) {
      return;
    }

    final List<Worker> workers = definition.getWorkers();
    final List<Binding> eligible = new ArrayList<>();
    for (final Binding binding : bindings) {
      if (!(binding.getOn() instanceof ContextChangeTrigger cct)) {
        continue;
      }
      try {
        final String listenLayer = cct.getListenLayer();
        if (listenLayer != null && !listenLayer.equals(changedLayer)) {
          continue;
        }
        if (!expressionEngineRegistry.evaluate(cct.getFilter(), contextSnapshot)) {
          continue;
        }
        if (binding.getWhen() != null
            && !expressionEngineRegistry.evaluate(binding.getWhen(), contextSnapshot)) {
          continue;
        }
        eligible.add(binding);
      } catch (Exception e) {
        var filterExpr = cct.getFilter();
        LOG.warnf(
            e,
            "Binding '%s' skipped — %s expression '%s' failed",
            binding.getName(),
            filterExpr != null ? filterExpr.type() : "unknown",
            filterExpr != null ? filterExpr.expression() : "n/a");
      }
    }

    CbrRetrievalResult cbrResult = cbrRetrievalService.retrieve(definition, caseInstance);
    List<RetrievedExperience> experiences = cbrResult.experiences();
    if (cbrResult.ensemble() != null
        && caseInstance.getCaseContext()
            instanceof io.casehub.api.context.MutableCaseContext mctx) {
      var layer =
          (io.casehub.engine.runtime.context.WritableLayerImpl)
              mctx.writableLayer(ContextLayer.WORKING);
      layer.engineSet("cbrEnsemble", MAPPER.convertValue(cbrResult.ensemble(), MAP_TYPE));
    }

    final PlanExecutionContext planCtx =
        new PlanExecutionContext(
            caseInstance.getUuid(),
            definition,
            caseInstance.getCaseContext(),
            caseInstance.getState(),
            caseInstance.tenancyId,
            experiences,
            ExecutionOrigin.BINDING_DISPATCH,
            (io.casehub.api.model.RetryState) null);

    List<Binding> selected = loopControl.select(planCtx, eligible);
    selected = applyDispatchBudget(caseInstance, definition, selected);
    if (selected.isEmpty()) {
      return;
    }

    final com.fasterxml.jackson.databind.JsonNode activationSnapshot =
        changedLayer != null && contextSnapshot.layer(changedLayer) != null
            ? contextSnapshot.layer(changedLayer).asJsonNode()
            : null;

    if (selected.size() == 1) {
      Binding b = selected.get(0);
      java.util.UUID effectiveSignalId =
          b.getOn() instanceof io.casehub.api.model.ScopeActivatedTrigger ? null : signalId;
      publishByTarget(
          caseInstance,
          definition,
          workers,
          b,
          triggerChannelId,
          triggerCorrelationId,
          effectiveSignalId,
          experiences,
          traceId,
          activationSnapshot,
          planCtx);
    } else {
      @SuppressWarnings("unchecked")
      java.util.concurrent.CompletableFuture<Void>[] futures =
          selected.stream()
              .map(
                  b -> {
                    java.util.UUID effectiveSignalId =
                        b.getOn() instanceof io.casehub.api.model.ScopeActivatedTrigger
                            ? null
                            : signalId;
                    return java.util.concurrent.CompletableFuture.runAsync(
                        () ->
                            publishByTarget(
                                caseInstance,
                                definition,
                                workers,
                                b,
                                triggerChannelId,
                                triggerCorrelationId,
                                effectiveSignalId,
                                experiences,
                                traceId,
                                activationSnapshot,
                                planCtx),
                        virtualThreads);
                  })
              .toArray(java.util.concurrent.CompletableFuture[]::new);
      java.util.concurrent.CompletableFuture.allOf(futures).join();
    }
  }

  private List<Binding> applyDispatchBudget(
      CaseInstance caseInstance, CaseDefinition definition, List<Binding> selected) {
    if (selected.isEmpty()) {
      return selected;
    }

    int caseBudget = Integer.MAX_VALUE;
    if (definition.getMaxConcurrentDispatches() != null) {
      long active =
          planModelStore.findByCaseId(caseInstance.getUuid(), caseInstance.tenancyId).stream()
              .filter(
                  pi -> {
                    var s = pi.status();
                    return s == TaskStatus.RUNNING
                        || s == TaskStatus.DISPATCHING
                        || s == TaskStatus.DELEGATED;
                  })
              .count();
      caseBudget = definition.getMaxConcurrentDispatches() - (int) active;
      if (caseBudget <= 0) {
        return List.of();
      }
    }

    int externalBudget =
        dispatchBudget.availableCapacity(
            new io.casehub.api.spi.DispatchBudgetQuery(
                caseInstance.getUuid(), caseInstance.tenancyId));

    int admitted = Math.min(selected.size(), Math.min(caseBudget, externalBudget));
    return admitted >= selected.size()
        ? selected
        : new java.util.ArrayList<>(selected.subList(0, admitted));
  }

  private void goals(
      final CaseInstance caseInstance,
      final CaseContext contextSnapshot,
      final CaseDefinition definition) {
    final List<Goal> goals = definition.getGoals();
    if (goals == null || goals.isEmpty()) {
      return;
    }

    final List<Goal> reachedGoals = new java.util.ArrayList<>();
    for (final Goal goal : goals) {
      if (caseInstance.getReachedGoalNames().contains(goal.getName())) {
        continue;
      }
      if (expressionEngineRegistry.evaluate(goal.getCondition(), contextSnapshot)) {
        LOG.infof("Goal '%s' REACHED!", goal.getName());
        reachedGoals.add(goal);
      }
    }

    if (!reachedGoals.isEmpty()) {
      for (Goal g : reachedGoals) {
        caseInstance.addReachedGoalName(g.getName());
      }
      eventDispatcher.dispatch(new GoalReachedEvent(caseInstance, reachedGoals));
    }
  }

  private void publishByTarget(
      final CaseInstance caseInstance,
      final CaseDefinition caseDefinition,
      final List<Worker> workers,
      final Binding binding,
      final String triggerChannelId,
      final String triggerCorrelationId,
      final UUID signalId,
      final List<RetrievedExperience> experiences,
      final String traceId,
      JsonNode activationSnapshot,
      final PlanExecutionContext planCtx) {
    if (binding.getContextWrite() != null && !binding.getContextWrite().isEmpty()) {
      binding
          .getContextWrite()
          .forEach((key, value) -> caseInstance.getCaseContext().set(key, value));
    }
    switch (binding.target()) {
      case CapabilityTarget ct ->
          publishWorkerSchedule(
              caseInstance,
              caseDefinition,
              workers,
              binding,
              ct.capability(),
              triggerChannelId,
              triggerCorrelationId,
              signalId,
              experiences,
              traceId,
              activationSnapshot);
      case SubCaseTarget st ->
          publishSubCaseSchedule(caseInstance, st.subCase(), binding.getName());
      case io.casehub.api.model.JudgmentTarget jt ->
          publishJudgmentSchedule(caseInstance, caseDefinition, binding, jt, experiences, planCtx);
      case io.casehub.api.model.SignalTarget st ->
          eventDispatcher.dispatch(
              new io.casehub.engine.common.internal.event.ContextSignalEvent(
                  caseInstance, binding.getName(), st.payload()));
      case ExtensionTarget et ->
          LOG.warnf(
              "No handler for ExtensionTarget %s on binding '%s'",
              et.getClass().getName(), binding.getName());
      case io.casehub.api.model.HumanTaskTarget ignored ->
          LOG.warnf(
              "Deprecated HumanTaskTarget on binding '%s' — use JudgmentTarget", binding.getName());
      case io.casehub.api.model.AgentTaskTarget at -> {
        Worker syntheticWorker = SyntheticAgentTaskWorker.create(binding.getName(), at);
        List<Worker> defWorkers = caseDefinition.getWorkers();
        synchronized (defWorkers) {
          if (defWorkers.stream().noneMatch(w -> w.name().equals(syntheticWorker.name()))) {
            defWorkers.add(syntheticWorker);
          }
        }
        scheduleWorker(
            caseInstance,
            defWorkers,
            binding,
            Capability.of(at.capability(), ".", "."),
            syntheticWorker.name(),
            signalId,
            experiences,
            activationSnapshot);
      }
    }
  }

  private void publishWorkerSchedule(
      final CaseInstance caseInstance,
      final CaseDefinition caseDefinition,
      final List<Worker> workers,
      final Binding binding,
      final Capability capability,
      final String triggerChannelId,
      final String triggerCorrelationId,
      final UUID signalId,
      final List<RetrievedExperience> experiences,
      final String traceId,
      JsonNode activationSnapshot) {
    if (binding.lifecycleScope() != io.casehub.api.model.LifecycleScope.BINDING) {
      var existing = scopedWorkerRegistry.get(caseInstance.getUuid(), binding.getName());
      if (existing.isPresent()) {
        routeToExistingSession(existing.get(), caseInstance);
        return;
      }
    }

    if (workers == null || workers.isEmpty()) {
      LOG.warnf("No workers defined; cannot schedule capability '%s'", capability.name());
      tryProvision(
          caseInstance,
          capability,
          binding.getName(),
          triggerChannelId,
          triggerCorrelationId,
          binding.getInputProjectionOverride(),
          traceId);
      return;
    }

    List<AgentCandidate> candidates =
        agentCandidateFactory.buildCandidates(
            caseInstance, caseDefinition, workers, capability, executionManager, capabilityHealth);

    if (candidates.isEmpty()) {
      LOG.warnf(
          "No eligible workers for capability '%s' (binding '%s') — all unavailable or no match",
          capability.name(), binding.getName());
      tryProvision(
          caseInstance,
          capability,
          binding.getName(),
          triggerChannelId,
          triggerCorrelationId,
          binding.getInputProjectionOverride(),
          traceId);
      return;
    }

    final JsonNode outcomeNode =
        caseInstance
            .getCaseContext()
            .layer(ContextLayer.WORKING)
            .asJsonNode()
            .path("_diagnostics")
            .path(binding.getName());
    if (outcomeNode.has("transientExcluded") && outcomeNode.has("excludedAgents")) {
      java.util.Set<String> transientSet =
          java.util.stream.StreamSupport.stream(
                  outcomeNode.get("transientExcluded").spliterator(), false)
              .map(JsonNode::asText)
              .collect(java.util.stream.Collectors.toSet());
      if (!transientSet.isEmpty()) {
        java.util.Set<String> permanentOnly =
            java.util.stream.StreamSupport.stream(
                    outcomeNode.get("excludedAgents").spliterator(), false)
                .map(JsonNode::asText)
                .filter(a -> !transientSet.contains(a))
                .collect(java.util.stream.Collectors.toSet());
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> diagnostics =
            (java.util.Map<String, Object>) caseInstance.getCaseContext().get("_diagnostics");
        if (diagnostics != null) {
          @SuppressWarnings("unchecked")
          java.util.Map<String, Object> bindingDiag =
              (java.util.Map<String, Object>) diagnostics.get(binding.getName());
          if (bindingDiag != null) {
            bindingDiag.put("excludedAgents", new java.util.ArrayList<>(permanentOnly));
            bindingDiag.remove("transientExcluded");
          }
        }
        LOG.debugf(
            "Cleared %d transient exclusions for binding '%s': %s",
            transientSet.size(), binding.getName(), transientSet);
      }
    }
    if (outcomeNode.has("excludedAgents")) {
      final java.util.Set<String> excluded =
          java.util.stream.StreamSupport.stream(
                  outcomeNode.get("excludedAgents").spliterator(), false)
              .map(JsonNode::asText)
              .collect(java.util.stream.Collectors.toSet());
      candidates = candidates.stream().filter(c -> !excluded.contains(c.workerId())).toList();
      if (!excluded.isEmpty()) {
        LOG.debugf(
            "Filtered %d excluded agents for binding '%s': %s",
            excluded.size(), binding.getName(), excluded);
      }
      if (candidates.isEmpty()) {
        LOG.warnf(
            "All candidates excluded for capability '%s' binding '%s' — auto-exhausting",
            capability.name(), binding.getName());
        handleAllCandidatesExhausted(caseInstance, binding.getName(), capability.name());
        return;
      }
    }

    final AgentRoutingContext ctx =
        new AgentRoutingContext(
            caseInstance.getUuid(),
            capability.name(),
            caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode(),
            caseInstance.tenancyId,
            experiences,
            null,
            null);

    final AgentRoutingStrategy routingStrategy =
        strategyResolver.resolve(AgentRoutingStrategy.class, caseDefinition.getAgentRouting());
    final RoutingResult assignment = routingStrategy.select(ctx, candidates);

    switch (assignment) {
      case RoutingResult.Selected s -> {
        final var a = s.single();
        LOG.infof(
            "Agent selected: worker='%s' capability='%s' binding='%s' rationale='%s'",
            a.executorId(), capability.name(), binding.getName(), a.reason());
        if (s.selectionContext() != null) {
          RoutingSelection rs = s.selectionContext();
          selectionContextStore.store(
              caseInstance.getUuid(),
              a.executorId(),
              new SelectionContext(
                  rs.strategyId(),
                  new SelectionContext.SelectedCandidate(
                      rs.selected().workerId(),
                      rs.selected().score(),
                      rs.selected().phase(),
                      rs.selected().reason()),
                  rs.alternatives().stream()
                      .map(
                          c ->
                              new SelectionContext.SelectedCandidate(
                                  c.workerId(), c.score(), c.phase(), c.reason()))
                      .toList()));
        }
        scheduleWorker(
            caseInstance,
            workers,
            binding,
            capability,
            a.executorId(),
            signalId,
            experiences,
            activationSnapshot);
      }
      case RoutingResult.Unresolvable u -> {
        LOG.warnf(
            "AgentRoutingStrategy: no qualified agent for capability '%s' binding '%s'",
            capability.name(), binding.getName());
        tryProvision(
            caseInstance,
            capability,
            binding.getName(),
            triggerChannelId,
            triggerCorrelationId,
            binding.getInputProjectionOverride(),
            traceId);
      }
      case RoutingResult.Escalated e -> handleEscalation(caseInstance, e, binding);
    }
  }

  private void routeToExistingSession(
      io.casehub.engine.common.internal.worker.scope.ScopedWorkerSession session,
      CaseInstance caseInstance) {
    if (session
        instanceof
        io.casehub.engine.common.internal.worker.scope.ScopedWorkerSession.Persistent p) {
      JsonNode snapshot = caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode();
      p.mailbox()
          .offer(
              new io.casehub.engine.common.internal.worker.scope.ContextEvent(snapshot, Map.of()));
      LOG.debugf(
          "Routed context event to persistent session for binding '%s' case %s",
          session.bindingName(), caseInstance.getUuid());
    }
  }

  @SuppressWarnings("unchecked")
  private void handleAllCandidatesExhausted(
      final CaseInstance caseInstance, final String bindingName, final String capabilityName) {
    final Map<String, Object> existingOutcomes =
        (Map<String, Object>) caseInstance.getCaseContext().get("_diagnostics");
    if (existingOutcomes != null) {
      final ObjectNode outcomesRoot = MAPPER.valueToTree(existingOutcomes).deepCopy();
      if (outcomesRoot.has(bindingName)) {
        ((ObjectNode) outcomesRoot.get(bindingName)).put("status", "REROUTES_EXHAUSTED");
        final Map<String, Object> outcomesMap = MAPPER.convertValue(outcomesRoot, MAP_TYPE);
        caseInstance.getCaseContext().set("_diagnostics", outcomesMap);
      }
    }
    eventDispatcher.dispatch(
        new WorkerOutcomeResolvedEvent(
            caseInstance, null, bindingName, capabilityName, OutcomeDisposition.EXHAUSTED));
  }

  private void scheduleWorker(
      final CaseInstance caseInstance,
      final List<Worker> workers,
      final Binding binding,
      final Capability capability,
      final String workerId,
      final UUID signalId,
      final List<RetrievedExperience> experiences,
      JsonNode activationSnapshot) {
    final Worker selectedWorker =
        workers.stream().filter(w -> w.name().equals(workerId)).findFirst().orElse(null);
    if (selectedWorker == null) {
      LOG.errorf(
          "Strategy selected worker '%s' but it was not found in the case definition", workerId);
      return;
    }

    LOG.debugf(
        "Scheduling worker='%s' capability='%s' binding='%s'",
        workerId, capability.name(), binding.getName());

    if (signalId != null) {
      settlementTracker.incrementExpected(signalId);
    }
    quiescenceTracker.onWorkerDispatched(caseInstance.getUuid());

    io.casehub.api.model.LifecycleScope ls = binding.lifecycleScope();
    io.casehub.api.model.ExecutionMode em = binding.executionMode();

    String credentialToken = null;
    CaseDefinition definition =
        caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
    if (definition != null) {
      String serviceAccountId = definition.getWorkerServiceAccountId(selectedWorker.name());
      boolean needsGrants = serviceAccountId != null || binding.getPermissionIntent() != null;
      if (needsGrants) {
        java.util.List<io.casehub.platform.api.acl.WorkerAction> actions =
            binding.getPermissionIntent() != null
                ? binding.getPermissionIntent()
                : java.util.List.of(io.casehub.api.acl.EngineWorkerActions.READ_CONTEXT);
        java.time.Instant deadline =
            caseInstance.getPropagationContext() != null
                ? caseInstance.getPropagationContext().getDeadline().orElse(null)
                : null;
        String caseDefId =
            definition.getNamespace() + "/" + definition.getName() + "/" + definition.getVersion();
        try {
          var credential =
              workerGrantOrchestrator.grantAndMint(
                  serviceAccountId,
                  actions,
                  caseInstance.getUuid(),
                  caseInstance.tenancyId,
                  deadline,
                  caseDefId);
          credentialToken = credential.token();
        } catch (io.casehub.platform.api.acl.WorkerAuthorizationDeniedException e) {
          LOG.warnf(
              "Worker authorization denied for binding '%s' case %s: %s",
              binding.getName(), caseInstance.getUuid(), e.reason());
          handleAllCandidatesExhausted(caseInstance, binding.getName(), capability.name());
          return;
        }
      }
    }

    eventDispatcher.dispatch(
        new WorkerScheduleEvent(
            caseInstance,
            selectedWorker,
            capability,
            binding.getName(),
            binding.getInputProjectionOverride(),
            signalId,
            ExecutionOrigin.BINDING_DISPATCH,
            experiences,
            ls != io.casehub.api.model.LifecycleScope.BINDING ? ls : null,
            em != io.casehub.api.model.ExecutionMode.TRANSIENT ? em : null,
            credentialToken,
            activationSnapshot,
            null));
  }

  private void handleEscalation(
      final CaseInstance caseInstance,
      final RoutingResult.Escalated escalation,
      final Binding binding) {
    LOG.infof(
        "Agent routing escalation: all candidates borderline for capability '%s' binding '%s'"
            + " caseId=%s — publishing escalation event",
        escalation.capabilityName(), binding.getName(), caseInstance.getUuid());

    eventDispatcher.dispatch(
        new AgentRoutingEscalationEvent(
            caseInstance.getUuid(),
            caseInstance.tenancyId,
            escalation.capabilityName(),
            binding.getName(),
            escalation.escalationReason()));
  }

  private void publishJudgmentSchedule(
      final CaseInstance caseInstance,
      final CaseDefinition caseDefinition,
      final Binding binding,
      final io.casehub.api.model.JudgmentTarget target,
      final List<RetrievedExperience> experiences,
      final PlanExecutionContext planCtx) {
    if (!judgmentScheduler.isPresent()) {
      LOG.warnf(
          "No JudgmentScheduler on classpath — skipping judgment binding '%s' caseId=%s",
          binding.getName(), caseInstance.getUuid());
      return;
    }

    Map<String, Object> inputData = Map.of();
    if (target.inputMapping() != null) {
      JsonNode caseContext =
          caseInstance
              .getCaseContext()
              .layer(io.casehub.api.context.ContextLayer.WORKING)
              .asJsonNode();
      inputData = transformAsMap(target.inputMapping(), caseContext);
    }

    java.time.Instant expiresAtDeadline = null;
    if (target.expiresIn() != null) {
      expiresAtDeadline = java.time.Instant.now().plus(target.expiresIn());
    } else if (target.expiresInExpression() != null) {
      String raw = resolveStringExpression(caseInstance, target.expiresInExpression(), "expiresIn");
      if (raw != null) {
        expiresAtDeadline = java.time.Instant.now().plus(java.time.Duration.parse(raw));
      }
    }
    if (target.expiresAtExpression() != null) {
      java.time.Instant absolute =
          expressionEngineRegistry
              .extractString(target.expiresAtExpression(), caseInstance.getCaseContext())
              .map(java.time.Instant::parse)
              .orElse(null);
      if (absolute != null) {
        expiresAtDeadline =
            expiresAtDeadline == null
                ? absolute
                : (absolute.isBefore(expiresAtDeadline) ? absolute : expiresAtDeadline);
      }
    }

    String resolutionTypeName =
        target.resolutionType() != null ? target.resolutionType().getName() : null;

    final java.time.Instant caseBudgetDeadline =
        java.util.Optional.ofNullable(caseInstance.getPropagationContext())
            .flatMap(PropagationContext::getDeadline)
            .orElse(null);
    final String resolvedTitle =
        target.titleExpression() != null
            ? resolveStringExpression(caseInstance, target.titleExpression(), "titleExpression")
            : target.title();
    final String resolvedScope =
        target.scopeExpression() != null
            ? resolveStringExpression(caseInstance, target.scopeExpression(), "scopeExpression")
            : target.scope();

    Set<String> resolvedGroups = null;
    Set<String> resolvedUsers = null;
    String payloadTypeName = null;
    Map<String, Double> candidateScores = Map.of();

    if (target.routingConfig() instanceof io.casehub.api.model.HumanRoutingConfig hrc) {
      final JsonNode caseContext =
          caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode();

      if (hrc.payloadType() != null && target.inputMapping() != null && !inputData.isEmpty()) {
        try {
          var bridge = bridgeResolver.resolveByType(hrc.payloadType());
          bridge.initialise(caseInstance.getCaseContext(), MAPPER.valueToTree(inputData));
        } catch (Exception e) {
          LOG.warnf(
              e,
              "Bridge validation failed for judgment binding '%s' caseId=%s — "
                  + "inputMapping output does not match payloadType %s. PlanItem stays PENDING.",
              binding.getName(),
              caseInstance.getUuid(),
              hrc.payloadType().getName());
          return;
        }
      }

      try {
        resolvedGroups = resolveCandidateSet(hrc.candidateGroups(), caseContext, "candidateGroups");
        resolvedUsers = resolveCandidateSet(hrc.candidateUsers(), caseContext, "candidateUsers");

        final HumanTaskRoutingStrategy humanTaskStrategy =
            strategyResolver.resolve(
                HumanTaskRoutingStrategy.class, caseDefinition.getHumanTaskRouting());
        final var routingCtx =
            new HumanTaskRoutingContext(
                caseInstance.getUuid(),
                binding.getName(),
                caseInstance.tenancyId,
                caseInstance.getCaseContext(),
                caseDefinition,
                experiences);
        final var htCandidates = HumanTaskCandidates.of(resolvedGroups, resolvedUsers);

        final HumanTaskRoutingResult routingResult =
            humanTaskStrategy.select(routingCtx, htCandidates);

        switch (routingResult) {
          case HumanTaskRoutingResult.Enriched e -> {
            resolvedGroups = e.candidateGroups();
            resolvedUsers = e.candidateUsers();
            candidateScores = e.candidateScores();
          }
          case HumanTaskRoutingResult.Unchanged u -> {}
          case HumanTaskRoutingResult.Escalated e -> {
            LOG.warnf(
                "HumanTask routing escalated for caseId=%s binding=%s: %s",
                caseInstance.getUuid(), binding.getName(), e.reason());
          }
        }
      } catch (Exception t) {
        LOG.warnf(
            t,
            "Judgment candidate resolution failed for caseId=%s binding=%s — PlanItem stays PENDING",
            caseInstance.getUuid(),
            binding.getName());
        return;
      }

      payloadTypeName = hrc.payloadType() != null ? hrc.payloadType().getName() : null;
    }

    if (!experiences.isEmpty()) {
      populateCandidates(caseInstance, binding.getName(), experiences);
    }

    judgmentScheduler
        .get()
        .schedule(
            new io.casehub.engine.common.spi.JudgmentScheduleRequest(
                caseInstance.getUuid(),
                caseInstance.tenancyId,
                binding.getName(),
                target,
                inputData,
                resolutionTypeName,
                expiresAtDeadline,
                caseBudgetDeadline,
                resolvedTitle,
                resolvedScope,
                resolvedGroups,
                resolvedUsers,
                payloadTypeName,
                experiences,
                candidateScores,
                planCtx.dispatchMetadata().get(binding.getName())));

    LOG.infof(
        "Judgment yield dispatched: caseId=%s binding=%s",
        caseInstance.getUuid(), binding.getName());
  }

  @SuppressWarnings("unchecked")
  private void populateCandidates(
      CaseInstance caseInstance, String bindingName, List<RetrievedExperience> experiences) {
    List<Map<String, Object>> summaries =
        experiences.stream()
            .map(
                exp -> {
                  var summary = new java.util.LinkedHashMap<String, Object>();
                  summary.put("caseId", exp.caseId());
                  summary.put(
                      "sourceType", exp.sourceType() != null ? exp.sourceType().name() : null);
                  summary.put("similarity", exp.similarityScore());
                  summary.put("caseType", exp.caseType());
                  summary.put("problem", exp.problem());
                  summary.put("confidence", exp.confidence());
                  summary.put(
                      "stepCount",
                      exp.documentSteps() != null
                          ? exp.documentSteps().size()
                          : (exp.planTrace() != null ? exp.planTrace().size() : 0));
                  return (Map<String, Object>) (Map<String, ?>) summary;
                })
            .toList();

    var mutableCtx = (io.casehub.api.context.MutableCaseContext) caseInstance.getCaseContext();
    var layer =
        (io.casehub.engine.runtime.context.WritableLayerImpl)
            mutableCtx.writableLayer(ContextLayer.WORKING);

    Map<String, Object> existing =
        (Map<String, Object>) caseInstance.getCaseContext().get("_candidates");
    var candidatesMap =
        existing != null
            ? new java.util.LinkedHashMap<>(existing)
            : new java.util.LinkedHashMap<String, Object>();
    candidatesMap.put(bindingName, summaries);
    layer.engineSet("_candidates", candidatesMap);

    LOG.debugf(
        "Populated %d candidates at _candidates.%s for caseId=%s",
        summaries.size(), bindingName, caseInstance.getUuid());
  }

  private Set<String> resolveCandidateSet(
      final CandidateSetSpec spec, final JsonNode caseContext, final String fieldName) {
    if (spec == null) {
      return null;
    }
    return switch (spec) {
      case CandidateSetSpec.Inline inline ->
          inline.strategy().evaluate(new CandidateSetContext(caseContext));
      case CandidateSetSpec.Named named -> {
        final CandidateSetStrategy resolved =
            strategyResolver.resolve(CandidateSetStrategy.class, named.strategyId());
        yield resolved.evaluate(new CandidateSetContext(caseContext, named.config()));
      }
    };
  }

  private String resolveStringExpression(
      final CaseInstance caseInstance,
      final io.casehub.platform.api.expression.ExpressionEvaluator evaluator,
      final String fieldName) {
    if (evaluator == null) {
      return null;
    }
    return expressionEngineRegistry
        .extractString(evaluator, caseInstance.getCaseContext())
        .orElse(null);
  }

  private void tryProvision(
      final CaseInstance caseInstance,
      final Capability capability,
      final String bindingName,
      final String triggerChannelId,
      final String triggerCorrelationId,
      final ExpressionEvaluator inputProjectionOverride,
      String traceId) {
    final ExpressionEvaluator effectiveProjection =
        inputProjectionOverride != null
            ? inputProjectionOverride
            : (capability.inputProjection() != null
                ? new JQExpressionEvaluator(capability.inputProjection())
                : null);
    final Map<String, Object> inputData =
        transformAsMap(
            effectiveProjection,
            caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode());
    final WorkRequest workRequest = WorkRequest.of(capability.name(), inputData);

    try {
      final var workerContext =
          workerContextProvider.buildContext(
              null, caseInstance.getUuid(), workRequest, caseInstance.getPropagationContext());

      String provCredentialToken = null;
      CaseDefinition provDefinition =
          caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
      if (provDefinition != null) {
        Binding provBinding =
            provDefinition.getBindings().stream()
                .filter(b -> bindingName.equals(b.getName()))
                .findFirst()
                .orElse(null);
        java.util.List<io.casehub.platform.api.acl.WorkerAction> provActions =
            provBinding != null && provBinding.getPermissionIntent() != null
                ? provBinding.getPermissionIntent()
                : java.util.List.of(io.casehub.api.acl.EngineWorkerActions.READ_CONTEXT);
        java.time.Instant provDeadline =
            caseInstance.getPropagationContext() != null
                ? caseInstance.getPropagationContext().getDeadline().orElse(null)
                : null;
        String provCaseDefId =
            provDefinition.getNamespace()
                + "/"
                + provDefinition.getName()
                + "/"
                + provDefinition.getVersion();
        try {
          var provCredential =
              workerGrantOrchestrator.grantAndMint(
                  null,
                  provActions,
                  caseInstance.getUuid(),
                  caseInstance.tenancyId,
                  provDeadline,
                  provCaseDefId);
          provCredentialToken = provCredential.token();
        } catch (io.casehub.platform.api.acl.WorkerAuthorizationDeniedException e) {
          LOG.warnf(
              "Worker authorization denied for provisioned worker binding '%s' case %s: %s",
              bindingName, caseInstance.getUuid(), e.reason());
          handleAllCandidatesExhausted(caseInstance, bindingName, capability.name());
          return;
        }
      }

      final ProvisionContext provisionContext =
          new ProvisionContext(
              caseInstance.getUuid(),
              caseInstance.tenancyId,
              capability.name(),
              workerContext,
              caseInstance.getPropagationContext(),
              triggerChannelId,
              triggerCorrelationId,
              provCredentialToken);

      final var caps = workerProvisioner.getCapabilities();
      workerProvisioner.provision(caps, provisionContext);

      lifecycleEventConsumer.accept(
          CaseLifecycleEvent.of(
              caseInstance, "ProvisionWorker", "WorkerStarted", null, "System", traceId));
    } catch (ProvisioningException e) {
      LOG.warnf(
          e,
          "WorkerProvisioner failed for capability '%s' binding '%s' on case %s — auto-exhausting",
          capability.name(),
          bindingName,
          caseInstance.getUuid());
      handleAllCandidatesExhausted(caseInstance, bindingName, capability.name());
    }
  }

  private void publishSubCaseSchedule(
      final CaseInstance caseInstance,
      final io.casehub.api.model.SubCase subCase,
      final String bindingName) {
    Object childContext;
    io.casehub.api.model.SubCaseMapping mapping = subCase.inputMapping();
    switch (mapping) {
      case io.casehub.api.model.SubCaseMapping.Expression expr -> {
        Map<String, Object> result =
            transformAsMap(
                expr.evaluator(),
                caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode());
        if (result.isEmpty()) {
          LOG.errorf(
              "SubCase inputMapping produced empty result for binding '%s' on case %s — not dispatching",
              bindingName, caseInstance.getUuid());
          return;
        }
        childContext = result;
      }
      case io.casehub.api.model.SubCaseMapping.Lambda lambda -> {
        try {
          childContext = lambda.fn().apply(caseInstance.getCaseContext());
        } catch (Exception e) {
          LOG.errorf(
              e,
              "SubCase inputMapping lambda failed for binding '%s' on case %s — not dispatching",
              bindingName,
              caseInstance.getUuid());
          return;
        }
      }
    }

    LOG.infof(
        "Publishing SubCaseScheduleEvent: parentCaseId=%s binding=%s subCase=%s/%s/%s waitForCompletion=%s",
        caseInstance.getUuid(),
        bindingName,
        subCase.namespace(),
        subCase.name(),
        subCase.version(),
        subCase.waitForCompletion());

    eventDispatcher.dispatch(
        new SubCaseScheduleEvent(caseInstance, subCase, childContext, null, bindingName));
  }

  private Map<String, Object> transformAsMap(
      final ExpressionEvaluator evaluator, final JsonNode input) {
    if (evaluator == null) {
      return Map.of();
    }
    try {
      List<JsonNode> result = expressionEngineRegistry.transform(evaluator, input);
      if (result.isEmpty()) {
        return Map.of();
      }
      return MAPPER.convertValue(result.get(0), MAP_TYPE);
    } catch (Exception e) {
      LOG.warnf(e, "transform failed for expression '%s' (type=%s)", evaluator, evaluator.type());
      return Map.of();
    }
  }

  private void observations(
      CaseInstance caseInstance,
      io.casehub.api.context.CaseContext contextSnapshot,
      io.casehub.api.model.CaseDefinition definition,
      java.util.Set<String> changedKeys,
      java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> changedValues,
      com.fasterxml.jackson.databind.JsonNode workingSnapshot) {
    io.casehub.api.model.signal.SignalConfig signalConfig = definition.getSignalConfig();
    java.util.Map<String, io.casehub.api.model.signal.PerceivedSignal> signals =
        signalRegistry.perceive(caseInstance.getUuid(), signalConfig.effectiveZeroThreshold());

    java.util.List<io.casehub.api.model.signal.Signal> newlyExpired =
        signalRegistry.findNewlyExpired(
            caseInstance.getUuid(), signalConfig.effectiveZeroThreshold());
    for (io.casehub.api.model.signal.Signal expired : newlyExpired) {
      signalRegistry.markExpired(caseInstance.getUuid(), expired.name());
      long lifetimeMs =
          java.time.Duration.between(expired.firstDeposited(), java.time.Instant.now()).toMillis();
      LOG.debugf(
          "Signal expired: case=%s signal=%s reinforcements=%d lifetimeMs=%d",
          caseInstance.getUuid(), expired.name(), expired.reinforcementCount(), lifetimeMs);
    }

    if (observationRegistry.observerCount(caseInstance.getUuid()) == 0) {
      return;
    }

    io.casehub.api.spi.observation.ObservationConfig config = definition.getObservationConfig();

    contextHistoryBuffer.record(
        caseInstance.getUuid(),
        new io.casehub.api.spi.observation.ContextSnapshot(
            changedKeys, changedValues, java.time.Instant.now()));
    contextHistoryBuffer.evictExpired(
        caseInstance.getUuid(), config.maxHistoryEntries(), config.maxHistoryAge());

    java.util.Map<String, java.util.List<io.casehub.api.spi.observation.EnvironmentObserver>>
        observers = observationRegistry.getObservers(caseInstance.getUuid());

    io.casehub.api.spi.observation.InterestLandscape landscape =
        observationRegistry.computeLandscape(caseInstance.getUuid());

    java.util.List<io.casehub.api.spi.observation.ContextSnapshot> history =
        contextHistoryBuffer.getHistory(
            caseInstance.getUuid(), config.maxHistoryEntries(), config.maxHistoryAge());

    for (var entry : observers.entrySet()) {
      String agentId = entry.getKey();
      java.util.List<io.casehub.api.spi.observation.Observation> agentObservations =
          new java.util.ArrayList<>();

      for (io.casehub.api.spi.observation.EnvironmentObserver observer : entry.getValue()) {
        if (!observer.watchedKeys().isEmpty()
            && java.util.Collections.disjoint(observer.watchedKeys(), changedKeys)) {
          continue;
        }

        io.casehub.api.spi.observation.ObservationContext ctx =
            new io.casehub.api.spi.observation.ObservationContext(
                workingSnapshot,
                changedKeys,
                history,
                agentId,
                caseInstance.tenancyId,
                caseInstance.getUuid(),
                signals,
                landscape);

        try {
          java.util.List<io.casehub.api.spi.observation.Observation> results =
              java.util.concurrent.CompletableFuture.supplyAsync(
                      () -> observer.observe(ctx), virtualThreads)
                  .orTimeout(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                  .join();
          if (results != null) {
            agentObservations.addAll(results);
          }
        } catch (java.util.concurrent.CompletionException e) {
          if (e.getCause() instanceof java.util.concurrent.TimeoutException) {
            LOG.warnf(
                "Observer %s timed out (>100ms) for case=%s agent=%s",
                observer.observerType(), caseInstance.getUuid(), agentId);
          } else {
            LOG.warnf(
                e.getCause(),
                "Observer %s failed for case=%s agent=%s",
                observer.observerType(),
                caseInstance.getUuid(),
                agentId);
          }
        }
      }

      observationRegistry.storeObservations(caseInstance.getUuid(), agentId, agentObservations);
    }
  }

  private void localRules(
      CaseInstance caseInstance,
      io.casehub.api.context.CaseContext contextSnapshot,
      io.casehub.api.model.CaseDefinition definition,
      java.util.Set<String> changedKeys,
      com.fasterxml.jackson.databind.JsonNode workingSnapshot) {
    if (ruleRegistry.ruleCount(caseInstance.getUuid()) == 0) {
      return;
    }

    io.casehub.api.spi.observation.RuleConfig config = definition.getRuleConfig();

    java.util.Map<String, io.casehub.api.model.signal.PerceivedSignal> signals =
        signalRegistry.perceive(
            caseInstance.getUuid(), definition.getSignalConfig().effectiveZeroThreshold());

    io.casehub.api.spi.observation.InterestLandscape landscape =
        observationRegistry.computeLandscape(caseInstance.getUuid());

    java.util.Map<String, java.util.List<io.casehub.api.spi.observation.LocalRule>> rulesByAgent =
        ruleRegistry.getRulesForCase(caseInstance.getUuid());

    io.casehub.engine.runtime.observation.LocalRuleEvaluator evaluator =
        new io.casehub.engine.runtime.observation.LocalRuleEvaluator(signalRegistry);

    java.util.List<io.casehub.api.spi.observation.RuleAction.WriteContext> batchedWrites =
        new java.util.ArrayList<>();

    for (var entry : rulesByAgent.entrySet()) {
      String agentId = entry.getKey();
      java.util.List<io.casehub.api.spi.observation.LocalRule> agentRules = entry.getValue();

      io.casehub.api.spi.observation.RuleContext ruleContext =
          new io.casehub.api.spi.observation.RuleContext(
              observationRegistry.getObservations(caseInstance.getUuid(), agentId),
              signals,
              workingSnapshot,
              changedKeys,
              landscape,
              agentId,
              caseInstance.tenancyId,
              caseInstance.getUuid());

      try {
        java.util.List<io.casehub.api.spi.observation.RuleFiring> firings =
            java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> evaluator.evaluate(agentId, agentRules, ruleContext, config),
                    virtualThreads)
                .orTimeout(
                    config.ruleEvaluationTimeoutMs(), java.util.concurrent.TimeUnit.MILLISECONDS)
                .join();

        ruleRegistry.storeFirings(caseInstance.getUuid(), agentId, firings);

        for (io.casehub.api.spi.observation.RuleFiring firing : firings) {
          for (io.casehub.api.spi.observation.RuleAction action : firing.executedActions()) {
            if (action instanceof io.casehub.api.spi.observation.RuleAction.WriteContext wc) {
              batchedWrites.add(wc);
            }
          }
        }
      } catch (java.util.concurrent.CompletionException e) {
        if (e.getCause() instanceof java.util.concurrent.TimeoutException) {
          LOG.warnf(
              "Rule evaluation timed out (>%dms) for case=%s agent=%s",
              config.ruleEvaluationTimeoutMs(), caseInstance.getUuid(), agentId);
        } else {
          LOG.warnf(
              e.getCause(),
              "Rule evaluation failed for case=%s agent=%s",
              caseInstance.getUuid(),
              agentId);
        }
      }
    }

    if (!batchedWrites.isEmpty()) {
      com.fasterxml.jackson.databind.JsonNode before = workingSnapshot.deepCopy();
      io.casehub.api.context.CaseContext liveContext = caseInstance.getCaseContext();
      for (io.casehub.api.spi.observation.RuleAction.WriteContext wc : batchedWrites) {
        liveContext.set(wc.key(), wc.value());
      }
      com.fasterxml.jackson.databind.JsonNode afterNode =
          liveContext.layer(io.casehub.api.context.ContextLayer.WORKING).asJsonNode();
      if (!before.equals(afterNode)) {
        LOG.debugf(
            "Applied %d batched rule context writes for case=%s, publishing CONTEXT_CHANGED",
            batchedWrites.size(), caseInstance.getUuid());
        eventDispatcher.dispatch(
            new CaseContextChangedEvent(caseInstance, liveContext.snapshot(), null));
      } else {
        LOG.debugf(
            "Rule writes produced no state change for case=%s — skipping re-publish",
            caseInstance.getUuid());
      }
    }
  }

  private void convergenceDetection(CaseInstance caseInstance, CaseDefinition caseDefinition) {
    if (stigmergyCoordinator.isPresent()) {
      var coordinator = stigmergyCoordinator.get();
      if (coordinator.isStigmergyCase(caseInstance.getUuid())) {
        var patterns =
            coordinator.detectPatterns(caseInstance.getUuid(), caseDefinition.getStigmergyConfig());
        for (var pattern : patterns) {
          LOG.debugf(
              "Coordination pattern detected for caseId=%s type=%s",
              caseInstance.getUuid(), pattern.type());
        }

        if (roleTrackerInstance.isPresent()) {
          var rt = roleTrackerInstance.get();
          var td = teamDetectorInstance.get();
          var spt = swarmProgressTrackerInstance.get();
          var provisioner =
              swarmProvisionerInstance.isPresent() ? swarmProvisionerInstance.get() : null;
          var stigConfig = caseDefinition.getStigmergyConfig();
          var swarmConfig = stigConfig != null ? stigConfig.swarm() : null;
          if (swarmConfig != null) {
            rt.accumulate(caseInstance.getUuid());
            if (rt.shouldDetect(caseInstance.getUuid(), swarmConfig)) {
              var roleEvents = rt.detect(caseInstance.getUuid(), swarmConfig);
              for (var e : roleEvents) {
                LOG.debugf("Swarm event for caseId=%s type=%s", caseInstance.getUuid(), e.type());
              }
              if (!roleEvents.isEmpty() && provisioner != null) {
                provisioner.notifyRolesChanged(
                    caseInstance.getUuid(), rt.getDetectedRoles(caseInstance.getUuid()));
              }
              var teamEvents = td.detect(caseInstance.getUuid(), swarmConfig);
              for (var e : teamEvents) {
                LOG.debugf("Swarm event for caseId=%s type=%s", caseInstance.getUuid(), e.type());
              }
              if (!teamEvents.isEmpty() && provisioner != null) {
                provisioner.notifyTeamsChanged(
                    caseInstance.getUuid(), td.getDetectedTeams(caseInstance.getUuid()));
              }
            }
            var progressEvents = spt.evaluate(caseInstance.getUuid(), stigConfig);
            if (!progressEvents.isEmpty() && provisioner != null) {
              provisioner.notifyProgressUpdated(
                  caseInstance.getUuid(), spt.getProgress(caseInstance.getUuid()));
            }

            if (provisioner != null) {
              var telemetryCollector =
                  new io.casehub.engine.runtime.stigmergy.SwarmTelemetryCollector(
                      coordinator, signalRegistry);
              var telemetry = telemetryCollector.snapshot(caseInstance.getUuid());
              if (!telemetry.isEmpty()) {
                provisioner.notifyTelemetrySnapshot(caseInstance.getUuid(), telemetry);
              }
            }

            if (provisioner != null) {
              provisioner.incrementCycleCount(caseInstance.getUuid());
              var consensus = signalRegistry.consensusSignals(caseInstance.getUuid(), 2, 0.01);
              boolean hasProvisioningConsensus =
                  consensus.keySet().stream()
                      .anyMatch(name -> name.startsWith("swarm:need-capacity"));
              if (hasProvisioningConsensus) {
                var provEvents =
                    provisioner.evaluateAndProvision(
                        caseInstance.getUuid(), swarmConfig, stigConfig);
                for (var e : provEvents) {
                  LOG.debugf(
                      "Swarm provisioning event for caseId=%s type=%s",
                      caseInstance.getUuid(), e.type());
                }
              }
              var deprovEvents =
                  provisioner.evaluateDeprovisioning(caseInstance.getUuid(), swarmConfig);
              for (var e : deprovEvents) {
                LOG.debugf(
                    "Swarm de-provisioning event for caseId=%s type=%s",
                    caseInstance.getUuid(), e.type());
              }
            }
          }
        }
      }
    }

    var stigConfig = caseDefinition.getStigmergyConfig();
    var improvementConfig = stigConfig != null ? stigConfig.improvement() : null;
    if (improvementConfig != null) {
      evolutionTicker.tick(caseInstance.getUuid(), caseInstance.tenancyId, improvementConfig);
      evolutionTimerBackstop.register(
          caseInstance.getUuid(), caseInstance.tenancyId, improvementConfig);
    }

    var budgetConfig = caseDefinition.getBudgetConfig();
    var convergenceConfig = caseDefinition.getConvergenceThresholdConfig();
    if (budgetConfig == null && convergenceConfig == null) {
      return;
    }

    var state = activityTracker.getState(caseInstance.getUuid());
    var now = java.time.Instant.now();

    if (budgetEnforcer.isExhausted(
        budgetConfig,
        state.totalDispatches(),
        state.totalSignalDeposits(),
        state.totalContextMutations(),
        state.totalEvaluationCycles())) {
      String metric =
          budgetEnforcer.exhaustedMetric(
              budgetConfig,
              state.totalDispatches(),
              state.totalSignalDeposits(),
              state.totalContextMutations(),
              state.totalEvaluationCycles());
      LOG.warnf("Budget exhausted for caseId=%s metric=%s", caseInstance.getUuid(), metric);
      eventDispatcher.dispatch(
          new io.casehub.engine.common.internal.event.CaseStatusChanged(
              caseInstance,
              caseInstance.getState().name(),
              "FAULTED",
              null,
              "Budget exhausted: " + metric));
      return;
    }

    if (convergenceDetector.evaluate(caseInstance.getUuid(), state, convergenceConfig, now)) {
      LOG.infof("Convergence detected for caseId=%s", caseInstance.getUuid());
      var convergedGoal = new io.casehub.api.model.Goal("_converged", null, "success");
      eventDispatcher.dispatch(
          new io.casehub.engine.common.internal.event.GoalReachedEvent(
              caseInstance, java.util.List.of(convergedGoal)));
    }
  }

  private void completionCheck(
      CaseInstance caseInstance, CaseContext contextSnapshot, CaseDefinition caseDefinition) {
    if (caseInstance.getState().isTerminal()) {
      return;
    }
    io.casehub.api.model.CaseCompletion completion = caseDefinition.getCompletion();
    if (!(completion instanceof io.casehub.api.model.PredicateBasedCompletion pbc)) {
      return;
    }
    try {
      boolean satisfied = expressionEngineRegistry.evaluate(pbc.getDoneWhen(), contextSnapshot);
      if (satisfied) {
        String oldStatus = caseInstance.getState().name();
        LOG.infof(
            "doneWhen predicate satisfied for caseId=%s — completing case", caseInstance.getUuid());
        eventDispatcher.dispatch(
            new io.casehub.engine.common.internal.event.CaseStatusChanged(
                caseInstance, oldStatus, CaseStatus.COMPLETED.name()));
      }
    } catch (Exception e) {
      LOG.warnf(e, "doneWhen evaluation failed for caseId=%s", caseInstance.getUuid());
    }
  }
}
