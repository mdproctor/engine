# Planning Robustness Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1390-planning-robustness/2026-12-13-planning-robustness-design.md`
**Focal issue:** #1390 — Planning robustness: compounds, transitions, replanning, compensation
**Issue group:** #1390

**Goal:** Fix 13 confirmed planning defects that cause cases to hang
silently, by introducing a unified transition protocol, correcting
compound completion semantics, making replanning atomic, and fixing
compensation to actually run.

**Architecture:** A new `PlanItemTransitionService` becomes the single
path for all outcome transitions, enforcing a consistent protocol
(CAS → persist → event → adaptation → compound eval → CONTEXT_CHANGED).
All existing handlers delegate to it. Compound completion is fixed to
count only COMPLETED items and exclude Primitive definitions. Replanning
uses a per-case ReadWriteLock for atomicity. Compensation sources from
the durable PlanItemStore instead of the evicted in-memory plan.

**Tech Stack:** Java 21, Quarkus 3.39.3, ConcurrentHashMap, ReentrantReadWriteLock, CDI

## Global Constraints

- Quarkus `3.39.3`, casehub `0.4-SNAPSHOT`
- All new classes in `planning-core` module unless stated otherwise
- Tests must be `*Test.java` (never `*IT.java` — surefire, not failsafe)
- Inject repos by SPI interface, never concrete class
- `TESTCONTAINERS_RYUK_DISABLED=true` for all test runs
- `mvn install -DskipTests -q` before module-specific test runs
- JQ evaluates working layer only
- All commits reference issue: `Refs #1390`

---

## Batch 1: PlanItemTransitionService — the spine

After this batch: a unified transition service exists, all handlers
delegate to it, existing tests pass. The transition service enforces the
effect matrix for every outcome transition.

### Task 1: TransitionContext and PlanItemTransitionService

**Files:**
- Create: `planning-core/src/main/java/io/casehub/engine/planning/handler/TransitionContext.java`
- Create: `planning-core/src/main/java/io/casehub/engine/planning/handler/PlanItemTransitionService.java`
- Create: `planning-core/src/test/java/io/casehub/engine/planning/handler/PlanItemTransitionServiceTest.java`

**Interfaces:**
- Consumes: `PlanItemStore.updateStatus(planItemId, status, tenancyId)`, `EventDispatcher.dispatch(event)`, `CompoundCompletionEvaluator.evaluate(caseId, tenancyId, plan, bindingName)`, `DefaultPlanAdaptationEvaluator.evaluateAdaptation(caseId, tenancyId, bindingName, status)`
- Produces: `PlanItemTransitionService.transition(UUID caseId, String tenancyId, PlanItem item, TaskStatus targetStatus, TransitionContext context)`, `TransitionContext.standard()`, `TransitionContext.withDisposition(OutcomeDisposition)`, `TransitionContext.withinCascade(String parentCompoundId)`

- [ ] **Step 1: Write failing test for TransitionContext**

```java
// PlanItemTransitionServiceTest.java
@Test
void standardContextHasNoDispositionAndIsNotCascading() {
    TransitionContext ctx = TransitionContext.standard();
    assertThat(ctx.isCascading()).isFalse();
    assertThat(ctx.disposition()).isEmpty();
    assertThat(ctx.cascadeParentCompoundId()).isEmpty();
}

@Test
void cascadingContextSuppressesCompoundEvalAndContextChanged() {
    TransitionContext ctx = TransitionContext.withinCascade("compound-1");
    assertThat(ctx.isCascading()).isTrue();
    assertThat(ctx.cascadeParentCompoundId()).contains("compound-1");
}

@Test
void dispositionContextCarriesDisposition() {
    TransitionContext ctx = TransitionContext.withDisposition(OutcomeDisposition.REROUTE);
    assertThat(ctx.disposition()).contains(OutcomeDisposition.REROUTE);
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest=PlanItemTransitionServiceTest#standardContextHasNoDispositionAndIsNotCascading -q`
Expected: FAIL — class not found

- [ ] **Step 3: Implement TransitionContext**

```java
// TransitionContext.java
package io.casehub.engine.planning.handler;

import io.casehub.api.model.OutcomeDisposition;
import java.util.Optional;

public record TransitionContext(
    boolean cascading,
    Optional<String> cascadeParentCompoundId,
    Optional<OutcomeDisposition> disposition
) {
    public static TransitionContext standard() {
        return new TransitionContext(false, Optional.empty(), Optional.empty());
    }

    public static TransitionContext withinCascade(String parentCompoundId) {
        return new TransitionContext(true, Optional.of(parentCompoundId), Optional.empty());
    }

    public static TransitionContext withDisposition(OutcomeDisposition disposition) {
        return new TransitionContext(false, Optional.empty(), Optional.of(disposition));
    }

    public boolean isCascading() { return cascading; }
}
```

