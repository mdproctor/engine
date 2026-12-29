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
import io.casehub.engine.planning.plan.PlanItemDefinition.Primitive;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for DefaultCasePlanModel agenda management and milestone tracking. See
 * casehubio/engine#76. Milestone/Goal/Stage alignment: casehubio/engine#84.
 */
class DefaultCasePlanModelTest {

  private DefaultCasePlanModel plan;

  @BeforeEach
  void setUp() {
    plan = new DefaultCasePlanModel(UUID.randomUUID());
  }

  @Test
  void agenda_returns_only_pending_items_sorted_by_priority() {
    PlanItem low = PlanItem.create("b-low", ExecutorRef.of("w-low"), 1);
    PlanItem high = PlanItem.create("b-high", ExecutorRef.of("w-high"), 10);
    PlanItem running = PlanItem.create("b-run", ExecutorRef.of("w-run"), 99);
    running.markRunning();

    plan.addPlanItem(low);
    plan.addPlanItem(high);
    plan.addPlanItem(running);

    List<PlanItem> agenda = plan.getAgenda();
    assertThat(agenda).hasSize(2);
    assertThat(agenda.get(0).getBindingName()).isEqualTo("b-high");
    assertThat(agenda.get(1).getBindingName()).isEqualTo("b-low");
  }

  @Test
  void getTopPlanItems_respects_limit() {
    for (int i = 0; i < 5; i++) {
      plan.addPlanItem(PlanItem.create("b-" + i, ExecutorRef.of("w-" + i), i));
    }
    assertThat(plan.getTopPlanItems(3)).hasSize(3);
  }

  @Test
  void getTopPlanItems_handles_limit_larger_than_agenda() {
    plan.addPlanItem(PlanItem.create("b-a", ExecutorRef.of("w-a"), 0));
    assertThat(plan.getTopPlanItems(100)).hasSize(1);
  }

  @Test
  void getPlanItem_returns_by_id() {
    PlanItem item = PlanItem.create("b-a", ExecutorRef.of("w-a"), 0);
    plan.addPlanItem(item);
    assertThat(plan.getPlanItem(item.id())).contains(item);
  }

  @Test
  void removePlanItem_removes_from_agenda() {
    PlanItem item = PlanItem.create("b-a", ExecutorRef.of("w-a"), 0);
    plan.addPlanItem(item);
    plan.removePlanItem(item.id());
    assertThat(plan.getAgenda()).isEmpty();
  }

  @Test
  void focus_and_rationale_roundtrip() {
    plan.setFocus("analysis");
    plan.setFocusRationale("high-value documents detected");
    assertThat(plan.getFocus()).contains("analysis");
    assertThat(plan.getFocusRationale()).contains("high-value documents detected");
  }

  @Test
  void extensible_kv_roundtrip() {
    plan.put("custom-key", 42);
    assertThat(plan.get("custom-key", Integer.class)).contains(42);
  }

