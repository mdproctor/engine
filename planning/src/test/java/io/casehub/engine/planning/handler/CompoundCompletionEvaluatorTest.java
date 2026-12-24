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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.casehub.api.model.coordination.ExecutorRef;
import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.internal.event.CompoundCompletedEvent;
import io.casehub.engine.planning.plan.CompletionSemantics;
import io.casehub.engine.planning.plan.DefaultCasePlanModel;
import io.casehub.engine.planning.plan.PlanItemDefinition;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class CompoundCompletionEvaluatorTest {

  private EventDispatcher eventDispatcher;
  private CompoundCompletionEvaluator evaluator;
  private UUID caseId;

  @BeforeEach
  void setUp() {
    eventDispatcher = mock(EventDispatcher.class);
    evaluator = new CompoundCompletionEvaluator(eventDispatcher);
    caseId = UUID.randomUUID();
  }

  private PlanItemDefinition.Primitive primitive(String id) {
    return new PlanItemDefinition.Primitive(id, id, ExecutorRef.of("worker"), null);
  }

  private PlanItemDefinition.Compound compoundWithBindings(
      String id, List<String> bindingNames, CompletionSemantics semantics) {
    var builder = PlanItemDefinition.Compound.builder(id).id(id).completion(semantics);
    for (String name : bindingNames) {
      builder.child(primitive(name));
      builder.binding(name, io.casehub.api.model.Participation.PARTICIPANT);
    }
    return builder.build();
  }

  private io.casehub.engine.planning.plan.PlanItem addCompletedItem(
      DefaultCasePlanModel model, String bindingName) {
    var item =
        io.casehub.engine.planning.plan.PlanItem.create(
            bindingName, ExecutorRef.of("w-" + bindingName), 0);
    model.addPlanItem(item);
    item.markRunning();
    item.markCompleted();
    return item;
  }

  private io.casehub.engine.planning.plan.PlanItem addFaultedItem(
      DefaultCasePlanModel model, String bindingName) {
    var item =
        io.casehub.engine.planning.plan.PlanItem.create(
            bindingName, ExecutorRef.of("w-" + bindingName), 0);
    model.addPlanItem(item);
    item.markFaulted();
    return item;
  }

  // ── ALL semantics ─────────────────────────────────────────────────────────

  @Test
  void all_semantics_not_complete_when_bindings_pending() {
    var parent = compoundWithBindings("parent", List.of("c1", "c2"), CompletionSemantics.all());
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    evaluator.evaluate(caseId, "tenant-1", model, "c1");
    verify(eventDispatcher, never()).dispatch(any());
  }

  @Test
  void all_semantics_completes_when_all_bindings_completed() {
    var parent = compoundWithBindings("parent", List.of("c1", "c2"), CompletionSemantics.all());
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    addCompletedItem(model, "c1");
    addCompletedItem(model, "c2");

    evaluator.evaluate(caseId, "tenant-1", model, "c2");

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher).dispatch(captor.capture());
    assertThat(captor.getValue().compoundId()).isEqualTo("parent");
  }

  @Test
  void all_semantics_faulted_binding_triggers_unreachability() {
    var parent = compoundWithBindings("parent", List.of("c1", "c2"), CompletionSemantics.all());
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    addCompletedItem(model, "c1");
    addFaultedItem(model, "c2");

    evaluator.evaluate(caseId, "tenant-1", model, "c2");

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher).dispatch(captor.capture());
    assertThat(captor.getValue().compoundId()).isEqualTo("parent");
    assertThat(model.getDefinitionStatus("parent")).isEqualTo(TaskStatus.FAULTED);
  }

  // ── M_OF_N semantics ──────────────────────────────────────────────────────

  @Test
  void m_of_n_completes_at_threshold() {
    var parent =
        compoundWithBindings("parent", List.of("c1", "c2", "c3"), CompletionSemantics.mOfN(2));
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    addCompletedItem(model, "c1");
    evaluator.evaluate(caseId, "tenant-1", model, "c1");
    verify(eventDispatcher, never()).dispatch(any());

    addCompletedItem(model, "c2");
    evaluator.evaluate(caseId, "tenant-1", model, "c2");
    verify(eventDispatcher).dispatch(any());
  }

  @Test
  void m_of_n_does_not_fire_below_threshold() {
    var parent =
        compoundWithBindings("parent", List.of("c1", "c2", "c3"), CompletionSemantics.mOfN(2));
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    addCompletedItem(model, "c1");
    evaluator.evaluate(caseId, "tenant-1", model, "c1");
    verify(eventDispatcher, never()).dispatch(any());
  }

  // ── FIRST_WINS semantics ──────────────────────────────────────────────────

  @Test
  void first_wins_completes_on_first_completed() {
    var parent =
        compoundWithBindings("parent", List.of("c1", "c2"), CompletionSemantics.firstWins());
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    addCompletedItem(model, "c1");
    evaluator.evaluate(caseId, "tenant-1", model, "c1");
    verify(eventDispatcher).dispatch(any());
  }

  // ── Propagation ───────────────────────────────────────────────────────────

  @Test
  void completion_propagates_to_parent_compound() {
    var inner = compoundWithBindings("inner", List.of("leaf1", "leaf2"), CompletionSemantics.all());
    var outer =
        PlanItemDefinition.Compound.builder("outer")
            .id("outer")
            .child(inner)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(outer);

    addCompletedItem(model, "leaf1");
    addCompletedItem(model, "leaf2");

    evaluator.evaluate(caseId, "tenant-1", model, "leaf2");

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher, times(2)).dispatch(captor.capture());
    var events = captor.getAllValues();
    assertThat(events)
        .extracting(CompoundCompletedEvent::compoundId)
        .containsExactly("inner", "outer");
  }

  @Test
  void propagation_stops_when_parent_not_complete() {
    var inner = compoundWithBindings("inner", List.of("leaf1"), CompletionSemantics.all());
    var sibling = compoundWithBindings("sibling", List.of("s1"), CompletionSemantics.all());
    var outer =
        PlanItemDefinition.Compound.builder("outer")
            .id("outer")
            .child(inner)
            .child(sibling)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(outer);

    addCompletedItem(model, "leaf1");

    evaluator.evaluate(caseId, "tenant-1", model, "leaf1");

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher, times(1)).dispatch(captor.capture());
    assertThat(captor.getValue().compoundId()).isEqualTo("inner");
  }

  // ── Edge cases ────────────────────────────────────────────────────────────

  @Test
  void evaluate_with_changed_item_not_in_any_compound_is_noop() {
    var model = new DefaultCasePlanModel(caseId);
    evaluator.evaluate(caseId, "tenant-1", model, "nonexistent");
    verify(eventDispatcher, never()).dispatch(any());
  }

  @Test
  void already_completed_compound_does_not_fire_again() {
    var parent = compoundWithBindings("parent", List.of("c1"), CompletionSemantics.all());
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    addCompletedItem(model, "c1");
    model.tryDefinitionTransition("parent", TaskStatus.PENDING, TaskStatus.RUNNING);
    model.tryDefinitionTransition("parent", TaskStatus.RUNNING, TaskStatus.COMPLETED);

    evaluator.evaluate(caseId, "tenant-1", model, "c1");
    verify(eventDispatcher, never()).dispatch(any());
  }

  @Test
  void runtime_added_compound_child_included_in_evaluation() {
    var c1 = compoundWithBindings("c1", List.of("c1-leaf"), CompletionSemantics.all());
    var parent =
        PlanItemDefinition.Compound.builder("parent")
            .id("parent")
            .child(c1)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(parent);

    var c2 = compoundWithBindings("c2", List.of("c2-leaf"), CompletionSemantics.all());
    model.addChild("parent", c2);

    addCompletedItem(model, "c1-leaf");
    evaluator.evaluate(caseId, "tenant-1", model, "c1-leaf");
    verify(eventDispatcher, times(1)).dispatch(any());

    addCompletedItem(model, "c2-leaf");
    evaluator.evaluate(caseId, "tenant-1", model, "c2-leaf");
    verify(eventDispatcher, times(3)).dispatch(any());
  }

  @Test
  void three_level_nesting_propagates_fully() {
    var leaf = compoundWithBindings("leaf", List.of("leaf-w"), CompletionSemantics.all());
    var mid =
        PlanItemDefinition.Compound.builder("mid")
            .id("mid")
            .child(leaf)
            .completion(CompletionSemantics.all())
            .build();
    var top =
        PlanItemDefinition.Compound.builder("top")
            .id("top")
            .child(mid)
            .completion(CompletionSemantics.all())
            .build();
    var model = new DefaultCasePlanModel(caseId);
    model.registerDefinition(top);

    addCompletedItem(model, "leaf-w");

    evaluator.evaluate(caseId, "tenant-1", model, "leaf-w");

    var captor = ArgumentCaptor.forClass(CompoundCompletedEvent.class);
    verify(eventDispatcher, times(3)).dispatch(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(CompoundCompletedEvent::compoundId)
        .containsExactly("leaf", "mid", "top");
  }
}
