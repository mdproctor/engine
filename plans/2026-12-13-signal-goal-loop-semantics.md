# Signal and Goal Loop Semantics Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1392-signal-goal-loop-sema/2026-12-13-signal-goal-loop-semantics-design.md`
**Focal issue:** #1392 — Signal and goal loop semantics
**Issue group:** #1392

**Goal:** Fix five correctness issues in the evaluation loop: redundant re-publishing, duplicate goal events, double-computed changedKeys, lost rule writes, and cascading binding failures.

**Architecture:** All changes are within the runtime evaluation loop (`CaseContextChangedEventHandler`) and two signal handlers (`SignalReceivedEventHandler`, `ContextSignalEventHandler`), plus a small field addition on `CaseInstance`. Each fix follows existing patterns already present in adjacent code paths.

**Tech Stack:** Java 21, Quarkus 3.39.3, JUnit 5, Mockito

## Global Constraints

- Tests must be `*Test.java` (never `*IT.java`) — surefire, not failsafe
- `TESTCONTAINERS_RYUK_DISABLED=true` for any integration test
- Run `mvn install -DskipTests -q` before module-specific test runs
- All JQ expressions evaluate against `context.layer(ContextLayer.WORKING).asJsonNode()`
- Use IntelliJ MCP for all code navigation and structural editing

---

## Batch 1: Per-binding try/catch and goal deduplication

These two fixes are independent but both modify `CaseContextChangedEventHandler` — batching avoids merge conflicts.

### Task 1: Per-binding try/catch in rules() (F5)

**Files:**
- Modify: `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java:371-387` — wrap each binding's filter/when evaluation in try/catch
- Test: `runtime/src/test/java/.../handler/CaseContextChangedEventHandlerBindingErrorTest.java`

**Interfaces:**
- Consumes: `ExpressionEngineRegistry.evaluate(ExpressionEvaluator, CaseContext)` — can throw
- Consumes: `ExpressionEvaluator.type()` and `ExpressionEvaluator.expression()` — for error messages
- Produces: no new interfaces — this is a behavioural fix

- [ ] **Step 1: Write failing test — bad expression doesn't block subsequent bindings**

Create `CaseContextChangedEventHandlerBindingErrorTest.java` in `runtime/src/test/java/io/casehub/engine/runtime/engine/handler/`. Use the same test scaffolding pattern as `CaseContextChangedEventHandlerRoutingTest` (Mockito, same constructor arguments). The test creates two bindings: binding-A with a filter that throws `IllegalArgumentException`, binding-B with a filter that returns true. Verify that binding-B still dispatches (a `WorkerScheduleEvent` is dispatched) even though binding-A threw.

```java
@Test
void badFilterExpression_doesNotBlockSubsequentBindings() {
    // binding-A: filter throws
    ExpressionEvaluator badFilter = mock(ExpressionEvaluator.class);
    when(badFilter.type()).thenReturn("jq");
    when(badFilter.expression()).thenReturn(".invalid[[[");
    when(expressionEngineRegistry.evaluate(eq(badFilter), any(CaseContext.class)))
        .thenThrow(new IllegalArgumentException("bad JQ"));

    ContextChangeTrigger triggerA = mock(ContextChangeTrigger.class);
    when(triggerA.getFilter()).thenReturn(badFilter);
    Binding bindingA = Binding.builder()
        .name("bad-binding")
        .on(triggerA)
        .target(new CapabilityTarget(capability))
        .build();

    // binding-B: filter passes
    ExpressionEvaluator goodFilter = mock(ExpressionEvaluator.class);
    when(expressionEngineRegistry.evaluate(eq(goodFilter), any(CaseContext.class)))
        .thenReturn(true);

    ContextChangeTrigger triggerB = mock(ContextChangeTrigger.class);
    when(triggerB.getFilter()).thenReturn(goodFilter);
    Binding bindingB = Binding.builder()
        .name("good-binding")
        .on(triggerB)
        .target(new CapabilityTarget(capability))
        .build();

    definition = rebuildDefinition(List.of(bindingA, bindingB));
    // ... invoke evaluateAndDispatch, verify WorkerScheduleEvent dispatched for good-binding
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=CaseContextChangedEventHandlerBindingErrorTest -q`
Expected: FAIL — the exception from binding-A propagates uncaught, so binding-B never evaluates.