  @Test
  void hasActivePlanItem_true_for_pending_item() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(item);
    assertThat(plan.hasActivePlanItem("binding-a")).isTrue();
  }

  @Test
  void hasActivePlanItem_true_for_running_item() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    item.markRunning();
    plan.addPlanItem(item);
    assertThat(plan.hasActivePlanItem("binding-a")).isTrue();
  }

  @Test
  void hasActivePlanItem_false_for_completed_item() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    item.markRunning();
    item.markCompleted();
    plan.addPlanItem(item);
    assertThat(plan.hasActivePlanItem("binding-a")).isFalse();
  }

  @Test
  void hasActivePlanItem_false_when_no_item() {
    assertThat(plan.hasActivePlanItem("binding-a")).isFalse();
  }

  @Test
  void hasActivePlanItem_false_for_faulted_item() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    item.markFaulted();
    plan.addPlanItem(item);
    assertThat(plan.hasActivePlanItem("binding-a")).isFalse();
  }

  @Test
  void addPlanItemIfAbsent_returns_true_when_no_active_item() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    assertThat(plan.addPlanItemIfAbsent(item)).isTrue();
    assertThat(plan.getAgenda()).hasSize(1);
  }

  @Test
  void addPlanItemIfAbsent_returns_false_when_pending_item_exists() {
    PlanItem first = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    PlanItem second = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItemIfAbsent(first);
    assertThat(plan.addPlanItemIfAbsent(second)).isFalse();
    assertThat(plan.getAgenda()).hasSize(1);
  }

  @Test
  void addPlanItemIfAbsent_returns_false_when_running_item_exists() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItemIfAbsent(item);
    item.markRunning();
    PlanItem second = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    assertThat(plan.addPlanItemIfAbsent(second)).isFalse();
  }

  @Test
  void addPlanItemIfAbsent_returns_false_when_prior_item_is_completed() {
    PlanItem first = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItemIfAbsent(first);
    first.markRunning();
    first.markCompleted();
    PlanItem second = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    assertThat(plan.addPlanItemIfAbsent(second))
        .as("COMPLETED PlanItems must not be replaced — prevents duplicate dispatch")
        .isFalse();
  }

  @Test
  void concurrent_addPlanItemIfAbsent_for_same_binding_adds_exactly_one() throws Exception {
    int threads = 10;
    java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(threads);
    java.util.concurrent.atomic.AtomicInteger addedCount =
        new java.util.concurrent.atomic.AtomicInteger(0);

    for (int i = 0; i < threads; i++) {
      int idx = i;
      Thread t =
          new Thread(
              () -> {
                try {
                  start.await();
                  PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-" + idx), 0);
                  if (plan.addPlanItemIfAbsent(item)) addedCount.incrementAndGet();
                } catch (InterruptedException ignored) {
                } finally {
                  done.countDown();
                }
              });
      t.start();
    }

    start.countDown();
    done.await(5, java.util.concurrent.TimeUnit.SECONDS);

    assertThat(addedCount.get())
        .as("Exactly one thread should have added the PlanItem")
        .isEqualTo(1);
    assertThat(plan.getAgenda()).hasSize(1);
  }

  @Test
  void getTopPlanItems_with_zero_limit_returns_empty() {
    plan.addPlanItem(PlanItem.create("b-a", ExecutorRef.of("w-a"), 5));
    plan.addPlanItem(PlanItem.create("b-b", ExecutorRef.of("w-b"), 3));
    assertThat(plan.getTopPlanItems(0))
        .as("getTopPlanItems(0) must return empty, not all items")
        .isEmpty();
  }

  @Test
  void get_returns_empty_when_type_does_not_match() {
    plan.put("count", 42);
    assertThat(plan.get("count", String.class))
        .as("get() must return empty when stored type does not match — no ClassCastException")
        .isEmpty();
    assertThat(plan.get("count", Integer.class)).contains(42);
  }

  // --- DELEGATED state integration in plan model ---

  @Test
  void addPlanItemIfAbsent_returns_false_when_delegated_item_exists() {
    // A DELEGATED item is active — must block duplicate scheduling
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("unknown"), 0);
    plan.addPlanItemIfAbsent(item);
    item.tryMarkDispatching();
    item.markDelegated();
    PlanItem second = PlanItem.create("binding-a", ExecutorRef.of("unknown"), 0);
    assertThat(plan.addPlanItemIfAbsent(second))
        .as("DELEGATED item must block new PlanItem for same binding")
        .isFalse();
  }

  @Test
  void getPlanItemByBindingName_returns_delegated_item() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(item);
    item.tryMarkDispatching();
    item.markDelegated();
    assertThat(plan.getPlanItemByBindingName("binding-a"))
        .as("DELEGATED item must be findable by binding name")
        .contains(item);
  }

  @Test
  void hasActivePlanItem_returns_true_for_delegated() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(item);
    item.tryMarkDispatching();
    item.markDelegated();
    assertThat(plan.hasActivePlanItem("binding-a"))
        .as("DELEGATED item counts as active — must block re-trigger")
        .isTrue();
  }

  @Test
  void agenda_excludes_delegated_items() {
    PlanItem pending = PlanItem.create("b-pending", ExecutorRef.of("unknown"), 0);
    PlanItem delegated = PlanItem.create("b-delegated", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(pending);
    plan.addPlanItem(delegated);
    delegated.tryMarkDispatching();
    delegated.markDelegated();

    List<PlanItem> agenda = plan.getAgenda();
    assertThat(agenda).containsExactly(pending);
  }

  // --- restorePlanItem() ---

  @Test
  void restorePlanItem_makesItemFindableByIdAndBinding() {
    UUID caseId = UUID.randomUUID();
    DefaultCasePlanModel model = new DefaultCasePlanModel(caseId);
    String planItemId = UUID.randomUUID().toString();
    PlanItem item =
        PlanItem.restore(
            planItemId, "task-binding", null, null, TaskStatus.DELEGATED, Instant.now());

    model.restorePlanItem(item);

    assertThat(model.getPlanItem(planItemId)).contains(item);
    assertThat(model.getPlanItemByBindingName("task-binding")).contains(item);
  }

  @Test
  void restorePlanItem_doesNotAddToAgenda() {
    UUID caseId = UUID.randomUUID();
    DefaultCasePlanModel model = new DefaultCasePlanModel(caseId);
    PlanItem item =
        PlanItem.restore(
            UUID.randomUUID().toString(), "task", null, null, TaskStatus.DELEGATED, Instant.now());

    model.restorePlanItem(item);

    // agenda only shows PENDING items
    assertThat(model.getAgenda()).isEmpty();
  }

  // --- findPlanItemByBindingName (any-status lookup) ---

  @Test
  void findPlanItemByBindingName_returnsCompletedItem() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(item);
    item.markRunning();
    item.markCompleted();
    assertThat(plan.findPlanItemByBindingName("binding-a"))
        .as("findPlanItemByBindingName must return items regardless of status")
        .contains(item);
  }

  @Test
  void findPlanItemByBindingName_returnsFaultedItem() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(item);
    item.markRunning();
    item.markFaulted();
    assertThat(plan.findPlanItemByBindingName("binding-a")).contains(item);
  }

  @Test
  void findPlanItemByBindingName_returnsPendingItem() {
    PlanItem item = PlanItem.create("binding-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(item);
    assertThat(plan.findPlanItemByBindingName("binding-a")).contains(item);
  }

  @Test
  void findPlanItemByBindingName_emptyForUnknown() {
    assertThat(plan.findPlanItemByBindingName("unknown")).isEmpty();
  }

  // --- evaluateCompletion fixes ---

  @Test
  void evaluateCompletion_excludesPrimitiveChildren() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .child(new Primitive("p1", "step", ExecutorRef.of("internal"), null))
            .binding("worker-a", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);
    PlanItem item = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(item);
    item.markRunning();
    item.markCompleted();

    assertThat(plan.evaluateCompletion("c1"))
        .as("Primitive children must not block completion — only scoped bindings count")
        .isTrue();
  }

  @Test
  void evaluateCompletion_mOfN_countsOnlyCompleted() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .binding("worker-b", Participation.PARTICIPANT)
            .completion(CompletionSemantics.mOfN(1))
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem faulted = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(faulted);
    faulted.markFaulted();

    assertThat(plan.evaluateCompletion("c1"))
        .as("MOfN must count only COMPLETED, not any terminal — FAULTED should not satisfy m=1")
        .isFalse();
  }

  @Test
  void evaluateCompletion_firstWins_doesNotCompleteOnFault() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .completion(CompletionSemantics.firstWins())
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem faulted = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(faulted);
    faulted.markFaulted();

    assertThat(plan.evaluateCompletion("c1"))
        .as("FirstWins must count only COMPLETED — FAULTED should not trigger completion")
        .isFalse();
  }

  @Test
  void evaluateCompletion_all_countsOnlyCompleted() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .binding("worker-b", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem completed = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(completed);
    completed.markRunning();
    completed.markCompleted();

    PlanItem faulted = PlanItem.create("worker-b", ExecutorRef.of("worker-b"), 0);
    plan.addPlanItem(faulted);
    faulted.markFaulted();

    assertThat(plan.evaluateCompletion("c1"))
        .as("All semantics must require all COMPLETED — one FAULTED means not complete")
        .isFalse();
  }

  // --- evaluateUnreachability ---

  @Test
  void evaluateUnreachability_all_unreachableWhenAnyParticipantFaulted() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .binding("worker-b", Participation.PARTICIPANT)
            .completion(CompletionSemantics.all())
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem faulted = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(faulted);
    faulted.markFaulted();

    assertThat(plan.evaluateUnreachability("c1"))
        .as("All semantics: any terminal non-COMPLETED participant makes completion unreachable")
        .isTrue();
  }

  @Test
  void evaluateUnreachability_mOfN_unreachableWhenRemainingCantReachM() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .binding("worker-b", Participation.PARTICIPANT)
            .binding("worker-c", Participation.PARTICIPANT)
            .completion(CompletionSemantics.mOfN(2))
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem completed = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(completed);
    completed.markRunning();
    completed.markCompleted();

    PlanItem faultedB = PlanItem.create("worker-b", ExecutorRef.of("worker-b"), 0);
    plan.addPlanItem(faultedB);
    faultedB.markFaulted();

    PlanItem faultedC = PlanItem.create("worker-c", ExecutorRef.of("worker-c"), 0);
    plan.addPlanItem(faultedC);
    faultedC.markFaulted();

    assertThat(plan.evaluateUnreachability("c1"))
        .as("MOfN(2): completedCount(1) + liveCount(0) < m(2) → unreachable")
        .isTrue();
  }

  @Test
  void evaluateUnreachability_firstWins_unreachableWhenAllTerminalNoneCompleted() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .binding("worker-b", Participation.PARTICIPANT)
            .completion(CompletionSemantics.firstWins())
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem faulted = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(faulted);
    faulted.markFaulted();

    PlanItem cancelled = PlanItem.create("worker-b", ExecutorRef.of("worker-b"), 0);
    plan.addPlanItem(cancelled);
    cancelled.markCancelled();

    assertThat(plan.evaluateUnreachability("c1"))
        .as("FirstWins: all terminal, none COMPLETED → unreachable")
        .isTrue();
  }

  @Test
  void evaluateUnreachability_mOfN_notUnreachableWhenStillPossible() {
    var compound =
        PlanItemDefinition.Compound.builder("compound")
            .id("c1")
            .binding("worker-a", Participation.PARTICIPANT)
            .binding("worker-b", Participation.PARTICIPANT)
            .binding("worker-c", Participation.PARTICIPANT)
            .completion(CompletionSemantics.mOfN(2))
            .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);

    PlanItem completed = PlanItem.create("worker-a", ExecutorRef.of("worker-a"), 0);
    plan.addPlanItem(completed);
    completed.markRunning();
    completed.markCompleted();

    PlanItem faulted = PlanItem.create("worker-b", ExecutorRef.of("worker-b"), 0);
    plan.addPlanItem(faulted);
    faulted.markFaulted();

    PlanItem running = PlanItem.create("worker-c", ExecutorRef.of("worker-c"), 0);
    plan.addPlanItem(running);
    running.markRunning();

    assertThat(plan.evaluateUnreachability("c1"))
        .as("MOfN(2): completedCount(1) + liveCount(1) >= m(2) → still reachable")
        .isFalse();
  }

  @Test
  void evaluateUnreachability_structuralChild_faultedCompoundMakesAllUnreachable() {
    var inner =
        PlanItemDefinition.Compound.builder("inner-compound")
            .id("inner")
            .completion(CompletionSemantics.all())
            .build();
    var outer =
        PlanItemDefinition.Compound.builder("outer-compound")
            .id("outer")
            .child(inner)
            .completion(CompletionSemantics.all())
            .build();
    plan.registerDefinition(outer);
    plan.tryDefinitionTransition("inner", TaskStatus.PENDING, TaskStatus.RUNNING);
    plan.tryDefinitionTransition("inner", TaskStatus.RUNNING, TaskStatus.FAULTED);

    assertThat(plan.evaluateUnreachability("outer"))
        .as("All semantics: a FAULTED structural Compound child makes the parent unreachable")
        .isTrue();
  }

  // ---------------------------------------------------------------------------

}