- [ ] **Step 4: Run TransitionContext tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest=PlanItemTransitionServiceTest -q`
Expected: PASS

- [ ] **Step 5: Write failing test for transition protocol — COMPLETED path**

```java
@Test
void completedTransitionRunsFullProtocol() {
    // Setup: mock PlanItemStore, EventDispatcher, CompoundCompletionEvaluator,
    // PlanAdaptationEvaluator, CasePlanModel
    // PlanItem in RUNNING status

    service.transition(caseId, tenancyId, item, TaskStatus.COMPLETED,
        TransitionContext.standard());

    // Verify protocol order:
    // 1. PlanItem status is now COMPLETED
    assertThat(item.getStatus()).isEqualTo(TaskStatus.COMPLETED);
    // 2. PlanItemStore.updateStatus called
    verify(planItemStore).updateStatus(item.getPlanItemId(), TaskStatus.COMPLETED, tenancyId);
    // 3. PlanItemStateChangedEvent dispatched
    verify(eventDispatcher).dispatch(argThat(e ->
        e instanceof PlanItemStateChangedEvent pse
        && pse.newStatus() == TaskStatus.COMPLETED));
    // 4. Adaptation evaluated (before compound eval)
    InOrder order = inOrder(adaptationEvaluator, completionEvaluator);
    order.verify(adaptationEvaluator).evaluateAdaptation(
        caseId, tenancyId, item.getBindingName(), TaskStatus.COMPLETED);
    // 5. Compound completion evaluated
    order.verify(completionEvaluator).evaluate(caseId, tenancyId, plan, item.getBindingName());
    // 6. CONTEXT_CHANGED dispatched
    verify(eventDispatcher).dispatch(argThat(e ->
        e instanceof CaseContextChangedEvent));
}
```

- [ ] **Step 6: Write failing tests for disposition variants**

```java
@Test
void faultedWithRerouteSuppressesAdaptationAndCompoundEval() {
    service.transition(caseId, tenancyId, item, TaskStatus.FAULTED,
        TransitionContext.withDisposition(OutcomeDisposition.REROUTE));

    assertThat(item.getStatus()).isEqualTo(TaskStatus.FAULTED);
    verify(planItemStore).updateStatus(any(), eq(TaskStatus.FAULTED), any());
    verify(eventDispatcher).dispatch(argThat(e -> e instanceof PlanItemStateChangedEvent));
    verifyNoInteractions(adaptationEvaluator);
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    // CONTEXT_CHANGED still fires for REROUTE
    verify(eventDispatcher).dispatch(argThat(e -> e instanceof CaseContextChangedEvent));
}

@Test
void faultedWithFaultDispositionSuppressesContextChanged() {
    service.transition(caseId, tenancyId, item, TaskStatus.FAULTED,
        TransitionContext.withDisposition(OutcomeDisposition.FAULT));

    verify(adaptationEvaluator).evaluateAdaptation(any(), any(), any(), eq(TaskStatus.FAULTED));
    verify(completionEvaluator).evaluate(any(), any(), any(), any());
    verify(eventDispatcher, never()).dispatch(argThat(e -> e instanceof CaseContextChangedEvent));
}

@Test
void cascadingContextSuppressesCompoundEvalAndContextChanged() {
    service.transition(caseId, tenancyId, item, TaskStatus.CANCELLED,
        TransitionContext.withinCascade("compound-1"));

    assertThat(item.getStatus()).isEqualTo(TaskStatus.CANCELLED);
    verify(planItemStore).updateStatus(any(), eq(TaskStatus.CANCELLED), any());
    verify(eventDispatcher).dispatch(argThat(e -> e instanceof PlanItemStateChangedEvent));
    verify(completionEvaluator, never()).evaluate(any(), any(), any(), any());
    verify(eventDispatcher, never()).dispatch(argThat(e -> e instanceof CaseContextChangedEvent));
}

@Test
void adaptationFailureDoesNotPreventCompoundEval() {
    doThrow(new RuntimeException("bad config"))
        .when(adaptationEvaluator).evaluateAdaptation(any(), any(), any(), any());

    service.transition(caseId, tenancyId, item, TaskStatus.COMPLETED,
        TransitionContext.standard());

    // Compound eval still runs despite adaptation failure
    verify(completionEvaluator).evaluate(any(), any(), any(), any());
}
```

- [ ] **Step 7: Implement PlanItemTransitionService**

```java
// PlanItemTransitionService.java
package io.casehub.engine.planning.handler;

import io.casehub.api.model.OutcomeDisposition;
import io.casehub.api.model.TaskStatus;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.engine.common.spi.PlanItemStore;
import io.casehub.engine.common.spi.event.PlanItemStateChangedEvent;
import io.casehub.engine.planning.adaptation.DefaultPlanAdaptationEvaluator;
import io.casehub.engine.planning.plan.CasePlanModel;
import io.casehub.engine.planning.plan.PlanItem;
// ... imports

public class PlanItemTransitionService {

    private final PlanItemStore planItemStore;
    private final EventDispatcher eventDispatcher;
    private final CompoundCompletionEvaluator completionEvaluator;
    private final DefaultPlanAdaptationEvaluator adaptationEvaluator;
    // ... BlackboardRegistry for plan lookup