- [ ] **Step 3: Implement per-binding try/catch**

In `CaseContextChangedEventHandler.rules()`, wrap the per-binding body (lines 372-386) in a try/catch:

```java
for (final Binding binding : bindings) {
    if (!(binding.getOn() instanceof ContextChangeTrigger cct)) {
        continue;
    }
    try {
        final String listenLayer = cct.getListenLayer();
        if (listenLayer != null && !listenLayer.equals(changedLayer)) {
            continue;
        }
        if (!expressionEngineRegistry.evaluate(cct.getFilter(), contextSnapshot)) {
            continue;
        }
        if (binding.getWhen() != null
            && !expressionEngineRegistry.evaluate(binding.getWhen(), contextSnapshot)) {
            continue;
        }
        eligible.add(binding);
    } catch (Exception e) {
        var filterExpr = cct.getFilter();
        LOG.warnf(e, "Binding '%s' skipped — %s expression '%s' failed",
            binding.getName(),
            filterExpr != null ? filterExpr.type() : "unknown",
            filterExpr != null ? filterExpr.expression() : "n/a");
    }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=CaseContextChangedEventHandlerBindingErrorTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java
git add runtime/src/test/java/.../handler/CaseContextChangedEventHandlerBindingErrorTest.java
git commit -m "feat(#1392): per-binding try/catch with expression error surfacing

Refs #1392"
```

### Task 2: Dedupe GOAL_REACHED events (F2)

**Files:**
- Modify: `common-core/src/main/java/.../model/CaseInstance.java:188` — add `reachedGoalNames` field
- Modify: `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java:505-525` — filter already-reached goals
- Test: `runtime/src/test/java/.../handler/CaseContextChangedEventHandlerGoalDedupeTest.java`

**Interfaces:**
- Consumes: `CaseInstance.getReachedGoalNames()` — new method
- Produces: `CaseInstance.addReachedGoalName(String)` — new method

- [ ] **Step 1: Add reachedGoalNames field to CaseInstance**

Add after line 190 in `CaseInstance.java`:

```java
private final Set<String> reachedGoalNames = java.util.concurrent.ConcurrentHashMap.newKeySet();

public Set<String> getReachedGoalNames() {
    return reachedGoalNames;
}

public boolean addReachedGoalName(String name) {
    return reachedGoalNames.add(name);
}
```

- [ ] **Step 2: Write failing test — same goal condition true twice → only one GoalReachedEvent**

Create `CaseContextChangedEventHandlerGoalDedupeTest.java`. Use same scaffolding as the routing test. Create a goal whose condition always returns true. Call `evaluateAndDispatch` twice. Verify `GoalReachedEvent` is dispatched exactly once.

```java
@Test
void goalReached_secondCycle_doesNotRefire() {
    Goal goal = mock(Goal.class);
    when(goal.getName()).thenReturn("goal-1");
    when(goal.getCondition()).thenReturn(alwaysTrueEvaluator);
    when(expressionEngineRegistry.evaluate(eq(alwaysTrueEvaluator), any(CaseContext.class)))
        .thenReturn(true);

    definition = rebuildDefinition(List.of(), List.of(goal));

    // First cycle — should fire
    invokeHandle(caseInstance, contextSnapshot);
    assertEquals(1, dispatchedGoalEvents());

    // Second cycle — should NOT re-fire
    invokeHandle(caseInstance, contextSnapshot);
    assertEquals(1, dispatchedGoalEvents());
}
```

