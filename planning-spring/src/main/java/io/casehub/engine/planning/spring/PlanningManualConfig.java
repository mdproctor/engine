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
package io.casehub.engine.planning.spring;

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
import io.casehub.engine.planning.adaptation.DeeperDecompositionHandler;
import io.casehub.engine.planning.adaptation.DefaultPlanAdaptationEvaluator;
import io.casehub.engine.planning.adaptation.ForwardReplanRevision;
import io.casehub.engine.planning.adaptation.LlmRepairStrategy;
import io.casehub.engine.planning.completion.PlanItemCompletionApplier;
import io.casehub.engine.planning.control.BlackboardPlanConfigurer;
import io.casehub.engine.planning.control.CompoundLifecycleEvaluator;
import io.casehub.engine.planning.control.CompoundStrategyDispatcher;
import io.casehub.engine.planning.control.PlanningStrategy;
import io.casehub.engine.planning.control.PlanningStrategyLoopControl;
import io.casehub.engine.planning.decomposition.DefaultGoalDecomposer;
import io.casehub.engine.planning.decomposition.LlmDecompositionStrategy;
import io.casehub.engine.planning.handler.ActionGateExpiredPlanItemHandler;
import io.casehub.engine.planning.handler.ActionGateRejectedPlanItemHandler;
import io.casehub.engine.planning.handler.CompoundCompletionEvaluator;
import io.casehub.engine.planning.handler.JudgmentPlanItemHandler;
import io.casehub.engine.planning.handler.PlanItemCompletionHandler;
import io.casehub.engine.planning.handler.PlanItemEscalationHandler;
import io.casehub.engine.planning.handler.PlanItemTransitionService;
import io.casehub.engine.planning.handler.RequiresThresholdEvaluator;
import io.casehub.engine.planning.handler.WorkerOutcomeResolvedHandler;
import io.casehub.engine.planning.handler.WorkerRetryExhaustionHandler;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.planning.subcase.SubCaseCompletionService;
import io.casehub.engine.runtime.engine.QuiescenceTracker;
import io.casehub.engine.runtime.routing.CbrRetrievalService;
import io.casehub.engine.runtime.routing.GoalAbandonmentEvaluator;
import io.casehub.engine.runtime.work.CaseResumptionService;
import io.casehub.platform.agent.AgentProvider;
import io.casehub.platform.api.routing.StrategyResolver;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;

@AutoConfiguration
public class PlanningManualConfig {

  // ── adaptation (Instance<T> → Optional<T>) ──

  @Bean
  public LlmRepairStrategy llmRepairStrategy(Optional<AgentProvider> agentProvider) {
    return new LlmRepairStrategy(agentProvider);
  }

  @Bean
  public ForwardReplanRevision forwardReplanRevision(Optional<AgentProvider> agentProvider) {
    return new ForwardReplanRevision(agentProvider);
  }

  @Bean
  public DeeperDecompositionHandler deeperDecompositionHandler(
      StrategyResolver strategyResolver,
      CaseDefinitionRegistry caseDefinitionRegistry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      Optional<CbrRetrievalService> cbrRetrievalService) {
    return new DeeperDecompositionHandler(
        strategyResolver,
        caseDefinitionRegistry,
        planModelStore,
        eventLogRepository,
        cbrRetrievalService);
  }

  @Bean
  public DefaultPlanAdaptationEvaluator defaultPlanAdaptationEvaluator(
      BlackboardRegistry registry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      CaseInstanceRepository caseInstanceRepository,
      CaseDefinitionRegistry caseDefinitionRegistry,
      StrategyResolver strategyResolver,
      Optional<CbrRetrievalService> cbrRetrievalService,
      CompoundCompletionEvaluator compoundCompletionEvaluator,
      @Value("${casehub.engine.adaptation.max-concurrent:3}") int maxConcurrent,
      @Value("${casehub.engine.decomposition.timeout-ms:30000}") long timeoutMs) {
    return new DefaultPlanAdaptationEvaluator(
        registry,
        planModelStore,
        eventLogRepository,
        caseInstanceRepository,
        caseDefinitionRegistry,
        strategyResolver,
        Optional.empty(),
        cbrRetrievalService,
        compoundCompletionEvaluator,
        maxConcurrent,
        timeoutMs);
  }

  // ── completion (Event<T> → ApplicationEventPublisher) ──

  @Bean
  public PlanItemCompletionApplier planItemCompletionApplier(
      BlackboardRegistry registry,
      io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader,
      EventDispatcher eventDispatcher,
      JQEvaluator jqEvaluator,
      BridgeResolver bridgeResolver,
      CaseDefinitionRegistry caseDefinitionRegistry,
      ApplicationEventPublisher publisher,
      PlanItemTransitionService transitionService) {
    return new PlanItemCompletionApplier(
        registry,
        caseInstanceLoader,
        eventDispatcher,
        jqEvaluator,
        bridgeResolver,
        caseDefinitionRegistry,
        publisher::publishEvent,
        transitionService);
  }

  // ── control (Instance<T> → List<T>) ──

  @Bean
  public CompoundLifecycleEvaluator compoundLifecycleEvaluator(
      ExpressionEngineRegistry expressionEngineRegistry,
      ApplicationEventPublisher publisher,
      CompoundCompletionEvaluator compoundCompletionEvaluator) {
    return new CompoundLifecycleEvaluator(
        expressionEngineRegistry, publisher::publishEvent, compoundCompletionEvaluator);
  }

