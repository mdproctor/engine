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
package io.casehub.engine.planning.quarkus;

import io.casehub.api.engine.CaseHubRuntime;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.engine.routing.ImplementationRoutingStrategy;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.context.BridgeResolver;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.JudgmentScheduler;
import io.casehub.engine.common.spi.PlanAdaptationEvaluator;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.SubCaseGroupRepository;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.engine.common.spi.event.PlanItemObsoleteEvent;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.adaptation.CostCeilingMetaReasoner;
import io.casehub.engine.planning.adaptation.DeeperDecompositionHandler;
import io.casehub.engine.planning.adaptation.DefaultPlanAdaptationEvaluator;
import io.casehub.engine.planning.adaptation.EveryStepTrigger;
import io.casehub.engine.planning.adaptation.ForwardReplanRevision;
import io.casehub.engine.planning.adaptation.GoapRepairStrategy;
import io.casehub.engine.planning.adaptation.LlmRepairStrategy;
import io.casehub.engine.planning.adaptation.OnFailureTrigger;
import io.casehub.engine.planning.adaptation.ProgressGatedTrigger;
import io.casehub.engine.planning.completion.GateCompletionApplier;
import io.casehub.engine.planning.completion.PlanItemCompletionApplier;
import io.casehub.engine.planning.control.AdaptivePlanningStrategy;
import io.casehub.engine.planning.control.BlackboardPlanConfigurer;
import io.casehub.engine.planning.control.ChoreographyStrategy;
import io.casehub.engine.planning.control.CompoundLifecycleEvaluator;
import io.casehub.engine.planning.control.CompoundStrategyDispatcher;
import io.casehub.engine.planning.control.GoapPlanningStrategy;
import io.casehub.engine.planning.control.PlanningStrategy;
import io.casehub.engine.planning.control.PlanningStrategyLoopControl;
import io.casehub.engine.planning.control.SequentialPlanningStrategy;
import io.casehub.engine.planning.decomposition.DefaultGoalDecomposer;
import io.casehub.engine.planning.decomposition.ExplicitHtnDecompositionStrategy;
import io.casehub.engine.planning.decomposition.GoapDecompositionStrategy;
import io.casehub.engine.planning.decomposition.LlmDecompositionStrategy;
import io.casehub.engine.planning.decomposition.PortfolioDecompositionStrategy;
import io.casehub.engine.planning.handler.ActionGateExpiredPlanItemHandler;
import io.casehub.engine.planning.handler.ActionGateRejectedPlanItemHandler;
import io.casehub.engine.planning.handler.CaseEvictionHandler;
import io.casehub.engine.planning.handler.CompoundCompletionEvaluator;
import io.casehub.engine.planning.handler.JudgmentPlanItemHandler;
import io.casehub.engine.planning.handler.PlanItemCompletionHandler;
import io.casehub.engine.planning.handler.PlanItemEscalationHandler;
import io.casehub.engine.planning.handler.PlanItemTransitionService;
import io.casehub.engine.planning.handler.RequiresThresholdEvaluator;
import io.casehub.engine.planning.handler.WorkerOutcomeResolvedHandler;
import io.casehub.engine.planning.handler.WorkerRetryExhaustionHandler;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.planning.snapshot.PlanningCasePlanModelSnapshotProvider;
import io.casehub.engine.planning.subcase.SubCaseCompletionService;
import io.casehub.engine.planning.subcase.SubCaseExecutionHandler;
import io.casehub.engine.planning.subcase.SubCaseGroupLifecycleEvent;
import io.casehub.engine.runtime.engine.QuiescenceTracker;
import io.casehub.engine.runtime.routing.CbrRetrievalService;
import io.casehub.engine.runtime.routing.GoalAbandonmentEvaluator;
import io.casehub.engine.runtime.work.CaseResumptionService;
import io.casehub.engine.runtime.work.PendingWorkRegistry;
import io.casehub.platform.agent.AgentProvider;
import io.casehub.platform.api.routing.StrategyResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

@ApplicationScoped
public class PlanningBeans {

  private static final Logger LOG = Logger.getLogger(PlanningBeans.class);

  // ── adaptation ──

  @Produces
  @ApplicationScoped
  EveryStepTrigger everyStepTrigger() {
    return new EveryStepTrigger();
  }

  @Produces
  @ApplicationScoped
  OnFailureTrigger onFailureTrigger() {
    return new OnFailureTrigger();
  }

  @Produces
  @ApplicationScoped
  CostCeilingMetaReasoner costCeilingMetaReasoner() {
    return new CostCeilingMetaReasoner();
  }

  @Produces
  @ApplicationScoped
  ProgressGatedTrigger progressGatedTrigger(EventLogRepository eventLogRepository) {
    return new ProgressGatedTrigger(eventLogRepository);
  }

