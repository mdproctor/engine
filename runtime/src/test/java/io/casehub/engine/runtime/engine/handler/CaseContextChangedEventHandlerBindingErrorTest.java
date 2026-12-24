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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.casehub.api.context.CaseContext;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.context.ReadableLayer;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.engine.LoopControl;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CapabilityTarget;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.ContextChangeTrigger;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.api.spi.routing.AgentRoutingStrategy;
import io.casehub.api.spi.routing.CbrRetrievalResult;
import io.casehub.api.spi.routing.RoutingResult;
import io.casehub.eidos.api.CapabilityHealth;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.event.WorkerScheduleEvent;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseMetaModel;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.scheduler.WorkerExecutionManager;
import io.casehub.platform.api.expression.ExpressionEvaluator;
import io.casehub.platform.api.routing.StrategyResolver;
import io.casehub.worker.api.Capability;
import io.casehub.worker.api.Worker;
import io.casehub.worker.api.WorkerFunction;
import io.casehub.worker.api.WorkerResult;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CaseContextChangedEventHandlerBindingErrorTest {

  @Mock EventDispatcher eventDispatcher;
  @Mock JQEvaluator jqEvaluator;
  @Mock CaseDefinitionRegistry caseDefinitionRegistry;
  @Mock ExpressionEngineRegistry expressionEngineRegistry;
  @Mock LoopControl loopControl;
  @Mock StrategyResolver strategyResolver;
  @Mock AgentRoutingStrategy agentRoutingStrategy;
  @Mock WorkerExecutionManager executionManager;
  @Mock CapabilityHealth capabilityHealth;

  @org.mockito.Spy
  io.casehub.engine.runtime.routing.AgentCandidateFactory agentCandidateFactory =
      new io.casehub.engine.runtime.routing.AgentCandidateFactory(
          new CaseContextChangedEventHandlerRoutingTest.TestStrategyResolver());

  @Mock io.casehub.api.spi.WorkerContextProvider workerContextProvider;
  @Mock io.casehub.api.spi.WorkerProvisioner workerProvisioner;
  @Mock Consumer<io.casehub.engine.common.spi.event.CaseLifecycleEvent> lifecycleEventConsumer;
  @Mock io.casehub.ledger.api.spi.LedgerTraceIdProvider traceIdProvider;
  @Mock io.casehub.engine.runtime.routing.CbrRetrievalService cbrRetrievalService;
  @Mock io.casehub.engine.common.internal.context.BridgeResolver bridgeResolver;
  @Mock io.casehub.engine.runtime.engine.SignalSettlementTracker settlementTracker;
  @Mock io.casehub.engine.runtime.acl.WorkerGrantOrchestrator workerGrantOrchestrator;
  @Mock java.util.concurrent.ExecutorService virtualThreads;
  @Mock io.casehub.engine.runtime.engine.CaseEvaluationSerializer evaluationSerializer;
  @Mock io.casehub.engine.runtime.engine.QuiescenceTracker quiescenceTracker;
  @Mock io.casehub.engine.common.internal.worker.scope.ScopedWorkerRegistry scopedWorkerRegistry;
  @Mock io.casehub.engine.runtime.routing.SelectionContextStore selectionContextStore;
  @Mock io.casehub.api.spi.DispatchBudget dispatchBudget;
  @Mock PlanModelStore planModelStore;

  @Mock
  Consumer<io.casehub.engine.common.spi.event.CaseContextUpdatedEvent>
      caseContextUpdatedEventConsumer;

  CaseContextChangedEventHandler handler;
  private CaseInstance caseInstance;
  private Capability capability;

  @BeforeEach
  void setUp() {
    handler =
        new CaseContextChangedEventHandler(
            eventDispatcher,
            jqEvaluator,
            caseDefinitionRegistry,
            expressionEngineRegistry,
            loopControl,
            strategyResolver,
            agentCandidateFactory,
            executionManager,
            capabilityHealth,
            workerContextProvider,
            workerProvisioner,
            lifecycleEventConsumer,
            traceIdProvider,
            cbrRetrievalService,
            bridgeResolver,
            settlementTracker,
            workerGrantOrchestrator,
            virtualThreads,
            evaluationSerializer,
            quiescenceTracker,
            scopedWorkerRegistry,
            selectionContextStore,
            dispatchBudget,
            planModelStore,
            caseContextUpdatedEventConsumer,
            java.util.Optional.empty(),
            mock(io.casehub.engine.common.internal.observation.ObservationRegistry.class),
            mock(io.casehub.engine.common.internal.observation.ContextHistoryBuffer.class),
            mock(io.casehub.engine.common.internal.signal.SignalRegistry.class),
            mock(io.casehub.engine.common.internal.observation.RuleRegistry.class),
            mock(io.casehub.engine.common.internal.convergence.ActivityTracker.class),
            mock(io.casehub.engine.runtime.convergence.ConvergenceDetector.class),
            mock(io.casehub.engine.runtime.convergence.BudgetEnforcer.class),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            java.util.Optional.empty(),
            new io.casehub.engine.runtime.improvement.EvolutionTicker(),
            new io.casehub.engine.runtime.improvement.EvolutionTimerBackstop());

    capability =
        Capability.builder()
            .name("research")
            .inputSchema("{ q: .q }")
            .outputSchema("{ r: .r }")
            .build();

    CaseMetaModel metaModel = mock(CaseMetaModel.class);

    CaseContext ctx = mock(CaseContext.class);
    ReadableLayer workingLayer = mock(ReadableLayer.class);
    when(workingLayer.asJsonNode())
        .thenReturn(com.fasterxml.jackson.databind.node.NullNode.instance);
    when(ctx.layer(ContextLayer.WORKING)).thenReturn(workingLayer);
    when(ctx.asJsonNode()).thenReturn(com.fasterxml.jackson.databind.node.NullNode.instance);
    when(ctx.snapshot()).thenReturn(ctx);

    caseInstance = new CaseInstance();
    caseInstance.setUuid(UUID.randomUUID());
    caseInstance.setState(CaseStatus.RUNNING);
    caseInstance.setCaseMetaModel(metaModel);
    caseInstance.setCaseContext(ctx);
    caseInstance.tenancyId = "tenant-1";

    org.mockito.Mockito.doAnswer(
            inv -> {
              io.casehub.engine.common.internal.event.CaseMutation mutation = inv.getArgument(0);
              if (mutation
                  instanceof io.casehub.engine.common.internal.event.CaseMutation.Evaluation eval) {
                eval.evaluator().accept(caseInstance);
              }
              return new io.casehub.engine.common.internal.event.MutationResult.EvaluationResult(
                  java.util.Set.of());
            })
        .when(evaluationSerializer)
        .submit(any(io.casehub.engine.common.internal.event.CaseMutation.class));

    when(traceIdProvider.currentTraceId()).thenReturn(java.util.Optional.empty());
    when(cbrRetrievalService.retrieve(any(), any())).thenReturn(CbrRetrievalResult.empty());
    when(dispatchBudget.availableCapacity(any())).thenReturn(Integer.MAX_VALUE);
    when(executionManager.getActiveWorkCount(any())).thenReturn(0);
    when(capabilityHealth.probe(any(), any(), any()))
        .thenReturn(new CapabilityHealth.CapabilityStatus.Ready());
    when(strategyResolver.resolve(eq(AgentRoutingStrategy.class), any()))
        .thenReturn(agentRoutingStrategy);
    when(agentRoutingStrategy.select(any(), any()))
        .thenReturn(RoutingResult.assigned("analyst-worker", "selected by test"));

    when(caseDefinitionRegistry.getCaseDefinition(metaModel))
        .thenAnswer(inv -> buildCurrentDefinition());
  }

  private CaseDefinition currentDefinition;

  private CaseDefinition buildCurrentDefinition() {
    return currentDefinition;
  }

  @Test
  void badFilterExpression_doesNotBlockSubsequentBindings() {
    ExpressionEvaluator badFilter = mock(ExpressionEvaluator.class);
    when(badFilter.type()).thenReturn("jq");
    when(badFilter.expression()).thenReturn(".invalid[[[");
    when(expressionEngineRegistry.evaluate(eq(badFilter), any(CaseContext.class)))
        .thenThrow(new IllegalArgumentException("bad JQ expression"));

    ExpressionEvaluator goodFilter = mock(ExpressionEvaluator.class);
    when(goodFilter.type()).thenReturn("jq");
    when(expressionEngineRegistry.evaluate(eq(goodFilter), any(CaseContext.class)))
        .thenReturn(true);

    Binding badBinding =
        Binding.builder()
            .name("bad-binding")
            .on(new ContextChangeTrigger(badFilter))
            .target(new CapabilityTarget(capability))
            .build();

    Binding goodBinding =
        Binding.builder()
            .name("good-binding")
            .on(new ContextChangeTrigger(goodFilter))
            .target(new CapabilityTarget(capability))
            .build();

    Worker worker =
        Worker.builder()
            .name("analyst-worker")
            .capabilityName("research")
            .function(
                new WorkerFunction.Sync<>(
                    Map.class, Map.class, (input, scope) -> WorkerResult.of(Map.of())))
            .build();

    currentDefinition =
        CaseDefinition.builder()
            .namespace("test")
            .name("Test")
            .version("1.0")
            .capabilities(capability)
            .workers(worker)
            .bindings(badBinding, goodBinding)
            .build();

    when(loopControl.select(any(), any())).thenAnswer(inv -> inv.getArgument(1));

    handler.handle(
        new CaseContextChangedEvent(
            caseInstance, caseInstance.getCaseContext(), ContextLayer.WORKING));

    verify(eventDispatcher).dispatch(any(WorkerScheduleEvent.class));
  }

  @Test
  void badWhenExpression_doesNotBlockSubsequentBindings() {
    ExpressionEvaluator passingFilter = mock(ExpressionEvaluator.class);
    when(expressionEngineRegistry.evaluate(eq(passingFilter), any(CaseContext.class)))
        .thenReturn(true);

    ExpressionEvaluator badWhen = mock(ExpressionEvaluator.class);
    when(badWhen.type()).thenReturn("mvel");
    when(badWhen.expression()).thenReturn("broken expression");
    when(expressionEngineRegistry.evaluate(eq(badWhen), any(CaseContext.class)))
        .thenThrow(new RuntimeException("MVEL parse error"));

    ExpressionEvaluator goodFilter = mock(ExpressionEvaluator.class);
    when(expressionEngineRegistry.evaluate(eq(goodFilter), any(CaseContext.class)))
        .thenReturn(true);

    Binding badBinding =
        Binding.builder()
            .name("bad-when-binding")
            .on(new ContextChangeTrigger(passingFilter))
            .when(badWhen)
            .target(new CapabilityTarget(capability))
            .build();

    Binding goodBinding =
        Binding.builder()
            .name("good-binding")
            .on(new ContextChangeTrigger(goodFilter))
            .target(new CapabilityTarget(capability))
            .build();

    Worker worker =
        Worker.builder()
            .name("analyst-worker")
            .capabilityName("research")
            .function(
                new WorkerFunction.Sync<>(
                    Map.class, Map.class, (input, scope) -> WorkerResult.of(Map.of())))
            .build();

    currentDefinition =
        CaseDefinition.builder()
            .namespace("test")
            .name("Test")
            .version("1.0")
            .capabilities(capability)
            .workers(worker)
            .bindings(badBinding, goodBinding)
            .build();

    when(loopControl.select(any(), any())).thenAnswer(inv -> inv.getArgument(1));

    handler.handle(
        new CaseContextChangedEvent(
            caseInstance, caseInstance.getCaseContext(), ContextLayer.WORKING));

    verify(eventDispatcher).dispatch(any(WorkerScheduleEvent.class));
  }
}
