# Plan Model Durability Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1395-plan-model-durability/2026-12-15-plan-model-durability-design.md`
**Focal issue:** #1395 — Plan model durability
**Issue group:** #1395

**Goal:** Make the plan model survive a JVM restart — persist compound structure, all PlanItem fields, and case-level plan state; hydrate fully inside BlackboardRegistry.

**Architecture:** Extend the existing PlanItemStore SPI (renamed to PlanModelStore) with compound and state methods. Add 10 columns to PlanItemEntity, create CompoundDefinitionEntity and PlanModelStateEntity. Rewrite BlackboardRegistry hydration to follow the CaseInstanceLoader pattern (hydrate externally, putIfAbsent atomically). Fix PlanItemRestorer to handle both HUMAN_TASK and JUDGMENT targets.

**Tech Stack:** Java 21, Quarkus 3.39.3, JPA/Hibernate, Flyway (V2000 series in db/engine-ledger/migration/)

## Global Constraints

- Plan-definition types in `engine-api`; execution types in `engine-common` (protocol: `plan-type-module-boundary.md`)
- Schema managed by Hibernate `drop-and-create` in test; Flyway V2000 series for production migration
- `TESTCONTAINERS_RYUK_DISABLED=true` required for all test commands
- Run `mvn install -DskipTests -q` before module-specific tests
- IntelliJ MCP required for all code navigation and structural editing

---

## Batch 1: SPI Foundation and Records

### Task 1: Rename PlanItemStore to PlanModelStore and add compound/state records

**Files:**
- Rename: `PlanItemStore` → `PlanModelStore` (use `ide_refactor_rename`)
- Rename: `InMemoryPlanItemStore` → `InMemoryPlanModelStore` (use `ide_refactor_rename`)
- Rename: `JpaPlanItemStore` → `JpaPlanModelStore` (use `ide_refactor_rename`)
- Rename: `CrossTenantPlanItemStore` → `CrossTenantPlanModelStore` (use `ide_refactor_rename`)
- Rename: `NoOpPlanItemStore` (planning-core) → `NoOpPlanModelStore` (use `ide_refactor_rename`)
- Rename: `NoOpPlanItemStore` (runtime-core) → `NoOpPlanModelStore` (use `ide_refactor_rename`)
- Rename: `SpringJpaPlanItemStore` → `SpringJpaPlanModelStore` (use `ide_refactor_rename`)
- Rename: `PlanItemStoreContractTest` → `PlanModelStoreContractTest` (use `ide_refactor_rename`)
- Rename: `InMemoryPlanItemStoreContractTest` → `InMemoryPlanModelStoreContractTest` (use `ide_refactor_rename`)
- Create: `common-core/src/main/java/io/casehub/engine/common/internal/model/CompoundDefinitionSaveRequest.java`
- Create: `common-core/src/main/java/io/casehub/engine/common/internal/model/CompoundDefinitionRecord.java`
- Create: `common-core/src/main/java/io/casehub/engine/common/internal/model/PlanModelStateSaveRequest.java`
- Create: `common-core/src/main/java/io/casehub/engine/common/internal/model/PlanModelStateRecord.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/model/PlanItemSaveRequest.java` — add `compensation`, `compensatesItemId`, `priority`
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/model/PlanItemRecord.java` — add `compensation`, `compensatesItemId`, `priority`
- Modify: `common-core/src/main/java/io/casehub/engine/common/spi/PlanItemStore.java` (now PlanModelStore) — add new methods
- Test: `common-core/src/test/java/io/casehub/engine/common/spi/PlanModelStoreContractTest.java`

**Interfaces:**
- Produces: `PlanModelStore` SPI with methods `saveCompoundDefinition`, `updateCompoundState`, `findCompoundsByCaseId`, `deleteCompoundsByCaseId`, `savePlanModelState`, `findPlanModelState`, `deletePlanModelState`
- Produces: `CompoundDefinitionSaveRequest(compoundId, caseId, name, status, generation, parentCompoundId, completionSemantics, dispatchMode, planningStrategy, repeatable, scopedBindings, children, tenancyId)`
- Produces: `CompoundDefinitionRecord` — same fields
- Produces: `PlanModelStateSaveRequest(caseId, focus, focusRationale, resourceBudget, requiresThresholdTriggered, configured, tenancyId)`
- Produces: `PlanModelStateRecord` — same fields

- [ ] **Step 1: Rename PlanItemStore → PlanModelStore via IDE refactor**

Use `ide_refactor_rename` on the PlanItemStore interface. This renames the interface and updates all references across the project.

```
ide_refactor_rename(file: "common-core/src/main/java/io/casehub/engine/common/spi/PlanItemStore.java",
                    line: 30, column: 18, newName: "PlanModelStore")
