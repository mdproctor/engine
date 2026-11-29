# Detached Copies for In-Memory Repositories — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Focal issue:** #1372 — In-memory repositories and stores return detached copies
**Issue group:** #1372 (single issue)

**Goal:** Make all in-memory repositories return deep copies so tests that
rely on live-object identity fail visibly, exposing the Phase 3 worklist.

**Architecture:** Add `deepCopy()` methods to CaseInstance, CaseQueueEntry,
and SubCaseGroup. Wire every read and write path in the four in-memory
repos/stores to copy. PlanItemRecord is a Java record (immutable) — only
its `JsonNode activationContext` needs copying on read. Newly-failing tests
get `@Disabled("Phase 3: requires rehydration fix")`.

**Tech Stack:** Java 23, Quarkus 3.39.3, Jackson (JsonNode.deepCopy)

## Global Constraints

- SPI interfaces do not change — only in-memory implementations.
- JPA implementations are not touched (they already return detached entities).
- `CaseInstanceCache` is not touched (Phase 2 addresses cache coherence).
- `CaseContext`, `PropagationContext`, `CaseMetaModel`, `PendingActionGate`
  are shared by reference — they are set-replaced, not mutated in place.

---

## Batch 1: deepCopy() methods on models

### Task 1: CaseInstance.deepCopy()

**Files:**
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/model/CaseInstance.java`
- Create: `common-core/src/test/java/io/casehub/engine/common/internal/model/CaseInstanceDeepCopyTest.java`

**Interfaces:**
- Produces: `CaseInstance.deepCopy()` → `CaseInstance` (new instance with
  same field values, fresh lock, copied collections and JsonNode)

- [ ] **Step 1: Write the failing test**

```java
package io.casehub.engine.common.internal.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.model.CaseStatus;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CaseInstanceDeepCopyTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void deepCopy_returnsNewInstance() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();
    assertThat(copy).isNotSameAs(original);
  }

  @Test
  void deepCopy_copiesAllScalarFields() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();

    assertThat(copy.id).isEqualTo(original.id);
    assertThat(copy.tenancyId).isEqualTo(original.tenancyId);
    assertThat(copy.getUuid()).isEqualTo(original.getUuid());
    assertThat(copy.getVersion()).isEqualTo(original.getVersion());
    assertThat(copy.getState()).isEqualTo(original.getState());
    assertThat(copy.getWaitingForWorkId()).isEqualTo(original.getWaitingForWorkId());
    assertThat(copy.getParentPlanItemId()).isEqualTo(original.getParentPlanItemId());
    assertThat(copy.getParentCaseId()).isEqualTo(original.getParentCaseId());
    assertThat(copy.getActorId()).isEqualTo(original.getActorId());
    assertThat(copy.getCreatedAt()).isEqualTo(original.getCreatedAt());
  }

  @Test
  void deepCopy_contextSnapshotIsIndependent() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();

    assertThat(copy.getContextSnapshot()).isNotSameAs(original.getContextSnapshot());
    ((ObjectNode) copy.getContextSnapshot()).put("mutated", true);
    assertThat(original.getContextSnapshot().has("mutated")).isFalse();
  }

  @Test
  void deepCopy_labelsAreIndependent() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();

    assertThat(copy.getLabels()).isNotSameAs(original.getLabels());
    copy.getLabels().add("new-label");
    assertThat(original.getLabels()).doesNotContain("new-label");
  }

  @Test
  void deepCopy_typesAreIndependent() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();

    assertThat(copy.getTypes()).isNotSameAs(original.getTypes());
    copy.getTypes().add("new-type");
    assertThat(original.getTypes()).doesNotContain("new-type");
  }

  @Test
  void deepCopy_exchangeHeadersAreIndependent() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();

    assertThat(copy.getExchangeHeaders()).isNotSameAs(original.getExchangeHeaders());
    copy.getExchangeHeaders().put("new-key", "value");
    assertThat(original.getExchangeHeaders()).doesNotContainKey("new-key");
  }

  @Test
  void deepCopy_sharesImmutableReferences() {
    CaseInstance original = buildInstance();
    CaseInstance copy = original.deepCopy();

    // CaseContext, PropagationContext, CaseMetaModel are set-replaced, not mutated
    assertThat(copy.getCaseContext()).isSameAs(original.getCaseContext());
    assertThat(copy.getPropagationContext()).isSameAs(original.getPropagationContext());
    assertThat(copy.getCaseMetaModel()).isSameAs(original.getCaseMetaModel());
  }

  private CaseInstance buildInstance() {
    CaseInstance ci = new CaseInstance();
    ci.id = 42L;
    ci.tenancyId = "tenant-1";
    ci.setUuid(UUID.randomUUID());
    ci.setVersion(3L);
    ci.setState(CaseStatus.RUNNING);
    ci.setWaitingForWorkId("work-1");
    ci.setParentPlanItemId(UUID.randomUUID());
    ci.setParentCaseId(UUID.randomUUID());
    ci.setActorId("actor-1");
    ci.setCreatedAt(Instant.now());

    ObjectNode snapshot = MAPPER.createObjectNode();
    snapshot.put("key", "value");
    ci.setContextSnapshot(snapshot);

    Set<String> labels = new HashSet<>();
    labels.add("urgent");
    ci.setLabels(labels);

    Set<String> types = new HashSet<>();
    types.add("incident");
    ci.setTypes(types);

    Map<String, Object> headers = new HashMap<>();
    headers.put("source", "test");
    ci.setExchangeHeaders(headers);

    return ci;
  }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=CaseInstanceDeepCopyTest -q`
Expected: FAIL — `deepCopy()` method does not exist

- [ ] **Step 3: Implement CaseInstance.deepCopy()**

Add method to `CaseInstance` using `ide_insert_member`:

```java
  /**
   * Returns a detached deep copy. Mutable collections and the context snapshot
   * are copied; immutable references (CaseContext, PropagationContext,
   * CaseMetaModel, PendingActionGate) are shared — they are set-replaced,
   * never mutated in place.
   */
  public CaseInstance deepCopy() {
    CaseInstance copy = new CaseInstance();
    copy.id = this.id;
    copy.tenancyId = this.tenancyId;
    copy.setCaseMetaModel(this.caseMetaModel);
    copy.setUuid(this.uuid);
    copy.setVersion(this.version);
    copy.setCaseContext(this.caseContext);
    copy.setPropagationContext(this.propagationContext);
    copy.setWaitingForWorkId(this.waitingForWorkId);
    copy.setParentPlanItemId(this.parentPlanItemId);
    copy.setParentCaseId(this.parentCaseId);
    copy.setActorId(this.actorId);
    copy.setState(this.state);
    copy.setPendingActionGate(this.pendingActionGate);
    copy.setCreatedAt(this.createdAt);
    if (this.contextSnapshot != null) {
      copy.setContextSnapshot(this.contextSnapshot.deepCopy());
    }
    if (this.labels != null) {
      copy.setLabels(new java.util.HashSet<>(this.labels));
    }
    if (this.types != null) {
      copy.setTypes(new java.util.HashSet<>(this.types));
    }
    if (this.exchangeHeaders != null) {
      copy.setExchangeHeaders(new java.util.HashMap<>(this.exchangeHeaders));
    }
    return copy;
  }