- [ ] **Step 3: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=CaseContextChangedEventHandlerGoalDedupeTest -q`
Expected: FAIL — 2 GoalReachedEvents dispatched

- [ ] **Step 4: Implement goal deduplication in goals()**

In `CaseContextChangedEventHandler.goals()`, filter out already-reached goals:

```java
private void goals(
    final CaseInstance caseInstance,
    final CaseContext contextSnapshot,
    final CaseDefinition definition) {
    final List<Goal> goals = definition.getGoals();
    if (goals == null || goals.isEmpty()) {
        return;
    }

    final List<Goal> reachedGoals = new java.util.ArrayList<>();
    for (final Goal goal : goals) {
        if (caseInstance.getReachedGoalNames().contains(goal.getName())) {
            continue;
        }
        if (expressionEngineRegistry.evaluate(goal.getCondition(), contextSnapshot)) {
            LOG.infof("Goal '%s' REACHED!", goal.getName());
            reachedGoals.add(goal);
        }
    }

    if (!reachedGoals.isEmpty()) {
        for (Goal g : reachedGoals) {
            caseInstance.addReachedGoalName(g.getName());
        }
        eventDispatcher.dispatch(new GoalReachedEvent(caseInstance, reachedGoals));
    }
}
```

- [ ] **Step 5: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=CaseContextChangedEventHandlerGoalDedupeTest -q`
Expected: PASS

- [ ] **Step 6: Run full module tests to check for regressions**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core,runtime -q`
Expected: All tests pass

- [ ] **Step 7: Commit**

```bash
git add common-core/src/main/java/.../model/CaseInstance.java
git add runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java
git add runtime/src/test/java/.../handler/CaseContextChangedEventHandlerGoalDedupeTest.java
git commit -m "feat(#1392): dedupe GOAL_REACHED with in-memory reached-goals set