```

Then rename each implementation class:
- `InMemoryPlanItemStore` → `InMemoryPlanModelStore`
- `JpaPlanItemStore` → `JpaPlanModelStore`
- `CrossTenantPlanItemStore` → `CrossTenantPlanModelStore`
- `NoOpPlanItemStore` (planning-core) → `NoOpPlanModelStore`
- `NoOpPlanItemStore` (runtime-core) → `NoOpPlanModelStore`
- `SpringJpaPlanItemStore` → `SpringJpaPlanModelStore`
- `PlanItemStoreContractTest` → `PlanModelStoreContractTest`
- `InMemoryPlanItemStoreContractTest` → `InMemoryPlanModelStoreContractTest`

- [ ] **Step 2: Add 3 new fields to PlanItemSaveRequest**

Add `compensation` (boolean), `compensatesItemId` (String, nullable), `priority` (int) to the record. Update the `primitive()` factory to default these (false, null, 0).

```java
public record PlanItemSaveRequest(
    // ... existing fields ...
    boolean compensation,
    String compensatesItemId,
    int priority
) {
    public static PlanItemSaveRequest primitive(...) {
        return new PlanItemSaveRequest(
            // ... existing args ...
            false, null, 0
        );
    }
}
```

- [ ] **Step 3: Add 3 new fields to PlanItemRecord**

Same 3 fields added to `PlanItemRecord`. Update its `primitive()` factory similarly.

- [ ] **Step 4: Fix all callers of PlanItemSaveRequest and PlanItemRecord constructors**

The record constructors changed arity. Use `ide_find_references` on each record to find all callers and update them to pass the new fields. Most callers use the `primitive()` factory and need no change. Full-constructor callers (e.g., in `DefaultPlanAdaptationEvaluator`, `DeeperDecompositionHandler`) need the new trailing arguments.

- [ ] **Step 5: Create CompoundDefinitionSaveRequest record**

```java
package io.casehub.engine.common.internal.model;

import io.casehub.engine.common.internal.model.TaskStatus;
import java.util.UUID;

public record CompoundDefinitionSaveRequest(
    String compoundId,
    UUID caseId,
    String name,
    TaskStatus status,
    int generation,
    String parentCompoundId,
    String completionSemantics,
    String dispatchMode,
    String planningStrategy,
    boolean repeatable,
    String scopedBindings,   // JSON
    String children,         // JSON
    String tenancyId
) {}
```

- [ ] **Step 6: Create CompoundDefinitionRecord**

Same fields as `CompoundDefinitionSaveRequest`.

- [ ] **Step 7: Create PlanModelStateSaveRequest record**

```java
package io.casehub.engine.common.internal.model;

import java.util.UUID;

public record PlanModelStateSaveRequest(
    UUID caseId,
    String focus,
    String focusRationale,
    String resourceBudget,              // JSON
    String requiresThresholdTriggered,  // JSON array of binding names
    boolean configured,
    String tenancyId
) {}
```

- [ ] **Step 8: Create PlanModelStateRecord**

Same fields as `PlanModelStateSaveRequest`.

- [ ] **Step 9: Add new default methods to PlanModelStore SPI**

Add compound and state methods as default methods (default to no-op/empty) so existing implementations compile:

```java
default void saveCompoundDefinition(CompoundDefinitionSaveRequest request, String tenancyId) {}
default void updateCompoundState(String compoundId, UUID caseId, TaskStatus status,
                                 int generation, String tenancyId) {}
default List<CompoundDefinitionRecord> findCompoundsByCaseId(UUID caseId, String tenancyId) {
    return List.of();
}
default void deleteCompoundsByCaseId(UUID caseId, String tenancyId) {}
default void savePlanModelState(PlanModelStateSaveRequest request, String tenancyId) {}
default Optional<PlanModelStateRecord> findPlanModelState(UUID caseId, String tenancyId) {
    return Optional.empty();
}
default void deletePlanModelState(UUID caseId, String tenancyId) {}
```

- [ ] **Step 10: Add contract tests for new methods**

Extend `PlanModelStoreContractTest` with tests for `saveCompoundDefinition`, `findCompoundsByCaseId`, `updateCompoundState`, `deleteCompoundsByCaseId`, `savePlanModelState`, `findPlanModelState`, `deletePlanModelState`.

- [ ] **Step 11: Build and verify**

Run: `mvn install -DskipTests -q` to verify compilation across all modules.

- [ ] **Step 12: Commit**

```bash
git add -A
git commit -m "refactor(#1395): rename PlanItemStore to PlanModelStore, add compound/state records and SPI methods