    public void transition(UUID caseId, String tenancyId,
                           PlanItem item, TaskStatus targetStatus,
                           TransitionContext context) {
        TaskStatus previousStatus = item.getStatus();

        // 1. CAS
        boolean transitioned = switch (targetStatus) {
            case COMPLETED -> item.markCompleted();
            case FAULTED -> item.markFaulted();
            case CANCELLED -> item.markCancelled();
            case REJECTED -> item.markRejected();
            case OBSOLETE -> item.markObsolete();
            case ESCALATED -> item.tryMarkEscalated();
            case SUSPENDED -> item.suspend();
            default -> false;
        };
        if (!transitioned) return;

        // 2. Persist
        planItemStore.updateStatus(item.getPlanItemId(), targetStatus, tenancyId);

        // 3. State event
        eventDispatcher.dispatch(new PlanItemStateChangedEvent(
            caseId, item.getPlanItemId(), item.getBindingName(),
            previousStatus, targetStatus, tenancyId));

        // Determine which effects apply
        boolean isTerminal = targetStatus.isTerminal();
        boolean isExecutionOutcome = targetStatus == TaskStatus.COMPLETED
            || targetStatus == TaskStatus.FAULTED;
        boolean isReroute = context.disposition()
            .map(d -> d == OutcomeDisposition.REROUTE).orElse(false);
        boolean isFaultDisposition = context.disposition()
            .map(d -> d == OutcomeDisposition.FAULT).orElse(false);
        boolean suppressCompoundEval = context.isCascading() || isReroute
            || targetStatus == TaskStatus.OBSOLETE
            || !isTerminal;
        boolean suppressAdaptation = !isExecutionOutcome || isReroute;
        boolean suppressContextChanged = context.isCascading() || isFaultDisposition;

        // 4. Adaptation (try/catch)
        if (!suppressAdaptation) {
            CasePlanModel plan = lookupPlan(caseId, tenancyId);
            try {
                adaptationEvaluator.evaluateAdaptation(
                    caseId, tenancyId, item.getBindingName(), targetStatus);
            } catch (Exception e) {
                log.warn("Adaptation failed for {} — continuing", item.getBindingName(), e);
            }
        }

        // 5. Compound eval
        if (!suppressCompoundEval) {
            CasePlanModel plan = lookupPlan(caseId, tenancyId);
            completionEvaluator.evaluate(caseId, tenancyId, plan, item.getBindingName());
        }

        // 6. CONTEXT_CHANGED
        if (!suppressContextChanged) {
            dispatchContextChanged(caseId, tenancyId);
        }
    }
}
```

- [ ] **Step 8: Run all PlanItemTransitionService tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest=PlanItemTransitionServiceTest -q`
Expected: ALL PASS

- [ ] **Step 9: Commit**

```bash
git add planning-core/src/main/java/io/casehub/engine/planning/handler/TransitionContext.java
git add planning-core/src/main/java/io/casehub/engine/planning/handler/PlanItemTransitionService.java
git add planning-core/src/test/java/io/casehub/engine/planning/handler/PlanItemTransitionServiceTest.java
git commit -m "feat(#1390): PlanItemTransitionService with effect matrix protocol

Introduces TransitionContext and PlanItemTransitionService that owns
the unified transition protocol: CAS → persist → event → adaptation
(try/catch) → compound eval → CONTEXT_CHANGED. Disposition variants
(REROUTE, FAULT) and cascading context control which effects fire.

Refs #1390"
```

### Task 2: Migrate all handlers to PlanItemTransitionService

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/PlanItemCompletionHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/completion/PlanItemCompletionApplier.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/WorkerOutcomeResolvedHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/WorkerRetryExhaustionHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/ActionGateRejectedPlanItemHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/ActionGateExpiredPlanItemHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/PlanItemEscalationHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/JudgmentPlanItemHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/subcase/SubCaseExecutionHandler.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/subcase/SubCaseCompletionService.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/RequiresThresholdEvaluator.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/adaptation/DefaultPlanAdaptationEvaluator.java` (terminal guard only)

**Interfaces:**
- Consumes: `PlanItemTransitionService.transition(caseId, tenancyId, item, status, context)`, `TransitionContext.standard()`, `TransitionContext.withDisposition(disposition)`, `TransitionContext.withinCascade(compoundId)`
- Produces: No new interfaces — handlers keep their existing event listener signatures

- [ ] **Step 1: Write test verifying PlanItemCompletionHandler delegates to transition service**

Add a test in the existing `PlanItemCompletionHandlerTest` that verifies the handler calls
`transitionService.transition` with COMPLETED status and standard context, and no longer
directly calls `CompoundCompletionEvaluator`, `PlanAdaptationEvaluator`, or emits
`PlanItemStateChangedEvent` itself.

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest=PlanItemCompletionHandlerTest -q`

- [ ] **Step 3: Migrate PlanItemCompletionHandler**

Strip all post-transition logic (adaptation eval, compound eval, state event, CONTEXT_CHANGED).
Replace with single `transitionService.transition(caseId, tenancyId, item, TaskStatus.COMPLETED, TransitionContext.standard())`.
Keep the output-writing and completion-index logic that happens before the transition.

Inject `PlanItemTransitionService` via constructor. Remove injected `CompoundCompletionEvaluator`,
`DefaultPlanAdaptationEvaluator`, and state-event dispatch from this handler.