```

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=CaseInstanceDeepCopyTest -q`
Expected: PASS (7 tests)

- [ ] **Step 5: Commit**

```bash
git add common-core/src/main/java/io/casehub/engine/common/internal/model/CaseInstance.java
git add common-core/src/test/java/io/casehub/engine/common/internal/model/CaseInstanceDeepCopyTest.java
git commit -m "feat(#1372): add CaseInstance.deepCopy() with tests

Refs #1372"
```

### Task 2: CaseQueueEntry.deepCopy() + SubCaseGroup.deepCopy()

**Files:**
- Modify: `engine-support-core/src/main/java/io/casehub/engine/queue/model/CaseQueueEntry.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/model/SubCaseGroup.java`
- Create: `engine-support-core/src/test/java/io/casehub/engine/queue/model/CaseQueueEntryDeepCopyTest.java`
- Create: `common-core/src/test/java/io/casehub/engine/common/internal/model/SubCaseGroupDeepCopyTest.java`

**Interfaces:**
- Produces: `CaseQueueEntry.deepCopy()` → `CaseQueueEntry`
- Produces: `SubCaseGroup.deepCopy()` → `SubCaseGroup`

- [ ] **Step 1: Write CaseQueueEntry deepCopy test**

```java
package io.casehub.engine.queue.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CaseQueueEntryDeepCopyTest {

  @Test
  void deepCopy_returnsNewInstance() {
    CaseQueueEntry original = buildEntry();
    CaseQueueEntry copy = original.deepCopy();
    assertThat(copy).isNotSameAs(original);
  }

  @Test
  void deepCopy_copiesAllFields() {
    CaseQueueEntry original = buildEntry();
    CaseQueueEntry copy = original.deepCopy();

    assertThat(copy.getId()).isEqualTo(original.getId());
    assertThat(copy.getCaseId()).isEqualTo(original.getCaseId());
    assertThat(copy.getTenancyId()).isEqualTo(original.getTenancyId());
    assertThat(copy.getViewId()).isEqualTo(original.getViewId());
    assertThat(copy.getViewName()).isEqualTo(original.getViewName());
    assertThat(copy.getStatus()).isEqualTo(original.getStatus());
    assertThat(copy.getAssignedTo()).isEqualTo(original.getAssignedTo());
    assertThat(copy.getClaimedAt()).isEqualTo(original.getClaimedAt());
    assertThat(copy.getEscalatedAt()).isEqualTo(original.getEscalatedAt());
    assertThat(copy.getPreviousViewId()).isEqualTo(original.getPreviousViewId());
    assertThat(copy.getPreviousViewName()).isEqualTo(original.getPreviousViewName());
    assertThat(copy.getCreatedAt()).isEqualTo(original.getCreatedAt());
  }

  @Test
  void deepCopy_mutationDoesNotAffectOriginal() {
    CaseQueueEntry original = buildEntry();
    CaseQueueEntry copy = original.deepCopy();
    copy.setAssignedTo("other-user");
    assertThat(original.getAssignedTo()).isEqualTo("user-1");
  }

  private CaseQueueEntry buildEntry() {
    CaseQueueEntry e =
        new CaseQueueEntry(
            UUID.randomUUID(),
            UUID.randomUUID(),
            "tenant-1",
            UUID.randomUUID(),
            "view-1",
            QueueEntryStatus.PENDING,
            Instant.now());
    e.setAssignedTo("user-1");
    e.setClaimedAt(Instant.now());
    e.setEscalatedAt(Instant.now());
    e.setPreviousViewId(UUID.randomUUID());
    e.setPreviousViewName("prev-view");
    return e;
  }
}
```

