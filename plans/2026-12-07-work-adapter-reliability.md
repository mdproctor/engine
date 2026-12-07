# Work-adapter reliability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Focal issue:** #1396 — Work-adapter reliability
**Issue group:** #1396

**Goal:** Fix six reliability defects in the work-adapter and CloudEvent
scheduler layers so that plan items are never permanently stuck DELEGATED,
terminal cases reject late completions, quorum gates resolve correctly,
scheduling failures are bounded, and CloudEvent emission is crash-safe.

**Architecture:** The changes span two modules: `work-adapter` (in-process
schedulers and completion appliers) and `engine-support-core` (CloudEvent
schedulers and consumer). The prerequisite is converting `@Produces` POJOs
to proper `@ApplicationScoped` CDI beans so `@Transactional` actually fires.
Then each finding is addressed independently: a periodic reconciliation job
replaces startup-only recovery, a lifecycle observer cancels orphaned
WorkItems on terminal case transitions, quorum gate group events are routed
correctly, scheduling failures are bounded with an attempt counter, CloudEvent
emission is reordered to persist-first, and the consumer gets tenant
verification and retry.

**Tech Stack:** Java 21, Quarkus 3.39.3, CDI (Arc), Quartz, JPA/Hibernate,
CloudEvents SDK

## Global Constraints

- All `@ConsumeEvent` handlers use `@RunOnVirtualThread` + void return
  (PP-20260723-c4c1cf)
- Inject repos by SPI interface, not concrete class
- Test classes must be `*Test.java`, never `*IT.java`
- `TESTCONTAINERS_RYUK_DISABLED=true` for all test commands
- `mvn install -DskipTests -q` before module-specific tests

---

## Batch 1: CDI bean conversion and apply result type

### Task 1: Add CompletionResult enum and update work-adapter PlanItemCompletionApplier

**Files:**
- Create: `work-adapter/src/main/java/io/casehub/work/engine/CompletionResult.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java`
- Test: `work-adapter/src/test/java/io/casehub/work/engine/PlanItemCompletionApplierTest.java`

**Interfaces:**
- Produces: `CompletionResult` enum with values `APPLIED`, `NOT_FOUND`, `ALREADY_TERMINAL`, `CASE_TERMINAL`
- Produces: `PlanItemCompletionApplier.apply(...)` returns `CompletionResult` instead of `void`

- [ ] **Step 1: Create CompletionResult enum**

```java
package io.casehub.work.engine;

public enum CompletionResult {
    APPLIED,
    NOT_FOUND,
    ALREADY_TERMINAL,
    CASE_TERMINAL
}
```

- [ ] **Step 2: Write failing test — apply returns NOT_FOUND for missing plan item**

In `PlanItemCompletionApplierTest`, add:

```java
@Test
void apply_returns_NOT_FOUND_when_planItem_missing() {
    when(registry.get(any())).thenReturn(Optional.empty());
    CompletionResult result = applier.apply(caseId, "missing", WorkItemStatus.COMPLETED, null, null);
    assertEquals(CompletionResult.NOT_FOUND, result);
}
```

- [ ] **Step 3: Run test to verify it fails**

Run: `mvn test -pl work-adapter -Dtest=PlanItemCompletionApplierTest#apply_returns_NOT_FOUND_when_planItem_missing -q`
Expected: compilation error — apply still returns void

- [ ] **Step 4: Change apply return type to CompletionResult**

Use `ide_replace_member` to change `PlanItemCompletionApplier.apply`:
- Return `CompletionResult.NOT_FOUND` where it currently returns after `item == null`
- Return `CompletionResult.NOT_FOUND` where it returns after `instance == null`
- Return `CompletionResult.ALREADY_TERMINAL` from the `applyStatus` false branch
- Return `CompletionResult.APPLIED` at the end
- Change return type from `void` to `CompletionResult`

- [ ] **Step 5: Write failing test — apply returns CASE_TERMINAL for terminal case**

```java
@Test
void apply_returns_CASE_TERMINAL_when_case_is_completed() {
    // set up plan item in DELEGATED, case in COMPLETED state
    when(instance.getState()).thenReturn(CaseStatus.COMPLETED);
    CompletionResult result = applier.apply(caseId, planItemId, WorkItemStatus.COMPLETED, ref, null);
    assertEquals(CompletionResult.CASE_TERMINAL, result);
}
```

- [ ] **Step 6: Add terminal case guard to apply**

Before the existing `applyStatus` call, add:

```java
if (instance.getState() != null && instance.getState().isTerminal()) {
    LOG.infof("Case %s is terminal (%s) — ignoring completion for PlanItem %s",
        caseId, instance.getState(), planItemId);
    return CompletionResult.CASE_TERMINAL;
}
```

- [ ] **Step 7: Run all PlanItemCompletionApplierTest tests**

Run: `mvn test -pl work-adapter -Dtest=PlanItemCompletionApplierTest -q`
Expected: all PASS