- [ ] **Step 4: Run PlanItemCompletionHandler tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest=PlanItemCompletionHandlerTest -q`

- [ ] **Step 5: Add adaptation terminal guard to DefaultPlanAdaptationEvaluator**

At the top of `evaluateAdaptation`, after finding the parent compound, add:
```java
if (plan.getDefinitionStatus(compoundId).isTerminal()) {
    return;
}
```

- [ ] **Step 6: Migrate remaining handlers — same pattern**

For each handler, replace its post-transition logic with a single
`transitionService.transition()` call. Use the appropriate context:

| Handler | Target Status | Context |
|---------|---------------|---------|
| PlanItemCompletionApplier | varies (COMPLETED, FAULTED, etc.) | `standard()` |
| WorkerOutcomeResolvedHandler (EXHAUSTED) | FAULTED | `withDisposition(EXHAUSTED)` |
| WorkerOutcomeResolvedHandler (REROUTE) | FAULTED | `withDisposition(REROUTE)` |
| WorkerOutcomeResolvedHandler (FAULT) | FAULTED | `withDisposition(FAULT)` |
| WorkerRetryExhaustionHandler | FAULTED | `standard()` |
| ActionGateRejectedPlanItemHandler | FAULTED | `standard()` |
| ActionGateExpiredPlanItemHandler | FAULTED | `standard()` |
| JudgmentPlanItemHandler.onFault | FAULTED | `standard()` |
| PlanItemEscalationHandler | ESCALATED | `standard()` |
| SubCaseExecutionHandler.faultPlanItem | FAULTED | `standard()` |
| SubCaseExecutionHandler.markCompleted | COMPLETED | `standard()` |
| SubCaseCompletionService.cancelPlanItemOnRejected | CANCELLED | `standard()` |
| RequiresThresholdEvaluator.cancelRemaining | CANCELLED | `standard()` |
| RequiresThresholdEvaluator.evaluateUnreachable | FAULTED | `standard()` |

Each handler removes its own CAS call, state event dispatch, compound eval,
and CONTEXT_CHANGED dispatch. The transition service handles all of it.

**Note on PlanItemCompletionApplier:** Keep the output mapping logic (JQ
evaluation, resolution validation) — only replace the status transition
and event dispatch.

**Note on WorkerOutcomeResolvedHandler:** Keep the deeper-decomposition
path (`tryDecompose`). If decomposition succeeds, use `transitionService`
with OBSOLETE. If it fails or is not applicable, use FAULTED with the
appropriate disposition.

- [ ] **Step 7: Wire ESCALATED exit path (PLAN-18)**

Find the oversight resolution handler (where `PlanItem.revertEscalated()` should
be called). Wire it to call `transitionService.transition(caseId, tenancyId,
item, TaskStatus.PENDING, TransitionContext.standard())`.

If no oversight resolution handler exists yet, add `revertEscalated()` as an
accepted source state in the transition service's CAS switch, so it transitions
ESCALATED → PENDING.

- [ ] **Step 8: Run full planning module test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -q`
Expected: ALL PASS. Fix any test failures caused by the migration. Tests that
directly verify handler behavior (e.g., checking that a handler emits
PlanItemStateChangedEvent) need to be updated to verify the handler calls
transitionService instead.

- [ ] **Step 9: Run planning module test suite (Quarkus adapters)**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`
Expected: ALL PASS

- [ ] **Step 10: Commit**

```bash
git add -A planning-core/src/ planning/src/
git commit -m "feat(#1390): migrate all handlers to PlanItemTransitionService

Every handler now delegates to PlanItemTransitionService for outcome
transitions. Post-transition effects (state event, adaptation, compound
eval, CONTEXT_CHANGED) are determined by the effect matrix, not the
individual handler. Adds adaptation terminal guard.

Refs #1390"
```

---

## Batch 2: Compound completion

After this batch: compounds correctly evaluate completion using only
COMPLETED PlanItems and Compound children. MOfN/FirstWins detect
unreachability and fault early. terminateCompound cascades through
nested compounds.

### Task 3: evaluateCompletion + evaluateUnreachability

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/CompoundCompletionEvaluator.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/PlanItemDefinition.java` (MOfN validation)
- Modify: existing test files for evaluateCompletion and CompoundCompletionEvaluator
- Create: `planning-core/src/test/java/io/casehub/engine/planning/plan/EvaluateUnreachabilityTest.java`

**Interfaces:**
- Consumes: `DefaultCasePlanModel.evaluateCompletion(compoundId)`, `PlanItemDefinition.Compound`
- Produces: `DefaultCasePlanModel.evaluateUnreachability(compoundId)` returns `boolean` (true if compound should fault), `CompoundCompletionEvaluator.evaluate` now calls both methods

- [ ] **Step 1: Write failing test — Primitive exclusion**