- [ ] **Step 2: Write SubCaseGroup deepCopy test**

```java
package io.casehub.engine.common.internal.model;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.model.OnThresholdReached;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SubCaseGroupDeepCopyTest {

  @Test
  void deepCopy_returnsNewInstance() {
    SubCaseGroup original = buildGroup();
    SubCaseGroup copy = original.deepCopy();
    assertThat(copy).isNotSameAs(original);
  }

  @Test
  void deepCopy_copiesAllFields() {
    SubCaseGroup original = buildGroup();
    SubCaseGroup copy = original.deepCopy();

    assertThat(copy.getParentCaseId()).isEqualTo(original.getParentCaseId());
    assertThat(copy.getGroupId()).isEqualTo(original.getGroupId());
    assertThat(copy.getInstanceCount()).isEqualTo(original.getInstanceCount());
    assertThat(copy.getRequiredCount()).isEqualTo(original.getRequiredCount());
    assertThat(copy.getCompletedCount()).isEqualTo(original.getCompletedCount());
    assertThat(copy.getRejectedCount()).isEqualTo(original.getRejectedCount());
    assertThat(copy.isPolicyTriggered()).isEqualTo(original.isPolicyTriggered());
    assertThat(copy.getOnThresholdReached()).isEqualTo(original.getOnThresholdReached());
    assertThat(copy.getChildCaseIds()).isEqualTo(original.getChildCaseIds());
    assertThat(copy.getBindingName()).isEqualTo(original.getBindingName());
  }

  @Test
  void deepCopy_childCaseIdsAreIndependent() {
    SubCaseGroup original = buildGroup();
    SubCaseGroup copy = original.deepCopy();

    copy.addChildCaseId(UUID.randomUUID());
    assertThat(copy.getChildCaseIds()).hasSize(2);
    assertThat(original.getChildCaseIds()).hasSize(1);
  }

  private SubCaseGroup buildGroup() {
    SubCaseGroup g = new SubCaseGroup();
    g.setParentCaseId(UUID.randomUUID());
    g.setGroupId("group-1");
    g.setInstanceCount(3);
    g.setRequiredCount(2);
    g.setCompletedCount(1);
    g.setRejectedCount(0);
    g.setPolicyTriggered(false);
    g.setOnThresholdReached(OnThresholdReached.KEEP);
    g.addChildCaseId(UUID.randomUUID());
    g.setBindingName("binding-1");
    return g;
  }
}
```