Refs #1395"
```

---

## Batch 2: Entity and Store Implementations

### Task 2: Extend PlanItemEntity with 10 new columns

**Files:**
- Modify: `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PlanItemEntity.java`
- Modify: `persistence-hibernate/src/main/java/io/casehub/persistence/jpa/JpaPlanModelStore.java` — update `toEntity()` and `toRecord()`

**Interfaces:**
- Consumes: `PlanItemSaveRequest` (3 new fields), `PlanItemRecord` (3 new fields)
- Produces: `PlanItemEntity` with all 10 new columns mapped bidirectionally

- [ ] **Step 1: Write failing test — round-trip persistence of new fields**

Add a test to `PlanModelStoreContractTest` that saves a PlanItem with compound fields populated and reads it back:

```java
@Test
void save_compoundFields_roundTrip() {
    var request = new PlanItemSaveRequest(
        caseId, "pi-1", "binding-a", TaskStatus.PENDING, Instant.now(),
        TargetType.CAPABILITY, null, TENANT,
        "desc", "executor", "exec-desc",
        PlanItemType.COMPOUND, "strategy-x", "ALL", "ORCHESTRATED",
        true, "compound-parent", "lifecycle", null, "cap-a",
        false, null, 5  // compensation, compensatesItemId, priority
    );
    store.save(request, TENANT);

    var records = store.findByCaseId(caseId, TENANT);
    assertThat(records).hasSize(1);
    var r = records.get(0);
    assertThat(r.planItemType()).isEqualTo(PlanItemType.COMPOUND);
    assertThat(r.planningStrategy()).isEqualTo("strategy-x");
    assertThat(r.completionSemantics()).isEqualTo("ALL");
    assertThat(r.dispatchMode()).isEqualTo("ORCHESTRATED");
    assertThat(r.repeatable()).isTrue();
    assertThat(r.parentCompoundId()).isEqualTo("compound-parent");
    assertThat(r.priority()).isEqualTo(5);
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=PlanModelStoreContractTest#save_compoundFields_roundTrip -q`
Expected: FAIL (fields not mapped)

- [ ] **Step 3: Add 10 columns to PlanItemEntity**

Add JPA column annotations for: `planItemType` (VARCHAR, default PRIMITIVE), `parentCompoundId` (nullable), `completionSemantics` (nullable), `dispatchMode` (nullable), `planningStrategy` (nullable), `repeatable` (boolean, default false), `variantId` (nullable), `compensation` (boolean, default false), `compensatesItemId` (nullable), `priority` (int, default 0).

- [ ] **Step 4: Update toEntity() and toRecord() in JpaPlanModelStore**

Map all 10 new fields bidirectionally. Change `save()` from `persist` to `merge` (upsert).

- [ ] **Step 5: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=PlanModelStoreContractTest#save_compoundFields_roundTrip -q`
Expected: PASS

- [ ] **Step 6: Commit**

```bash
git add -A
git commit -m "feat(#1395): add 10 columns to PlanItemEntity, map bidirectionally

PERS-F9: planItemType, parentCompoundId, completionSemantics, dispatchMode,
planningStrategy, repeatable, variantId. Plus compensation, compensatesItemId,
priority for saga and scheduling correctness.

Refs #1395"
```

### Task 3: Create CompoundDefinitionEntity and PlanModelStateEntity

**Files:**
- Create: `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/CompoundDefinitionEntity.java`
- Create: `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PlanModelStateEntity.java`
- Modify: `persistence-hibernate/src/main/java/io/casehub/persistence/jpa/JpaPlanModelStore.java` — implement compound and state methods
- Modify: `engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryPlanModelStore.java` — implement compound and state methods

**Interfaces:**
- Consumes: `CompoundDefinitionSaveRequest`, `CompoundDefinitionRecord`, `PlanModelStateSaveRequest`, `PlanModelStateRecord`
- Produces: JPA and in-memory implementations of all compound/state methods on `PlanModelStore`

- [ ] **Step 1: Write failing contract tests for compound persistence**

Add to `PlanModelStoreContractTest`:

```java
@Test
void saveAndFind_compoundDefinition() {
    var request = new CompoundDefinitionSaveRequest(
        "compound-1", caseId, "goal-compound",
        TaskStatus.RUNNING, 2, null, "ALL", "ORCHESTRATED",
        "goap", false, "{}", "[\"child-1\",\"child-2\"]", TENANT
    );
    store.saveCompoundDefinition(request, TENANT);

    var compounds = store.findCompoundsByCaseId(caseId, TENANT);
    assertThat(compounds).hasSize(1);
    var c = compounds.get(0);
    assertThat(c.compoundId()).isEqualTo("compound-1");
    assertThat(c.status()).isEqualTo(TaskStatus.RUNNING);
    assertThat(c.generation()).isEqualTo(2);
    assertThat(c.children()).isEqualTo("[\"child-1\",\"child-2\"]");
}

@Test
void updateCompoundState() {
    var request = new CompoundDefinitionSaveRequest(
        "compound-1", caseId, "goal-compound",
        TaskStatus.PENDING, 0, null, "ALL", "ORCHESTRATED",
        "goap", false, null, null, TENANT
    );
    store.saveCompoundDefinition(request, TENANT);
    store.updateCompoundState("compound-1", caseId, TaskStatus.RUNNING, 1, TENANT);

    var compounds = store.findCompoundsByCaseId(caseId, TENANT);
    assertThat(compounds.get(0).status()).isEqualTo(TaskStatus.RUNNING);
    assertThat(compounds.get(0).generation()).isEqualTo(1);
}

@Test
void deleteCompoundsByCaseId() {
    store.saveCompoundDefinition(new CompoundDefinitionSaveRequest(
        "compound-1", caseId, "c1", TaskStatus.PENDING, 0,
        null, "ALL", "ORCHESTRATED", null, false, null, null, TENANT
    ), TENANT);
    store.deleteCompoundsByCaseId(caseId, TENANT);

    assertThat(store.findCompoundsByCaseId(caseId, TENANT)).isEmpty();
}
```

Similar tests for `savePlanModelState`, `findPlanModelState`, `deletePlanModelState`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=PlanModelStoreContractTest -q`
Expected: FAIL (default no-op implementations return empty)

- [ ] **Step 3: Create CompoundDefinitionEntity**

```java
@Entity
@Table(name = "compound_definition",
       indexes = @Index(name = "idx_compound_def_case", columnList = "caseId"))
public class CompoundDefinitionEntity {
    @Id
    @Column(name = "compound_id")
    private String compoundId;

    @Column(name = "case_id", nullable = false)
    private UUID caseId;

    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private TaskStatus status;

    @Column(nullable = false)
    private int generation;

    @Column(name = "parent_compound_id")
    private String parentCompoundId;

    @Column(name = "completion_semantics")
    private String completionSemantics;

    @Column(name = "dispatch_mode")
    private String dispatchMode;

    @Column(name = "planning_strategy")
    private String planningStrategy;

    @Column(nullable = false)
    private boolean repeatable;

    @Column(name = "scoped_bindings", columnDefinition = "TEXT")
    private String scopedBindings;

    @Column(columnDefinition = "TEXT")
    private String children;

    @Column(name = "tenancy_id", nullable = false)
    private String tenancyId;

    // getters, setters, toRecord(), fromRequest() methods
}
```

- [ ] **Step 4: Create PlanModelStateEntity**

```java
@Entity
@Table(name = "plan_model_state")
public class PlanModelStateEntity {
    @Id
    @Column(name = "case_id")
    private UUID caseId;

    private String focus;

    @Column(name = "focus_rationale")
    private String focusRationale;

    @Column(name = "resource_budget", columnDefinition = "TEXT")
    private String resourceBudget;

    @Column(name = "requires_threshold_triggered", columnDefinition = "TEXT")
    private String requiresThresholdTriggered;

    @Column(nullable = false)
    private boolean configured;

    @Column(name = "tenancy_id", nullable = false)
    private String tenancyId;

    // getters, setters, toRecord(), fromRequest() methods
}
```

- [ ] **Step 5: Implement compound/state methods in JpaPlanModelStore**

Override the default methods with real JPA implementations using `EntityManager`.

- [ ] **Step 6: Implement compound/state methods in InMemoryPlanModelStore**

Use `ConcurrentHashMap<String, CompoundDefinitionRecord>` and `ConcurrentHashMap<UUID, PlanModelStateRecord>`. Return detached copies.

- [ ] **Step 7: Run contract tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core,engine-support-core -Dtest=*PlanModelStoreContractTest -q`
Expected: PASS

- [ ] **Step 8: Run full module tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core,engine-support-core -q`
Expected: All pass

- [ ] **Step 9: Commit**

```bash
git add -A
git commit -m "feat(#1395): create CompoundDefinitionEntity and PlanModelStateEntity

New JPA entities for compound runtime state and case-level plan model
state. Both JPA and in-memory implementations updated.

Refs #1395"
```

---

## Batch 3: Restoration and Hydration

### Task 4: Widen PlanItem.restore() and fix PlanItemRestorer (SURF-F7)

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/PlanItem.java` — widen `restore()` to accept all statuses + new params
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/registry/PlanItemRestorer.java` — fix both target branches
- Test: `planning/src/test/java/io/casehub/engine/planning/registry/PlanItemRestorerTest.java` (new or extend existing)

**Interfaces:**
- Consumes: `PlanItemRecord` (with new fields)
- Produces: `PlanItem.restore()` accepting all `TaskStatus` values + `priority`, `compensation`, `compensatesItemId`
- Produces: `PlanItemRestorer.restore()` correctly building `HumanTaskTarget` for `HUMAN_TASK` and `JudgmentTarget` for `JUDGMENT`

- [ ] **Step 1: Write failing test — restore PENDING item**

```java
@Test
void restore_pendingItem_succeeds() {
    PlanItem item = PlanItem.restore(
        "pi-1", "binding-a", null, null,
        TaskStatus.PENDING, Instant.now(), "desc",
        5, false, null  // priority, compensation, compensatesItemId
    );
    assertThat(item.status()).isEqualTo(TaskStatus.PENDING);
    assertThat(item.priority()).isEqualTo(5);
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — `restore()` rejects PENDING status

- [ ] **Step 3: Widen PlanItem.restore()**

Remove the status restriction. Add `priority`, `compensation`, `compensatesItemId` parameters. Set all three in the restore constructor.

- [ ] **Step 4: Write failing test — PlanItemRestorer builds JudgmentTarget**

```java
@Test
void restore_judgmentTarget_buildsJudgmentTarget() {
    var record = new PlanItemRecord(
        caseId, "pi-1", "binding-a", TaskStatus.DELEGATED, Instant.now(), null,
        TargetType.JUDGMENT, "$.output", TENANT,
        "desc", "executor", "exec-desc",
        PlanItemType.PRIMITIVE, null, null, null, false, null,
        "lifecycle", null, "cap-a", null,
        false, null, 0  // compensation, compensatesItemId, priority
    );
    PlanItem item = restorer.restore(record);
    assertThat(item.target()).isInstanceOf(JudgmentTarget.class);
    assertThat(((JudgmentTarget) item.target()).outputMappingExpression()).isEqualTo("$.output");
}

@Test
void restore_humanTaskTarget_buildsHumanTaskTarget() {
    var record = new PlanItemRecord(
        caseId, "pi-1", "binding-a", TaskStatus.DELEGATED, Instant.now(), null,
        TargetType.HUMAN_TASK, "$.output", TENANT,
        "desc", "executor", "exec-desc",
        PlanItemType.PRIMITIVE, null, null, null, false, null,
        "lifecycle", null, "cap-a", null,
        false, null, 0
    );
    PlanItem item = restorer.restore(record);
    assertThat(item.target()).isInstanceOf(HumanTaskTarget.class);
}
```

- [ ] **Step 5: Run tests to verify they fail**

Expected: FAIL — JUDGMENT falls through to null, HUMAN_TASK returns JudgmentTarget

- [ ] **Step 6: Fix PlanItemRestorer**

Fix both branches:
- `TargetType.HUMAN_TASK` → new `buildHumanTaskTarget(outputMappingExpression)` returning `HumanTaskTarget`
- `TargetType.JUDGMENT` → new `buildJudgmentTarget(outputMappingExpression)` returning `JudgmentTarget`

Pass `priority`, `compensation`, `compensatesItemId` from the record through to `PlanItem.restore()`.

- [ ] **Step 7: Run all tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`
Expected: PASS

- [ ] **Step 8: Commit**

```bash
git add -A
git commit -m "fix(#1395): widen PlanItem.restore() to all statuses, fix PlanItemRestorer target types

SURF-F7: both HUMAN_TASK and JUDGMENT branches were wrong. HUMAN_TASK now
builds HumanTaskTarget, JUDGMENT builds JudgmentTarget. restore() accepts
all TaskStatus values with priority, compensation, compensatesItemId.

Refs #1395"
```

### Task 5: BlackboardRegistry hydration rewrite

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/registry/BlackboardRegistry.java` — rewrite `getOrCreate()`, remove `get()` lazy hydration
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/control/PlanningStrategyLoopControl.java` — pass CaseDefinition to `getOrCreate()`
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/decomposition/DefaultGoalDecomposer.java` — pass CaseDefinition to `getOrCreate()`
- Modify: `planning/src/main/java/io/casehub/engine/planning/compensation/CaseCompensationServiceImpl.java` — look up CaseDefinition and pass to `getOrCreate()`
- Test: `planning/src/test/java/io/casehub/engine/planning/registry/BlackboardRegistryLazyHydrationTest.java` — rewrite for new hydration pattern
- Test: `planning/src/test/java/io/casehub/engine/planning/registry/BlackboardRegistryHydrationTest.java` (new)

**Interfaces:**
- Consumes: `PlanModelStore` (findByCaseId, findCompoundsByCaseId, findPlanModelState), `EventLogRepository` (findByCaseAndTypes), `CaseDefinition`, `PlanItemRestorer`
- Produces: `getOrCreate(UUID caseId, String tenancyId, CaseDefinition definition)` — fully hydrating on first access

- [ ] **Step 1: Write failing test — hydration rebuilds compound structure**

```java
@Test
void getOrCreate_withPersistedCompound_rebuildsStructure() {
    // Pre-populate store with a compound and plan items
    store.saveCompoundDefinition(new CompoundDefinitionSaveRequest(
        "compound-1", caseId, "goal-compound",
        TaskStatus.RUNNING, 1, null, "ALL", "ORCHESTRATED",
        "goap", false, "{\"binding-a\": {}}", "[\"child-1\"]", TENANT
    ));
    store.save(PlanItemSaveRequest.primitive(
        caseId, "pi-1", "binding-a", TaskStatus.COMPLETED, Instant.now(),
        TargetType.CAPABILITY, null, TENANT,
        "desc", "executor", "exec-desc"
    ), TENANT);

    var entry = registry.getOrCreate(caseId, TENANT, caseDefinition);
    var plan = entry.planModel();

    assertThat(plan.getAllPlanItems()).hasSize(1);
    assertThat(plan.getAllCompounds()).isNotEmpty();
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — current `getOrCreate` creates empty entry

- [ ] **Step 3: Rewrite getOrCreate()**

Change signature to accept `CaseDefinition`. Implement the hydration-then-putIfAbsent pattern:
1. Check `entries` map — return on hit
2. Load from `PlanModelStore` (findByCaseId, findCompoundsByCaseId, findPlanModelState)
3. If store returns nothing → build fresh empty CaseEntry
4. If store returns data → build fully-hydrated CaseEntry:
   a. Register adapted compound definitions from entities
   b. Register non-adapted compounds from `CaseDefinition.getCompounds()`
   c. Sort PlanItemRecords by `createdAt` ascending
   d. Restore PlanItems via `PlanItemRestorer` — PENDING → agenda, others → itemsById/latestByBinding
   e. Infer non-adapted compound state from PlanItem statuses via `scopedBindings()`
   f. Derive completionIndex from `executorName` on PlanItems
   g. Derive subcase completionIndex entries from EventLog `SUBCASE_STARTED` events
   h. Restore focus, budget, requiresThresholdTriggered, configured from PlanModelStateRecord
5. Atomically insert via `putIfAbsent` — discard if another thread won

Add `EventLogRepository` as a constructor parameter.

- [ ] **Step 4: Remove get() lazy-hydration path**

Remove the existing `get(caseId, tenancyId)` method that does lazy hydration from `findDelegated()`. Keep the `get(caseId)` cross-tenant read-only variant unchanged.

- [ ] **Step 5: Migrate all 3 callers of getOrCreate**

Use `ide_find_references` on `getOrCreate` to find all callers:
- `PlanningStrategyLoopControl.select()` — pass `ctx.definition()`
- `DefaultGoalDecomposer.decompose()` — pass `definition` (already in scope)
- `CaseCompensationServiceImpl.fireNextCompensationStep()` — look up definition via `CaseDefinitionRegistry`

- [ ] **Step 6: Write test — completionIndex derived correctly**

```java
@Test
void getOrCreate_derivesCompletionIndex_fromExecutorName() {
    store.save(PlanItemSaveRequest.primitive(
        caseId, "pi-1", "binding-a", TaskStatus.COMPLETED, Instant.now(),
        TargetType.CAPABILITY, null, TENANT,
        "desc", "worker-executor", "exec-desc"
    ), TENANT);

    var entry = registry.getOrCreate(caseId, TENANT, caseDefinition);
    assertThat(entry.completionIndex().get("worker-executor")).isEqualTo("pi-1");
}
```

- [ ] **Step 7: Write test — new case creates no store reads**

```java
@Test
void getOrCreate_newCase_noStoreReads() {
    // Store is empty for this caseId
    var entry = registry.getOrCreate(newCaseId, TENANT, caseDefinition);
    assertThat(entry.planModel().getAllPlanItems()).isEmpty();
    // Verify no compound/state loaded (store returned empty)
}
```

- [ ] **Step 8: Write test — hydration idempotency (putIfAbsent)**

```java
@Test
void getOrCreate_calledTwice_returnsSameEntry() {
    var entry1 = registry.getOrCreate(caseId, TENANT, caseDefinition);
    var entry2 = registry.getOrCreate(caseId, TENANT, caseDefinition);
    assertThat(entry1).isSameAs(entry2);
}
```

- [ ] **Step 9: Run all planning tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`
Expected: PASS (existing tests may need updates for new getOrCreate signature)

- [ ] **Step 10: Commit**

```bash
git add -A
git commit -m "feat(#1395): rewrite BlackboardRegistry hydration — full plan model recovery on restart

PLAN-11: getOrCreate now hydrates from PlanModelStore on first access,
following the CaseInstanceLoader pattern. Removes the lazy-hydration
get() path. Rebuilds compound structure, completionIndex, agenda, and
case-level state.

Refs #1395"
```

---

## Batch 4: Write Points and Integration Tests

### Task 6: Add persistence write points to plan model mutations

**Files:**
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java` — add store calls on compound mutations
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/control/PlanningStrategyLoopControl.java` — persist `configured` state
- Modify: `planning-core/src/main/java/io/casehub/engine/planning/registry/BlackboardRegistry.java` — persist on focus/budget/requires changes, delete on evict

**Interfaces:**
- Consumes: `PlanModelStore` (saveCompoundDefinition, updateCompoundState, savePlanModelState, deleteCompoundsByCaseId, deletePlanModelState)
- Produces: Every compound mutation persisted eagerly; eviction deletes compound/state rows

- [ ] **Step 1: Write failing test — registerDefinition persists adapted compound**

```java
@Test
void registerDefinition_adaptedCompound_persists() {
    // Build a compound definition and register it
    var compound = PlanItemDefinition.compound("adapted-1", "adapted",
        List.of(), "goap", CompletionSemantics.all(), DispatchMode.ORCHESTRATED,
        null, null, false, Map.of());
    casePlanModel.registerDefinition(compound);

    // Verify it was persisted
    var compounds = store.findCompoundsByCaseId(caseId, TENANT);
    assertThat(compounds).hasSize(1);
    assertThat(compounds.get(0).compoundId()).isEqualTo("adapted-1");
}
```

- [ ] **Step 2: Run test to verify it fails**

Expected: FAIL — `registerDefinition` does not call store

- [ ] **Step 3: Add PlanModelStore dependency to DefaultCasePlanModel**

Inject `PlanModelStore` into `DefaultCasePlanModel`. Add store calls to:
- `registerDefinition()` — for adapted compounds, call `saveCompoundDefinition()`
- `replaceCompound()` — update compound entity, re-save children (single transaction)
- `promoteToCompound()` — save new compound entity

The model needs a way to distinguish adapted from original compounds. Use a `Set<String> adaptedCompoundIds` field, populated when compounds are registered via adaptation (not during initial configuration from CaseDefinition).

- [ ] **Step 4: Wire adaptation generation persistence**

In `DefaultPlanAdaptationEvaluator` (or via a callback on `DefaultCasePlanModel`), after incrementing the adaptation generation, call `store.updateCompoundState(compoundId, caseId, status, newGeneration, tenancyId)`.

- [ ] **Step 5: Wire focus/budget/requires persistence**

In `BlackboardRegistry` or `DefaultCasePlanModel`:
- `setFocus()` → `store.savePlanModelState(...)`
- `setResourceBudget()` → `store.savePlanModelState(...)`
- `markRequiresThresholdTriggered()` → `store.savePlanModelState(...)`

In `PlanningStrategyLoopControl` after first configuration:
- `store.savePlanModelState(...)` with `configured=true`

- [ ] **Step 6: Wire eviction cleanup**

In `BlackboardRegistry.evict()`:
- Call `store.deleteCompoundsByCaseId(caseId, tenancyId)` — best-effort, log failures
- Call `store.deletePlanModelState(caseId, tenancyId)` — best-effort, log failures

- [ ] **Step 7: Run all tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -q`
Expected: PASS

- [ ] **Step 8: Commit**

```bash
git add -A
git commit -m "feat(#1395): add persistence write points for compound mutations, focus, budget, eviction

Eagerly persists compound definitions on register/replace/promote,
adaptation generation on adaptation, focus/budget/requires on change,
configured on first planning loop. Eviction deletes compound and state
rows (best-effort).

Refs #1395"
```

### Task 7: EngineRestartHarness integration tests

**Files:**
- Create: `planning/src/test/java/io/casehub/engine/planning/it/PlanModelDurabilityTest.java`
- Modify: existing restart harness test infrastructure as needed

**Interfaces:**
- Consumes: All prior tasks — full plan model durability stack

- [ ] **Step 1: Write restart test — compound structure survives restart**

```java
@Test
void compoundStructure_survivesRestart() {
    // Start a case with a decomposed goal that creates compounds
    // Run until compounds are registered and items dispatched
    // Clear all in-memory state (simulated restart)
    // Re-access the plan model via getOrCreate
    // Assert compound structure matches pre-restart state
}
```

- [ ] **Step 2: Write restart test — completionIndex survives restart**

```java
@Test
void completionIndex_survivesRestart() {
    // Start a case, dispatch a worker, complete it
    // Verify completionIndex has the entry
    // Simulate restart
    // Verify completionIndex still has the entry
}
```

- [ ] **Step 3: Write restart test — judgment completion after restart applies output mapping (SURF-F7)**

```java
@Test
void judgmentCompletion_afterRestart_appliesOutputMapping() {
    // Start a case with a judgment binding
    // Dispatch the judgment item
    // Simulate restart
    // Complete the judgment with output data
    // Verify the output mapping was applied to the case context
}
```

- [ ] **Step 4: Write restart test — adaptation generation prevents stale events**

```java
@Test
void adaptationGeneration_preventsStaleEvents_afterRestart() {
    // Start a case, trigger adaptation (increments generation)
    // Simulate restart
    // Verify generation is preserved
    // Attempt adaptation with stale generation → verify rejected
}
```

- [ ] **Step 5: Write restart test — pending items in agenda after restart**

```java
@Test
void pendingItems_inAgenda_afterRestart() {
    // Start a case with PENDING plan items
    // Simulate restart
    // Verify items are in the agenda and dispatch works
}
```

- [ ] **Step 6: Write restart test — subcase completion after restart**

```java
@Test
void subcaseCompletion_afterRestart_marksParentCompleted() {
    // Start a case with a subcase binding
    // Start the subcase (creates DELEGATED parent item + SUBCASE_STARTED event)
    // Simulate restart
    // Complete the subcase
    // Verify parent PlanItem is COMPLETED
}
```

- [ ] **Step 7: Run all integration tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl planning -Dtest=PlanModelDurabilityTest -q`
Expected: PASS

- [ ] **Step 8: Run full test suite regression check**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -q`
Expected: No new failures beyond pre-existing ones

- [ ] **Step 9: Update DefaultCasePlanModel class comment**

Remove the "Plan state is transient — rebuilt from EventLog on engine recovery" language. Replace with accurate description.

- [ ] **Step 10: Commit**

```bash
git add -A
git commit -m "test(#1395): EngineRestartHarness tests for plan model durability

Compound structure, completionIndex, judgment targets (SURF-F7),
adaptation generation, PENDING agenda, and subcase completion all
verified across simulated restart.

Refs #1395"
```

---

## References

- `docs/specs/issue-1395-plan-model-durability/2026-12-15-plan-model-durability-design.md` — design spec
- `common-core/src/main/java/io/casehub/engine/common/spi/PlanItemStore.java:30` — SPI to rename
- `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PlanItemEntity.java:42` — entity to extend
- `planning-core/src/main/java/io/casehub/engine/planning/registry/BlackboardRegistry.java:44` — hydration rewrite
- `planning-core/src/main/java/io/casehub/engine/planning/registry/PlanItemRestorer.java:30` — SURF-F7 fix
- `planning-core/src/main/java/io/casehub/engine/planning/plan/DefaultCasePlanModel.java:36` — write point hooks
- `planning-core/src/main/java/io/casehub/engine/planning/plan/PlanItem.java` — restore() widening
- `planning-core/src/main/java/io/casehub/engine/planning/control/PlanningStrategyLoopControl.java:41` — getOrCreate caller
- `planning-core/src/main/java/io/casehub/engine/planning/decomposition/DefaultGoalDecomposer.java:57` — getOrCreate caller
- `planning/src/main/java/io/casehub/engine/planning/compensation/CaseCompensationServiceImpl.java:67` — getOrCreate caller
- `plan-type-module-boundary.md` — protocol constraining type placement
- GitHub #1395 — focal issue
- GitHub #1380 — parent epic
- PLAN-11, PERS-F9, SURF-F7 — audit findings
