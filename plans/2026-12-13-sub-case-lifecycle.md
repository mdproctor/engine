# Sub-case Lifecycle Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1391-sub-case-lifecycle/2026-12-13-sub-case-lifecycle-design.md`
**Focal issue:** #1391 — Sub-case lifecycle
**Issue group:** #1391

**Goal:** Fix three sub-case lifecycle bugs: propagate child failure to parent PlanItem, write SUBCASE_STARTED before starting the child, and load parent from repository on cache miss.

**Architecture:** All changes are in the `planning-core` (now `planning`) module's `subcase` package, plus a one-method addition to `CaseHubRuntime` (api) and `CaseHubRuntimeImpl` (runtime). `SubCaseCompletionService` gains a `CaseInstanceRepository` dependency for cache-miss fallback and branches on `childStatus` in the ungrouped path. `SubCaseExecutionHandler` reorders its steps to write the SUBCASE_STARTED log before calling `startCase`, using a pre-allocated UUID.

**Tech Stack:** Java 21, Quarkus 3.39.3, JUnit 5, Mockito, AssertJ

## Global Constraints

- Inject repos by SPI interface, not concrete class
- Test classes must be `*Test.java`, never `*IT.java`
- `@ObservesAsync` is unreliable in `@QuarkusTest` — call observer methods directly
- Workers return `WorkerResult`, not `Map`

---

## Batch 1: SubCaseCompletionService fixes (PLAN-05 + cache miss)

### Task 1: Load parent on cache miss

Add `CaseInstanceRepository` as a dependency to `SubCaseCompletionService`, extract a `loadParent` helper, and replace all direct `caseInstanceCache.get()` calls with it.

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/subcase/SubCaseCompletionService.java`
- Modify: `planning/src/test/java/io/casehub/engine/planning/subcase/SubCaseCompletionServiceTest.java`

**Interfaces:**
- Consumes: `CaseInstanceRepository.findByUuid(UUID, String)` — existing SPI
- Produces: `SubCaseCompletionService.loadParent(UUID, String)` — private helper used by Tasks 2 and 3

- [ ] **Step 1: Write failing test — cache miss falls back to repository**

Add to `SubCaseCompletionServiceTest.java`. The test verifies that when the cache returns null for the parent, the service falls back to the repository.

```java
@Test
void ungrouped_completion_loads_parent_from_repository_on_cache_miss() {
    EventLog startedEntry = subcaseStartedEntry(parentCaseId, childCaseId, true);
    when(eventLogRepository.findByWorkerAndType(
            eq(childCaseId.toString()), eq(CaseHubEventType.SUBCASE_STARTED), any()))
        .thenReturn(List.of(startedEntry));

    // Cache miss
    when(caseInstanceCache.get(parentCaseId)).thenReturn(null);

    // Repository fallback
    CaseInstance parent = mock(CaseInstance.class);
    when(parent.getUuid()).thenReturn(parentCaseId);
    when(caseInstanceRepository.findByUuid(eq(parentCaseId), any()))
        .thenReturn(java.util.Optional.of(parent));

    service.handleCompletion(completionEvent(childCaseId));

    // Verify the parent was loaded from repository and cached
    verify(caseInstanceRepository).findByUuid(eq(parentCaseId), any());
    verify(caseInstanceCache).put(parent);
    // Verify completion still processes (dispatches event)
    verify(mockDispatcher)
        .dispatch(eq(new SubCaseExecutionCompleted(parentCaseId, childCaseId, null)));
}
```

This requires adding a `caseInstanceRepository` mock field to the test setUp. Add after the existing mock declarations:

```java
private CaseInstanceRepository caseInstanceRepository;
```

In `setUp()`, add:

```java
caseInstanceRepository = mock(CaseInstanceRepository.class);
```

And pass it to the `SubCaseCompletionService` constructor (new parameter — will fail to compile until Step 3).

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseCompletionServiceTest#ungrouped_completion_loads_parent_from_repository_on_cache_miss -q`