- [ ] **Step 3: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=SubCaseGroupDeepCopyTest -q`
Run: `mvn test -pl engine-support-core -Dtest=CaseQueueEntryDeepCopyTest -q`
Expected: FAIL — `deepCopy()` methods do not exist

- [ ] **Step 4: Implement CaseQueueEntry.deepCopy()**

Add to `CaseQueueEntry` using `ide_insert_member`:

```java
  public CaseQueueEntry deepCopy() {
    CaseQueueEntry copy = new CaseQueueEntry(id, caseId, tenancyId, viewId, viewName, status, createdAt);
    copy.setAssignedTo(assignedTo);
    copy.setClaimedAt(claimedAt);
    copy.setEscalatedAt(escalatedAt);
    copy.setPreviousViewId(previousViewId);
    copy.setPreviousViewName(previousViewName);
    return copy;
  }
```

- [ ] **Step 5: Implement SubCaseGroup.deepCopy()**

Add to `SubCaseGroup` using `ide_insert_member`:

```java
  public SubCaseGroup deepCopy() {
    SubCaseGroup copy = new SubCaseGroup();
    copy.setParentCaseId(parentCaseId);
    copy.setGroupId(groupId);
    copy.setInstanceCount(instanceCount);
    copy.setRequiredCount(requiredCount);
    copy.setCompletedCount(completedCount);
    copy.setRejectedCount(rejectedCount);
    copy.setPolicyTriggered(policyTriggered);
    copy.setOnThresholdReached(onThresholdReached);
    copy.addAllChildCaseIds(childCaseIds);
    copy.setBindingName(bindingName);
    return copy;
  }
```

- [ ] **Step 6: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=SubCaseGroupDeepCopyTest -q`
Run: `mvn test -pl engine-support-core -Dtest=CaseQueueEntryDeepCopyTest -q`
Expected: PASS

- [ ] **Step 7: Commit**

```bash
git add engine-support-core/src/main/java/io/casehub/engine/queue/model/CaseQueueEntry.java
git add engine-support-core/src/test/java/io/casehub/engine/queue/model/CaseQueueEntryDeepCopyTest.java
git add common-core/src/main/java/io/casehub/engine/common/internal/model/SubCaseGroup.java
git add common-core/src/test/java/io/casehub/engine/common/internal/model/SubCaseGroupDeepCopyTest.java
git commit -m "feat(#1372): add CaseQueueEntry and SubCaseGroup deepCopy()

Refs #1372"
```

---

## Batch 2: Wire repos to return detached copies

### Task 3: Wire all in-memory repos to use deepCopy

**Files:**
- Modify: `engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryCaseInstanceRepository.java`
- Modify: `engine-support-core/src/main/java/io/casehub/engine/queue/store/InMemoryCaseQueueEntryStore.java`
- Modify: `engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemorySubCaseGroupRepository.java`
- Modify: `engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryPlanItemStore.java`
- Modify: `engine-support-core/src/test/java/io/casehub/engine/persistence/memory/InMemoryCaseInstanceRepositoryContractTest.java`
- Modify: `engine-support-core/src/test/java/io/casehub/engine/queue/store/InMemoryCaseQueueEntryStoreTest.java`
- Modify: `engine-support-core/src/test/java/io/casehub/engine/persistence/memory/InMemorySubCaseGroupRepositoryContractTest.java`

**Interfaces:**
- Consumes: `CaseInstance.deepCopy()`, `CaseQueueEntry.deepCopy()`,
  `SubCaseGroup.deepCopy()` from Batch 1

- [ ] **Step 1: Add contract test — CaseInstance detachment**

Add to `InMemoryCaseInstanceRepositoryContractTest`:

```java
  @Test
  void findByUuid_returnsDetachedCopy() {
    CaseInstance saved = saveInstance();
    CaseInstance a = repo.findByUuid(saved.getUuid(), TENANT).orElseThrow();
    CaseInstance b = repo.findByUuid(saved.getUuid(), TENANT).orElseThrow();
    assertThat(a).isNotSameAs(b);
  }

  @Test
  void mutatingReturnedInstance_doesNotAffectStore() {
    CaseInstance saved = saveInstance();
    CaseInstance fetched = repo.findByUuid(saved.getUuid(), TENANT).orElseThrow();
    fetched.setActorId("mutated");
    CaseInstance fresh = repo.findByUuid(saved.getUuid(), TENANT).orElseThrow();
    assertThat(fresh.getActorId()).isNotEqualTo("mutated");
  }
```