- [ ] **Step 8: Fix callers — update HumanTaskRecoveryService**

`HumanTaskRecoveryService.tryRecover` calls `applier.apply(...)` and ignores the return.
Update to use the return value:

```java
CompletionResult result = applier.apply(r.caseId(), r.planItemId(), ref.status(), ref, null);
if (result == CompletionResult.APPLIED) {
    LOG.infof("Recovered PlanItem %s in case %s — WorkItem %s was %s",
        r.planItemId(), r.caseId(), ref.id(), ref.status());
    return true;
}
LOG.debugf("PlanItem %s recovery result: %s", r.planItemId(), result);
return false;
```

- [ ] **Step 9: Run full work-adapter test suite**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl work-adapter -q`
Expected: all PASS

- [ ] **Step 10: Commit**

```bash
git add work-adapter/src/main/java/io/casehub/work/engine/CompletionResult.java \
       work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java \
       work-adapter/src/main/java/io/casehub/work/engine/recovery/HumanTaskRecoveryService.java \
       work-adapter/src/test/java/io/casehub/work/engine/PlanItemCompletionApplierTest.java
git commit -m "feat(#1396): add CompletionResult return type and terminal case guard to PlanItemCompletionApplier

Refs #1396"
```

### Task 2: Convert work-adapter POJOs to @ApplicationScoped CDI beans

**Files:**
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/HumanTaskScheduleHandler.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/JudgmentWorkItemScheduler.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/ActionGateCompletionApplier.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/WorkItemLifecycleAdapter.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/recovery/HumanTaskRecoveryService.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java`
- Test: existing tests in `work-adapter/src/test/java/`

**Interfaces:**
- Consumes: `CompletionResult` from Task 1
- Produces: All six classes become `@ApplicationScoped` with `@Inject` constructors

- [ ] **Step 1: Convert HumanTaskScheduleHandler to CDI bean**

Add `@ApplicationScoped` and `@Inject` to constructor. Remove `@SuppressWarnings("removal")` if no longer needed.

```java
@ApplicationScoped
public class HumanTaskScheduleHandler implements HumanTaskScheduler {
    @Inject
    public HumanTaskScheduleHandler(
        BlackboardRegistry registry,
        WorkItemCreator workItemCreator,
        PlanItemStore planItemStore) {
```

- [ ] **Step 2: Convert JudgmentWorkItemScheduler to CDI bean**

Same pattern — `@ApplicationScoped`, `@Inject` constructor.

- [ ] **Step 3: Convert PlanItemCompletionApplier to CDI bean**

Replace `Consumer<T>` lambdas with direct `@Inject` fields:
- `Consumer<CaseContextChangedEvent>` → `@Inject EventDispatcher eventDispatcher`
- `Consumer<PlanItemStateChangedEvent>` → `@Inject Event<PlanItemStateChangedEvent> planItemStateChangedEvents`
- `Consumer<PlanItemObsoleteEvent>` → `@Inject Event<PlanItemObsoleteEvent> planItemObsoleteEvents`

Update method bodies to call `eventDispatcher.dispatch(...)` and `events.fireAsync(...)` directly.

- [ ] **Step 4: Convert ActionGateCompletionApplier to CDI bean**

Replace `Consumer<T>` lambdas with `@Inject EventDispatcher`.

- [ ] **Step 5: Convert WorkItemLifecycleAdapter to CDI bean**

Replace `Consumer<CaseContextChangedEvent>` with `@Inject EventDispatcher`.

- [ ] **Step 6: Convert HumanTaskRecoveryService to CDI bean**

Add `@ApplicationScoped` and `@Inject` constructor.

- [ ] **Step 7: Strip producer methods from EngineAdapterBeans**

Remove all `@Produces` methods for the six converted classes. Keep:
- CDI observer bridge methods (`onWorkItemLifecycle`, `onWorkItemGroupLifecycle`, `onCaseLifecycle`)
- Startup methods (`onStartup`, `onStartupRecovery`)
- `@ConsumeEvent` handler (`onActionGateCancelled`)

The observer methods now use `@Inject` parameters directly since the beans are CDI-managed.

- [ ] **Step 8: Update tests to construct beans directly or mock**

Existing tests that `new` the POJOs need constructor changes to match the new signatures. Tests that relied on `Consumer<T>` parameters now pass mock `EventDispatcher` or `Event<T>`.

- [ ] **Step 9: Run full work-adapter test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl work-adapter -q`
Expected: all PASS

- [ ] **Step 10: Commit**

```bash
git add work-adapter/src/main/java/io/casehub/work/engine/ \
       work-adapter/src/test/java/io/casehub/work/engine/
git commit -m "refactor(#1396): convert work-adapter POJOs to @ApplicationScoped CDI beans

@Transactional was inert on @Produces POJOs — CDI doesn't intercept them.
Converting to proper beans enables transactional boundaries for all subsequent
reliability fixes.