  @Produces
  @ApplicationScoped
  GoapRepairStrategy goapRepairStrategy() {
    return new GoapRepairStrategy();
  }

  @Produces
  @ApplicationScoped
  LlmRepairStrategy llmRepairStrategy(Instance<AgentProvider> agentProviders) {
    return new LlmRepairStrategy(
        agentProviders.isResolvable() ? Optional.of(agentProviders.get()) : Optional.empty());
  }

  @Produces
  @ApplicationScoped
  ForwardReplanRevision forwardReplanRevision(Instance<AgentProvider> agentProviders) {
    return new ForwardReplanRevision(
        agentProviders.isResolvable() ? Optional.of(agentProviders.get()) : Optional.empty());
  }

  @Produces
  @ApplicationScoped
  DeeperDecompositionHandler deeperDecompositionHandler(
      StrategyResolver strategyResolver,
      CaseDefinitionRegistry caseDefinitionRegistry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      Instance<CbrRetrievalService> cbrRetrievalService) {
    return new DeeperDecompositionHandler(
        strategyResolver,
        caseDefinitionRegistry,
        planModelStore,
        eventLogRepository,
        cbrRetrievalService.isResolvable()
            ? Optional.of(cbrRetrievalService.get())
            : Optional.empty());
  }

  @Produces
  @ApplicationScoped
  DefaultPlanAdaptationEvaluator defaultPlanAdaptationEvaluator(
      BlackboardRegistry registry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      CaseInstanceRepository caseInstanceRepository,
      CaseDefinitionRegistry caseDefinitionRegistry,
      StrategyResolver strategyResolver,
      @io.quarkus.arc.All Instance<Object> agentMemoryRetriever,
      Instance<CbrRetrievalService> cbrRetrievalService,
      CompoundCompletionEvaluator compoundCompletionEvaluator,
      @ConfigProperty(name = "casehub.engine.adaptation.max-concurrent", defaultValue = "3")
          int maxConcurrent,
      @ConfigProperty(name = "casehub.engine.decomposition.timeout-ms", defaultValue = "30000")
          long timeoutMs) {
    return new DefaultPlanAdaptationEvaluator(
        registry,
        planModelStore,
        eventLogRepository,
        caseInstanceRepository,
        caseDefinitionRegistry,
        strategyResolver,
        Optional.empty(),
        cbrRetrievalService.isResolvable()
            ? Optional.of(cbrRetrievalService.get())
            : Optional.empty(),
        compoundCompletionEvaluator,
        maxConcurrent,
        timeoutMs);
  }

  // ── completion ──

  @Produces
  @ApplicationScoped
  GateCompletionApplier gateCompletionApplier(EventDispatcher eventDispatcher) {
    return new GateCompletionApplier(eventDispatcher);
  }

  @Produces
  @ApplicationScoped
  PlanItemCompletionApplier planItemCompletionApplier(
      BlackboardRegistry registry,
      io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader,
      EventDispatcher eventDispatcher,
      JQEvaluator jqEvaluator,
      BridgeResolver bridgeResolver,
      CaseDefinitionRegistry caseDefinitionRegistry,
      Event<PlanItemObsoleteEvent> planItemObsoleteEvents,
      PlanItemTransitionService transitionService) {
    return new PlanItemCompletionApplier(
        registry,
        caseInstanceLoader,
        eventDispatcher,
        jqEvaluator,
        bridgeResolver,
        caseDefinitionRegistry,
        event -> planItemObsoleteEvents.fireAsync(event),
        transitionService);
  }

  // ── control ──

  @Produces
  @ApplicationScoped
  AdaptivePlanningStrategy adaptivePlanningStrategy() {
    return new AdaptivePlanningStrategy();
  }

  @Produces
  @ApplicationScoped
  ChoreographyStrategy choreographyStrategy() {
    return new ChoreographyStrategy();
  }

  @Produces
  @ApplicationScoped
  SequentialPlanningStrategy sequentialPlanningStrategy() {
    return new SequentialPlanningStrategy();
  }

  @Produces
  @ApplicationScoped
  GoapPlanningStrategy goapPlanningStrategy() {
    return new GoapPlanningStrategy();
  }

  @Produces
  @ApplicationScoped
  CompoundLifecycleEvaluator compoundLifecycleEvaluator(
      ExpressionEngineRegistry expressionEngineRegistry,
      EventDispatcher eventDispatcher,
      CompoundCompletionEvaluator compoundCompletionEvaluator) {
    return new CompoundLifecycleEvaluator(
        expressionEngineRegistry, eventDispatcher, compoundCompletionEvaluator);
  }

  @Produces
  @ApplicationScoped
  CompoundStrategyDispatcher compoundStrategyDispatcher(Instance<PlanningStrategy> strategyBeans) {
    var strategies =
        StreamSupport.stream(strategyBeans.spliterator(), false)
            .collect(Collectors.toMap(PlanningStrategy::id, s -> s));
    return new CompoundStrategyDispatcher(strategies::get);
  }

