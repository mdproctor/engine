# Case Rehydration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1393-case-rehydration/2026-12-14-case-rehydration-design.md`
**Focal issue:** #1393 — Case rehydration: CaseInstanceLoader, PropagationContext, context durability
**Issue group:** #1393

**Goal:** Complete the CaseInstanceLoader so that every code path that needs a CaseInstance gets a fully rehydrated one — context, PropagationContext, labels, types, pendingActionGate, reachedGoalNames — with no bypass callers remaining.

**Architecture:** The CaseInstanceLoader skeleton and CaseInstanceMapper were delivered in #1386. This plan implements `rehydrate()` with dual-path context recovery (durable store first, snapshot fallback), PropagationContext deserialization, and reachedGoalNames reconstruction from EventLog. All 7 bypass callers migrate to the loader. The loader is exposed as an SPI in common-core for cross-module injection.

**Tech Stack:** Java 21, Quarkus 3.39.3, JPA/Hibernate, Jackson, JUnit 5

## Global Constraints

- IntelliJ MCP is required for all code navigation and structural editing
- All commits reference #1393 (`Refs #1393` or `Closes #1393`)
- TDD: write failing test first, then implement
- No schema migrations — the `propagation_context` column was added in #1386
- `CaseInstanceMapper` (persistence-jpa-common) is NOT modified — it already maps all fields
- The loader SPI goes in `common-core/spi/`; the implementation stays in `runtime-core`

---

## Batch 1: Foundation — SPI, loader implementation, PropagationContext fix

After this batch: the loader fully rehydrates cases, the cache has atomicity, and PropagationContext budget is correct. No callers are migrated yet — the old paths still work.

### Task 1: CaseInstanceLoader SPI and CaseInstanceCache.computeIfAbsent

**Files:**
- Create: `common-core/src/main/java/io/casehub/engine/common/spi/loader/CaseInstanceLoader.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/spi/cache/CaseInstanceCache.java`
- Modify: `runtime-core/src/main/java/io/casehub/engine/runtime/engine/cache/CaseInstanceCacheImpl.java`
- Test: `runtime-core/src/test/java/io/casehub/engine/runtime/engine/cache/CaseInstanceCacheImplTest.java`

**Interfaces:**
- Produces: `CaseInstanceLoader` SPI (`load(UUID, String)`, `require(UUID, String)`, `evict(UUID)`), `CaseInstanceCache.computeIfAbsent(UUID, CaseInstance)`

- [ ] **Step 1: Write test for CaseInstanceCache.computeIfAbsent**

```java
@Test
void computeIfAbsent_returnsExistingWhenPresent() {
    CaseInstance existing = buildTestInstance();
    cache.put(existing);
    CaseInstance challenger = buildTestInstance(); // same UUID
    CaseInstance result = cache.computeIfAbsent(existing.getUuid(), challenger);
    assertSame(existing, result);
}

@Test
void computeIfAbsent_insertsWhenAbsent() {
    CaseInstance instance = buildTestInstance();
    CaseInstance result = cache.computeIfAbsent(instance.getUuid(), instance);
    assertSame(instance, result);
    assertSame(instance, cache.get(instance.getUuid()));
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseInstanceCacheImplTest -q`
Expected: compilation failure — `computeIfAbsent` does not exist

- [ ] **Step 3: Add computeIfAbsent to CaseInstanceCache SPI**

Add default method to `CaseInstanceCache`:

```java
default CaseInstance computeIfAbsent(UUID caseId, CaseInstance instance) {
    CaseInstance existing = get(caseId);
    if (existing != null) return existing;
    put(instance);
    return instance;
}
```

- [ ] **Step 4: Override in CaseInstanceCacheImpl for atomicity**

```java
@Override
public CaseInstance computeIfAbsent(UUID caseId, CaseInstance instance) {
    CaseInstance existing = cache.putIfAbsent(caseId, instance);
    return existing != null ? existing : instance;
}
```

- [ ] **Step 5: Create CaseInstanceLoader SPI interface**