Refs #1396"
```

## Batch 2: Quorum gate routing and bounded retries

### Task 3: Route GateRef group events to ActionGateCompletionApplier

**Files:**
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/WorkItemLifecycleAdapter.java`
- Test: `work-adapter/src/test/java/io/casehub/work/engine/WorkItemLifecycleAdapterTest.java`

**Interfaces:**
- Consumes: `ActionGateCompletionApplier.applyGroupCompletion(GateRef, GroupStatus, String, String, String)`

- [ ] **Step 1: Write failing test — GateRef group event routes to gate applier**

```java
@Test
void onWorkItemGroupLifecycle_routes_GateRef_to_gateApplier() {
    String callerRef = GateRef.encode(caseId, 42);
    var event = new WorkItemGroupLifecycleEvent(callerRef, GroupStatus.COMPLETED,
        null, null, null, tenancyId);
    adapter.onWorkItemGroupLifecycle(event);
    verify(gateApplier).applyGroupCompletion(
        argThat(g -> g.gateId() == 42), eq(GroupStatus.COMPLETED), any(), any(), eq(tenancyId));
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `mvn test -pl work-adapter -Dtest=WorkItemLifecycleAdapterTest#onWorkItemGroupLifecycle_routes_GateRef_to_gateApplier -q`
Expected: FAIL — GateRef is filtered out by the `instanceof PlanItemRef` check

- [ ] **Step 3: Fix onWorkItemGroupLifecycle to handle GateRef**

In `onWorkItemGroupLifecycle`, add GateRef handling before the PlanItemRef check:

```java
CallerRef ref = CallerRef.parse(event.callerRef());
if (ref instanceof GateRef gateRef) {
    gateApplier.applyGroupCompletion(
        gateRef, event.groupStatus(), null, null, event.tenancyId());
    return;
}
if (!(ref instanceof PlanItemRef piRef)) {
    return;
}
```

Note: `applyGroupCompletion` signature needs `tenancyId` — check the existing method and add if missing.

- [ ] **Step 4: Write failing test — additional terminal group statuses are handled**

```java
@Test
void onWorkItemGroupLifecycle_handles_FAULTED_group_status() {
    // PlanItemRef case — currently only COMPLETED and REJECTED are handled
    // FAULTED should mark the plan item as faulted
}
```

- [ ] **Step 5: Add FAULTED, EXPIRED, CANCELLED to applyGroupStatus**

```java
private boolean applyGroupStatus(PlanItem item, GroupStatus status) {
    try {
        switch (status) {
            case COMPLETED -> item.markCompleted();
            case REJECTED -> item.markRejected();
            case FAULTED -> item.markFaulted();
            case EXPIRED -> item.markFaulted();
            case CANCELLED -> item.markCancelled();
            default -> { return false; }
        }
        return true;
    } catch (IllegalStateException e) {
        // existing handling
    }
}
```

- [ ] **Step 6: Run all WorkItemLifecycleAdapterTest tests**

Run: `mvn test -pl work-adapter -Dtest=WorkItemLifecycleAdapterTest -q`
Expected: all PASS

- [ ] **Step 7: Commit**

```bash
git add work-adapter/src/main/java/io/casehub/work/engine/WorkItemLifecycleAdapter.java \
       work-adapter/src/test/java/io/casehub/work/engine/WorkItemLifecycleAdapterTest.java
git commit -m "fix(#1396): route GateRef group events to ActionGateCompletionApplier

GateRef group events were filtered by instanceof PlanItemRef check.
applyGroupCompletion existed but had zero callers. Also handle FAULTED,
EXPIRED, CANCELLED group statuses that previously left items DELEGATED.

Refs #1396"
```

### Task 4: Add tenancyId to HumanTaskScheduleHandler and bounded dispatch retries

