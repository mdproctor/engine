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
package io.casehub.engine.planning.plan;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.model.Participation;
import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.coordination.TaskStatus;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ReplaceCompoundAtomicityTest {

  private DefaultCasePlanModel plan;

  @BeforeEach
  void setUp() {
    plan = new DefaultCasePlanModel(UUID.randomUUID());
  }

  private PlanItemDefinition.Compound compound(String id, String... bindings) {
    var builder =
        PlanItemDefinition.Compound.builder(id)
            .id(id)
            .completion(CompletionSemantics.all())
            .dispatchMode(DispatchMode.CHOREOGRAPHED);
    for (String b : bindings) {
      builder.child(
          new PlanItemDefinition.Primitive(
              id + "-" + b, "Step " + b, ExecutorRef.of("w-" + b), null));
      builder.binding(b, Participation.PARTICIPANT);
    }
    return builder.build();
  }

  @Test
  void replaceCompound_preservesRunningStatus() {
    var original = compound("goal", "cap-a");
    plan.registerDefinition(original);
    plan.tryDefinitionTransition("goal", TaskStatus.PENDING, TaskStatus.RUNNING);

    var replacement = compound("goal", "cap-d");
    plan.replaceCompound("goal", replacement, 1);

    assertThat(plan.getDefinitionStatus("goal"))
        .as("Compound must stay RUNNING after replacement — not reset to PENDING")
        .isEqualTo(TaskStatus.RUNNING);
  }

  @Test
  void replaceCompound_obsoletesDisplacedItems() {
    var original = compound("goal", "binding-a", "binding-b");
    plan.registerDefinition(original);
    plan.tryDefinitionTransition("goal", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem delegated = PlanItem.create("binding-a", ExecutorRef.of("w-a"), 0);
    plan.addPlanItem(delegated);
    delegated.tryMarkDispatching();
    delegated.markDelegated();

    PlanItem running = PlanItem.create("binding-b", ExecutorRef.of("w-b"), 0);
    plan.addPlanItem(running);
    running.markRunning();

    var replacement = compound("goal", "binding-c");
    plan.replaceCompound("goal", replacement, 1);

    assertThat(delegated.getStatus())
        .as("Displaced DELEGATED items must be transitioned to OBSOLETE")
        .isEqualTo(TaskStatus.OBSOLETE);
    assertThat(running.getStatus())
        .as("Displaced RUNNING items must be transitioned to OBSOLETE")
        .isEqualTo(TaskStatus.OBSOLETE);
  }

  @Test
  void replaceCompound_recursivelyRemovesNestedCompounds() {
    var inner =
        PlanItemDefinition.Compound.builder("inner")
            .id("inner")
            .binding("inner-binding", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    var outer =
        PlanItemDefinition.Compound.builder("goal")
            .id("goal")
            .child(inner)
            .binding("outer-binding", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    plan.registerDefinition(outer);

    var replacement = compound("goal", "new-binding");
    plan.replaceCompound("goal", replacement, 1);

    assertThat(plan.getDefinition("inner"))
        .as("Nested compound definitions must be recursively removed")
        .isNull();
    assertThat(plan.getChildrenOf("goal")).doesNotContain("inner");
  }

  @Test
  void replaceCompound_preservesCompletedItems() {
    var original = compound("goal", "binding-a", "binding-b");
    plan.registerDefinition(original);
    plan.tryDefinitionTransition("goal", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem completed = PlanItem.create("binding-a", ExecutorRef.of("w-a"), 0);
    plan.addPlanItem(completed);
    completed.markRunning();
    completed.markCompleted();

    PlanItem pending = PlanItem.create("binding-b", ExecutorRef.of("w-b"), 0);
    plan.addPlanItem(pending);

    var replacement = compound("goal", "binding-c");
    plan.replaceCompound("goal", replacement, 1);

    assertThat(completed.getStatus())
        .as("Already COMPLETED items must not be changed")
        .isEqualTo(TaskStatus.COMPLETED);
  }
}