Refs #1392"
```

## Batch 2: changedKeys computation and rule write target

These two fixes both modify `evaluateAndDispatch` and `localRules` — they must be done together.

### Task 3: Compute changedKeys once per cycle (F3) and rule writes to live context (F4)

**Files:**
- Modify: `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java:274-353` — compute changedKeys/changedValues once in `evaluateAndDispatch`, pass to `observations()` and `localRules()`
- Modify: `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java:1298-1340` — `observations()` signature change, receive changedKeys as parameter
- Modify: `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java:1400-1491` — `localRules()` signature change, receive changedKeys as parameter, write to live context
- Test: `runtime-core/src/test/java/.../handler/CaseContextChangedEventHandlerChangedKeysTest.java`

**Interfaces:**
- Consumes: `ContextHistoryBuffer.computeChangedKeys(UUID, JsonNode)` — called once instead of twice
- Consumes: `ContextHistoryBuffer.extractChangedValues(JsonNode, Set<String>)` — called once
- Produces: no new interfaces — internal method signature changes

- [ ] **Step 1: Write failing test — localRules receives non-empty changedKeys**

Create `CaseContextChangedEventHandlerChangedKeysTest.java`. Set up a case with a local rule that checks `changedKeys`. Verify the rule context receives the actual changed keys, not an empty set.

The test needs to verify that `localRules` receives the same `changedKeys` that `observations` does. The simplest approach: mock `ContextHistoryBuffer.computeChangedKeys` to return `Set.of("key1")` on the FIRST call. With the current bug, `localRules` calls it a second time after `observations` recorded the snapshot, getting an empty set. After the fix, `localRules` uses the pre-computed set.

Set up a `RuleRegistry` that has one rule for the case. Capture the `RuleContext` passed to `LocalRuleEvaluator.evaluate` and verify its `changedKeys()` is non-empty.

```java
@Test
void localRules_receivesPreComputedChangedKeys() {
    // Set up: contextHistoryBuffer returns Set.of("key1") on first call
    when(contextHistoryBuffer.computeChangedKeys(any(), any()))
        .thenReturn(Set.of("key1"))  // first call (the one we keep)
        .thenReturn(Set.of());       // second call (the bug — empty)

    // Set up a rule so localRules runs
    when(ruleRegistry.ruleCount(caseId)).thenReturn(1);
    when(ruleRegistry.getRulesForCase(caseId)).thenReturn(Map.of("agent-1", List.of(rule)));

    invokeEvaluateAndDispatch();

    // Capture the RuleContext and verify changedKeys is {"key1"}, not empty
    verify(ruleRegistry).storeFirings(eq(caseId), eq("agent-1"), firingCaptor.capture());
    // The fix ensures localRules uses the pre-computed changedKeys
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseContextChangedEventHandlerChangedKeysTest -q`
Expected: FAIL — localRules gets empty changedKeys from second `computeChangedKeys` call

- [ ] **Step 3: Implement — compute changedKeys once in evaluateAndDispatch**

In `evaluateAndDispatch`, compute changedKeys/changedValues once before the step calls:

```java
private void evaluateAndDispatch(
    final CaseContextChangedEvent event, final CaseInstance caseInstance) {
    // ... existing setup code ...

    // Compute changedKeys once for the cycle
    final com.fasterxml.jackson.databind.JsonNode workingSnapshot =
        contextSnapshot.layer(io.casehub.api.context.ContextLayer.WORKING) != null
            ? contextSnapshot.layer(io.casehub.api.context.ContextLayer.WORKING).asJsonNode()
            : null;
    final java.util.Set<String> changedKeys = workingSnapshot != null
        ? contextHistoryBuffer.computeChangedKeys(caseInstance.getUuid(), workingSnapshot)
        : java.util.Set.of();
    final java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> changedValues =
        workingSnapshot != null
            ? contextHistoryBuffer.extractChangedValues(workingSnapshot, changedKeys)
            : java.util.Map.of();

    // ... timing code stays the same, but pass changedKeys/changedValues ...

    observations(caseInstance, contextSnapshot, caseDefinition, changedKeys, changedValues, workingSnapshot);

    localRules(caseInstance, contextSnapshot, caseDefinition, changedKeys, workingSnapshot);

    // ... rest unchanged ...
}
```

- [ ] **Step 4: Update observations() signature — receive changedKeys as parameter**

Change `observations()` to accept pre-computed values. Remove its internal `computeChangedKeys` and `extractChangedValues` calls. Keep the `contextHistoryBuffer.record()` and `evictExpired()` calls.

```java
private void observations(
    CaseInstance caseInstance,
    io.casehub.api.context.CaseContext contextSnapshot,
    io.casehub.api.model.CaseDefinition definition,
    java.util.Set<String> changedKeys,
    java.util.Map<String, com.fasterxml.jackson.databind.JsonNode> changedValues,
    com.fasterxml.jackson.databind.JsonNode workingSnapshot) {

    // ... signal perceive and expiry code unchanged ...

    io.casehub.api.spi.observation.ObservationConfig config = definition.getObservationConfig();

    // Record history (no longer computing changedKeys here)
    contextHistoryBuffer.record(
        caseInstance.getUuid(),
        new io.casehub.api.spi.observation.ContextSnapshot(
            changedKeys, changedValues, java.time.Instant.now()));
    contextHistoryBuffer.evictExpired(
        caseInstance.getUuid(), config.maxHistoryEntries(), config.maxHistoryAge());

    // ... observer loop unchanged, using the passed changedKeys ...
}
```

- [ ] **Step 5: Update localRules() — receive changedKeys, write to live context**

Change `localRules()` to accept pre-computed changedKeys. Remove its internal `computeChangedKeys` call. Change batched writes to target `caseInstance.getCaseContext()` instead of `contextSnapshot`:

```java
private void localRules(
    CaseInstance caseInstance,
    io.casehub.api.context.CaseContext contextSnapshot,
    io.casehub.api.model.CaseDefinition definition,
    java.util.Set<String> changedKeys,
    com.fasterxml.jackson.databind.JsonNode workingSnapshot) {

    if (ruleRegistry.ruleCount(caseInstance.getUuid()) == 0) {
        return;
    }

    io.casehub.api.spi.observation.RuleConfig config = definition.getRuleConfig();

    java.util.Map<String, io.casehub.api.model.signal.PerceivedSignal> signals =
        signalRegistry.perceive(
            caseInstance.getUuid(), definition.getSignalConfig().effectiveZeroThreshold());

    // Use passed workingSnapshot and changedKeys instead of recomputing
    // ... (rest of method uses changedKeys parameter) ...

    if (!batchedWrites.isEmpty()) {
        // Write to LIVE context, not snapshot
        io.casehub.api.context.CaseContext liveContext = caseInstance.getCaseContext();
        for (io.casehub.api.spi.observation.RuleAction.WriteContext wc : batchedWrites) {
            liveContext.set(wc.key(), wc.value());
        }
        LOG.debugf(
            "Applied %d batched rule context writes for case=%s, publishing CONTEXT_CHANGED",
            batchedWrites.size(), caseInstance.getUuid());
        eventDispatcher.dispatch(
            new CaseContextChangedEvent(caseInstance, liveContext.snapshot(), null));
    }
}
```

- [ ] **Step 6: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseContextChangedEventHandlerChangedKeysTest -q`
Expected: PASS

- [ ] **Step 7: Write test — rule write persists on live context**

Add to the same test class:

```java
@Test
void localRuleWrite_persistsOnLiveContext() {
    // Set up: a rule that fires and writes "ruleKey" = "ruleValue"
    // After localRules completes, verify caseInstance.getCaseContext().get("ruleKey") == "ruleValue"
    // This fails with the old code because writes went to the snapshot copy
}
```

- [ ] **Step 8: Run test to verify it passes (should pass with the Step 5 fix)**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseContextChangedEventHandlerChangedKeysTest -q`
Expected: PASS

- [ ] **Step 9: Run full module tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core,runtime-core,runtime -q`
Expected: All tests pass

- [ ] **Step 10: Commit**

```bash
git add runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java
git add runtime-core/src/test/java/.../handler/CaseContextChangedEventHandlerChangedKeysTest.java
git commit -m "feat(#1392): compute changedKeys once per cycle, rule writes to live context

Fixes localRules receiving empty changedKeys because observations()
recorded the snapshot to history before localRules computed its own.
Also fixes rule writes going to a snapshot copy instead of the live
CaseContext.

Refs #1392"
```

## Batch 3: No-re-publish diff guards

### Task 4: Diff guard on bulk signal, context signal, and local rules re-publish (F1)

**Files:**
- Modify: `runtime/src/main/java/.../handler/SignalReceivedEventHandler.java:362-393` — diff guard on `applyBulkSignalUnderLock`
- Modify: `runtime-core/src/main/java/.../handler/ContextSignalEventHandler.java:44-72` — diff guard on `handle`
- Modify: `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java` — diff guard on `localRules` re-publish (from Task 3)
- Test: `runtime/src/test/java/.../handler/SignalReceivedEventHandlerBulkDiffTest.java`
- Test: `runtime-core/src/test/java/.../handler/ContextSignalEventHandlerTest.java`

**Interfaces:**
- Consumes: `CaseContext.layer(ContextLayer.WORKING).asJsonNode()` — for before/after comparison
- Produces: no new interfaces

- [ ] **Step 1: Write failing test — bulk signal with same values doesn't re-publish**

Create `SignalReceivedEventHandlerBulkDiffTest.java`:

```java
@Test
void bulkSignal_sameValues_doesNotPublishContextChanged() {
    // Pre-set the context with { "key1": "val1" }
    // Send bulk signal with same { "key1": "val1" }
    // Verify eventDispatcher.dispatch(CaseContextChangedEvent) is NOT called
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=SignalReceivedEventHandlerBulkDiffTest -q`
Expected: FAIL — CaseContextChangedEvent is always dispatched

- [ ] **Step 3: Implement diff guard on applyBulkSignalUnderLock**

```java
private void applyBulkSignalUnderLock(
    CaseInstance instance, BulkSignalReceivedEvent event, String traceId) {
    JsonNode before = instance.getCaseContext()
        .layer(ContextLayer.WORKING).asJsonNode().deepCopy();

    instance.getCaseContext().setAll(event.updates());

    JsonNode after = instance.getCaseContext()
        .layer(ContextLayer.WORKING).asJsonNode();

    if (before.equals(after)) {
        LOG.debugf("Bulk signal produced no state change for caseId=%s — skipping",
            event.caseId());
        return;
    }

    // ... rest of method unchanged (EventLog, lifecycle event, dispatch) ...
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=SignalReceivedEventHandlerBulkDiffTest -q`
Expected: PASS

- [ ] **Step 5: Write failing test — context signal with same values doesn't re-publish**

Create `ContextSignalEventHandlerTest.java`:

```java
@Test
void contextSignal_sameValues_doesNotPublishContextChanged() {
    // Pre-set the context with { "key1": "val1" }
    // Fire context signal with same { "key1": "val1" }
    // Verify no CaseContextChangedEvent dispatched
    // Verify no EventLog written
}
```

- [ ] **Step 6: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=ContextSignalEventHandlerTest -q`
Expected: FAIL

- [ ] **Step 7: Implement diff guard on ContextSignalEventHandler.handle**

```java
public void handle(ContextSignalEvent event) {
    var caseInstance = event.caseInstance();
    var bindingName = event.bindingName();
    var payload = event.payload();

    JsonNode before = caseInstance.getCaseContext()
        .layer(io.casehub.api.context.ContextLayer.WORKING).asJsonNode().deepCopy();

    payload.forEach((key, value) -> caseInstance.getCaseContext().set(key, value));

    JsonNode after = caseInstance.getCaseContext()
        .layer(io.casehub.api.context.ContextLayer.WORKING).asJsonNode();

    if (before.equals(after)) {
        LOG.debugf("Context signal '%s' produced no state change for caseId=%s — skipping",
            bindingName, caseInstance.getUuid());
        return;
    }

    LOG.infof("Applying context signal: case=%s, binding=%s, keys=%s",
        caseInstance.getUuid(), bindingName, payload.keySet());

    // ... EventLog and dispatch unchanged ...
}
```

- [ ] **Step 8: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=ContextSignalEventHandlerTest -q`
Expected: PASS

- [ ] **Step 9: Implement diff guard on localRules re-publish**

In the `localRules` method (already modified in Task 3), add a diff guard before publishing. After the batched writes to the live context, compare before/after:

```java
if (!batchedWrites.isEmpty()) {
    JsonNode before = workingSnapshot.deepCopy();
    io.casehub.api.context.CaseContext liveContext = caseInstance.getCaseContext();
    for (io.casehub.api.spi.observation.RuleAction.WriteContext wc : batchedWrites) {
        liveContext.set(wc.key(), wc.value());
    }
    JsonNode afterNode = liveContext.layer(io.casehub.api.context.ContextLayer.WORKING).asJsonNode();
    if (!before.equals(afterNode)) {
        LOG.debugf(
            "Applied %d batched rule context writes for case=%s, publishing CONTEXT_CHANGED",
            batchedWrites.size(), caseInstance.getUuid());
        eventDispatcher.dispatch(
            new CaseContextChangedEvent(caseInstance, liveContext.snapshot(), null));
    } else {
        LOG.debugf(
            "Rule writes produced no state change for case=%s — skipping re-publish",
            caseInstance.getUuid());
    }
}
```

- [ ] **Step 10: Write test for localRules diff guard**

Add to the changedKeys test class (or a new test):

```java
@Test
void localRuleWrite_sameValue_doesNotRepublish() {
    // Set up: rule writes the same value already present
    // Verify no CaseContextChangedEvent dispatched from localRules
}
```

- [ ] **Step 11: Run all tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core,runtime-core,runtime -q`
Expected: All tests pass

- [ ] **Step 12: Commit**

```bash
git add runtime/src/main/java/.../handler/SignalReceivedEventHandler.java
git add runtime-core/src/main/java/.../handler/ContextSignalEventHandler.java
git add runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java
git add runtime/src/test/java/.../handler/SignalReceivedEventHandlerBulkDiffTest.java
git add runtime-core/src/test/java/.../handler/ContextSignalEventHandlerTest.java
git commit -m "feat(#1392): no re-publish when signal or rule write changes nothing

Adds before/after diff guards to bulk signals, context signals, and
local rule writes. Skips CaseContextChangedEvent publish when the
WORKING layer is unchanged.

Refs #1392"
```

## References

- `docs/specs/issue-1392-signal-goal-loop-sema/2026-12-13-signal-goal-loop-semantics-design.md` — design spec
- `runtime-core/src/main/java/.../handler/CaseContextChangedEventHandler.java` — main evaluation loop
- `runtime/src/main/java/.../handler/SignalReceivedEventHandler.java:207-219` — existing applyAndDiff pattern
- `runtime-core/src/main/java/.../handler/ContextSignalEventHandler.java` — context signal handler
- `common-core/src/main/java/.../model/CaseInstance.java` — case domain object
- `common-core/src/main/java/.../observation/ContextHistoryBuffer.java:40` — computeChangedKeys
- `runtime/src/test/java/.../handler/CaseContextChangedEventHandlerRoutingTest.java` — test scaffolding pattern
- GitHub #1392 — focal issue
- GitHub #1379 — parent epic (Phase 2)