```java
package io.casehub.engine.common.spi.loader;

import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseNotFoundException;
import java.util.UUID;

public interface CaseInstanceLoader {
    CaseInstance load(UUID caseId, String tenancyId);
    CaseInstance require(UUID caseId, String tenancyId);
    void evict(UUID caseId);
}
```

- [ ] **Step 6: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseInstanceCacheImplTest -q`
Expected: PASS

- [ ] **Step 7: Commit**

```
feat(#1393): add CaseInstanceLoader SPI and CaseInstanceCache.computeIfAbsent

Refs #1393
```

### Task 2: Implement CaseInstanceLoader with full rehydration

**Files:**
- Modify: `runtime-core/src/main/java/io/casehub/engine/runtime/engine/loader/CaseInstanceLoader.java` (rename class to `CaseInstanceLoaderImpl`, implement SPI)
- Test: `runtime-core/src/test/java/io/casehub/engine/runtime/engine/loader/CaseInstanceLoaderImplTest.java`

**Interfaces:**
- Consumes: `CaseInstanceLoader` SPI (Task 1), `CaseInstanceCache.computeIfAbsent` (Task 1), `CaseInstanceRepository.findByUuid(UUID, String)`, `CaseDefinitionRegistry.getCaseDefinition(CaseMetaModel)`, `CaseContextRecoveryStrategy.recover(CaseInstance)`, `EventLogRepository.findByCaseAndTypes(UUID, Collection, String)`, `PropagationContext.fromStorage(String, Map, Instant, Duration)`
- Produces: `CaseInstanceLoaderImpl` — CDI-managed `@ApplicationScoped` implementation with full `rehydrate()`

- [ ] **Step 1: Write tests for rehydrate behaviour**

Create `CaseInstanceLoaderImplTest` with mocked dependencies. Key tests:

```java
@Test
void load_cacheHit_returnsCachedInstance() {
    CaseInstance cached = buildFullInstance();
    when(cache.get(CASE_ID)).thenReturn(cached);
    CaseInstance result = loader.load(CASE_ID, TENANT);
    assertSame(cached, result);
    verifyNoInteractions(repository);
}

@Test
void load_cacheMiss_loadsFromDbAndRehydrates() {
    when(cache.get(CASE_ID)).thenReturn(null);
    CaseInstance dbInstance = buildDbInstance(); // has contextSnapshot and rawPropagationContextJson
    when(repository.findByUuid(CASE_ID, TENANT)).thenReturn(Optional.of(dbInstance));
    when(recoveryStrategy.recover(dbInstance)).thenReturn(mockContext);
    when(cache.computeIfAbsent(eq(CASE_ID), any())).thenAnswer(inv -> inv.getArgument(1));

    CaseInstance result = loader.load(CASE_ID, TENANT);

    assertNotNull(result.getCaseContext());
    assertNotNull(result.getPropagationContext());
    verify(cache).computeIfAbsent(eq(CASE_ID), any());
}

@Test
void load_cacheMiss_notInDb_returnsNull() {
    when(cache.get(CASE_ID)).thenReturn(null);
    when(repository.findByUuid(CASE_ID, TENANT)).thenReturn(Optional.empty());
    assertNull(loader.load(CASE_ID, TENANT));
}

@Test
void require_notFound_throwsCaseNotFoundException() {
    when(cache.get(CASE_ID)).thenReturn(null);
    when(repository.findByUuid(CASE_ID, TENANT)).thenReturn(Optional.empty());
    assertThrows(CaseNotFoundException.class, () -> loader.require(CASE_ID, TENANT));
}

@Test
void rehydrate_restoresPropagationContext() {
    CaseInstance instance = buildDbInstance();
    instance.setRawPropagationContextJson(
        "{\"traceId\":\"abc\",\"inheritedAttributes\":{},\"deadline\":\"2026-12-14T12:00:00Z\",\"remainingBudget\":\"PT10M\"}");
    when(recoveryStrategy.recover(instance)).thenReturn(mockContext);

    // invoke load which calls rehydrate internally
    when(cache.get(CASE_ID)).thenReturn(null);
    when(repository.findByUuid(CASE_ID, TENANT)).thenReturn(Optional.of(instance));
    when(cache.computeIfAbsent(eq(CASE_ID), any())).thenAnswer(inv -> inv.getArgument(1));

    CaseInstance result = loader.load(CASE_ID, TENANT);

    assertNotNull(result.getPropagationContext());
    assertEquals("abc", result.getPropagationContext().getTraceId());
}

@Test
void rehydrate_restoresReachedGoalNames() {
    CaseInstance instance = buildDbInstance();
    when(recoveryStrategy.recover(instance)).thenReturn(mockContext);
    EventLog goalEvent = buildGoalReachedEvent("goal-A");
    when(eventLogRepository.findByCaseAndTypes(eq(CASE_ID), eq(Set.of(CaseHubEventType.GOAL_REACHED)), eq(TENANT)))
        .thenReturn(List.of(goalEvent));

    when(cache.get(CASE_ID)).thenReturn(null);
    when(repository.findByUuid(CASE_ID, TENANT)).thenReturn(Optional.of(instance));
    when(cache.computeIfAbsent(eq(CASE_ID), any())).thenAnswer(inv -> inv.getArgument(1));

    CaseInstance result = loader.load(CASE_ID, TENANT);

    assertTrue(result.getReachedGoalNames().contains("goal-A"));
}

@Test
void rehydrate_durableStoreUsedWhenConfigured() {
    CaseInstance instance = buildDbInstance();
    CaseDefinition definition = mock(CaseDefinition.class);
    when(definition.getContextStoreFactory()).thenReturn("durable-store");
    when(definitionRegistry.getCaseDefinition(instance.getCaseMetaModel())).thenReturn(definition);
    CaseContextStoreFactory factory = mock(CaseContextStoreFactory.class);
    when(factory.isDurable()).thenReturn(true);
    when(strategyResolver.resolve(CaseContextStoreFactory.class, "durable-store")).thenReturn(factory);
    CaseContext durableContext = mock(CaseContext.class);
    // mock CaseContextImpl.loadFromStore — this may require a static mock or test double

    when(cache.get(CASE_ID)).thenReturn(null);
    when(repository.findByUuid(CASE_ID, TENANT)).thenReturn(Optional.of(instance));
    when(cache.computeIfAbsent(eq(CASE_ID), any())).thenAnswer(inv -> inv.getArgument(1));

    CaseInstance result = loader.load(CASE_ID, TENANT);
    // verify the durable store path was taken
    verify(recoveryStrategy, never()).recover(any());
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseInstanceLoaderImplTest -q`
Expected: compilation failure — `CaseInstanceLoaderImpl` does not exist

- [ ] **Step 3: Implement CaseInstanceLoaderImpl**

Rename the existing `CaseInstanceLoader` class to `CaseInstanceLoaderImpl`, make it implement the SPI, add `@ApplicationScoped`, and inject all dependencies:

```java
package io.casehub.engine.runtime.engine.loader;

import io.casehub.api.context.CaseContext;
import io.casehub.api.context.CaseContextStoreFactory;
import io.casehub.api.context.PropagationContext;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseMetaModel;
import io.casehub.engine.common.internal.model.CaseNotFoundException;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.engine.common.spi.recovery.CaseContextRecoveryStrategy;
import io.casehub.engine.runtime.context.CaseContextImpl;
import io.casehub.platform.api.routing.StrategyResolver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;

@ApplicationScoped
public class CaseInstanceLoaderImpl implements io.casehub.engine.common.spi.loader.CaseInstanceLoader {

    private static final Logger LOG = Logger.getLogger(CaseInstanceLoaderImpl.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Inject CaseInstanceRepository repository;
    @Inject CaseInstanceCache cache;
    @Inject CaseDefinitionRegistry definitionRegistry;
    @Inject CaseContextRecoveryStrategy recoveryStrategy;
    @Inject StrategyResolver strategyResolver;
    @Inject EventLogRepository eventLogRepository;

    @Override
    public CaseInstance load(UUID caseId, String tenancyId) {
        CaseInstance cached = cache.get(caseId);
        if (cached != null) return cached;

        CaseInstance instance = repository.findByUuid(caseId, tenancyId).orElse(null);
        if (instance == null) return null;

        rehydrate(instance, tenancyId);
        return cache.computeIfAbsent(caseId, instance);
    }

    @Override
    public CaseInstance require(UUID caseId, String tenancyId) {
        CaseInstance instance = load(caseId, tenancyId);
        if (instance == null) throw new CaseNotFoundException(caseId);
        return instance;
    }

    @Override
    public void evict(UUID caseId) {
        cache.remove(caseId);
    }

    private void rehydrate(CaseInstance instance, String tenancyId) {
        restoreContext(instance);
        restorePropagationContext(instance);
        restoreReachedGoalNames(instance, tenancyId);
    }

    private void restoreContext(CaseInstance instance) {
        CaseMetaModel metaModel = instance.getCaseMetaModel();
        if (metaModel == null) {
            LOG.warnf("No CaseMetaModel for caseId=%s — falling back to snapshot recovery", instance.getUuid());
            instance.setCaseContext(recoveryStrategy.recover(instance));
            return;
        }

        CaseDefinition definition = definitionRegistry.getCaseDefinition(metaModel);
        if (definition != null) {
            String factoryName = definition.getContextStoreFactory();
            if (factoryName != null && !factoryName.isBlank()) {
                try {
                    CaseContextStoreFactory factory =
                        strategyResolver.resolve(CaseContextStoreFactory.class, factoryName);
                    if (factory != null && factory.isDurable()) {
                        CaseContext context = CaseContextImpl.loadFromStore(factory, instance.getUuid());
                        instance.setCaseContext(context);
                        return;
                    }
                } catch (Exception e) {
                    LOG.warnf(e, "Cannot resolve CaseContextStoreFactory '%s' for caseId=%s — falling back to snapshot",
                        factoryName, instance.getUuid());
                }
            }
        } else {
            LOG.warnf("CaseDefinition not registered for metaModel '%s', caseId=%s — falling back to snapshot",
                metaModel.getName(), instance.getUuid());
        }

        instance.setCaseContext(recoveryStrategy.recover(instance));
    }

    private void restorePropagationContext(CaseInstance instance) {
        String json = instance.getRawPropagationContextJson();
        if (json == null || json.isBlank()) return;

        try {
            JsonNode node = MAPPER.readTree(json);
            String traceId = node.get("traceId").asText();

            Instant deadline = null;
            if (node.has("deadline") && !node.get("deadline").isNull()) {
                deadline = Instant.parse(node.get("deadline").asText());
            }

            Duration remainingBudget = null;
            if (node.has("remainingBudget") && !node.get("remainingBudget").isNull()) {
                remainingBudget = Duration.parse(node.get("remainingBudget").asText());
            }

            Map<String, String> attributes = new HashMap<>();
            JsonNode attrsNode = node.get("inheritedAttributes");
            if (attrsNode != null && attrsNode.isObject()) {
                attrsNode.fields().forEachRemaining(e -> attributes.put(e.getKey(), e.getValue().asText()));
            }

            instance.setPropagationContext(
                PropagationContext.fromStorage(traceId, attributes, deadline, remainingBudget));
        } catch (Exception e) {
            LOG.warnf(e, "Failed to deserialize PropagationContext for caseId=%s", instance.getUuid());
        }
    }

    private void restoreReachedGoalNames(CaseInstance instance, String tenancyId) {
        try {
            List<EventLog> goalEvents = eventLogRepository.findByCaseAndTypes(
                instance.getUuid(), Set.of(CaseHubEventType.GOAL_REACHED), tenancyId);
            for (EventLog event : goalEvents) {
                JsonNode metadata = event.getMetadata();
                if (metadata != null && metadata.has("goalName")) {
                    instance.addReachedGoalName(metadata.get("goalName").asText());
                }
            }
        } catch (Exception e) {
            LOG.warnf(e, "Failed to restore reachedGoalNames for caseId=%s", instance.getUuid());
        }
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -Dtest=CaseInstanceLoaderImplTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```
feat(#1393): implement CaseInstanceLoaderImpl with full rehydration

Dual-path context recovery (durable store first, snapshot fallback),
PropagationContext deserialization from raw JSON, and reachedGoalNames
reconstruction from GOAL_REACHED EventLog entries.

Refs #1393
```

### Task 3: Fix PropagationContext.createChild() budget derivation (DSL-F-13)

**Files:**
- Modify: `api/src/main/java/io/casehub/api/context/PropagationContext.java:159-173`
- Test: `api/src/test/java/io/casehub/api/context/PropagationContextTest.java`

**Interfaces:**
- Consumes: `PropagationContext.fromStorage()` (existing)
- Produces: Fixed `createChild()` that derives budget from `deadline`

- [ ] **Step 1: Write failing test for the budget drift bug**

```java
@Test
void createChild_afterFromStorage_budgetDerivedFromDeadline() {
    Instant deadline = Instant.now().plusSeconds(60); // 60s from now
    PropagationContext restored = PropagationContext.fromStorage(
        "trace-1", Map.of(), deadline, Duration.ofMinutes(10));

    // Before fix: child gets ~10min (remainingBudget minus near-zero elapsed)
    // After fix: child gets ~60s (deadline minus now)
    PropagationContext child = restored.createChild();

    Duration childBudget = child.getRemainingBudget().orElseThrow();
    assertTrue(childBudget.toSeconds() <= 65,
        "Child budget should be ~60s (from deadline), not ~10min (from remainingBudget). Got: " + childBudget);
    assertTrue(childBudget.toSeconds() >= 55,
        "Child budget should be ~60s. Got: " + childBudget);
}

@Test
void createChild_noDeadline_noBudget() {
    PropagationContext root = PropagationContext.createRoot("trace-1", Map.of());
    PropagationContext child = root.createChild();
    assertTrue(child.getRemainingBudget().isEmpty());
    assertTrue(child.getDeadline().isEmpty());
}

@Test
void createChild_expiredDeadline_zeroBudget() {
    Instant pastDeadline = Instant.now().minusSeconds(10);
    PropagationContext restored = PropagationContext.fromStorage(
        "trace-1", Map.of(), pastDeadline, Duration.ofMinutes(5));
    PropagationContext child = restored.createChild();
    assertEquals(Duration.ZERO, child.getRemainingBudget().orElseThrow());
}
```

- [ ] **Step 2: Run tests to verify the first test fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl api -Dtest=PropagationContextTest -q`
Expected: first test FAILS (child budget is ~10min instead of ~60s)

- [ ] **Step 3: Fix createChild() to derive from deadline**

Replace the `createChild(Map)` method body:

```java
public PropagationContext createChild(Map<String, String> additionalAttributes) {
    Map<String, String> childAttrs = new HashMap<>(this.inheritedAttributes);
    childAttrs.putAll(additionalAttributes);

    Duration childBudget = null;
    Instant childDeadline = null;
    if (this.deadline != null) {
        Duration remaining = Duration.between(Instant.now(), this.deadline);
        childBudget = remaining.isNegative() ? Duration.ZERO : remaining;
        childDeadline = childBudget.isZero() ? Instant.now() : Instant.now().plus(childBudget);
    }

    return new PropagationContext(this.traceId, childAttrs, childDeadline, childBudget);
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl api -Dtest=PropagationContextTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```
fix(#1393): derive child budget from deadline, not remainingBudget+createdAt

After fromStorage(), createdAt resets to Instant.now(), making the full
remainingBudget available again on every restore. The deadline is the
absolute source of truth — it doesn't drift.

Fixes DSL-F-13.

Refs #1393
```

---

## Batch 2: Caller migration — all bypass paths use the loader

After this batch: every code path that needs a CaseInstance uses the loader. The old `loadOrRestoreCaseInstance` logic is replaced. Cache exclusivity is enforced.

### Task 4: Migrate DefaultWorkerExecutionRecoveryService and CaseRecoveryService

**Files:**
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/DefaultWorkerExecutionRecoveryService.java:57-95`
- Modify: `runtime-core/src/main/java/io/casehub/engine/runtime/recovery/CaseRecoveryService.java:44-68,82-119`
- Test: existing tests for these classes should continue to pass

**Interfaces:**
- Consumes: `CaseInstanceLoader` SPI (Task 1)

- [ ] **Step 1: Migrate DefaultWorkerExecutionRecoveryService.loadOrRestoreCaseInstance()**

Replace the method body. Remove the `resolveFactory` method and unused field injections (`CaseContextStoreFactory`, `StrategyResolver`, `CaseDefinitionRegistry`, `CaseContextRecoveryStrategy`). The service retains its `WorkerExecutionRecoveryService` SPI role but delegates instance loading:

```java
@Inject io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;

@Override
public CaseInstance loadOrRestoreCaseInstance(UUID caseId) {
    return caseInstanceLoader.require(caseId, currentPrincipal.tenancyId());
}
```

Note: `loadOrRestoreCaseInstance` takes no tenancyId parameter. The existing callers run on request threads with a `CurrentPrincipal` available. If `CurrentPrincipal` is not already injected, inject it. Check the existing class for how tenancyId is resolved.

- [ ] **Step 2: Migrate CaseRecoveryService.unfault()**

Replace the cross-tenant repository lookup with the loader. Remove the `CrossTenantCaseInstanceRepository` injection. Remove the direct `caseInstanceCache.put()`:

```java
@Inject io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;

public Optional<CaseInstance> unfault(UUID caseId) {
    CaseInstance instance = caseInstanceLoader.load(caseId, /* tenancyId — see note below */);
    if (instance == null) {
        LOG.warnf("Unfault: case not found: %s", caseId);
        return Optional.empty();
    }
    // ... rest of method unchanged, but remove the caseInstanceCache.put(instance) line
    // since the loader already cached it
}
```

Note: `unfault` currently uses `crossTenantRepository.findByUuid(caseId)` with no tenancyId. The loader requires tenancyId. Two options: (a) add tenancyId parameter to `unfault()`, (b) use `CurrentPrincipal`. Check callers to determine which is appropriate. If `unfault` is admin-only (cross-tenant), `CurrentPrincipal` may not carry the right tenant. In that case, the loader's `load(UUID, String)` can be called with the instance's own tenancyId after a preliminary cross-tenant lookup — but the spec says to use the loader. The simplest approach: the loader's tenant-scoped `findByUuid` will find the case if tenancyId is correct. If `unfault` truly needs cross-tenant, add a `loadCrossTenant(UUID)` method to the loader SPI that uses `CrossTenantCaseInstanceRepository`. This is a localised addition.

- [ ] **Step 3: Run existing tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core,runtime -q`
Expected: PASS (existing behaviour preserved)

- [ ] **Step 4: Commit**

```
refactor(#1393): migrate recovery services to CaseInstanceLoader

DefaultWorkerExecutionRecoveryService.loadOrRestoreCaseInstance() now
delegates to the loader. CaseRecoveryService.unfault() uses the loader
instead of CrossTenantCaseInstanceRepository. Both get fully rehydrated
instances.

Refs #1393
```

### Task 5: Migrate CaseHubReactor.requireInstance and query

**Files:**
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/engine/CaseHubReactor.java:433-446`
- Test: existing reactor tests should continue to pass

**Interfaces:**
- Consumes: `CaseInstanceLoader` SPI (Task 1)

- [ ] **Step 1: Replace requireInstance with loader**

Inject the loader and replace the cache-only lookup:

```java
@Inject io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;

private CaseInstance requireInstance(UUID caseId) {
    String tenancyId = currentPrincipal.tenancyId();
    return caseInstanceLoader.require(caseId, tenancyId);
}
```

The `CaseNotFoundException` thrown by `loader.require()` replaces the current `IllegalArgumentException`. Check callers for catch blocks that match on `IllegalArgumentException` and update them.

- [ ] **Step 2: Replace query method**

```java
Object query(UUID caseId, String path) {
    String tenancyId = currentPrincipal.tenancyId();
    CaseInstance instance = caseInstanceLoader.require(caseId, tenancyId);
    return instance.getCaseContext().getPath(path);
}
```

- [ ] **Step 3: Remove direct CaseInstanceCache injection if no longer needed**

Check all usages of `caseInstanceCache` in `CaseHubReactor`. `buildInstance()` still needs `cache.put()` for creation. If `caseInstanceCache` is used only by `requireInstance`, `query`, and `buildInstance`, keep the injection for `buildInstance` only.

- [ ] **Step 4: Run existing tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -q`
Expected: PASS

- [ ] **Step 5: Commit**

```
refactor(#1393): migrate CaseHubReactor to CaseInstanceLoader

requireInstance() and query() now use the loader with DB fallback
instead of cache-only lookup. After restart, signals and cancel
requests no longer fail with "Case instance not found".

Fixes LIFE-F11.

Refs #1393
```

### Task 6: Migrate work-adapter, resilience, and bridge callers

**Files:**
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java:63,73,107`
- Modify: `work-adapter/src/main/java/io/casehub/work/engine/WorkItemLifecycleAdapter.java` (find the `findByUuid` call)
- Modify: `resilience-core/src/main/java/io/casehub/engine/resilience/deadletter/DeadLetterReplayService.java` (find the `findByUuid` call)
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/bridge/QhorusMessageSignalBridge.java:170`
- Test: existing tests for these classes should continue to pass

**Interfaces:**
- Consumes: `CaseInstanceLoader` SPI (Task 1)

- [ ] **Step 1: Migrate PlanItemCompletionApplier**

Replace `CrossTenantCaseInstanceRepository` injection with `CaseInstanceLoader`:

```java
@Inject io.casehub.engine.common.spi.loader.CaseInstanceLoader caseInstanceLoader;
```

Replace line 107:
```java
// Before:
CaseInstance instance = caseInstanceRepository.findByUuid(caseId).orElse(null);
// After:
CaseInstance instance = caseInstanceLoader.load(caseId, ref.tenancyId());
```

Check what `ref.tenancyId()` returns — if `WorkItemRef` doesn't carry tenancyId, use `CurrentPrincipal` or add it. Remove the `CrossTenantCaseInstanceRepository` field if no other method uses it.

- [ ] **Step 2: Migrate WorkItemLifecycleAdapter**

Same pattern — find the `findByUuid` call, replace with `caseInstanceLoader.load()` or `require()`.

- [ ] **Step 3: Migrate DeadLetterReplayService**

Replace `findByUuid` with `caseInstanceLoader.load()` (nullable — skip replay for missing cases):

```java
// Before:
CaseInstance instance = caseInstanceRepository.findByUuid(caseId).orElse(null);
// After:
CaseInstance instance = caseInstanceLoader.load(caseId, entry.getTenancyId());
```

- [ ] **Step 4: Migrate QhorusMessageSignalBridge**

Replace `findByUuid` at line 170 with `caseInstanceLoader.require()`.

- [ ] **Step 5: Run all affected module tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl work-adapter,resilience-core,runtime -q`
Expected: PASS

- [ ] **Step 6: Commit**

```
refactor(#1393): migrate work-adapter, resilience, and bridge callers to loader

PlanItemCompletionApplier, WorkItemLifecycleAdapter, DeadLetterReplayService,
and QhorusMessageSignalBridge now use CaseInstanceLoader instead of
CrossTenantCaseInstanceRepository. All get fully rehydrated instances.

Fixes SURF-F2, EXEC-R5-05.

Refs #1393
```

---

## Batch 3: Integration tests — restart survival verification

After this batch: EngineRestartHarness tests prove the full rehydration path works under JPA, PropagationContext survives restart, goals don't re-fire, and context durability is verified.

### Task 7: Restart rehydration integration tests

**Files:**
- Create or modify: `integration-tests/src/test/java/io/casehub/engine/integration/restart/CaseRehydrationRestartTest.java`
- Test: this IS the test

**Interfaces:**
- Consumes: `CaseInstanceLoader` (Task 2), `EngineRestartHarness` (from #1373)

- [ ] **Step 1: Write integration test — full rehydration after restart**

Using `EngineRestartHarness`, write a `@QuarkusTest` that:
1. Starts a case with a budget (PropagationContext with deadline)
2. Dispatches a worker that completes successfully (context is mutated)
3. A goal is reached (reachedGoalNames populated)
4. Simulates restart (`harness.simulateRestart()`)
5. Loads the case via `caseInstanceLoader.require()`
6. Asserts: `getCaseContext()` is non-null and contains the worker output
7. Asserts: `getPropagationContext()` is non-null with correct traceId
8. Asserts: `getPropagationContext().createChild().getRemainingBudget()` reflects wall-clock time since original deadline (DSL-F-13 regression)
9. Asserts: `getReachedGoalNames()` contains the goal
10. Asserts: `getLabels()`, `getTypes()`, `getPendingActionGate()` are restored

- [ ] **Step 2: Write integration test — signal after restart**

1. Start a case
2. Simulate restart
3. Send a signal via `reactor.signal(caseId, ...)`
4. Assert: no exception (LIFE-F11 regression — previously threw "Case instance not found")
5. Assert: signal was processed (context reflects the signal)

- [ ] **Step 3: Write integration test — context durability verification**

1. Start a case with a binding that has `contextWrite` configured
2. Worker completes → binding fires → `contextWrite` applied
3. Verify `_diagnostics` is in the context after a worker completion
4. Simulate restart
5. Assert: contextWrite values survive in the restored context
6. Assert: `_diagnostics` values survive

- [ ] **Step 4: Run integration tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl integration-tests -Dtest=CaseRehydrationRestartTest -q`
Expected: PASS

- [ ] **Step 5: Run full test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn clean test -q`
Expected: PASS — no regressions

- [ ] **Step 6: Commit**

```
test(#1393): add restart rehydration integration tests

Verifies full rehydration (context, PropagationContext, reachedGoalNames,
labels, types, pendingActionGate) survives JPA restart. Regression tests
for DSL-F-13 (budget drift), LIFE-F11 (signal after restart), and
context durability (_diagnostics and contextWrite).

Refs #1393
```

---

## References

- `docs/specs/issue-1393-case-rehydration/2026-12-14-case-rehydration-design.md` — design spec
- `runtime-core/src/main/java/io/casehub/engine/runtime/engine/loader/CaseInstanceLoader.java` — existing skeleton
- `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/CaseInstanceMapper.java` — shared mapper
- `api/src/main/java/io/casehub/api/context/PropagationContext.java:159-173` — budget bug
- `runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/DefaultWorkerExecutionRecoveryService.java:72-125` — loadOrRestoreCaseInstance to replace
- `runtime-core/src/main/java/io/casehub/engine/runtime/recovery/CaseRecoveryService.java:82-119` — unfault migration
- `work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java:107` — work-adapter bypass
- `resilience-core/src/main/java/io/casehub/engine/resilience/deadletter/DeadLetterReplayService.java` — DLQ bypass
- `runtime/src/main/java/io/casehub/engine/runtime/bridge/QhorusMessageSignalBridge.java:170` — bridge bypass
- `runtime/src/main/java/io/casehub/engine/runtime/engine/CaseHubReactor.java:433-446` — requireInstance bypass
- `docs/specs/issue-1386-core-serialisation-architecture/2026-11-30-core-serialisation-architecture-design.md` — parent design
- `.notes/reviews/2026-11-28-engine-audit/PLAN.md` — audit plan
- casehubio/engine#1393
- casehubio/engine#1386
- casehubio/engine#1380