  @Bean
  public CompoundStrategyDispatcher compoundStrategyDispatcher(
      List<PlanningStrategy> strategyBeans) {
    var strategies = strategyBeans.stream().collect(Collectors.toMap(PlanningStrategy::id, s -> s));
    return new CompoundStrategyDispatcher(strategies::get);
  }

  @Bean
  public PlanningStrategyLoopControl planningStrategyLoopControl(
      BlackboardRegistry registry,
      CompoundLifecycleEvaluator compoundLifecycleEvaluator,
      CompoundStrategyDispatcher compoundDispatcher,
      List<BlackboardPlanConfigurer> configurers,
      ImplementationRoutingStrategy implementationRoutingStrategy,
      ExpressionEngineRegistry expressionEngineRegistry) {
    return new PlanningStrategyLoopControl(
        registry,
        compoundLifecycleEvaluator,
        compoundDispatcher,
        configurers,
        implementationRoutingStrategy,
        expressionEngineRegistry);
  }

  // ── decomposition (Instance<T> → Optional<T> + @ConfigProperty → @Value) ──

  @Bean
  public LlmDecompositionStrategy llmDecompositionStrategy(Optional<AgentProvider> agentProvider) {
    return new LlmDecompositionStrategy(agentProvider);
  }

  @Bean
  public DefaultGoalDecomposer defaultGoalDecomposer(
      StrategyResolver strategyResolver,
      GoalAbandonmentEvaluator abandonmentEvaluator,
      BlackboardRegistry blackboardRegistry,
      PlanModelStore planModelStore,
      EventLogRepository eventLogRepository,
      Optional<CbrRetrievalService> cbrRetrievalService,
      @Value("${casehub.engine.decomposition.timeout-ms:30000}") long timeoutMs) {
    return new DefaultGoalDecomposer(
        strategyResolver,
        abandonmentEvaluator,
        blackboardRegistry,
        planModelStore,
        eventLogRepository,
        cbrRetrievalService,
        timeoutMs);
  }

  // ── handler (Event<T> + Instance<T> → publisher + Optional<T>) ──

  @Bean
  public ActionGateExpiredPlanItemHandler actionGateExpiredPlanItemHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new ActionGateExpiredPlanItemHandler(registry, transitionService);
  }

  @Bean
  public ActionGateRejectedPlanItemHandler actionGateRejectedPlanItemHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new ActionGateRejectedPlanItemHandler(registry, transitionService);
  }

  @Bean
  public PlanItemEscalationHandler planItemEscalationHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new PlanItemEscalationHandler(registry, transitionService);
  }

  @Bean
  public WorkerRetryExhaustionHandler workerRetryExhaustionHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new WorkerRetryExhaustionHandler(registry, transitionService);
  }

  @Bean
  public JudgmentPlanItemHandler judgmentPlanItemHandler(
      BlackboardRegistry registry,
      CaseDefinitionRegistry caseDefinitionRegistry,
      Optional<JudgmentScheduler> judgmentScheduler,
      ApplicationEventPublisher publisher,
      PlanItemTransitionService transitionService) {
    return new JudgmentPlanItemHandler(
        registry,
        caseDefinitionRegistry,
        judgmentScheduler,
        publisher::publishEvent,
        transitionService);
  }

  @Bean
  public PlanItemTransitionService planItemTransitionService(
      PlanModelStore planModelStore,
      EventDispatcher eventDispatcher,
      ApplicationEventPublisher publisher,
      CompoundCompletionEvaluator compoundCompletionEvaluator,
      Optional<PlanAdaptationEvaluator> planAdaptationEvaluator,
      BlackboardRegistry registry,
      CrossTenantCaseInstanceRepository caseInstanceRepository,
      QuiescenceTracker quiescenceTracker) {
    var service =
        new PlanItemTransitionService(
            planModelStore,
            eventDispatcher,
            publisher::publishEvent,
            compoundCompletionEvaluator,
            planAdaptationEvaluator,
            registry,
            caseInstanceRepository,
            Optional.of(quiescenceTracker));
    compoundCompletionEvaluator.setTransitionService(service);
    return service;
  }

  @Bean
  public PlanItemCompletionHandler planItemCompletionHandler(
      BlackboardRegistry registry, PlanItemTransitionService transitionService) {
    return new PlanItemCompletionHandler(registry, transitionService);
  }

  @Bean
  public WorkerOutcomeResolvedHandler workerOutcomeResolvedHandler(
      BlackboardRegistry registry,
      PlanItemTransitionService transitionService,
      Optional<DeeperDecompositionHandler> deeperDecompositionHandler) {
    return new WorkerOutcomeResolvedHandler(
        registry, transitionService, deeperDecompositionHandler);
  }

  @Bean
  public RequiresThresholdEvaluator requiresThresholdEvaluator(
      PlanItemTransitionService transitionService) {
    return new RequiresThresholdEvaluator(transitionService);
  }

  // ── subcase (Event<T> → ApplicationEventPublisher) ──

  @Bean
  public SubCaseCompletionService subCaseCompletionService(
      EventLogRepository eventLogRepository,
      JQEvaluator jqEvaluator,
      CaseInstanceCache caseInstanceCache,
      CaseInstanceRepository caseInstanceRepository,
      CaseResumptionService caseResumptionService,
      SubCaseGroupRepository subCaseGroupRepository,
      CaseHubRuntime caseHubRuntime,
      EventDispatcher eventDispatcher,
      BlackboardRegistry registry,
      ApplicationEventPublisher publisher,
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
        publisher::publishEvent,
        caseDefinitionRegistry,
        expressionEngineRegistry,
        transitionService);
  }
}