  @Produces
  @ApplicationScoped
  PlanningStrategyLoopControl planningStrategyLoopControl(
      BlackboardRegistry registry,
      CompoundLifecycleEvaluator compoundLifecycleEvaluator,
      CompoundStrategyDispatcher compoundDispatcher,
      Instance<BlackboardPlanConfigurer> configurers,
      ImplementationRoutingStrategy implementationRoutingStrategy,
      ExpressionEngineRegistry expressionEngineRegistry) {
    return new PlanningStrategyLoopControl(
        registry,
        compoundLifecycleEvaluator,
        compoundDispatcher,
        StreamSupport.stream(configurers.spliterator(), false).toList(),
        implementationRoutingStrategy,
        expressionEngineRegistry);
  }

  // ── decomposition ──

  @Produces
  @ApplicationScoped
  ExplicitHtnDecompositionStrategy explicitHtnDecompositionStrategy() {
    return new ExplicitHtnDecompositionStrategy();
  }

  @Produces
  @ApplicationScoped
  GoapDecompositionStrategy goapDecompositionStrategy() {
    return new GoapDecompositionStrategy();
  }

  @Produces
  @ApplicationScoped
  LlmDecompositionStrategy llmDecompositionStrategy(Instance<AgentProvider> agentProviders) {
    return new LlmDecompositionStrategy(
        agentProviders.isResolvable() ? Optional.of(agentProviders.get()) : Optional.empty());
  }

  @Produces
  @ApplicationScoped
  PortfolioDecompositionStrategy portfolioDecompositionStrategy(StrategyResolver strategyResolver) {
    return new PortfolioDecompositionStrategy(strategyResolver);
  }

  @Produces
  @ApplicationScoped
  DefaultGoalDecomposer defaultGoalDecomposer(
      StrategyResolver strategyResolver,
      GoalAbandonmentEvaluator abandonmentEvaluator,
      BlackboardRegistry blackboardRegistry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      Instance<CbrRetrievalService> cbrRetrievalService,
      @ConfigProperty(name = "casehub.engine.decomposition.timeout-ms", defaultValue = "30000")
          long timeoutMs) {
    return new DefaultGoalDecomposer(
        strategyResolver,
        abandonmentEvaluator,
        blackboardRegistry,
        planModelStore,
        eventLogRepository,
        cbrRetrievalService.isResolvable()
            ? Optional.of(cbrRetrievalService.get())
            : Optional.empty(),
        timeoutMs);
  }

  // ── handler ──

  @Produces
  @ApplicationScoped
  CaseEvictionHandler caseEvictionHandler(BlackboardRegistry registry) {
    return new CaseEvictionHandler(registry);
  }

  @Produces
  @ApplicationScoped
  CompoundCompletionEvaluator compoundCompletionEvaluator(EventDispatcher eventDispatcher) {
    return new CompoundCompletionEvaluator(eventDispatcher);
  }

  @Produces
  @ApplicationScoped
  PlanItemTransitionService planItemTransitionService(
      PlanModelStore planModelStore,
      EventDispatcher eventDispatcher,
      Event<PlanItemStateChangedEvent> planItemStateChangedEvents,
      CompoundCompletionEvaluator compoundCompletionEvaluator,
      Instance<PlanAdaptationEvaluator> planAdaptationEvaluator,
      BlackboardRegistry registry,
      CrossTenantCaseInstanceRepository caseInstanceRepository,
      QuiescenceTracker quiescenceTracker) {
    var service =
        new PlanItemTransitionService(
            planModelStore,
            eventDispatcher,
            event -> planItemStateChangedEvents.fireAsync(event),
            compoundCompletionEvaluator,
            planAdaptationEvaluator.isResolvable()
                ? Optional.of(planAdaptationEvaluator.get())
                : Optional.empty(),
            registry,
            caseInstanceRepository,
            Optional.of(quiescenceTracker));
    compoundCompletionEvaluator.setTransitionService(service);
    return service;
  }

  @Produces
  @ApplicationScoped
  RequiresThresholdEvaluator requiresThresholdEvaluator(
      PlanItemTransitionService transitionService) {
    return new RequiresThresholdEvaluator(transitionService);
  }

  void onPlanItemStateChangedForRequires(
      @jakarta.enterprise.event.ObservesAsync PlanItemStateChangedEvent event,
      RequiresThresholdEvaluator evaluator,
      BlackboardRegistry registry) {
    registry.get(event.caseId()).ifPresent(plan -> evaluator.onPlanItemStateChanged(plan, event));
  }