```java
// In DefaultCasePlanModelTest or new test
@Test
void evaluateCompletionExcludesPrimitiveChildren() {
    // Compound with one Primitive child and one PARTICIPANT scoped binding
    // Primitive definition status: PENDING (never transitioned)
    // Scoped binding PlanItem status: COMPLETED
    // Expected: evaluateCompletion returns true (Primitive excluded)
    var compound = new PlanItemDefinition.Compound.Builder("c1", "compound")
        .child(new PlanItemDefinition.Primitive("p1", "step", null, null))
        .binding("worker-a", Participation.PARTICIPANT)
        .completion(CompletionSemantics.all())
        .build();
    plan.registerDefinition(compound);
    plan.tryDefinitionTransition("c1", TaskStatus.PENDING, TaskStatus.RUNNING);
    PlanItem item = createPlanItem("worker-a", TaskStatus.COMPLETED);
    plan.addPlanItem(item);

    assertThat(plan.evaluateCompletion("c1")).isTrue();
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — returns false because Primitive "p1" definition status is PENDING

- [ ] **Step 3: Write failing test — MOfN counts COMPLETED only**

```java
@Test
void mOfNCountsOnlyCompleted() {
    // Compound with MOfN(1) and two PARTICIPANT bindings
    // binding-a PlanItem: FAULTED, binding-b PlanItem: COMPLETED
    // Expected: evaluateCompletion returns true (1 COMPLETED >= m=1)
    // Before fix: returns true (but for wrong reason: 2 terminal >= 1)
    // This test validates correct behavior after fix
}

@Test
void firstWinsDoesNotCompleteOnFault() {
    // Compound with FirstWins and one PARTICIPANT binding
    // binding-a PlanItem: FAULTED
    // Expected: evaluateCompletion returns false
    // Before fix: returns true (1 terminal >= 1)
}
```

- [ ] **Step 4: Write failing test — evaluateUnreachability**

```java
// EvaluateUnreachabilityTest.java
@Test
void allSemanticsUnreachableWhenAnyParticipantFaultedNotCompleted() {
    // Compound with All semantics, two PARTICIPANT bindings
    // binding-a: FAULTED, binding-b: RUNNING
    // Expected: evaluateUnreachability returns true
}

@Test
void mOfNUnreachableWhenRemainingCantReachM() {
    // Compound with MOfN(2), three PARTICIPANT bindings
    // binding-a: COMPLETED, binding-b: FAULTED, binding-c: FAULTED
    // completedCount(1) + liveCount(0) < m(2)
    // Expected: evaluateUnreachability returns true
}

@Test
void firstWinsUnreachableWhenAllTerminalNoneCompleted() {
    // Compound with FirstWins, two PARTICIPANT bindings
    // binding-a: FAULTED, binding-b: CANCELLED
    // Expected: evaluateUnreachability returns true
}

@Test
void mOfNNotUnreachableWhenStillPossible() {
    // MOfN(2), three bindings: COMPLETED, FAULTED, RUNNING
    // completedCount(1) + liveCount(1) >= m(2)
    // Expected: evaluateUnreachability returns false
}
```

- [ ] **Step 5: Implement evaluateCompletion fix + evaluateUnreachability**

In `DefaultCasePlanModel`:

1. `evaluateCompletion`: filter `children.stream()` to only
   `definitions.get(childId) instanceof PlanItemDefinition.Compound`.
   Count only COMPLETED status (not any terminal) for scoped bindings.

2. New method `evaluateUnreachability(String compoundId)` returns boolean:
   - Counts COMPLETED and live (non-terminal) participants
   - Returns true based on CompletionSemantics:
     - All: any terminal non-COMPLETED → unreachable
     - MOfN: completedCount + liveCount < m → unreachable
     - FirstWins: liveCount == 0 && completedCount == 0 → unreachable

3. Add MOfN validation in `PlanItemDefinition.Compound.Builder.build()`:
   validate `m <= scopedBindings.size()` for PARTICIPANT bindings.

- [ ] **Step 6: Update CompoundCompletionEvaluator.evaluate**

After `evaluateCompletion` returns false, call `evaluateUnreachability`. If
unreachable, transition compound to FAULTED and emit CompoundCompletedEvent.
Remove the `hasAnyFaultedParticipant` check — no longer needed.

- [ ] **Step 7: Run all completion tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest="DefaultCasePlanModelTest+CompoundCompletionEvaluatorTest+CompoundPlanModelTest+EvaluateUnreachabilityTest+CasePlanModelReplaceCompoundTest" -q`
Expected: ALL PASS

- [ ] **Step 8: Commit**

```bash
git add -A planning-core/src/
git commit -m "feat(#1390): fix compound completion — Primitive exclusion, COMPLETED-only counting, unreachability

evaluateCompletion now excludes Primitive children and counts only
COMPLETED status toward thresholds. New evaluateUnreachability method
detects when MOfN/FirstWins/All can no longer be satisfied and faults
the compound early. MOfN(m) validated at definition load time.

Refs #1390"
```

### Task 4: terminateCompound cascading

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/handler/CompoundCompletionEvaluator.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java` (remove faultCompound)
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/control/CompoundLifecycleEvaluator.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/adaptation/DefaultPlanAdaptationEvaluator.java` (applyConcession)
- Create: `planning-core/src/test/java/io/casehub/engine/planning/handler/TerminateCompoundTest.java`

**Interfaces:**
- Consumes: `PlanItemTransitionService.transition(...)` with `TransitionContext.withinCascade(compoundId)`
- Produces: `CompoundCompletionEvaluator.terminateCompound(UUID caseId, String tenancyId, CasePlanModel plan, String compoundId, TaskStatus targetStatus)`

- [ ] **Step 1: Write failing test — cascade cancels children and nested compounds**