**Files:**
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/HumanTaskScheduleHandler.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/JudgmentWorkItemScheduler.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/model/PlanItemSaveRequest.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/model/PlanItemRecord.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/spi/PlanItemStore.java`
- Test: `work-adapter/src/test/java/io/casehub/work/engine/HumanTaskScheduleHandlerTest.java`

**Interfaces:**
- Consumes: `WorkItemLifecycle.cancel(UUID id, String actorId, String reason)` for save-failure compensation
- Consumes: `WorkItemCreator.findActiveByCallerRef(String callerRef)` for compensation lookup
- Produces: `PlanItemSaveRequest` gains `dispatchAttempts` field
- Produces: `PlanItemRecord` gains `dispatchAttempts` field

- [ ] **Step 1: Add dispatchAttempts field to PlanItemSaveRequest and PlanItemRecord**

Add `int dispatchAttempts` as the last field in both records. Update the `primitive()` factory methods to accept and pass the new field (default 0).

- [ ] **Step 2: Write failing test — tenancyId is set on WorkItemCreateRequest**

```java
@Test
void schedule_sets_tenancyId_on_create_request() {
    // set up request with tenancyId = "tenant-1"
    handler.schedule(request);
    var createReq = capturedCreateRequest();
    assertEquals("tenant-1", createReq.tenancyId());
}
```

- [ ] **Step 3: Add .tenancyId(request.tenancyId()) to WorkItemCreateRequest builders**

In both `handleTemplateMode` and `handleInlineMode` / `createInline`, add `.tenancyId(request.tenancyId())` to the builder chain.

- [ ] **Step 4: Write failing test — third consecutive failure faults the plan item**

```java
@Test
void schedule_faults_after_max_dispatch_attempts() {
    when(workItemCreator.create(any())).thenThrow(new RuntimeException("bad template"));
    // first two attempts revert to PENDING
    handler.schedule(requestWithAttempts(0));
    handler.schedule(requestWithAttempts(1));
    // third faults
    handler.schedule(requestWithAttempts(2));
    verify(item).markFaulted();
}
```

- [ ] **Step 5: Implement bounded retry logic**

In `handleTemplateMode` and `handleInlineMode`, on create failure:

```java
int attempts = /* read from plan item store or request */;
if (attempts >= MAX_DISPATCH_ATTEMPTS) {
    item.markFaulted();
    planItemStore.updateStatus(item.getPlanItemId(), TaskStatus.FAULTED, request.tenancyId());
    LOG.errorf("PlanItem %s faulted after %d dispatch attempts: %s",
        item.getPlanItemId(), attempts, e.getMessage());
    return;
}
item.revertDispatching();
planItemStore.incrementDispatchAttempts(item.getPlanItemId(), request.tenancyId());
```

- [ ] **Step 6: Write failing test — save failure after create compensates**

```java
@Test
void schedule_cancels_workItem_when_save_fails_after_create() {
    when(workItemCreator.create(any())).thenReturn(workItemRef);
    doThrow(new RuntimeException("DB error")).when(planItemStore).save(any(), any());
    assertThrows(RuntimeException.class, () -> handler.schedule(request));
    verify(workItemLifecycle).cancel(eq(workItemRef.id()), eq("casehub-engine"), any());
}
```

- [ ] **Step 7: Wrap create+save in try/catch with compensation**

```java
WorkItemRef created;
try {
    created = workItemCreator.create(requestBuilder.build());
} catch (Exception e) {
    // existing revert logic with bounded retry
    return;
}
try {
    planItemStore.save(saveRequest, request.tenancyId());
} catch (Exception e) {
    LOG.warnf("Save failed after WorkItem created — compensating: %s", e.getMessage());
    try {
        workItemLifecycle.cancel(created.id(), "casehub-engine", "save-failure-compensation");
    } catch (Exception cancel) {
        LOG.errorf(cancel, "Failed to cancel orphaned WorkItem %s", created.id());
    }
    throw e;
}
item.markDelegated();
```

- [ ] **Step 8: Add WorkItemLifecycle dependency to HumanTaskScheduleHandler constructor**

The handler needs `WorkItemLifecycle` for the compensation cancel.

- [ ] **Step 9: Apply same fixes to JudgmentWorkItemScheduler**

The judgment scheduler has the same defects. Apply tenancyId (already set — verify), bounded retries, and save-failure compensation.

- [ ] **Step 10: Run full work-adapter test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl work-adapter -q`
Expected: all PASS

- [ ] **Step 11: Commit**

```bash
git add common-core/src/main/java/io/casehub/engine/common/internal/model/PlanItemSaveRequest.java \
       common-core/src/main/java/io/casehub/engine/common/internal/model/PlanItemRecord.java \
       work-adapter/src/main/java/io/casehub/work/engine/HumanTaskScheduleHandler.java \
       work-adapter/src/main/java/io/casehub/work/engine/JudgmentWorkItemScheduler.java \
       work-adapter/src/test/java/io/casehub/work/engine/HumanTaskScheduleHandlerTest.java
git commit -m "fix(#1396): set tenancyId, bound retries, compensate on save failure

HumanTaskScheduleHandler was missing tenancyId on create requests. Create
failures now count toward a dispatch attempt limit (3); after exhaustion
the plan item is faulted. If save fails after a successful create, the
orphaned WorkItem is cancelled.

Refs #1396"
```

## Batch 3: Periodic reconciliation and terminal case cancellation

### Task 5: Create DelegatedItemReconciler

**Files:**
- Create: `work-adapter/src/main/java/io/casehub/work/engine/recovery/DelegatedItemReconciler.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java`
- Test: `work-adapter/src/test/java/io/casehub/work/engine/recovery/DelegatedItemReconcilerTest.java`

**Interfaces:**
- Consumes: `CrossTenantPlanItemStore.findAllDelegated()` → `List<PlanItemRecord>`
- Consumes: `WorkItemCreator.findByCallerRef(String)` → `Optional<WorkItemRef>`
- Consumes: `PlanItemCompletionApplier.apply(...)` → `CompletionResult` from Task 1
- Consumes: `CallerRef.parse(String)`, `PlanItemRef.encode(UUID, String)`, `GateRef.encode(UUID, int)`
- Produces: `DelegatedItemReconciler.reconcile()` → `ReconciliationSummary(int scanned, int applied, int notReady, int failed)`