- [ ] **Step 2: Add contract test — CaseQueueEntry detachment**

Add to `InMemoryCaseQueueEntryStoreTest`:

```java
  @Test
  void findById_returnsDetachedCopy() {
    CaseQueueEntry saved = store.save(buildEntry());
    CaseQueueEntry a = store.findById(saved.getId()).orElseThrow();
    CaseQueueEntry b = store.findById(saved.getId()).orElseThrow();
    assertThat(a).isNotSameAs(b);
  }

  @Test
  void mutatingReturnedEntry_doesNotAffectStore() {
    CaseQueueEntry saved = store.save(buildEntry());
    CaseQueueEntry fetched = store.findById(saved.getId()).orElseThrow();
    fetched.setAssignedTo("mutated");
    CaseQueueEntry fresh = store.findById(saved.getId()).orElseThrow();
    assertThat(fresh.getAssignedTo()).isNotEqualTo("mutated");
  }
```

- [ ] **Step 3: Add contract test — SubCaseGroup detachment**

Add to `InMemorySubCaseGroupRepositoryContractTest`:

```java
  @Test
  void findByChildCaseId_returnsDetachedCopy() {
    // Set up group, register child, then fetch twice
    SubCaseGroup a = repo.findByChildCaseId(childId, TENANT).orElseThrow();
    SubCaseGroup b = repo.findByChildCaseId(childId, TENANT).orElseThrow();
    assertThat(a).isNotSameAs(b);
  }

  @Test
  void mutatingReturnedGroup_doesNotAffectStore() {
    SubCaseGroup fetched = repo.findByChildCaseId(childId, TENANT).orElseThrow();
    fetched.setCompletedCount(999);
    SubCaseGroup fresh = repo.findByChildCaseId(childId, TENANT).orElseThrow();
    assertThat(fresh.getCompletedCount()).isNotEqualTo(999);
  }
```

- [ ] **Step 4: Run contract tests to verify they fail**

Run: `mvn test -pl engine-support-core -Dtest="InMemoryCaseInstanceRepositoryContractTest#findByUuid_returnsDetachedCopy+mutatingReturnedInstance_doesNotAffectStore" -q`
Expected: FAIL — returns same live object

- [ ] **Step 5: Wire InMemoryCaseInstanceRepository**

Using `ide_replace_text_in_file` for each method:

**save():** change `store.put(instance.getUuid(), instance)` to
`store.put(instance.getUuid(), instance.deepCopy())`

**update():** change `store.put(instance.getUuid(), instance)` to
`store.put(instance.getUuid(), instance.deepCopy())`

**findByUuid(uuid, tenancyId):** change
`return java.util.Optional.ofNullable(instance)` to
`return java.util.Optional.ofNullable(instance != null ? instance.deepCopy() : null)`

**findByUuid(uuid):** change
`return java.util.Optional.ofNullable(store.get(uuid))` to
`CaseInstance ci = store.get(uuid); return java.util.Optional.ofNullable(ci != null ? ci.deepCopy() : null)`

**findByStatus(), findAll(), findByNamespaceAndName(), query():** add
`.map(CaseInstance::deepCopy)` before `.toList()` in each stream pipeline.

**save() and update() return value:** return `instance` (the caller's
copy, not the stored copy) — same semantics as before.

- [ ] **Step 6: Wire InMemoryCaseQueueEntryStore**

**save():** change `store.put(entry.getId(), entry)` to
`store.put(entry.getId(), entry.deepCopy())`

**findById():** change `Optional.ofNullable(store.get(id))` to
`Optional.ofNullable(store.get(id)).map(CaseQueueEntry::deepCopy)`

**findByCaseAndView():** add `.map(CaseQueueEntry::deepCopy)` before
`.findFirst()`

**findByView(), findByCaseId():** add `.map(CaseQueueEntry::deepCopy)`
before `.toList()`

**upsertByCaseAndView():** the existing code mutates `ex` in place —
change to store a deepCopy after mutation.