```java
// TerminateCompoundTest.java
@Test
void terminateCompoundCancelsChildrenAndNestedCompounds() {
    // Setup: compound-1 with two PARTICIPANT bindings (binding-a RUNNING,
    // binding-b RUNNING), one nested compound-2 (RUNNING) with its own
    // binding-c (RUNNING)
    // Call: terminateCompound(compound-1, COMPLETED)
    // Expected:
    //   - compound-1 definition status: COMPLETED
    //   - binding-a PlanItem: CANCELLED
    //   - binding-b PlanItem: CANCELLED
    //   - compound-2 definition status: CANCELLED (or FAULTED?)
    //   - binding-c PlanItem: CANCELLED
    //   - CompoundCompletedEvent emitted for compound-1
    //   - Parent compound eval runs (if compound-1 has a parent)
}

@Test
void terminateCompoundDoesNotCancelAlreadyTerminalItems() {
    // binding-a: COMPLETED (should stay COMPLETED, not be cancelled)
    // binding-b: RUNNING (should be CANCELLED)
}
```

- [ ] **Step 2: Run test to verify it fails**

- [ ] **Step 3: Implement terminateCompound on CompoundCompletionEvaluator**

```java
public void terminateCompound(UUID caseId, String tenancyId,
                              CasePlanModel plan, String compoundId,
                              TaskStatus targetStatus) {
    // 1. Transition compound definition to targetStatus
    plan.tryDefinitionTransition(compoundId, plan.getDefinitionStatus(compoundId), targetStatus);

    // 2. Cancel non-terminal scoped binding PlanItems
    PlanItemDefinition def = plan.getDefinition(compoundId);
    if (def instanceof PlanItemDefinition.Compound compound) {
        for (String bindingName : compound.scopedBindings().keySet()) {
            plan.getPlanItemByBindingName(bindingName).ifPresent(item -> {
                if (!item.getStatus().isTerminal()) {
                    transitionService.transition(caseId, tenancyId, item,
                        TaskStatus.CANCELLED, TransitionContext.withinCascade(compoundId));
                }
            });
        }

        // 3. Recursively terminate nested compounds
        for (String childId : plan.getChildrenOf(compoundId)) {
            PlanItemDefinition childDef = plan.getDefinition(childId);
            if (childDef instanceof PlanItemDefinition.Compound
                && !plan.getDefinitionStatus(childId).isTerminal()) {
                terminateCompound(caseId, tenancyId, plan, childId, TaskStatus.CANCELLED);
            }
        }
    }

    // 4. Emit CompoundCompletedEvent
    eventDispatcher.dispatch(new CompoundCompletedEvent(caseId, compoundId, targetStatus, tenancyId));

    // 5. Evaluate parent compound completion
    plan.getParentOf(compoundId).ifPresent(parentId ->
        evaluate(caseId, tenancyId, plan, compoundId));
}
```

- [ ] **Step 4: Migrate callers — CompoundLifecycleEvaluator, faultCompound, applyConcession**

Replace `CompoundLifecycleEvaluator.terminateRunningCompounds` exit-condition
path to call `terminateCompound(compoundId, COMPLETED)`.

Replace all callers of `plan.faultCompound(compoundId)` with
`terminateCompound(compoundId, FAULTED)`.

Replace `applyConcession` in `DefaultPlanAdaptationEvaluator` to call
`terminateCompound(compoundId, FAULTED)`.

Remove `DefaultCasePlanModel.faultCompound` method.

- [ ] **Step 5: Run full planning test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -q`
Expected: ALL PASS

- [ ] **Step 6: Commit**

```bash
git add -A planning-core/src/
git commit -m "feat(#1390): terminateCompound with cascading cancellation

One method for all compound termination paths: exit-condition,
faultCompound, concession. Cascades through nested compounds, cancels
all non-terminal children, emits CompoundCompletedEvent, evaluates
parent. Children always CANCELLED regardless of compound target status.

Refs #1390"
```

---

## Batch 3: Replanning safety

After this batch: replaceCompound is atomic under a per-case
ReadWriteLock, promoteToCompound lookup works for engine-built compounds,
adaptation resolves binding names correctly, and dispatch budget doesn't
strand items.

### Task 5: Per-case ReadWriteLock + replaceCompound atomicity

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/adaptation/DefaultPlanAdaptationEvaluator.java`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/control/PlanningStrategyLoopControl.java` (config flag)
- Create: `planning-core/src/test/java/io/casehub/engine/planning/plan/ReplaceCompoundAtomicityTest.java`

**Interfaces:**
- Consumes: `PlanItemTransitionService.transition(...)` with OBSOLETE for displaced items
- Produces: `DefaultCasePlanModel.readLock()`, `DefaultCasePlanModel.writeLock()` (package-private for callers that need explicit locking)

- [ ] **Step 1: Write failing test — replaceCompound preserves compound status**

```java
// ReplaceCompoundAtomicityTest.java
@Test
void replaceCompoundPreservesRunningStatus() {
    // Setup: compound-1 with RUNNING status, one Primitive child, one binding
    // Replace with new compound definition
    // Expected: compound-1 status remains RUNNING (not reset to PENDING)
}