- [ ] **Step 1: Write failing test — reconciler applies terminal WorkItem completion**

```java
@Test
void reconcile_applies_completion_for_terminal_workItem() {
    PlanItemRecord record = PlanItemRecord.primitive(caseId, "pi-1", "binding",
        TaskStatus.DELEGATED, Instant.now(), TargetType.HUMAN_TASK, null, "t1", null, null, null);
    when(planItemStore.findAllDelegated()).thenReturn(List.of(record));
    WorkItemRef ref = mockWorkItemRef(WorkItemStatus.COMPLETED);
    when(workItemCreator.findByCallerRef(any())).thenReturn(Optional.of(ref));
    when(applier.apply(any(), any(), any(), any(), any())).thenReturn(CompletionResult.APPLIED);

    var summary = reconciler.reconcile();
    assertEquals(1, summary.applied());
    verify(applier).apply(eq(caseId), eq("pi-1"), eq(WorkItemStatus.COMPLETED), eq(ref), isNull());
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: class doesn't exist yet

- [ ] **Step 3: Implement DelegatedItemReconciler**

```java
@ApplicationScoped
public class DelegatedItemReconciler {
    private static final Logger LOG = Logger.getLogger(DelegatedItemReconciler.class);

    private final CrossTenantPlanItemStore planItemStore;
    private final WorkItemCreator workItemCreator;
    private final PlanItemCompletionApplier applier;

    @Inject
    public DelegatedItemReconciler(CrossTenantPlanItemStore planItemStore,
            WorkItemCreator workItemCreator, PlanItemCompletionApplier applier) { ... }

    public ReconciliationSummary reconcile() {
        List<PlanItemRecord> delegated = planItemStore.findAllDelegated();
        int applied = 0, notReady = 0, failed = 0;
        for (PlanItemRecord r : delegated) {
            try {
                String callerRef = PlanItemRef.encode(r.caseId(), r.planItemId());
                Optional<WorkItemRef> refOpt = workItemCreator.findByCallerRef(callerRef);
                if (refOpt.isEmpty()) {
                    notReady++;
                    continue;
                }
                WorkItemRef ref = refOpt.get();
                if (!ref.status().isTerminal()) {
                    notReady++;
                    continue;
                }
                CompletionResult result = applier.apply(
                    r.caseId(), r.planItemId(), ref.status(), ref, null);
                if (result == CompletionResult.APPLIED) applied++;
                else notReady++;
            } catch (Exception e) {
                LOG.warnf(e, "Reconciliation failed for PlanItem %s case %s",
                    r.planItemId(), r.caseId());
                failed++;
            }
        }
        LOG.infof("Reconciliation: scanned=%d applied=%d notReady=%d failed=%d",
            delegated.size(), applied, notReady, failed);
        return new ReconciliationSummary(delegated.size(), applied, notReady, failed);
    }

    public record ReconciliationSummary(int scanned, int applied, int notReady, int failed) {}
}
```

- [ ] **Step 4: Write tests for edge cases — no WorkItem, non-terminal, exception isolation**

```java
@Test
void reconcile_skips_nonTerminal_workItem() { ... }

@Test
void reconcile_skips_missing_workItem() { ... }

@Test
void reconcile_isolates_per_item_failures() {
    // first item throws, second item succeeds — both processed
}
```

- [ ] **Step 5: Wire startup recovery to use reconciler**

In `EngineAdapterBeans.onStartupRecovery`, call `reconciler.reconcile()` instead of `recoveryService.init()`.

- [ ] **Step 6: Register Quartz periodic job**

Add a Quartz job bean that calls `reconciler.reconcile()` on a configurable schedule (default 5 minutes). Use `@Scheduled` from `quarkus-scheduler` if the project already uses it, otherwise wire through the existing scheduler infrastructure.

- [ ] **Step 7: Run full work-adapter test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl work-adapter -q`
Expected: all PASS

- [ ] **Step 8: Commit**

```bash
git add work-adapter/src/main/java/io/casehub/work/engine/recovery/DelegatedItemReconciler.java \
       work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java \
       work-adapter/src/test/java/io/casehub/work/engine/recovery/DelegatedItemReconcilerTest.java
git commit -m "feat(#1396): periodic reconciliation of DELEGATED items

Replaces startup-only HumanTaskRecoveryService with DelegatedItemReconciler
that runs both at startup and periodically. Handles PlanItemRef and GateRef.
Isolates failures per item.

Refs #1396"
```

### Task 6: Cancel outstanding WorkItems on terminal case transition

