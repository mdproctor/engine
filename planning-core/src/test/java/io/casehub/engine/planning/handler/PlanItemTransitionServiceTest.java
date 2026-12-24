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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.event.OutcomeDisposition;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository;
import io.casehub.engine.common.spi.PlanAdaptationEvaluator;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

class PlanItemTransitionServiceTest {

  private UUID caseId;
  private String tenancyId;
  private PlanModelStore planModelStore;
  private EventDispatcher eventDispatcher;
  private CompoundCompletionEvaluator completionEvaluator;
  private PlanAdaptationEvaluator adaptationEvaluator;
  private BlackboardRegistry registry;
  private CrossTenantCaseInstanceRepository caseInstanceRepository;
  private CasePlanModel plan;
  private List<PlanItemStateChangedEvent> stateEvents;
  private PlanItemTransitionService service;

  @BeforeEach
  void setUp() {
    caseId = UUID.randomUUID();
    tenancyId = "test-tenant";
    planModelStore = mock(PlanModelStore.class);
    eventDispatcher = mock(EventDispatcher.class);
    completionEvaluator = mock(CompoundCompletionEvaluator.class);
    adaptationEvaluator = mock(PlanAdaptationEvaluator.class);
    registry = mock(BlackboardRegistry.class);
    caseInstanceRepository = mock(CrossTenantCaseInstanceRepository.class);
    plan = mock(CasePlanModel.class);
    stateEvents = new ArrayList<>();
    Consumer<PlanItemStateChangedEvent> stateEventConsumer = stateEvents::add;

    when(registry.get(caseId)).thenReturn(Optional.of(plan));

    CaseInstance ci = mock(CaseInstance.class);
    var caseContext = mock(io.casehub.api.context.CaseContext.class);
    when(ci.getCaseContext()).thenReturn(caseContext);
    when(caseContext.snapshot()).thenReturn(caseContext);
    when(ci.getUuid()).thenReturn(caseId);
    when(caseInstanceRepository.findByUuid(caseId)).thenReturn(Optional.of(ci));

    service =
        new PlanItemTransitionService(
            planModelStore,
            eventDispatcher,
            stateEventConsumer,
            completionEvaluator,
            Optional.of(adaptationEvaluator),
            registry,
            caseInstanceRepository,
            Optional.empty());
  }

  private PlanItem runningItem(String bindingName) {
    PlanItem pi = PlanItem.create(bindingName, ExecutorRef.of("worker"), 0);
    pi.markRunning();
    return pi;
  }

  // --- TransitionContext tests ---

  @Test
  void standardContextHasNoDispositionAndIsNotCascading() {
    TransitionContext ctx = TransitionContext.standard();
    assertThat(ctx.isCascading()).isFalse();
    assertThat(ctx.disposition()).isEmpty();
    assertThat(ctx.cascadeParentCompoundId()).isEmpty();
  }

  @Test
  void cascadingContextCarriesParentCompoundId() {
    TransitionContext ctx = TransitionContext.withinCascade("compound-1");
    assertThat(ctx.isCascading()).isTrue();
    assertThat(ctx.cascadeParentCompoundId()).contains("compound-1");
  }

  @Test
  void dispositionContextCarriesDisposition() {
    TransitionContext ctx = TransitionContext.withDisposition(OutcomeDisposition.REROUTE);
    assertThat(ctx.disposition()).contains(OutcomeDisposition.REROUTE);
  }

  // --- COMPLETED transition ---