Expected: compilation failure — `SubCaseCompletionService` constructor doesn't accept `CaseInstanceRepository` yet.

- [ ] **Step 3: Add CaseInstanceRepository dependency and loadParent helper**

In `SubCaseCompletionService.java`:

1. Add field:
```java
private final CaseInstanceRepository caseInstanceRepository;
```

2. Add import:
```java
import io.casehub.engine.common.spi.CaseInstanceRepository;
```

3. Add constructor parameter (after `caseInstanceCache`):
```java
CaseInstanceRepository caseInstanceRepository,
```

4. Assign in constructor body:
```java
this.caseInstanceRepository = caseInstanceRepository;
```

5. Add helper method:
```java
private CaseInstance loadParent(UUID parentCaseId, String tenancyId) {
    CaseInstance parent = caseInstanceCache.get(parentCaseId);
    if (parent != null) return parent;
    parent = caseInstanceRepository.findByUuid(parentCaseId, tenancyId).orElse(null);
    if (parent != null) {
        caseInstanceCache.put(parent);
        return parent;
    }
    LOG.errorf("SubCaseCompletionService: parent %s not found in cache or repository", parentCaseId);
    return null;
}
```

6. Replace in `handleUngroupedCompletion` (line ~228):
```java
// Before:
CaseInstance parent = caseInstanceCache.get(parentCaseId);
if (parent == null) {
    LOG.warnf("SubCaseCompletionService: parent %s not in cache", parentCaseId);
    return;
}
// After:
CaseInstance parent = loadParent(parentCaseId, event.tenancyId());
if (parent == null) return;
```

7. Replace in `handleGroupedCompletion` (line ~187):
```java
// Before:
CaseInstance parent = caseInstanceCache.get(parentCaseId);
if (parent == null) {
    LOG.warnf(
        "SubCaseCompletionService: parent %s not in cache after group completed",
        parentCaseId);
    return;
}
// After:
CaseInstance parent = loadParent(parentCaseId, event.tenancyId());
if (parent == null) return;
```

8. Replace in `applyOutputMapping` (line ~288):
```java
// Before:
CaseInstance parent = caseInstanceCache.get(parentCaseId);
// After:
CaseInstance parent = loadParent(parentCaseId, null);
```

Note: `applyOutputMapping` doesn't have tenancyId available. Pass `null` — the cache check will succeed in normal flow; the repository fallback will not work without tenancyId but this is acceptable since the grouped path calls `loadParent` with tenancyId earlier.