**claimIfPending():** mutates the stored entry (correct — it's a write).
Return a deepCopy of the mutated entry:
`return Optional.of(entry.deepCopy())`

- [ ] **Step 7: Wire InMemorySubCaseGroupRepository**

**getOrCreate():** `computeIfAbsent` builds a new object (fine), but
returns the live stored reference. Change to return
`groups.computeIfAbsent(...).deepCopy()` — but only the return value,
not the stored object.

**registerChild(), incrementCompleted(), incrementRejected():** these
mutate the stored object (correct — write operations), then return it.
Change to return `g.deepCopy()` after mutation.

**markPolicyTriggered():** returns boolean — no copy needed.

**findByChildCaseId():** change `Optional.ofNullable(groups.get(k))` to
`Optional.ofNullable(groups.get(k)).map(SubCaseGroup::deepCopy)`

**findAllByParentCaseId():** add `.map(SubCaseGroup::deepCopy)` before
`.toList()`

- [ ] **Step 8: Wire InMemoryPlanItemStore read path**

PlanItemRecord is a Java record — only `activationContext` (JsonNode) is
mutable. In each find method, map the record to copy the JsonNode:

Add a private helper:
```java
  private static PlanItemRecord copyRecord(PlanItemRecord r) {
    if (r.activationContext() == null) return r;
    return new PlanItemRecord(
        r.caseId(), r.planItemId(), r.bindingName(), r.status(), r.createdAt(),
        r.completedAt(), r.targetType(), r.outputMappingExpression(), r.tenancyId(),
        r.description(), r.executorName(), r.executorDescription(), r.planItemType(),
        r.planningStrategy(), r.completionSemantics(), r.dispatchMode(), r.repeatable(),
        r.parentCompoundId(), r.lifecycleScope(), r.activationContext().deepCopy(),
        r.variantId(), r.capabilityName());
  }
```

Add `.map(InMemoryPlanItemStore::copyRecord)` before `.toList()` in
`findByCaseId`, `findDelegated`, `findDelegatedCrossTenant`,
`findAllDelegated`.

- [ ] **Step 9: Run contract tests to verify they pass**

Run: `mvn test -pl engine-support-core -Dtest="InMemoryCaseInstanceRepositoryContractTest,InMemoryCaseQueueEntryStoreTest,InMemorySubCaseGroupRepositoryContractTest" -q`
Expected: PASS — all detachment assertions hold

- [ ] **Step 10: Commit**

```bash
git add engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryCaseInstanceRepository.java
git add engine-support-core/src/main/java/io/casehub/engine/queue/store/InMemoryCaseQueueEntryStore.java
git add engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemorySubCaseGroupRepository.java
git add engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryPlanItemStore.java
git add engine-support-core/src/test/
git commit -m "feat(#1372): wire in-memory repos to return detached copies

All reads return deepCopy(); writes store deepCopy() of input.
Contract tests assert identity inequality and mutation isolation.

Refs #1372"
```

### Task 4: Run full suite and catalogue failures

**Files:**
- Modify: various test files (add `@Disabled` annotations)

- [ ] **Step 1: Run full test suite with fail-at-end**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn clean test -fae`

Collect every newly-failing test. Exclude pre-existing failures (the
three `globalTrustScore` Hibernate mapping errors in persistence-hibernate,
ledger, and inbound modules).

- [ ] **Step 2: For each newly-failing test**

Confirm the failure is caused by live-object identity reliance (the test
mutates an object it got from the repo and expects the mutation to be
visible on a subsequent read, or it asserts identity `==` with the
stored object).

Add `@Disabled("Phase 3: requires rehydration fix")` to the test method.

- [ ] **Step 3: Re-run full suite**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn clean test -fae`
Expected: same result as baseline (0 new failures beyond pre-existing;
newly-disabled tests are skipped)

- [ ] **Step 4: Commit**

```bash
git add -A
git commit -m "test(#1372): @Disabled tests that relied on live-object identity

These tests fail because they depended on in-memory repositories
returning the same live object on every read. They are the Phase 3
worklist — each will be re-enabled when its rehydration path is fixed.

Closes #1372"
```

---

## References

- [docs/specs/issue-1372-detached-copies/2026-11-29-detached-copies-design.md] — design spec
- [common-core/.../CaseInstance.java] — primary model
- [engine-support-core/.../InMemoryCaseInstanceRepository.java] — primary repo
- [engine-support-core/.../InMemoryPlanItemStore.java] — plan item store
- [engine-support-core/.../InMemoryCaseQueueEntryStore.java] — queue entry store
- [engine-support-core/.../InMemorySubCaseGroupRepository.java] — sub-case group repo
- [.notes/reviews/2026-11-28-engine-audit/PLAN.md] — audit plan, Phase 1 item 1.1
- [GitHub #1372] — focal issue