  @Produces
  @ApplicationScoped
  ActionGateExpiredPlanItemHandler actionGateExpiredPlanItemHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new ActionGateExpiredPlanItemHandler(registry, transitionService);
  }

  @Produces
  @ApplicationScoped
  ActionGateRejectedPlanItemHandler actionGateRejectedPlanItemHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new ActionGateRejectedPlanItemHandler(registry, transitionService);
  }

  @Produces
  @ApplicationScoped
  PlanItemEscalationHandler planItemEscalationHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new PlanItemEscalationHandler(registry, transitionService);
  }

  @Produces
  @ApplicationScoped
  WorkerRetryExhaustionHandler workerRetryExhaustionHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new WorkerRetryExhaustionHandler(registry, transitionService);
  }

  @Produces
  @ApplicationScoped
  JudgmentPlanItemHandler judgmentPlanItemHandler(
      BlackboardRegistry registry,
      CaseDefinitionRegistry caseDefinitionRegistry,
      Instance<JudgmentScheduler> judgmentScheduler,
      Event<PlanItemStateChangedEvent> planItemStateChangedEvents,
      PlanItemTransitionService transitionService) {
    return new JudgmentPlanItemHandler(
        registry,
        caseDefinitionRegistry,
        judgmentScheduler.isResolvable() ? Optional.of(judgmentScheduler.get()) : Optional.empty(),
        event -> planItemStateChangedEvents.fireAsync(event),
        transitionService);
  }

  @Produces
  @ApplicationScoped
  PlanItemCompletionHandler planItemCompletionHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new PlanItemCompletionHandler(registry, transitionService);
  }

  @Produces
  @ApplicationScoped
  WorkerOutcomeResolvedHandler workerOutcomeResolvedHandler(
      BlackboardRegistry registry,
      PlanItemTransitionService transitionService,
      Instance<DeeperDecompositionHandler> deeperDecompositionHandler) {
    return new WorkerOutcomeResolvedHandler(
        registry,
        transitionService,
        deeperDecompositionHandler.isResolvable()
            ? Optional.of(deeperDecompositionHandler.get())
            : Optional.empty());
  }

  // ── registry ──

  @Produces
  @ApplicationScoped
  BlackboardRegistry blackboardRegistry(
      PlanModelStore planModelStore,
      io.casehub.engine.common.spi.EventLogRepository eventLogRepository) {
    return new BlackboardRegistry(planModelStore, eventLogRepository);
  }

  // ── snapshot ──

  @Produces
  @ApplicationScoped
  PlanningCasePlanModelSnapshotProvider planningCasePlanModelSnapshotProvider(
      BlackboardRegistry registry) {
    return new PlanningCasePlanModelSnapshotProvider(registry);
  }

  // ── subcase ──

  @Produces
  @ApplicationScoped
  SubCaseCompletionService subCaseCompletionService(
      EventLogRepository eventLogRepository,
      JQEvaluator jqEvaluator,
      CaseInstanceCache caseInstanceCache,
      CaseInstanceRepository caseInstanceRepository,
      CaseResumptionService caseResumptionService,
      SubCaseGroupRepository subCaseGroupRepository,
      CaseHubRuntime caseHubRuntime,
      EventDispatcher eventDispatcher,
      BlackboardRegistry registry,
      Event<SubCaseGroupLifecycleEvent> groupLifecycleEvents,
      CaseDefinitionRegistry caseDefinitionRegistry,
      ExpressionEngineRegistry expressionEngineRegistry,
      PlanItemTransitionService transitionService) {
    return new SubCaseCompletionService(
        eventLogRepository,
        jqEvaluator,
        caseInstanceCache,
        caseInstanceRepository,
        caseResumptionService,
        subCaseGroupRepository,
        caseHubRuntime,
        eventDispatcher,
        registry,
        event -> groupLifecycleEvents.fireAsync(event),
        caseDefinitionRegistry,
        expressionEngineRegistry,
        transitionService);
  }

  @Produces
  @ApplicationScoped
  SubCaseExecutionHandler subCaseExecutionHandler(
      CaseHubRuntime caseHubRuntime,
      CaseDefinitionRegistry caseDefinitionRegistry,
      CaseInstanceRepository caseInstanceRepository,
      EventLogRepository eventLogRepository,
      PendingWorkRegistry pendingWorkRegistry,
      SubCaseGroupRepository subCaseGroupRepository,
      BlackboardRegistry registry,
      CaseInstanceCache caseInstanceCache,
      PlanItemTransitionService transitionService,
      CaseResumptionService caseResumptionService) {
    return new SubCaseExecutionHandler(
        caseHubRuntime,
        caseDefinitionRegistry,
        caseInstanceRepository,
        eventLogRepository,
        pendingWorkRegistry,
        subCaseGroupRepository,
        registry,
        caseInstanceCache,
        transitionService,
        caseResumptionService);
  }
}