  @Test
  void completedTransitionRunsFullProtocol() {
    PlanItem item = runningItem("worker-a");

    service.transition(caseId, tenancyId, item, TaskStatus.COMPLETED, TransitionContext.standard());

    assertThat(item.getStatus()).isEqualTo(TaskStatus.COMPLETED);
    verify(planModelStore).updateStatus(item.id(), TaskStatus.COMPLETED, tenancyId);
    assertThat(stateEvents).hasSize(1);
    assertThat(stateEvents.getFirst().newStatus()).isEqualTo(TaskStatus.COMPLETED);

    InOrder order = Mockito.inOrder(adaptationEvaluator, completionEvaluator);
    order
        .verify(adaptationEvaluator)
        .evaluateAdaptation(caseId, tenancyId, "worker-a", TaskStatus.COMPLETED);
    order.verify(completionEvaluator).evaluate(caseId, tenancyId, plan, "worker-a");

    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- FAULTED with dispositions ---

  @Test
  void faultedDefaultRunsFullProtocol() {
    PlanItem item = runningItem("worker-a");

    service.transition(caseId, tenancyId, item, TaskStatus.FAULTED, TransitionContext.standard());

    assertThat(item.getStatus()).isEqualTo(TaskStatus.FAULTED);
    verify(adaptationEvaluator)
        .evaluateAdaptation(caseId, tenancyId, "worker-a", TaskStatus.FAULTED);
    verify(completionEvaluator).evaluate(caseId, tenancyId, plan, "worker-a");
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void faultedWithRerouteSuppressesAdaptationAndCompoundEval() {
    PlanItem item = runningItem("worker-a");

    service.transition(
        caseId,
        tenancyId,
        item,
        TaskStatus.FAULTED,
        TransitionContext.withDisposition(OutcomeDisposition.REROUTE));

    assertThat(item.getStatus()).isEqualTo(TaskStatus.FAULTED);
    verify(planModelStore).updateStatus(item.id(), TaskStatus.FAULTED, tenancyId);
    assertThat(stateEvents).hasSize(1);
    verifyNoInteractions(adaptationEvaluator);
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void faultedWithFaultDispositionSuppressesContextChanged() {
    PlanItem item = runningItem("worker-a");

    service.transition(
        caseId,
        tenancyId,
        item,
        TaskStatus.FAULTED,
        TransitionContext.withDisposition(OutcomeDisposition.FAULT));

    assertThat(item.getStatus()).isEqualTo(TaskStatus.FAULTED);
    verify(adaptationEvaluator).evaluateAdaptation(any(), any(), any(), eq(TaskStatus.FAULTED));
    verify(completionEvaluator).evaluate(any(), any(), any(), any());
    verify(eventDispatcher, never()).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- Cascading context ---

  @Test
  void cascadingContextSuppressesCompoundEvalAndContextChanged() {
    PlanItem item = runningItem("worker-a");

    service.transition(
        caseId,
        tenancyId,
        item,
        TaskStatus.CANCELLED,
        TransitionContext.withinCascade("compound-1"));

    assertThat(item.getStatus()).isEqualTo(TaskStatus.CANCELLED);
    verify(planModelStore).updateStatus(any(), eq(TaskStatus.CANCELLED), any());
    assertThat(stateEvents).hasSize(1);
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    verify(eventDispatcher, never()).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- Adaptation failure resilience ---

  @Test
  void adaptationFailureDoesNotPreventCompoundEval() {
    PlanItem item = runningItem("worker-a");
    doThrow(new RuntimeException("bad config"))
        .when(adaptationEvaluator)
        .evaluateAdaptation(any(), any(), any(), any());

    service.transition(caseId, tenancyId, item, TaskStatus.COMPLETED, TransitionContext.standard());

    verify(completionEvaluator).evaluate(any(), any(), any(), any());
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- CANCELLED, REJECTED — compound eval but no adaptation ---

  @Test
  void cancelledTransitionRunsCompoundEvalButNotAdaptation() {
    PlanItem item = runningItem("worker-a");

    service.transition(caseId, tenancyId, item, TaskStatus.CANCELLED, TransitionContext.standard());

    assertThat(item.getStatus()).isEqualTo(TaskStatus.CANCELLED);
    verifyNoInteractions(adaptationEvaluator);
    verify(completionEvaluator).evaluate(caseId, tenancyId, plan, "worker-a");
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- OBSOLETE — no compound eval, no adaptation ---

  @Test
  void obsoleteTransitionSkipsCompoundEvalAndAdaptation() {
    PlanItem item = runningItem("worker-a");

    service.transition(caseId, tenancyId, item, TaskStatus.OBSOLETE, TransitionContext.standard());

    assertThat(item.getStatus()).isEqualTo(TaskStatus.OBSOLETE);
    verifyNoInteractions(adaptationEvaluator);
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- ESCALATED — non-terminal, no compound eval ---

  @Test
  void escalatedTransitionEmitsEventAndContextChangedButDoesNotPersist() {
    PlanItem item = PlanItem.create("worker-a", ExecutorRef.of("worker"), 0);

    service.transition(caseId, tenancyId, item, TaskStatus.ESCALATED, TransitionContext.standard());

    assertThat(item.getStatus()).isEqualTo(TaskStatus.ESCALATED);
    verify(planModelStore, never()).updateStatus(any(), any(), any());
    verifyNoInteractions(adaptationEvaluator);
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  // --- CAS failure — no effects ---

  @Test
  void failedCasProducesNoEffects() {
    PlanItem item = runningItem("worker-a");
    item.markCompleted();

    service.transition(caseId, tenancyId, item, TaskStatus.COMPLETED, TransitionContext.standard());

    verify(planModelStore, never()).updateStatus(any(), any(), any());
    assertThat(stateEvents).isEmpty();
    verifyNoInteractions(adaptationEvaluator);
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    verify(eventDispatcher, never()).dispatch(any());
  }
}