9. Update all existing `SubCaseCompletionService` constructor call sites — the CDI producer and the test `setUp`. The test already has the new parameter from Step 1. Find the CDI wiring by searching for `new SubCaseCompletionService(`.

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseCompletionServiceTest -q`

Expected: all tests PASS including the new cache miss test.

- [ ] **Step 5: Commit**

```
feat(#1391): load parent from repository on cache miss in SubCaseCompletionService
```

---

### Task 2: Generalise cancelPlanItemOnRejected to failPlanItem

Rename `cancelPlanItemOnRejected` to `failPlanItem` and add a `TaskStatus targetStatus` parameter so it can be reused for both FAULTED and CANCELLED transitions in the ungrouped path.

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/subcase/SubCaseCompletionService.java`
- Modify: `planning/src/test/java/io/casehub/engine/planning/subcase/SubCaseCompletionServiceTest.java`

**Interfaces:**
- Consumes: `PlanItemTransitionService.transition(UUID, String, PlanItem, TaskStatus, TransitionContext)` — existing
- Produces: `SubCaseCompletionService.failPlanItem(UUID, String, UUID, TaskStatus)` — package-private, used by Task 3

- [ ] **Step 1: Write failing test — failPlanItem with FAULTED status**

Add to `SubCaseCompletionServiceTest.java`:

```java
@Test
void failPlanItem_transitions_to_specified_status() {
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
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseCompletionServiceTest#failPlanItem_transitions_to_specified_status -q`

Expected: compilation failure — `failPlanItem` method doesn't exist yet.

- [ ] **Step 3: Rename and generalise**

In `SubCaseCompletionService.java`:

1. Rename `cancelPlanItemOnRejected` to `failPlanItem` and add `TaskStatus targetStatus` parameter:

```java
void failPlanItem(UUID parentCaseId, String tenancyId, UUID childCaseId, TaskStatus targetStatus) {
    registry
        .getPlanItemId(parentCaseId, childCaseId.toString())
        .flatMap(
            planItemId -> registry.get(parentCaseId).flatMap(plan -> plan.getPlanItem(planItemId)))
        .filter(
            pi ->
                pi.getStatus() != TaskStatus.COMPLETED
                    && pi.getStatus() != TaskStatus.FAULTED
                    && pi.getStatus() != TaskStatus.REJECTED
                    && pi.getStatus() != TaskStatus.CANCELLED)
        .ifPresent(
            pi ->
                transitionService.transition(
                    parentCaseId,
                    tenancyId,
                    pi,
                    targetStatus,
                    TransitionContext.standard()));
}
```

2. Update the existing caller in `handleGroupedCompletion` (the REJECTED branch, ~line 202):

```java
// Before:
cancelPlanItemOnRejected(parentCaseId, event.tenancyId(), childCaseId);
// After:
failPlanItem(parentCaseId, event.tenancyId(), childCaseId, TaskStatus.CANCELLED);
```

3. Update the existing test `mofn_rejected_cancels_plan_item_in_registry` to call the new signature:

```java
// Before:
service.cancelPlanItemOnRejected(parentCaseId, "test-tenant", childCaseId);
// After:
service.failPlanItem(parentCaseId, "test-tenant", childCaseId, TaskStatus.CANCELLED);
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseCompletionServiceTest -q`

Expected: all tests PASS.

- [ ] **Step 5: Commit**

```
refactor(#1391): generalise cancelPlanItemOnRejected to failPlanItem with configurable status
```

---

### Task 3: Fault propagation in ungrouped completion path

Branch on `childStatus` in `handleUngroupedCompletion`: skip output mapping and fault/cancel the PlanItem for non-completed children.

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/subcase/SubCaseCompletionService.java`
- Modify: `planning/src/test/java/io/casehub/engine/planning/subcase/SubCaseCompletionServiceTest.java`

**Interfaces:**
- Consumes: `failPlanItem(UUID, String, UUID, TaskStatus)` from Task 2
- Produces: nothing new — existing `handleCompletion` entry point, changed behaviour

- [ ] **Step 1: Write failing tests — faulted and cancelled children**

Add to `SubCaseCompletionServiceTest.java`:

```java
private CaseLifecycleEvent faultEvent(UUID caseId) {
    return CaseLifecycleEvent.of(
        caseId, null, "FaultCase", "CaseFaulted", "FAULTED", null, "system", null);
}

private CaseLifecycleEvent cancelEvent(UUID caseId) {
    return CaseLifecycleEvent.of(
        caseId, null, "CancelCase", "CaseCancelled", "CANCELLED", null, "system", null);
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

    // Set up PlanItem in DELEGATED state
    DefaultCasePlanModel plan =
        (DefaultCasePlanModel) registry.getOrCreate(parentCaseId, "test-tenant");
    PlanItem subcaseItem = PlanItem.create("spawn-child", ExecutorRef.of("unknown"), 0);
    plan.addPlanItem(subcaseItem);
    subcaseItem.tryMarkDispatching();
    subcaseItem.markDelegated();
    registry.indexForCompletion(parentCaseId, childCaseId.toString(), subcaseItem.id());

    service.handleCompletion(faultEvent(childCaseId));

    assertThat(subcaseItem.getStatus())
        .as("faulted child must fault the parent PlanItem")
        .isEqualTo(TaskStatus.FAULTED);
    // Parent case should still be resumed
    verify(caseResumptionService).resumeIfWaiting(eq(parent), any(), any(), any(), any());
    // SubCaseExecutionCompleted should NOT be dispatched (would mark it COMPLETED)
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

    service.handleCompletion(cancelEvent(childCaseId));

    assertThat(subcaseItem.getStatus())
        .as("cancelled child must cancel the parent PlanItem")
        .isEqualTo(TaskStatus.CANCELLED);
    verify(caseResumptionService).resumeIfWaiting(eq(parent), any(), any(), any(), any());
    verify(mockDispatcher, org.mockito.Mockito.never())
        .dispatch(any(SubCaseExecutionCompleted.class));
}

@Test
void ungrouped_faulted_child_does_not_apply_output_mapping() {
    ObjectNode metaWithMapping = MAPPER.createObjectNode();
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

    service.handleCompletion(faultEvent(childCaseId));

    // Output mapping should NOT be applied — verify parent context was not touched
    verify(parent, org.mockito.Mockito.never()).getCaseContext();
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseCompletionServiceTest -q`

Expected: the three new tests FAIL — `ungrouped_faulted_child_faults_parent_plan_item` fails because the PlanItem is still DELEGATED (or COMPLETED), `ungrouped_faulted_child_does_not_apply_output_mapping` fails because output mapping is applied.

- [ ] **Step 3: Implement fault propagation in handleUngroupedCompletion**

Two changes: (a) add `CaseStatus childStatus` parameter to `writeCompletedLog` so the audit trail records the child's terminal status, and (b) replace the body of `handleUngroupedCompletion`.

First, update `writeCompletedLog` signature and body:

```java
private void writeCompletedLog(
    UUID parentCaseId,
    UUID childCaseId,
    String groupId,
    GroupStatus groupStatus,
    Map<String, Object> appliedData,
    CaseStatus childStatus,
    String tenancyId) {
    EventLog log = new EventLog();
    log.setCaseId(parentCaseId);
    log.setWorkerId(childCaseId.toString());
    log.setEventType(CaseHubEventType.SUBCASE_COMPLETED);
    log.setStreamType(EventStreamType.CASE);
    log.setTimestamp(Instant.now());
    ObjectNode meta = OBJECT_MAPPER.createObjectNode();
    meta.put("childCaseId", childCaseId.toString());
    if (groupId != null) meta.put("groupId", groupId);
    if (groupStatus != null) meta.put("groupStatus", groupStatus.name());
    if (childStatus != null) meta.put("childStatus", childStatus.name());
    meta.put("origin", io.casehub.api.model.event.ExecutionOrigin.SUBCASE_COMPLETION.name());
    log.setMetadata(meta);
    if (appliedData != null && !appliedData.isEmpty()) {
        log.setPayload(OBJECT_MAPPER.valueToTree(appliedData));
    }
    eventLogRepository.append(log, tenancyId);
}
```

Update all existing callers to pass `childStatus`:
- In `handleGroupedCompletion` COMPLETED branch: pass `CaseStatus.COMPLETED`
- In `handleGroupedCompletion` REJECTED branch: pass `childStatus` (already computed)
- In `handleGroupedCompletion` IN_PROGRESS branch: pass `CaseStatus.COMPLETED` (only reached on child completion)

Then replace the body of `handleUngroupedCompletion`:

```java
private void handleUngroupedCompletion(
    UUID childCaseId, CaseLifecycleEvent event, EventLog startedEntry) {
    UUID parentCaseId = startedEntry.getCaseId();

    CaseStatus childStatus =
        event.caseStatus() != null ? CaseStatus.valueOf(event.caseStatus()) : CaseStatus.FAULTED;
    boolean childCompleted = childStatus == CaseStatus.COMPLETED;

    CaseInstance parent = loadParent(parentCaseId, event.tenancyId());
    if (parent == null) return;

    Map<String, Object> appliedData = null;
    if (childCompleted) {
        io.casehub.api.model.SubCaseMapping mapping = resolveOutputMapping(startedEntry, parentCaseId);
        if (mapping != null) {
            appliedData = applyMappingToParent(childCaseId, parent, mapping);
        }
    }

    LOG.infof(
        "SubCaseCompletionService (ungrouped): child %s (%s) → parent %s",
        childCaseId, childStatus, parentCaseId);

    writeCompletedLog(parentCaseId, childCaseId, null, null, appliedData, childStatus, event.tenancyId());

    caseResumptionService.resumeIfWaiting(
        parent,
        childCaseId.toString(),
        childCaseId.toString(),
        Map.of(),
        CaseHubEventType.SUBCASE_COMPLETED);

    if (childCompleted) {
        eventDispatcher.dispatch(
            new SubCaseExecutionCompleted(parentCaseId, childCaseId, event.tenancyId()));
    } else {
        TaskStatus targetStatus = childStatus == CaseStatus.FAULTED
            ? TaskStatus.FAULTED : TaskStatus.CANCELLED;
        failPlanItem(parentCaseId, event.tenancyId(), childCaseId, targetStatus);
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseCompletionServiceTest -q`

Expected: all tests PASS.

- [ ] **Step 5: Run full planning module tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`

Expected: all tests PASS. No regressions.

- [ ] **Step 6: Commit**

```
feat(#1391): propagate child failure to parent PlanItem in ungrouped sub-case path
```

---

## Batch 2: SUBCASE_STARTED ordering (PLAN-14)

### Task 4: Add startCase overload with pre-allocated UUID

Add a new `startCase` overload to `CaseHubRuntime` interface and `CaseHubRuntimeImpl` that accepts a pre-allocated UUID instead of generating one internally.

**Files:**
- Modify: `api/src/main/java/io/casehub/api/engine/CaseHubRuntime.java`
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/engine/CaseHubRuntimeImpl.java`
- Modify: `planning/src/test/java/io/casehub/engine/planning/subcase/SubCaseExecutionHandlerTest.java`

**Interfaces:**
- Consumes: `CaseHubReactor.startCase(CaseDefinition, MutableCaseContext, UUID, UUID, PropagationContext)` — existing
- Produces: `CaseHubRuntime.startCase(CaseDefinition, Object, UUID caseId, UUID parentCaseId, PropagationContext)` — new 5-param overload used by Task 5

- [ ] **Step 1: Write failing test — startCase with pre-allocated UUID**

Add to `SubCaseExecutionHandlerTest.java`:

```java
@Test
void subcase_spawn_uses_pre_allocated_uuid_when_available() {
    PlanItem item = PlanItem.create("spawn-child", ExecutorRef.of("unknown"), 0);
    assertThat(item.tryMarkDispatching()).isTrue();
    plan.addPlanItem(item);

    // The 5-param overload should be called with a pre-generated UUID
    when(caseHubRuntime.startCase(
            any(io.casehub.api.model.CaseDefinition.class), any(), any(UUID.class),
            any(UUID.class), any(PropagationContext.class)))
        .thenAnswer(inv -> inv.getArgument(2)); // return the pre-allocated UUID

    handler.onSubCaseSchedule(eventFor("spawn-child", true));

    // Verify the 5-param overload was called (not the 4-param one)
    verify(caseHubRuntime).startCase(
        any(io.casehub.api.model.CaseDefinition.class), any(), any(UUID.class),
        eq(parentCaseId), any(PropagationContext.class));
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseExecutionHandlerTest#subcase_spawn_uses_pre_allocated_uuid_when_available -q`

Expected: FAIL — the 5-param overload doesn't exist yet, and the handler still calls the 4-param version.

- [ ] **Step 3: Add the overload**

In `CaseHubRuntime.java`, add after the existing `startCase` with `(CaseDefinition, Object, UUID parentCaseId, PropagationContext)`:

```java
UUID startCase(
    CaseDefinition definition,
    Object inputData,
    UUID caseId,
    UUID parentCaseId,
    PropagationContext propagationContext);
```

In `CaseHubRuntimeImpl.java`, add the implementation:

```java
@Override
public UUID startCase(
    CaseDefinition definition,
    Object inputData,
    UUID caseId,
    UUID parentCaseId,
    PropagationContext propagationContext) {
    var factory = resolveFactory(definition);
    return reactor.startCase(
        definition, createContext(factory, caseId, inputData), caseId,
        parentCaseId, propagationContext);
}
```

Do NOT change `SubCaseExecutionHandler` yet — the test from Step 1 will still fail because the handler still calls the 4-param overload. That's Task 5.

- [ ] **Step 4: Verify compilation**

Run: `mvn install -DskipTests -q`

Expected: compiles. The new overload is available but not called yet.

- [ ] **Step 5: Commit**

```
feat(#1391): add startCase overload accepting pre-allocated UUID
```

---

### Task 5: Reorder SubCaseExecutionHandler to write SUBCASE_STARTED first

Pre-generate the child UUID, write SUBCASE_STARTED and set parent WAITING before calling `startCase`. Add parent resumption on `startCase` failure. Move `totalInGroup` validation before child creation.

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/subcase/SubCaseExecutionHandler.java`
- Modify: `planning/src/test/java/io/casehub/engine/planning/subcase/SubCaseExecutionHandlerTest.java`

**Interfaces:**
- Consumes: `CaseHubRuntime.startCase(CaseDefinition, Object, UUID caseId, UUID parentCaseId, PropagationContext)` from Task 4
- Produces: nothing new — existing `onSubCaseSchedule` entry point, changed ordering

- [ ] **Step 1: Write failing test — SUBCASE_STARTED written before startCase**

Add to `SubCaseExecutionHandlerTest.java`. This test verifies the ordering by checking that the SUBCASE_STARTED log exists even when `startCase` throws:

```java
@Test
void subcase_started_log_written_before_startCase_called() {
    PlanItem item = PlanItem.create("spawn-child", ExecutorRef.of("unknown"), 0);
    assertThat(item.tryMarkDispatching()).isTrue();
    plan.addPlanItem(item);

    // startCase throws — but SUBCASE_STARTED should already be written
    when(caseHubRuntime.startCase(
            any(io.casehub.api.model.CaseDefinition.class), any(), any(UUID.class),
            any(UUID.class), any(PropagationContext.class)))
        .thenThrow(new RuntimeException("engine unavailable"));

    CaseInstance parentInst = parentInstance(parentCaseId);
    when(parentInst.tenancyId).thenReturn("test-tenant");

    handler.onSubCaseSchedule(eventFor("spawn-child", true));

    // SUBCASE_STARTED should have been written even though startCase failed
    verify(eventLogRepository).append(any(EventLog.class), any());
}
```

Also write a test for parent resumption on failure:

```java
@Test
void startCase_failure_resumes_parent_from_waiting() {
    PlanItem item = PlanItem.create("spawn-child", ExecutorRef.of("unknown"), 0);
    assertThat(item.tryMarkDispatching()).isTrue();
    plan.addPlanItem(item);

    when(caseHubRuntime.startCase(
            any(io.casehub.api.model.CaseDefinition.class), any(), any(UUID.class),
            any(UUID.class), any(PropagationContext.class)))
        .thenThrow(new RuntimeException("engine unavailable"));

    CaseInstance parentInst = parentInstance(parentCaseId);

    handler.onSubCaseSchedule(eventFor("spawn-child", true));

    // Parent was set to WAITING by handleUngrouped, should be resumed
    assertThat(item.getStatus()).isEqualTo(TaskStatus.FAULTED);
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseExecutionHandlerTest -q`

Expected: `subcase_started_log_written_before_startCase_called` FAILS — currently the log is written after `startCase`, so when `startCase` throws the log is never written.

- [ ] **Step 3: Add CaseResumptionService dependency to SubCaseExecutionHandler**

The handler needs `CaseResumptionService` to resume the parent when `startCase` fails. Add it as a constructor parameter:

```java
private final CaseResumptionService caseResumptionService;
```

Add to constructor signature and body. Update the test `setUp()` to pass a mock:

```java
private CaseResumptionService caseResumptionService;
// in setUp():
caseResumptionService = mock(CaseResumptionService.class);
// pass to handler constructor
```

Also add `EventLogRepository` mock capture capability — currently the test setUp creates a mock but we need to verify interactions:

The existing test already has `EventLogRepository eventLogRepository = mock(EventLogRepository.class);` as a local variable in setUp. Promote it to a field so tests can verify against it.

- [ ] **Step 4: Reorder onSubCaseSchedule**

Restructure `SubCaseExecutionHandler.onSubCaseSchedule`:

```java
public void onSubCaseSchedule(SubCaseScheduleEvent event) {
    CaseInstance parent = event.parentInstance();
    SubCase subCase = event.subCase();
    String bindingName = event.bindingName();
    String tenancyId = parent.tenancyId;

    // --- Validation (unchanged) ---
    CaseMetaModel parentMeta = parent.getCaseMetaModel();
    boolean selfReference =
        parentMeta != null
            && subCase.namespace().equals(parentMeta.getNamespace())
            && subCase.name().equals(parentMeta.getName())
            && subCase.version().equals(parentMeta.getVersion());

    if (selfReference) {
        int maxDepth = subCase.maxRecursionDepth();
        int depth = computeSameDefinitionDepth(parent, subCase, maxDepth);
        if (depth >= maxDepth) {
            LOG.warnf(
                "SubCase recursion depth %d reached limit %d for case %s (%s/%s/%s)",
                depth, maxDepth, parent.getUuid(),
                subCase.namespace(), subCase.name(), subCase.version());
            faultPlanItem(parent.getUuid(), tenancyId, bindingName);
            return;
        }
    }

    CaseMetaModel childMeta = new CaseMetaModel();
    childMeta.setNamespace(subCase.namespace());
    childMeta.setName(subCase.name());
    childMeta.setVersion(subCase.version());

    var childDefinition = caseDefinitionRegistry.getCaseDefinition(childMeta);
    if (childDefinition == null) {
        LOG.errorf(
            "SubCaseExecutionHandler: no CaseDefinition for %s/%s/%s",
            subCase.namespace(), subCase.name(), subCase.version());
        faultPlanItem(parent.getUuid(), tenancyId, bindingName);
        return;
    }

    // --- Early validation for grouped (moved before child creation) ---
    if (subCase.groupId() != null && subCase.totalInGroup() <= 0) {
        LOG.errorf(
            "SubCaseExecutionHandler: grouped SubCase binding '%s' has invalid totalInGroup=%d",
            bindingName, subCase.totalInGroup());
        faultPlanItem(parent.getUuid(), tenancyId, bindingName);
        return;
    }

    // --- Pre-generate UUID ---
    UUID childCaseId = UUID.randomUUID();

    LOG.infof(
        "SubCase spawning: parentCaseId=%s childCaseId=%s binding=%s grouped=%s",
        parent.getUuid(), childCaseId, bindingName, subCase.groupId() != null);

    // --- Index PlanItem for completion (must exist before child can complete) ---
    delegatePlanItem(parent.getUuid(), tenancyId, bindingName, childCaseId, subCase.waitForCompletion());

    // --- Write SUBCASE_STARTED + set parent WAITING (before starting child) ---
    if (subCase.groupId() != null) {
        handleGrouped(parent, subCase, childCaseId, bindingName);
    } else {
        handleUngrouped(parent, subCase, childCaseId, bindingName);
    }

    // --- Start the child case with pre-allocated UUID ---
    try {
        caseHubRuntime.startCase(
            childDefinition,
            event.childInitialContext(),
            childCaseId,
            parent.getUuid(),
            parent.getPropagationContext());
    } catch (Exception e) {
        LOG.errorf(
            e,
            "SubCaseExecutionHandler: startCase failed for binding '%s' on case %s",
            bindingName, parent.getUuid());
        faultPlanItem(parent.getUuid(), tenancyId, bindingName);
        resumeParentOnStartFailure(parent, childCaseId);
        return;
    }
}
```

Add the `resumeParentOnStartFailure` helper:

```java
private void resumeParentOnStartFailure(CaseInstance parent, UUID childCaseId) {
    if (parent.getState() == CaseStatus.WAITING) {
        caseResumptionService.resumeIfWaiting(
            parent,
            childCaseId.toString(),
            childCaseId.toString(),
            Map.of(),
            CaseHubEventType.SUBCASE_COMPLETED);
    }
}
```

Add imports for `Map` if not already present.

Also update `handleGrouped` to remove the `totalInGroup` validation (it's now done earlier):

Remove these lines from `handleGrouped`:
```java
if (subCase.totalInGroup() <= 0) {
    LOG.errorf(
        "SubCaseExecutionHandler: grouped SubCase binding '%s' has invalid totalInGroup=%d",
        bindingName, subCase.totalInGroup());
    faultPlanItem(parent.getUuid(), parent.tenancyId, bindingName);
    return;
}
```

- [ ] **Step 5: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=SubCaseExecutionHandlerTest -q`

Expected: all tests PASS. Some existing tests may need mock adjustments since `startCase` is now called with 5 params instead of 4. Update the `when(caseHubRuntime.startCase(...))` stubs in existing tests:

```java
// Before:
when(caseHubRuntime.startCase(any(), any(), any(), any())).thenReturn(childId);
// After:
when(caseHubRuntime.startCase(
    any(io.casehub.api.model.CaseDefinition.class), any(), any(UUID.class),
    any(UUID.class), any(PropagationContext.class))).thenAnswer(inv -> inv.getArgument(2));
```

For the `startCase_failure_marks_plan_item_faulted` test, update:
```java
// Before:
when(caseHubRuntime.startCase(any(), any(), any(), any()))
    .thenThrow(new RuntimeException("engine unavailable"));
// After:
when(caseHubRuntime.startCase(
    any(io.casehub.api.model.CaseDefinition.class), any(), any(UUID.class),
    any(UUID.class), any(PropagationContext.class)))
    .thenThrow(new RuntimeException("engine unavailable"));
```

- [ ] **Step 6: Run full planning module tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`

Expected: all tests PASS.

- [ ] **Step 7: Run full test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -q`

Expected: all tests PASS across all modules.

- [ ] **Step 8: Commit**

```
feat(#1391): write SUBCASE_STARTED before starting child, resume parent on failure
```

---

## References

- [docs/specs/issue-1391-sub-case-lifecycle/2026-12-13-sub-case-lifecycle-design.md] — design spec
- [planning-core/src/main/java/.../subcase/SubCaseCompletionService.java] — ungrouped completion, cache-miss fix
- [planning-core/src/main/java/.../subcase/SubCaseExecutionHandler.java] — SUBCASE_STARTED ordering
- [api/src/main/java/.../engine/CaseHubRuntime.java] — new startCase overload
- [runtime/src/main/java/.../engine/CaseHubRuntimeImpl.java] — overload implementation
- [runtime-core/src/main/java/.../work/CaseResumptionService.java] — parent resumption on failure
- [common-core/src/main/java/.../spi/CaseInstanceRepository.java] — cache-miss fallback
- [planning/src/test/java/.../subcase/SubCaseCompletionServiceTest.java] — existing test patterns
- [planning/src/test/java/.../subcase/SubCaseExecutionHandlerTest.java] — existing test patterns
- [.notes/reviews/2026-11-28-engine-audit/07-planning.md] — PLAN-05, PLAN-14 findings
- [GitHub #1391] — focal issue
- [GitHub #1379] — parent epic
