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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.CaseContext;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.context.WritableLayer;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.JudgmentTarget;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.context.BridgeResolver;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.jq.ValidationResult;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseMetaModel;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.event.PlanItemObsoleteEvent;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.planning.store.NoOpPlanModelStore;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class PlanItemCompletionApplierTest {

  private PlanItemCompletionApplier applier;
  private BlackboardRegistry registry;
  private io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository crossTenantRepository;
  private io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;
  private EventDispatcher eventDispatcher;

  private Consumer<PlanItemStateChangedEvent> stateChangedEvents;
  private Consumer<PlanItemObsoleteEvent> obsoleteEvents;
  private JQEvaluator jqEvaluator;
  private CaseDefinitionRegistry caseDefinitionRegistry;

  private static final UUID CASE_ID = UUID.randomUUID();
  private static final String PLAN_ITEM_ID = "pi-001";
  private static final String TENANCY_ID = "test-tenant";

  @SuppressWarnings("unchecked")
  @BeforeEach
  void setUp() {
    registry = mock(BlackboardRegistry.class);
    caseInstanceLoader = mock(io.casehub.engine.common.spi.loader.CaseInstanceLoader.class);
    eventDispatcher = mock(EventDispatcher.class);
    stateChangedEvents = mock(Consumer.class);
    obsoleteEvents = mock(Consumer.class);
    jqEvaluator = mock(JQEvaluator.class);
    caseDefinitionRegistry = mock(CaseDefinitionRegistry.class);

    crossTenantRepository =
        mock(io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository.class);
    var transitionService =
        new io.casehub.engine.planning.handler.PlanItemTransitionService(
            new NoOpPlanModelStore(),
            eventDispatcher,
            stateChangedEvents,
            new io.casehub.engine.planning.handler.CompoundCompletionEvaluator(eventDispatcher),
            java.util.Optional.empty(),
            registry,
            crossTenantRepository,
            java.util.Optional.empty());
    applier =
        new PlanItemCompletionApplier(
            registry,
            caseInstanceLoader,
            eventDispatcher,
            jqEvaluator,
            mock(BridgeResolver.class),
            caseDefinitionRegistry,
            obsoleteEvents,
            transitionService);
  }

  @Test
  void completed_marks_planItem_and_fires_context_changed() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    mockCaseInstance();

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(item).markCompleted();
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void rejected_marks_planItem_and_fires_state_changed_event() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    mockCaseInstance();

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.REJECTED, null, null);

    verify(item).markRejected();
    verify(stateChangedEvents).accept(any(PlanItemStateChangedEvent.class));
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void faulted_marks_planItem_and_fires_state_changed_event() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    mockCaseInstance();

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.FAULTED, null, null);

    verify(item).markFaulted();
    verify(stateChangedEvents).accept(any(PlanItemStateChangedEvent.class));
  }

  @Test
  void obsolete_marks_planItem_and_fires_obsolete_event() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    mockCaseInstance();

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.OBSOLETE, null, null);

    verify(item).markObsolete();
    verify(obsoleteEvents).accept(any(PlanItemObsoleteEvent.class));
  }

  @Test
  void cancelled_marks_planItem() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    mockCaseInstance();

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.CANCELLED, null, null);

    verify(item).markCancelled();
  }

  @Test
  void planItem_not_found_does_nothing() {
    CasePlanModel plan = mock(CasePlanModel.class);
    when(registry.get(CASE_ID)).thenReturn(Optional.of(plan));
    when(plan.getPlanItem(PLAN_ITEM_ID)).thenReturn(Optional.empty());

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(eventDispatcher, never()).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void no_casePlanModel_does_nothing() {
    when(registry.get(CASE_ID)).thenReturn(Optional.empty());

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(eventDispatcher, never()).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void caseInstance_not_found_still_transitions_but_no_context_changed() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    when(caseInstanceLoader.load(CASE_ID, null)).thenReturn(null);

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(item).markCompleted();
    verify(eventDispatcher, never()).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void already_terminal_planItem_skips_silently() {
    PlanItem item = mockPlanItem(TaskStatus.COMPLETED);
    org.mockito.Mockito.doThrow(new IllegalStateException("already terminal"))
        .when(item)
        .markCompleted();
    mockCaseInstance();

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(eventDispatcher, never()).dispatch(any(CaseContextChangedEvent.class));
  }

  @Test
  void suspend_marks_planItem_suspended() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);

    applier.applySuspend(CASE_ID, PLAN_ITEM_ID);

    verify(item).markSuspended();
  }

  @Test
  void resume_marks_planItem_resumed_when_suspended() {
    PlanItem item = mockPlanItem(TaskStatus.SUSPENDED);

    applier.applyResume(CASE_ID, PLAN_ITEM_ID);

    verify(item).markResumed();
  }

  @Test
  void resume_skips_when_not_suspended() {
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);

    applier.applyResume(CASE_ID, PLAN_ITEM_ID);

    verify(item, never()).markResumed();
  }

  @Test
  void null_resolution_evaluates_outputMapping_against_empty_object() {
    JudgmentTarget target =
        JudgmentTarget.builder()
            .prompt("Resolve ticket")
            .title("Resolve ticket")
            .outputMapping("{ status: \"RESOLVED\" }")
            .build();
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    when(item.getTarget()).thenReturn(target);
    CaseInstance instance = mockCaseInstance();

    ObjectMapper mapper = new ObjectMapper();
    ValidationResult vr = mock(ValidationResult.class);
    when(vr.ok()).thenReturn(true);
    when(vr.output()).thenReturn(List.of(mapper.createObjectNode().put("status", "RESOLVED")));
    when(jqEvaluator.eval(eq("{ status: \"RESOLVED\" }"), any(JsonNode.class))).thenReturn(vr);

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(item).markCompleted();
    verify(instance.getCaseContext()).set(eq("status"), eq("RESOLVED"));
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  private PlanItem mockPlanItem(TaskStatus status) {
    CasePlanModel plan = mock(CasePlanModel.class);
    PlanItem item = mock(PlanItem.class);
    when(registry.get(CASE_ID)).thenReturn(Optional.of(plan));
    when(plan.getPlanItem(PLAN_ITEM_ID)).thenReturn(Optional.of(item));
    when(item.getStatus()).thenReturn(status);
    when(item.id()).thenReturn(PLAN_ITEM_ID);
    when(item.getBindingName()).thenReturn("test-binding");
    return item;
  }

  @Test
  void completed_withOutputMapping_handlesNullConflictResolverStrategy() {
    JudgmentTarget target =
        JudgmentTarget.builder()
            .prompt("Review judgment")
            .title("Review")
            .outputMapping("{ approved: .approved }")
            .build();
    PlanItem item = mockPlanItem(TaskStatus.DELEGATED);
    when(item.getTarget()).thenReturn(target);
    when(item.getBindingName()).thenReturn("judgment-binding");

    CaseInstance instance = mockCaseInstance();
    CaseMetaModel metaModel = mock(CaseMetaModel.class);
    when(instance.getCaseMetaModel()).thenReturn(metaModel);

    CaseDefinition def =
        CaseDefinition.builder()
            .namespace("test")
            .name("judgment-test")
            .version("1.0.0")
            .binding(Binding.builder().name("judgment-binding").judgment(target).on("true").build())
            .build();
    when(caseDefinitionRegistry.getCaseDefinition(metaModel)).thenReturn(def);

    ObjectMapper mapper = new ObjectMapper();
    ValidationResult vr = mock(ValidationResult.class);
    when(vr.ok()).thenReturn(true);
    when(vr.output()).thenReturn(List.of(mapper.createObjectNode().put("approved", true)));
    when(jqEvaluator.eval(eq("{ approved: .approved }"), any(JsonNode.class))).thenReturn(vr);

    applier.apply(CASE_ID, PLAN_ITEM_ID, TaskStatus.COMPLETED, null, null);

    verify(item).markCompleted();
    verify(instance.getCaseContext()).set(eq("approved"), eq(true));
    verify(eventDispatcher).dispatch(any(CaseContextChangedEvent.class));
  }

  private CaseInstance mockCaseInstance() {
    CaseInstance instance = mock(CaseInstance.class);
    CaseContext context = mock(CaseContext.class);
    WritableLayer workingLayer = mock(WritableLayer.class);
    when(caseInstanceLoader.load(CASE_ID, null)).thenReturn(instance);
    // PlanItemTransitionService reads the instance from the cross-tenant repo for CONTEXT_CHANGED
    when(crossTenantRepository.findByUuid(CASE_ID)).thenReturn(Optional.of(instance));
    when(instance.getUuid()).thenReturn(CASE_ID);
    when(instance.getCaseContext()).thenReturn(context);
    when(context.snapshot()).thenReturn(context);
    when(context.layer(ContextLayer.WORKING)).thenReturn(workingLayer);
    instance.tenancyId = TENANCY_ID;
    return instance;
  }
}