@Test
void replaceCompoundObsoletesDisplacedItems() {
    // Setup: compound-1 with binding-a (DELEGATED), binding-b (RUNNING)
    // Replace with new compound that has binding-c only
    // Expected: binding-a and binding-b PlanItems transitioned to OBSOLETE
}

@Test
void replaceCompoundRecursivelyRemovesNestedCompounds() {
    // Setup: compound-1 with nested compound-2 containing binding-c
    // Replace compound-1 with new structure (no nested compound)
    // Expected: compound-2 and binding-c are cleaned up
}
```

- [ ] **Step 2: Run tests to verify they fail**

- [ ] **Step 3: Add ReentrantReadWriteLock to DefaultCasePlanModel**

Add field: `private final ReentrantReadWriteLock planLock = new ReentrantReadWriteLock();`

Add read lock to: `evaluateCompletion`, `evaluateUnreachability`,
`getCompoundsByStatus`, `getAllCompounds`.

Add write lock to: `replaceCompound`, `promoteToCompound`.

- [ ] **Step 4: Fix replaceCompound**

Inside write lock:
1. Save compound's current `PlanItemExecutionState`
2. Explicitly obsolete all non-terminal PlanItems for displaced bindings
   (iterate old compound's scoped bindings, find PlanItems, transition to OBSOLETE)
3. Recursively remove nested compound definitions
4. Remove old compound definition
5. Register new compound via `registerDefinition`
6. Restore saved `PlanItemExecutionState` for the compound
7. Update adaptation generation

- [ ] **Step 5: Fix configuration flag timing (PLAN-17)**

In `PlanningStrategyLoopControl.select()`, move configuration under the
write lock. Check the configured flag inside the lock. If not configured,
run configurers, then set the flag. If a configurer throws, the flag
stays false.

- [ ] **Step 6: Update adaptation evaluator to acquire write lock before replaceCompound**

In `DefaultPlanAdaptationEvaluator.applyRevision()`:
1. Re-snapshot inside the lock (get current pending/running items)
2. Call `plan.replaceCompound()` (which acquires its own write lock, but
   since `ReentrantReadWriteLock` is reentrant, this works)

- [ ] **Step 7: Run all replanning tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -Dtest="CasePlanModelReplaceCompoundTest+ReplaceCompoundAtomicityTest+CasePlanModelPromoteTest+DefaultPlanAdaptationEvaluatorTest+ForwardReplanRevisionTest" -q`
Expected: ALL PASS

- [ ] **Step 8: Commit**

```bash
git add -A planning-core/src/
git commit -m "feat(#1390): per-case ReadWriteLock + atomic replaceCompound

Adds ReentrantReadWriteLock to DefaultCasePlanModel. replaceCompound
explicitly obsoletes displaced items, recursively removes nested
compounds, and preserves compound RUNNING status. Configuration runs
under write lock with flag set only on success.

Refs #1390"
```

### Task 6: promoteToCompound + binding resolution + dispatch budget

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java` (promoteToCompound)
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/adaptation/DeeperDecompositionHandler.java` (try/catch)
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/adaptation/DefaultPlanAdaptationEvaluator.java` (binding resolution)
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/control/PlanningStrategyLoopControl.java` (dispatch budget)

**Interfaces:**
- Consumes: `DefaultCasePlanModel.parentIndex` for lookup, `CaseDefinition.findBindingsByCapability`
- Produces: No new interfaces — fixes existing behavior

- [ ] **Step 1: Write failing test — promoteToCompound with engine-built Primitive**

```java
// CasePlanModelPromoteTest.java (add to existing)
@Test
void promoteToCompoundWorksWithDecomposedPrimitive() {
    // Setup: compound with Primitive child id="goal-step-0",
    // scoped binding "worker-a" mapped to this Primitive via parentIndex
    // Call: promoteToCompound("worker-a", newCompound)
    // Expected: succeeds (currently throws because definitions.get("worker-a") is null)
}
```

- [ ] **Step 2: Write failing test — dispatch budget before CAS**

```java
@Test
void dispatchBudgetDoesNotStrandItems() {
    // Setup: 3 eligible bindings, maxConcurrentDispatches=2
    // Call: filterAndIndexForDispatch
    // Expected: 2 items RUNNING/DISPATCHING, 1 item still PENDING
    // Before fix: 3 items CAS'd to RUNNING/DISPATCHING, then 1 dropped by budget
}
```

- [ ] **Step 3: Fix promoteToCompound**

Change lookup from `definitions.get(bindingName)` to:
```java
String parentCompoundId = parentIndex.get(bindingName);
// Find the Primitive child in the parent compound whose scoped binding matches
PlanItemDefinition.Compound parent = (Compound) definitions.get(parentCompoundId);
PlanItemDefinition oldDef = parent.children().stream()
    .filter(child -> /* binding maps to this child */)
    .findFirst().orElseThrow();
```

- [ ] **Step 4: Wrap DeeperDecompositionHandler.tryDecompose in try/catch**

In `WorkerOutcomeResolvedHandler` or `DeeperDecompositionHandler`, wrap the
`tryDecompose` call so any exception falls through to the fault path.

- [ ] **Step 5: Fix adaptation binding resolution (PLAN-09)**

