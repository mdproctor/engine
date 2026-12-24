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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.Participation;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CompoundCompletedEvent;
import io.casehub.engine.planning.plan.CompletionSemantics;
import io.casehub.engine.planning.plan.DefaultCasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
import io.casehub.engine.planning.plan.PlanItemDefinition;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class TerminateCompoundTest {

  private EventDispatcher eventDispatcher;
  private CompoundCompletionEvaluator evaluator;
  private UUID caseId;

  private PlanItemTransitionService transitionService;

  @BeforeEach
  void setUp() {
    eventDispatcher = mock(EventDispatcher.class);
    evaluator = new CompoundCompletionEvaluator(eventDispatcher);
    transitionService = mock(PlanItemTransitionService.class);
    org.mockito.Mockito.doAnswer(
            inv -> {
              PlanItem item = inv.getArgument(2);
              TaskStatus target = inv.getArgument(3);
              item.markCancelled();
              return true;
            })
        .when(transitionService)
        .transition(
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.any(),
            org.mockito.ArgumentMatchers.eq(TaskStatus.CANCELLED),
            org.mockito.ArgumentMatchers.any());
    evaluator.setTransitionService(transitionService);
    caseId = UUID.randomUUID();
  }

  @Test
  void terminateCompound_cancelsRunningChildrenAndNestedCompounds() {
    var inner =
        PlanItemDefinition.Compound.builder("inner")
            .id("inner")
            .binding("binding-c", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    var outer =
        PlanItemDefinition.Compound.builder("outer")
            .id("outer")
            .child(inner)
            .binding("binding-a", Participation.PARTICIPANT)
            .binding("binding-b", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(outer);
    model.tryDefinitionTransition("outer", TaskStatus.PENDING, TaskStatus.RUNNING);
    model.tryDefinitionTransition("inner", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem itemA = PlanItem.create("binding-a", ExecutorRef.of("w-a"), 0);
    model.addPlanItem(itemA);
    itemA.markRunning();

    PlanItem itemB = PlanItem.create("binding-b", ExecutorRef.of("w-b"), 0);
    model.addPlanItem(itemB);
    itemB.markRunning();

    PlanItem itemC = PlanItem.create("binding-c", ExecutorRef.of("w-c"), 0);
    model.addPlanItem(itemC);
    itemC.markRunning();

    evaluator.terminateCompound(caseId, "tenant-1", model, "outer", TaskStatus.COMPLETED);

    assertThat(model.getDefinitionStatus("outer")).isEqualTo(TaskStatus.COMPLETED);
    assertThat(itemA.getStatus()).isEqualTo(TaskStatus.CANCELLED);
    assertThat(itemB.getStatus()).isEqualTo(TaskStatus.CANCELLED);
    assertThat(model.getDefinitionStatus("inner")).isEqualTo(TaskStatus.CANCELLED);
    assertThat(itemC.getStatus()).isEqualTo(TaskStatus.CANCELLED);
  }

  @Test
  void terminateCompound_doesNotCancelAlreadyTerminalItems() {
    var compound =
        PlanItemDefinition.Compound.builder("comp")
            .id("comp")
            .binding("binding-a", Participation.PARTICIPANT)
            .binding("binding-b", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(compound);
    model.tryDefinitionTransition("comp", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem completed = PlanItem.create("binding-a", ExecutorRef.of("w-a"), 0);
    model.addPlanItem(completed);
    completed.markRunning();
    completed.markCompleted();

    PlanItem running = PlanItem.create("binding-b", ExecutorRef.of("w-b"), 0);
    model.addPlanItem(running);
    running.markRunning();

    evaluator.terminateCompound(caseId, "tenant-1", model, "comp", TaskStatus.COMPLETED);

    assertThat(completed.getStatus())
        .as("Already COMPLETED items must not be overwritten")
        .isEqualTo(TaskStatus.COMPLETED);
    assertThat(running.getStatus()).isEqualTo(TaskStatus.CANCELLED);
  }

  @Test
  void terminateCompound_emitsCompoundCompletedEvent() {
    var compound =
        PlanItemDefinition.Compound.builder("comp")
            .id("comp")
            .binding("binding-a", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(compound);
    model.tryDefinitionTransition("comp", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("w-a"), 0);
    model.addPlanItem(item);
    item.markRunning();

    evaluator.terminateCompound(caseId, "tenant-1", model, "comp", TaskStatus.FAULTED);

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher).dispatch(captor.capture());
    assertThat(captor.getValue().compoundId()).isEqualTo("comp");
    assertThat(model.getDefinitionStatus("comp")).isEqualTo(TaskStatus.FAULTED);
  }

  @Test
  void terminateCompound_evaluatesParentCompoundAfterTermination() {
    var inner =
        PlanItemDefinition.Compound.builder("inner")
            .id("inner")
            .binding("leaf", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    var outer =
        PlanItemDefinition.Compound.builder("outer")
            .id("outer")
            .child(inner)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(outer);
    model.tryDefinitionTransition("outer", TaskStatus.PENDING, TaskStatus.RUNNING);
    model.tryDefinitionTransition("inner", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem item = PlanItem.create("leaf", ExecutorRef.of("w-leaf"), 0);
    model.addPlanItem(item);
    item.markRunning();

    evaluator.terminateCompound(caseId, "tenant-1", model, "inner", TaskStatus.COMPLETED);

    assertThat(model.getDefinitionStatus("inner")).isEqualTo(TaskStatus.COMPLETED);
    assertThat(model.getDefinitionStatus("outer"))
        .as("Parent compound should complete when its only Compound child completes")
        .isEqualTo(TaskStatus.COMPLETED);

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher, times(2)).dispatch(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(CompoundCompletedEvent::compoundId)
        .containsExactly("inner", "outer");
  }
}