**Files:**
- Create: `work-adapter/src/main/java/io/casehub/work/engine/TerminalCaseWorkItemCanceller.java`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java`
- Test: `work-adapter/src/test/java/io/casehub/work/engine/TerminalCaseWorkItemCancellerTest.java`

**Interfaces:**
- Consumes: `CaseLifecycleEvent` (observed via `@ObservesAsync`)
- Consumes: `CrossTenantPlanItemStore.findDelegatedCrossTenant(UUID caseId)`
- Consumes: `WorkItemCreator.findActiveByCallerRef(String)` → `Optional<WorkItemRef>`
- Consumes: `WorkItemLifecycle.cancel(UUID id, String actorId, String reason)`
- Consumes: `PlanItemStore.updateStatus(String planItemId, TaskStatus status, String tenancyId)`

- [ ] **Step 1: Write failing test — cancels WorkItems when case completes**

```java
@Test
void onTerminalCase_cancels_delegated_workItems() {
    CaseLifecycleEvent event = new CaseLifecycleEvent(caseId, "t1", "CompleteCase",
        "CaseCompleted", "COMPLETED", null, null, null, null, null, null, null, null);
    PlanItemRecord record = PlanItemRecord.primitive(caseId, "pi-1", "binding",
        TaskStatus.DELEGATED, Instant.now(), TargetType.HUMAN_TASK, null, "t1", null, null, null);
    when(planItemStore.findDelegatedCrossTenant(caseId)).thenReturn(List.of(record));
    WorkItemRef ref = mockActiveWorkItemRef();
    when(workItemCreator.findActiveByCallerRef(any())).thenReturn(Optional.of(ref));

    canceller.onCaseLifecycle(event);

    verify(workItemLifecycle).cancel(eq(ref.id()), eq("casehub-engine"),
        contains("case terminal"));
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: class doesn't exist yet

- [ ] **Step 3: Implement TerminalCaseWorkItemCanceller**

```java
@ApplicationScoped
public class TerminalCaseWorkItemCanceller {
    private static final Set<String> TERMINAL_STATUSES =
        Set.of("COMPLETED", "CANCELLED", "FAULTED", "TIMED_OUT");

    @Inject CrossTenantPlanItemStore planItemStore;
    @Inject WorkItemCreator workItemCreator;
    @Inject WorkItemLifecycle workItemLifecycle;
    @Inject PlanItemStore planItemStoreScoped;

    public void onCaseLifecycle(CaseLifecycleEvent event) {
        if (!TERMINAL_STATUSES.contains(event.caseStatus())) return;

        List<PlanItemRecord> delegated = planItemStore.findDelegatedCrossTenant(event.caseId());
        for (PlanItemRecord r : delegated) {
            try {
                String callerRef = PlanItemRef.encode(r.caseId(), r.planItemId());
                workItemCreator.findActiveByCallerRef(callerRef).ifPresent(ref ->
                    workItemLifecycle.cancel(ref.id(), "casehub-engine",
                        "case terminal: " + event.caseStatus()));
                planItemStoreScoped.updateStatus(r.planItemId(), TaskStatus.CANCELLED, r.tenancyId());
            } catch (Exception e) {
                LOG.warnf(e, "Failed to cancel WorkItem for PlanItem %s case %s",
                    r.planItemId(), r.caseId());
            }
        }
    }
}
```

- [ ] **Step 4: Wire observer in EngineAdapterBeans**

```java
void onTerminalCaseLifecycle(@ObservesAsync CaseLifecycleEvent event,
        TerminalCaseWorkItemCanceller canceller) {
    canceller.onCaseLifecycle(event);
}
```

- [ ] **Step 5: Write tests for edge cases — non-terminal ignored, no active WorkItem, failure isolation**

- [ ] **Step 6: Run full work-adapter test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl work-adapter -q`
Expected: all PASS

- [ ] **Step 7: Commit**

```bash
git add work-adapter/src/main/java/io/casehub/work/engine/TerminalCaseWorkItemCanceller.java \
       work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java \
       work-adapter/src/test/java/io/casehub/work/engine/TerminalCaseWorkItemCancellerTest.java
git commit -m "feat(#1396): cancel outstanding WorkItems on terminal case transition

Observes CaseLifecycleEvent. When a case reaches COMPLETED, CANCELLED,
FAULTED, or TIMED_OUT, finds all DELEGATED plan items and cancels their
active WorkItems via the SPI. Isolates failures per item.

Refs #1396"
```

## Batch 4: CloudEvent scheduler and consumer fixes

### Task 7: Persist-first ordering and deterministic IDs in CloudEvent schedulers

**Files:**
- Modify: `engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/CloudEventHumanTaskScheduler.java`
- Modify: `engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/CloudEventJudgmentScheduler.java`
- Modify: `engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/CloudEventActionGateScheduler.java`
- Test: `engine-support-core/src/test/java/io/casehub/engine/work/cloudevent/CloudEventHumanTaskSchedulerTest.java`
- Test: `engine-support-core/src/test/java/io/casehub/engine/work/cloudevent/CloudEventActionGateSchedulerTest.java`

**Interfaces:**
- Consumes: `PlanItemStore.save(PlanItemSaveRequest, String)` — called before CloudEvent emit
- Produces: Deterministic CloudEvent IDs derived from callerRef

- [ ] **Step 1: Write failing test — CloudEvent ID is deterministic from callerRef**

```java
@Test
void schedule_uses_deterministic_cloudEvent_id() {
    scheduler.schedule(request);
    CloudEvent ce = emittedEvents.get(0);
    String expectedId = UUID.nameUUIDFromBytes(callerRef.getBytes(StandardCharsets.UTF_8)).toString();
    assertEquals(expectedId, ce.getId());
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — currently uses `UUID.randomUUID()`

- [ ] **Step 3: Fix CloudEventHumanTaskScheduler — persist first, deterministic ID**

In `schedule()`:
1. Move `planItemStore.save(...)` and `item.markDelegated()` BEFORE `cloudEventConsumer.accept(cloudEvent)`
2. Replace `UUID.randomUUID().toString()` with `UUID.nameUUIDFromBytes(callerRef.getBytes(StandardCharsets.UTF_8)).toString()`

- [ ] **Step 4: Apply same fix to CloudEventJudgmentScheduler.scheduleBinding**

Same two changes — persist first, deterministic ID.

- [ ] **Step 5: Fix CloudEventActionGateScheduler — throw on quorum gates**

Replace the `LOG.warnf(...); return;` for quorum gates with:

```java
throw new UnsupportedOperationException(
    "Quorum gates not supported via CloudEvent — caseId=" + request.caseId()
    + " gateId=" + request.gateId());
```

Same for `CloudEventJudgmentScheduler.scheduleGate`.

- [ ] **Step 6: Write test verifying persist-before-emit ordering**

```java
@Test
void schedule_persists_delegated_before_emitting_cloudEvent() {
    AtomicBoolean savedBeforeEmit = new AtomicBoolean(false);
    // mock planItemStore.save to record call order
    // mock cloudEventConsumer to check save was called
    scheduler.schedule(request);
    assertTrue(savedBeforeEmit.get());
}
```

- [ ] **Step 7: Run engine-support-core tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl engine-support-core -q`
Expected: all PASS

- [ ] **Step 8: Commit**

```bash
git add engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/ \
       engine-support-core/src/test/java/io/casehub/engine/work/cloudevent/
git commit -m "fix(#1396): persist-first ordering and deterministic IDs in CloudEvent schedulers

Reverse emit-then-save to save-then-emit. Derive CloudEvent ID from
callerRef so consumers can deduplicate. Throw on unsupported quorum gates
instead of silently skipping.

Refs #1396"
```

### Task 8: Consumer tenant verification and bounded retry

**Files:**
- Modify: `engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/WorkItemLifecycleCloudEventConsumer.java`
- Test: `engine-support-core/src/test/java/io/casehub/engine/work/cloudevent/WorkItemLifecycleCloudEventConsumerTest.java`

**Interfaces:**
- Consumes: `CrossTenantCaseInstanceRepository.findByUuid(UUID)` for tenant lookup
- Consumes: `PlanItemCompletionApplier` (planning-core) for plan item completions
- Consumes: `GateCompletionApplier` for gate completions

- [ ] **Step 1: Write failing test — plan item completion rejected for wrong tenant**

```java
@Test
void onLifecycleCloudEvent_rejects_planItem_completion_with_wrong_tenant() {
    CloudEvent ce = buildCompletedEvent("pi:case1:item1", "wrong-tenant");
    when(caseInstanceRepo.findByUuid(caseId)).thenReturn(Optional.of(instanceWithTenant("correct-tenant")));
    consumer.onLifecycleCloudEvent(ce);
    verify(planItemApplier, never()).apply(any(), any(), any(), any(), any());
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — currently no tenant check for plan items

- [ ] **Step 3: Add tenant verification for all ref types**

In `handlePlanItem`, before calling `planItemApplier.apply`:

```java
CaseInstance instance = caseInstanceRepository.findByUuid(pi.caseId()).orElse(null);
if (instance == null) {
    LOG.warnf("Case %s not found — cannot verify tenant", pi.caseId());
    return;
}
if (!tenancyId.equals(instance.tenancyId)) {
    LOG.errorf("Tenant mismatch: event=%s case=%s — rejecting completion for PlanItem %s",
        tenancyId, instance.tenancyId, pi.planItemId());
    return;
}
```

Same check in `handleJudgment`.

- [ ] **Step 4: Write failing test — applier failure is retried**

```java
@Test
void onLifecycleCloudEvent_retries_on_applier_failure() {
    doThrow(new RuntimeException("transient")).doNothing()
        .when(planItemApplier).apply(any(), any(), any(), any(), any());
    consumer.onLifecycleCloudEvent(completedEvent);
    verify(planItemApplier, times(2)).apply(any(), any(), any(), any(), any());
}
```

- [ ] **Step 5: Add bounded retry wrapper**

```java
private void withRetry(Runnable action, String context, int maxAttempts) {
    for (int attempt = 1; attempt <= maxAttempts; attempt++) {
        try {
            action.run();
            return;
        } catch (Exception e) {
            if (attempt == maxAttempts) {
                LOG.errorf(e, "Exhausted %d retries for %s", maxAttempts, context);
            } else {
                LOG.warnf(e, "Attempt %d/%d failed for %s — retrying", attempt, maxAttempts, context);
            }
        }
    }
}
```

Wrap each `planItemApplier.apply` and `gateApplier.apply` call.

- [ ] **Step 6: Add CrossTenantCaseInstanceRepository dependency to constructor**

- [ ] **Step 7: Run engine-support-core tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl engine-support-core -q`
Expected: all PASS

- [ ] **Step 8: Update Spring wiring in EngineSupportAutoConfiguration**

The constructor changes in Tasks 7 and 8 require matching updates in the Spring `@Bean` factory methods.

- [ ] **Step 9: Update Quarkus wiring in WorkCloudEventBeans**

Same — constructor changes require matching producer method updates in `work-cloudevent`.

- [ ] **Step 10: Run full project test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn clean test -q`
Expected: all PASS

- [ ] **Step 11: Commit**

```bash
git add engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/WorkItemLifecycleCloudEventConsumer.java \
       engine-support-core/src/test/java/io/casehub/engine/work/cloudevent/WorkItemLifecycleCloudEventConsumerTest.java \
       engine-support-spring/src/main/java/io/casehub/engine/support/spring/EngineSupportAutoConfiguration.java \
       work-cloudevent/src/main/java/io/casehub/engine/work/cloudevent/quarkus/WorkCloudEventBeans.java
git commit -m "fix(#1396): tenant verification and bounded retry in CloudEvent consumer

Verify tenancyId against case tenant for all ref types (plan items, judgments,
gates) — previously only gates were checked. Wrap applier calls in bounded
retry (3 attempts). Update Spring and Quarkus wiring.

Refs #1396"
```

## Batch 5: Terminal case guard in planning-core PlanItemCompletionApplier

### Task 9: Add terminal case guard to planning-core PlanItemCompletionApplier

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/completion/PlanItemCompletionApplier.java`
- Test: `planning/src/test/java/io/casehub/engine/planning/completion/PlanItemCompletionApplierTest.java`

**Interfaces:**
- Consumes: `CrossTenantCaseInstanceRepository.findByUuid(UUID)` → `CaseInstance`
- Consumes: `CaseInstance.getState()` to check terminal status

- [ ] **Step 1: Write failing test — apply returns early for terminal case**

```java
@Test
void apply_skips_completion_when_case_is_terminal() {
    when(instance.getState()).thenReturn(CaseStatus.COMPLETED);
    applier.apply(caseId, planItemId, TaskStatus.COMPLETED, null, null);
    verify(item, never()).markCompleted();
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — currently applies completion regardless of case state

- [ ] **Step 3: Add terminal case guard**

In `apply()`, after the `caseInstanceRepository.findByUuid` lookup:

```java
if (instance != null && instance.getState() != null && instance.getState().isTerminal()) {
    LOG.infof("Case %s is terminal (%s) — ignoring completion for PlanItem %s",
        caseId, instance.getState(), planItemId);
    return;
}
```

- [ ] **Step 4: Run planning module tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`
Expected: all PASS

- [ ] **Step 5: Commit**

```bash
git add planning-core/src/main/java/io/casehub/engine/planning/completion/PlanItemCompletionApplier.java \
       planning/src/test/java/io/casehub/engine/planning/completion/PlanItemCompletionApplierTest.java
git commit -m "fix(#1396): terminal case guard in planning-core PlanItemCompletionApplier

Late completions arriving via CloudEvent for a terminal case were applied
to the finished case's context. Now returns early when case state is
terminal.

Closes #1396"
```

## References

- [2026-12-07-work-adapter-reliability-design.md] — design spec this plan implements
- [decisions.md] — 6 captured design decisions (D1-D6)
- [10-rest-workadapter-resilience.md] — SURF-F4, F5, F6, F8 audit findings
- [09-integration-support.md] — INTG-F10, F15 audit findings
- [work-adapter/src/main/java/io/casehub/work/engine/WorkItemLifecycleAdapter.java] — group routing fix target
- [work-adapter/src/main/java/io/casehub/work/engine/HumanTaskScheduleHandler.java] — tenancy and retry fix target
- [work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java] — terminal guard and return type
- [work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java] — CDI wiring hub
- [work-adapter/src/main/java/io/casehub/work/engine/recovery/HumanTaskRecoveryService.java] — replaced by reconciler
- [engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/CloudEventHumanTaskScheduler.java] — persist-first fix
- [engine-support-core/src/main/java/io/casehub/engine/work/cloudevent/WorkItemLifecycleCloudEventConsumer.java] — tenant guard
- [planning-core/src/main/java/io/casehub/engine/planning/completion/PlanItemCompletionApplier.java] — terminal guard
- PP-20260723-c4c1cf — virtual-thread handler convention
- GitHub #1396 — focal issue
- GitHub #1380 — parent epic