In `DefaultPlanAdaptationEvaluator.buildCompletedSteps` and
`buildStepDescriptors`, carry binding name and capability name as separate
fields. In `applyRevision`, resolve revised step capability names to
binding names via `findBindingsByCapability`. Skip unknown capabilities.

- [ ] **Step 6: Fix dispatch budget timing (PLAN-10)**

In `PlanningStrategyLoopControl.filterAndIndexForDispatch`, apply the
dispatch budget to filter the list BEFORE the CAS loop. Only CAS-mark
items that survive the budget.

- [ ] **Step 7: Run all affected tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning-core -q`
Expected: ALL PASS

- [ ] **Step 8: Commit**

```bash
git add -A planning-core/src/
git commit -m "feat(#1390): promoteToCompound fix, binding resolution, dispatch budget

promoteToCompound looks up via parentIndex instead of definition id.
tryDecompose wrapped in try/catch. Adaptation resolves capability names
to binding names. Dispatch budget applied before CAS to prevent
stranding items.

Refs #1390"
```

---

## Batch 4: Compensation

After this batch: compensation sources compensable items from
PlanItemStore, compensating items reach RUNNING, and state events
fire correctly to advance the saga.

### Task 7: Compensation fixes

**Files:**
- Modify: `planning/src/main/java/io/casehub/engine/planning/compensation/CaseCompensationServiceImpl.java`
- Modify: existing test `planning/src/test/java/io/casehub/engine/planning/compensation/CaseCompensationServiceImplTest.java`

**Interfaces:**
- Consumes: `PlanItemStore.findByCaseId(caseId, tenancyId)` returns `List<PlanItemRecord>`, `PlanItemTransitionService.transition(...)`
- Produces: No new interfaces — fixes existing compensation lifecycle

- [ ] **Step 1: Write failing test — compensation sources from PlanItemStore**

```java
@Test
void compensateQueriesPlanItemStoreNotPlanModel() {
    // Setup: case in COMPLETED status, plan model evicted (empty),
    // PlanItemStore has COMPLETED PlanItemRecords with compensatedBy bindings
    // Call: compensate(caseId)
    // Expected: compensation PlanItems are created for each compensable record
    // Before fix: no items found (plan model is empty), case immediately COMPENSATED
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=CaseCompensationServiceImplTest -q`

- [ ] **Step 3: Write failing test — compensating items reach RUNNING**

```java
@Test
void compensatingCapabilityItemReachesRunning() {
    // Setup: compensation PlanItem for a CapabilityTarget
    // Call: dispatchCompensatingBinding
    // Expected: item transitions to RUNNING (not stuck at DISPATCHING)
}
```

- [ ] **Step 4: Implement compensation fixes**

In `CaseCompensationServiceImpl`:

1. `fireNextCompensationStep`: replace `plan.getAllPlanItems()` with
   `planItemStore.findByCaseId(caseId, tenancyId)`. Filter for COMPLETED
   records where the binding has `compensatedBy`. Map `PlanItemRecord`
   fields to build the compensation sequence.

2. `dispatchCompensatingBinding`: after dispatching, transition the
   compensating item to RUNNING (CapabilityTarget) or DELEGATED
   (JudgmentTarget/SubCaseTarget) using the transition service or
   direct PlanItem CAS.

3. Route compensating item completions through
   `PlanItemTransitionService` so `PlanItemStateChangedEvent` fires
   and the observer advances.

- [ ] **Step 5: Run compensation tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=CaseCompensationServiceImplTest -q`
Expected: ALL PASS

- [ ] **Step 6: Run full test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn clean test -q`
Expected: ALL PASS across all modules

- [ ] **Step 7: Commit**

```bash
git add -A planning/src/
git commit -m "feat(#1390): fix compensation — source from PlanItemStore, items reach RUNNING

Compensation now queries PlanItemStore for COMPLETED items with
compensatedBy bindings instead of the evicted plan model. Compensating
items transition to RUNNING so the completion handler can process them.
State events fire correctly for the observer to advance the saga.

Refs #1390"
```

---

## References

- `docs/specs/issue-1390-planning-robustness/2026-12-13-planning-robustness-design.md` — design spec
- `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java` — plan model
- `planning-core/src/main/java/io/casehub/engine/planning/handler/PlanItemCompletionHandler.java` — gold standard handler
- `planning-core/src/main/java/io/casehub/engine/planning/handler/CompoundCompletionEvaluator.java` — parent chain walk
- `planning-core/src/main/java/io/casehub/engine/planning/adaptation/DefaultPlanAdaptationEvaluator.java` — adaptation
- `planning-core/src/main/java/io/casehub/engine/planning/control/PlanningStrategyLoopControl.java` — select loop
- `planning/src/main/java/io/casehub/engine/planning/compensation/CaseCompensationServiceImpl.java` — compensation
- `common-core/src/main/java/io/casehub/engine/common/spi/PlanItemStore.java` — durable store SPI
- `common-core/src/main/java/io/casehub/engine/common/spi/event/PlanItemStateChangedEvent.java` — state event record
- `.notes/reviews/2026-11-28-engine-audit/07-planning.md` — PLAN-XX audit findings
- GitHub #1390 — focal issue
- GitHub #1379 — parent (Phase 2)
