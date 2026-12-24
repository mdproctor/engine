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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemType;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.spi.CrossTenantPlanModelStore;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.work.api.WorkItemRef;
import io.casehub.work.api.WorkItemStatus;
import io.casehub.work.api.spi.WorkItemCreator;
import io.casehub.work.api.spi.WorkItemLifecycle;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TerminalCaseWorkItemCancellerTest {

  private static final UUID CASE_ID = UUID.randomUUID();
  private static final String TENANCY_ID = "tenant-1";
  private static final String PLAN_ITEM_ID = "pi-001";

  private CrossTenantPlanModelStore crossTenantStore;
  private PlanModelStore planModelStore;
  private WorkItemCreator workItemCreator;
  private WorkItemLifecycle workItemLifecycle;
  private TerminalCaseWorkItemCanceller canceller;

  @BeforeEach
  void setUp() {
    crossTenantStore = mock(CrossTenantPlanModelStore.class);
    planModelStore = mock(PlanModelStore.class);
    workItemCreator = mock(WorkItemCreator.class);
    workItemLifecycle = mock(WorkItemLifecycle.class);
    canceller =
        new TerminalCaseWorkItemCanceller(
            crossTenantStore, planModelStore, workItemCreator, workItemLifecycle);
  }

  @Test
  void cancels_delegated_workItems_when_case_completes() {
    CaseLifecycleEvent event =
        CaseLifecycleEvent.of(
            CASE_ID, TENANCY_ID, "CompleteCase", "CaseCompleted", "COMPLETED", null, null, null);

    PlanItemRecord record = planItemRecord();
    when(crossTenantStore.findDelegatedCrossTenant(CASE_ID)).thenReturn(List.of(record));

    UUID workItemId = UUID.randomUUID();
    WorkItemRef ref = workItemRef(workItemId);
    when(workItemCreator.findActiveByCallerRef(any())).thenReturn(Optional.of(ref));

    canceller.onCaseLifecycle(event);

    verify(workItemLifecycle).cancel(eq(workItemId), eq("casehub-engine"), contains("COMPLETED"));
    verify(planModelStore).updateStatus(eq(PLAN_ITEM_ID), eq(TaskStatus.CANCELLED), eq(TENANCY_ID));
  }

  @Test
  void ignores_non_terminal_case_status() {
    CaseLifecycleEvent event =
        CaseLifecycleEvent.of(
            CASE_ID, TENANCY_ID, "StartCase", "CaseStarted", "RUNNING", null, null, null);

    canceller.onCaseLifecycle(event);

    verify(crossTenantStore, never()).findDelegatedCrossTenant(any());
  }

  @Test
  void handles_missing_active_workItem_gracefully() {
    CaseLifecycleEvent event =
        CaseLifecycleEvent.of(
            CASE_ID, TENANCY_ID, "CompleteCase", "CaseCompleted", "COMPLETED", null, null, null);

    PlanItemRecord record = planItemRecord();
    when(crossTenantStore.findDelegatedCrossTenant(CASE_ID)).thenReturn(List.of(record));
    when(workItemCreator.findActiveByCallerRef(any())).thenReturn(Optional.empty());

    canceller.onCaseLifecycle(event);

    verify(workItemLifecycle, never()).cancel(any(), any(), any());
    verify(planModelStore).updateStatus(eq(PLAN_ITEM_ID), eq(TaskStatus.CANCELLED), eq(TENANCY_ID));
  }

  @Test
  void isolates_per_item_failures() {
    CaseLifecycleEvent event =
        CaseLifecycleEvent.of(
            CASE_ID, TENANCY_ID, "CompleteCase", "CaseCompleted", "FAULTED", null, null, null);

    PlanItemRecord failing = planItemRecord("pi-fail");
    PlanItemRecord succeeding = planItemRecord("pi-ok");
    when(crossTenantStore.findDelegatedCrossTenant(CASE_ID))
        .thenReturn(List.of(failing, succeeding));

    when(workItemCreator.findActiveByCallerRef(contains("pi-fail")))
        .thenThrow(new RuntimeException("simulated failure"));
    when(workItemCreator.findActiveByCallerRef(contains("pi-ok"))).thenReturn(Optional.empty());

    canceller.onCaseLifecycle(event);

    verify(planModelStore).updateStatus(eq("pi-ok"), eq(TaskStatus.CANCELLED), eq(TENANCY_ID));
  }

  private PlanItemRecord planItemRecord() {
    return planItemRecord(PLAN_ITEM_ID);
  }

  private PlanItemRecord planItemRecord(String planItemId) {
    return new PlanItemRecord(
        CASE_ID,
        planItemId,
        "binding",
        TaskStatus.DELEGATED,
        Instant.now(),
        null,
        TargetType.HUMAN_TASK,
        null,
        TENANCY_ID,
        null,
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
        null,
        null,
        false,
        null,
        0);
  }

  private WorkItemRef workItemRef(UUID id) {
    return new WorkItemRef(
        id,
        WorkItemStatus.PENDING,
        null,
        null,
        null,
        null,
        null,
        TENANCY_ID,
        null,
        null,
        null,
        null);
  }
}
