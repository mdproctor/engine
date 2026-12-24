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
package io.casehub.engine.planning.subcase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.engine.CaseHubRuntime;
import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.GroupStatus;
import io.casehub.engine.common.internal.model.SubCaseGroup;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.SubCaseGroupRepository;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.engine.planning.event.SubCaseExecutionCompleted;
import io.casehub.engine.planning.plan.DefaultCasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.planning.store.NoOpPlanModelStore;
import io.casehub.engine.runtime.work.CaseResumptionService;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for new SubCaseCompletionService behaviors: event publishing and M-of-N REJECTED
 * PlanItem cancellation. See casehubio/engine#322.
 */
class SubCaseCompletionServiceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private BlackboardRegistry registry;
  private EventDispatcher mockDispatcher;
  private CaseResumptionService caseResumptionService;
  private CaseInstanceCache caseInstanceCache;
  private EventLogRepository eventLogRepository;
  private CaseHubRuntime caseHubRuntime;
  private SubCaseGroupRepository subCaseGroupRepository;
  private CaseInstanceRepository caseInstanceRepository;

  private final List<SubCaseGroupLifecycleEvent> capturedGroupEvents = new ArrayList<>();
  private final Consumer<SubCaseGroupLifecycleEvent> groupLifecycleEvents =
      capturedGroupEvents::add;

  private SubCaseCompletionService service;

  private UUID parentCaseId;
  private UUID childCaseId;

  @BeforeEach
  void setUp() {
    registry = new BlackboardRegistry(new NoOpPlanModelStore(), null);
    mockDispatcher = mock(EventDispatcher.class);
    caseResumptionService = mock(CaseResumptionService.class);
    caseInstanceCache = mock(CaseInstanceCache.class);
    eventLogRepository = mock(EventLogRepository.class);
    caseHubRuntime = mock(CaseHubRuntime.class);
    caseInstanceRepository = mock(CaseInstanceRepository.class);

    subCaseGroupRepository = mock(SubCaseGroupRepository.class);

    capturedGroupEvents.clear();

    var transitionService =
        new io.casehub.engine.planning.handler.PlanItemTransitionService(
            new NoOpPlanModelStore(),
            mockDispatcher,
            e -> {},
            new io.casehub.engine.planning.handler.CompoundCompletionEvaluator(mockDispatcher),
            java.util.Optional.empty(),
            registry,
            mock(io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository.class),
            java.util.Optional.empty());
    service =
        new SubCaseCompletionService(
            eventLogRepository,
            mock(JQEvaluator.class),
            caseInstanceCache,
            caseInstanceRepository,
            caseResumptionService,
            subCaseGroupRepository,
            caseHubRuntime,
            mockDispatcher,
            registry,
            groupLifecycleEvents,
            mock(io.casehub.engine.common.spi.CaseDefinitionRegistry.class),
            mock(io.casehub.api.engine.ExpressionEngineRegistry.class),
            transitionService);

    parentCaseId = UUID.randomUUID();
    childCaseId = UUID.randomUUID();
  }

  private EventLog subcaseStartedEntry(UUID parentId, UUID childId, boolean waitForCompletion) {
    EventLog entry = mock(EventLog.class);
    ObjectNode meta = MAPPER.createObjectNode();
    meta.put("childCaseId", childId.toString());
    meta.put("waitForCompletion", waitForCompletion);
    when(entry.getMetadata()).thenReturn(meta);
    when(entry.getCaseId()).thenReturn(parentId);
    when(entry.getWorkerId()).thenReturn(childId.toString());
    return entry;
  }

  private CaseLifecycleEvent completionEvent(UUID caseId) {
    return CaseLifecycleEvent.of(
        caseId, null, "CompleteCase", "CaseCompleted", "COMPLETED", null, "system", null);
  }

  private CaseLifecycleEvent completionEvent(UUID caseId, String tenancyId) {
    return CaseLifecycleEvent.of(
        caseId, tenancyId, "CompleteCase", "CaseCompleted", "COMPLETED", null, "system", null);
  }

  private CaseLifecycleEvent faultEvent(UUID caseId, String tenancyId) {
    return CaseLifecycleEvent.of(
        caseId, tenancyId, "FaultCase", "CaseFaulted", "FAULTED", null, "system", null);
  }

  private CaseLifecycleEvent cancelEvent(UUID caseId, String tenancyId) {
    return CaseLifecycleEvent.of(
        caseId, tenancyId, "CancelCase", "CaseCancelled", "CANCELLED", null, "system", null);
  }

  @Test
  void ungrouped_completion_publishes_subcase_execution_completed_event() {
    EventLog startedEntry = subcaseStartedEntry(parentCaseId, childCaseId, true);
    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    CaseInstance parent = mock(CaseInstance.class);
    when(parent.getUuid()).thenReturn(parentCaseId);
    when(caseInstanceCache.get(parentCaseId)).thenReturn(parent);

    service.handleCompletion(completionEvent(childCaseId));

    verify(mockDispatcher)
        .dispatch(eq(new SubCaseExecutionCompleted(parentCaseId, childCaseId, null)));
  }

  @Test
  void groupedCompletion_firesSubCaseGroupLifecycleEvent_forAllTransitions() {
    final String groupId = "test-group";
    ObjectNode meta = MAPPER.createObjectNode();
    meta.put("groupId", groupId);
    EventLog startedEntry = mock(EventLog.class);
    when(startedEntry.getMetadata()).thenReturn(meta);
    when(startedEntry.getCaseId()).thenReturn(parentCaseId);

    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    SubCaseGroup group = new SubCaseGroup();
    group.setGroupId(groupId);
    group.setParentCaseId(parentCaseId);
    group.setInstanceCount(3);
    group.setRequiredCount(2);
    group.setCompletedCount(1);
    group.setRejectedCount(0);
    when(subCaseGroupRepository.incrementCompleted(eq(parentCaseId), eq(groupId), any()))
        .thenReturn(group);

    service.handleCompletion(completionEvent(childCaseId));

    assertThat(capturedGroupEvents).hasSize(1);
    assertThat(capturedGroupEvents.get(0))
        .isEqualTo(
            new SubCaseGroupLifecycleEvent(
                parentCaseId,
                null,
                groupId,
                group.getInstanceCount(),
                group.getRequiredCount(),
                group.getCompletedCount(),
                group.getRejectedCount(),
                GroupStatus.IN_PROGRESS));
  }

  @Test
  void mofn_rejected_cancels_plan_item_in_registry() {
    // Set up a DELEGATED plan item in the registry
    DefaultCasePlanModel plan =
        (DefaultCasePlanModel) registry.getOrCreate(parentCaseId, "test-tenant");
    PlanItem subcaseItem = PlanItem.create("spawn-sites", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(subcaseItem);
    subcaseItem.tryMarkDispatching();
    subcaseItem.markDelegated();
    registry.indexForCompletion(parentCaseId, childCaseId.toString(), subcaseItem.id());

    service.failPlanItem(parentCaseId, "test-tenant", childCaseId, TaskStatus.CANCELLED);

    assertThat(subcaseItem.getStatus())
        .as("M-of-N REJECTED must cancel the SubCase PlanItem for observability")
        .isEqualTo(TaskStatus.CANCELLED);
  }

  @Test
  void failPlanItem_transitions_to_faulted_status() {
    DefaultCasePlanModel plan =
        (DefaultCasePlanModel) registry.getOrCreate(parentCaseId, "test-tenant");
    PlanItem subcaseItem = PlanItem.create("spawn-sites", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(subcaseItem);
    subcaseItem.tryMarkDispatching();
    subcaseItem.markDelegated();
    registry.indexForCompletion(parentCaseId, childCaseId.toString(), subcaseItem.id());

    service.failPlanItem(parentCaseId, "test-tenant", childCaseId, TaskStatus.FAULTED);

    assertThat(subcaseItem.getStatus())
        .as("failPlanItem with FAULTED must transition the PlanItem to FAULTED")
        .isEqualTo(TaskStatus.FAULTED);
  }

  @Test
  void ungrouped_completion_loads_parent_from_repository_on_cache_miss() {
    EventLog startedEntry = subcaseStartedEntry(parentCaseId, childCaseId, true);
    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    when(caseInstanceCache.get(parentCaseId)).thenReturn(null);

    CaseInstance parent = mock(CaseInstance.class);
    when(parent.getUuid()).thenReturn(parentCaseId);
    when(caseInstanceRepository.findByUuid(eq(parentCaseId), eq("test-tenant")))
        .thenReturn(java.util.Optional.of(parent));

    service.handleCompletion(completionEvent(childCaseId, "test-tenant"));

    verify(caseInstanceRepository).findByUuid(eq(parentCaseId), eq("test-tenant"));
    verify(caseInstanceCache).put(parent);
    verify(mockDispatcher)
        .dispatch(eq(new SubCaseExecutionCompleted(parentCaseId, childCaseId, "test-tenant")));
  }

  @Test
  void ungrouped_faulted_child_faults_parent_plan_item() {
    EventLog startedEntry = subcaseStartedEntry(parentCaseId, childCaseId, true);
    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    CaseInstance parent = mock(CaseInstance.class);
    when(parent.getUuid()).thenReturn(parentCaseId);
    when(caseInstanceCache.get(parentCaseId)).thenReturn(parent);

    DefaultCasePlanModel plan =
        (DefaultCasePlanModel) registry.getOrCreate(parentCaseId, "test-tenant");
    PlanItem subcaseItem = PlanItem.create("spawn-child", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(subcaseItem);
    subcaseItem.tryMarkDispatching();
    subcaseItem.markDelegated();
    registry.indexForCompletion(parentCaseId, childCaseId.toString(), subcaseItem.id());

    service.handleCompletion(faultEvent(childCaseId, "test-tenant"));

    assertThat(subcaseItem.getStatus())
        .as("faulted child must fault the parent PlanItem")
        .isEqualTo(TaskStatus.FAULTED);
    verify(caseResumptionService).resumeIfWaiting(eq(parent), any(), any(), any(), any());
    verify(mockDispatcher, org.mockito.Mockito.never())
        .dispatch(any(SubCaseExecutionCompleted.class));
  }

  @Test
  void ungrouped_cancelled_child_cancels_parent_plan_item() {
    EventLog startedEntry = subcaseStartedEntry(parentCaseId, childCaseId, true);
    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    CaseInstance parent = mock(CaseInstance.class);
    when(parent.getUuid()).thenReturn(parentCaseId);
    when(caseInstanceCache.get(parentCaseId)).thenReturn(parent);

    DefaultCasePlanModel plan =
        (DefaultCasePlanModel) registry.getOrCreate(parentCaseId, "test-tenant");
    PlanItem subcaseItem = PlanItem.create("spawn-child", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(subcaseItem);
    subcaseItem.tryMarkDispatching();
    subcaseItem.markDelegated();
    registry.indexForCompletion(parentCaseId, childCaseId.toString(), subcaseItem.id());

    service.handleCompletion(cancelEvent(childCaseId, "test-tenant"));

    assertThat(subcaseItem.getStatus())
        .as("cancelled child must cancel the parent PlanItem")
        .isEqualTo(TaskStatus.CANCELLED);
    verify(caseResumptionService).resumeIfWaiting(eq(parent), any(), any(), any(), any());
    verify(mockDispatcher, org.mockito.Mockito.never())
        .dispatch(any(SubCaseExecutionCompleted.class));
  }

  @Test
  void ungrouped_faulted_child_does_not_apply_output_mapping() {
    com.fasterxml.jackson.databind.node.ObjectNode metaWithMapping = MAPPER.createObjectNode();
    metaWithMapping.put("childCaseId", childCaseId.toString());
    metaWithMapping.put("waitForCompletion", true);
    metaWithMapping.put("outputMapping", ".result");
    EventLog startedEntry = mock(EventLog.class);
    when(startedEntry.getMetadata()).thenReturn(metaWithMapping);
    when(startedEntry.getCaseId()).thenReturn(parentCaseId);
    when(startedEntry.getWorkerId()).thenReturn(childCaseId.toString());

    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    CaseInstance parent = mock(CaseInstance.class);
    when(parent.getUuid()).thenReturn(parentCaseId);
    when(caseInstanceCache.get(parentCaseId)).thenReturn(parent);

    service.handleCompletion(faultEvent(childCaseId, "test-tenant"));

    verify(parent, org.mockito.Mockito.never()).getCaseContext();
  }
}
