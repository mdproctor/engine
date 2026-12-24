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
package io.casehub.work.engine.recovery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.persistence.memory.InMemoryPlanModelStore;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.casehub.engine.runtime.context.CaseContextImpl;
import io.casehub.engine.runtime.quarkus.VertxEventDispatcher;
import io.casehub.work.api.WorkItem;
import io.casehub.work.api.WorkItemStatus;
import io.casehub.work.api.spi.WorkItemStore;
import io.casehub.work.engine.PlanItemRef;
import io.casehub.work.memory.InMemoryWorkItemStore;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

@QuarkusTest
class HumanTaskRecoveryServiceTest {

  @Inject HumanTaskRecoveryService recoveryService;
  @Inject BlackboardRegistry registry;
  @Inject PlanModelStore planModelStore;
  @Inject WorkItemStore workItemStore;
  @Inject CaseInstanceRepository caseInstanceRepository;
  @Inject VertxEventDispatcher eventDispatcher;

  private UUID caseId;
  private String planItemId;
  private String callerRef;

  @BeforeEach
  void setUp() {
    if (planModelStore instanceof InMemoryPlanModelStore mem) {
      mem.clear();
    }
    if (workItemStore instanceof InMemoryWorkItemStore mem) {
      mem.clear();
    }
    caseId = UUID.randomUUID();
    planItemId = UUID.randomUUID().toString();
    callerRef = PlanItemRef.encode(caseId, planItemId);

    planModelStore.save(
        PlanItemSaveRequest.primitive(
            caseId,
            planItemId,
            "review-task",
            TaskStatus.DELEGATED,
            Instant.now(),
            TargetType.HUMAN_TASK,
            null,
            "test-tenant",
            null,
            null,
            null),
        "test-tenant");

    // Set up CaseInstance so PlanItemCompletionApplier can fire CONTEXT_CHANGED
    CaseInstance instance = new CaseInstance();
    instance.setUuid(caseId);
    instance.setState(io.casehub.api.model.CaseStatus.RUNNING);
    instance.setCaseContext(new CaseContextImpl(Map.of("stage", "review")));
    caseInstanceRepository.save(instance, "test-tenant");
  }

  @AfterEach
  void tearDown() {
    if (planModelStore instanceof InMemoryPlanModelStore mem) {
      mem.clear();
    }
    if (workItemStore instanceof InMemoryWorkItemStore mem) {
      mem.clear();
    }
    registry.evict(caseId);
  }

  @Test
  void onStart_transitionsPlanItemWhenWorkItemIsCompleted() {
    createWorkItem(callerRef, WorkItemStatus.COMPLETED);

    AtomicBoolean contextChangedFired = new AtomicBoolean(false);
    eventDispatcher.registerDirect(
        CaseContextChangedEvent.class, e -> contextChangedFired.set(true));

    recoveryService.init();

    assertThat(lookupStatus()).isEqualTo(TaskStatus.COMPLETED);
    await().atMost(Duration.ofSeconds(2)).untilTrue(contextChangedFired);
  }

  @Test
  void onStart_transitionsPlanItemToRejectedWhenWorkItemIsRejected() {
    createWorkItem(callerRef, WorkItemStatus.REJECTED);
    recoveryService.init();
    assertThat(lookupStatus()).isEqualTo(TaskStatus.REJECTED);
  }

  @Test
  void onStart_transitionsPlanItemToFaultedWhenWorkItemIsExpired() {
    createWorkItem(callerRef, WorkItemStatus.EXPIRED);
    recoveryService.init();
    assertThat(lookupStatus()).isEqualTo(TaskStatus.FAULTED);
  }

  @Test
  void onStart_skipsWhenWorkItemIsStillInFlight() {
    createWorkItem(callerRef, WorkItemStatus.IN_PROGRESS);
    recoveryService.init();
    assertThat(lookupStatus()).isEqualTo(TaskStatus.DELEGATED);
  }

  @Test
  void onStart_skipsWhenNoMatchingWorkItemFound() {
    recoveryService.init();
    assertThat(lookupStatus()).isEqualTo(TaskStatus.DELEGATED);
  }

  @Test
  void onStart_isIdempotent_whenPlanItemAlreadyTerminal() {
    createWorkItem(callerRef, WorkItemStatus.COMPLETED);
    recoveryService.init();
    recoveryService.init();
    assertThat(lookupStatus()).isEqualTo(TaskStatus.COMPLETED);
  }

  private TaskStatus lookupStatus() {
    return planModelStore.findByCaseId(caseId, "test-tenant").stream()
        .filter(r -> r.planItemId().equals(planItemId))
        .findFirst()
        .map(io.casehub.engine.common.internal.model.PlanItemRecord::status)
        .orElseThrow();
  }

  private WorkItem createWorkItem(String ref, WorkItemStatus status) {
    WorkItem w =
        WorkItem.builder()
            .id(UUID.randomUUID())
            .callerRef(ref)
            .title("Test WorkItem")
            .status(status)
            .createdAt(Instant.now())
            .build();
    return workItemStore.put(w);
  }
}
