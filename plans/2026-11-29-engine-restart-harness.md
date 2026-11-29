# EngineRestartHarness Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Focal issue:** #1373 — EngineRestartHarness: JPA-backed restart simulation
**Issue group:** #1373

**Goal:** A test harness that simulates JVM restart within a `@QuarkusTest` —
clears all in-memory state via `Resettable`, re-runs startup recovery via
`StartupRecoveryParticipant`, and validates that JPA-persisted state is
sufficient to resume a case.

**Architecture:** Two new SPIs in `common-core` (`EngineLifecycleSimulator`,
`StartupRecoveryParticipant`). Implementation in `runtime-core`
(`DefaultEngineLifecycleSimulator`). Two existing beans gain `Resettable`.
Two startup observers gain `StartupRecoveryParticipant`. Test profile and
test class in `runtime/src/test`.

**Tech Stack:** Quarkus 3.39.3, CDI, JPA/Hibernate, H2 in-memory database

## Global Constraints

- Quarkus version: `3.39.3`
- Test classes must be `*Test.java`, never `*IT.java` (surefire, not failsafe)
- Inject repos by SPI interface, never concrete class
- `@ObservesAsync` is unreliable in `@QuarkusTest` — call observer methods directly
- SPIs live in `common-core` package `io.casehub.engine.common.spi`
- casehub-engine-ledger on test classpath causes silent timeouts — if transitive,
  add H2 datasource config and `NoOpLedgerEntryRepository`

---

## Batch 1: SPIs and Resettable gaps

After this batch: two new SPIs exist and compile, two beans are
Resettable-safe. No runtime behaviour change — purely additive.

### Task 1: Create `StartupRecoveryParticipant` SPI

**Files:**
- Create: `common-core/src/main/java/io/casehub/engine/common/spi/StartupRecoveryParticipant.java`

**Interfaces:**
- Produces: `StartupRecoveryParticipant { int priority(); void recover(); }`

- [ ] **Step 1: Write the SPI interface**

```java
package io.casehub.engine.common.spi;

/**
 * Recovery steps that re-run after a simulated restart. Each participant
 * declares its priority (mirroring {@code @Priority} on
 * {@code @Observes StartupEvent}) and the simulator sorts and calls
 * them in order.
 */
public interface StartupRecoveryParticipant {

  int priority();

  void recover();
}
```

- [ ] **Step 2: Verify compilation**

Run: `mvn compile -pl common-core -q`
Expected: BUILD SUCCESS

- [ ] **Step 3: Commit**

```bash
git add common-core/src/main/java/io/casehub/engine/common/spi/StartupRecoveryParticipant.java
git commit -m "feat(#1373): add StartupRecoveryParticipant SPI

Refs #1373"
```

### Task 2: Create `EngineLifecycleSimulator` SPI

**Files:**
- Create: `common-core/src/main/java/io/casehub/engine/common/spi/EngineLifecycleSimulator.java`

**Interfaces:**
- Produces: `EngineLifecycleSimulator { void simulateRestart(); }`

- [ ] **Step 1: Write the SPI interface**

```java
package io.casehub.engine.common.spi;

/**
 * Simulates engine lifecycle events for testing. {@link #simulateRestart()}
 * clears all in-memory state via {@link Resettable} and re-runs startup
 * recovery via {@link StartupRecoveryParticipant}, simulating a JVM restart
 * while the database persists.
 */
public interface EngineLifecycleSimulator {

  void simulateRestart();
}
```

- [ ] **Step 2: Verify compilation**

Run: `mvn compile -pl common-core -q`
Expected: BUILD SUCCESS

- [ ] **Step 3: Commit**

```bash
git add common-core/src/main/java/io/casehub/engine/common/spi/EngineLifecycleSimulator.java
git commit -m "feat(#1373): add EngineLifecycleSimulator SPI

Refs #1373"
```

### Task 3: Make `PendingWorkRegistry` and `CaseRecoveryStateRegistry` Resettable

**Files:**
- Modify: `runtime-core/src/main/java/io/casehub/engine/runtime/work/PendingWorkRegistry.java`
- Modify: `runtime-core/src/main/java/io/casehub/engine/runtime/recovery/CaseRecoveryStateRegistry.java`
- Create: `runtime-core/src/test/java/io/casehub/engine/runtime/work/PendingWorkRegistryResetTest.java`
- Create: `runtime-core/src/test/java/io/casehub/engine/runtime/recovery/CaseRecoveryStateRegistryResetTest.java`

**Interfaces:**
- Consumes: `Resettable` SPI from `common-core`
- Produces: both beans now implement `Resettable.reset()` clearing their maps

- [ ] **Step 1: Write failing test for `PendingWorkRegistry.reset()`**

```java
package io.casehub.engine.runtime.work;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.engine.common.spi.Resettable;
import org.junit.jupiter.api.Test;

class PendingWorkRegistryResetTest {

  @Test
  void implements_resettable() {
    var registry = new PendingWorkRegistry(key -> java.util.List.of());
    assertThat(registry).isInstanceOf(Resettable.class);
  }

  @Test
  void reset_clears_pending_futures() {
    var registry = new PendingWorkRegistry(key -> java.util.List.of());
    registry.register("key-1");
    assertThat(registry.hasPending("key-1")).isTrue();

    ((Resettable) registry).reset();

    assertThat(registry.hasPending("key-1")).isFalse();
  }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `mvn test -pl runtime-core -Dtest=PendingWorkRegistryResetTest -q`
Expected: FAIL — `PendingWorkRegistry` does not implement `Resettable`

- [ ] **Step 3: Add `Resettable` to `PendingWorkRegistry`**

Add `implements Resettable` to the class declaration and add the `reset()` method:

```java
@Override
public void reset() {
  lock.lock();
  try {
    pending.clear();
  } finally {
    lock.unlock();
  }
}
```

The class declaration becomes:
```java
public class PendingWorkRegistry implements Resettable {
```

Add import: `import io.casehub.engine.common.spi.Resettable;`

- [ ] **Step 4: Run test to verify it passes**

Run: `mvn test -pl runtime-core -Dtest=PendingWorkRegistryResetTest -q`
Expected: PASS

- [ ] **Step 5: Write failing test for `CaseRecoveryStateRegistry.reset()`**

```java
package io.casehub.engine.runtime.recovery;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.engine.common.spi.Resettable;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CaseRecoveryStateRegistryResetTest {

  @Test
  void implements_resettable() {
    assertThat(new CaseRecoveryStateRegistry()).isInstanceOf(Resettable.class);
  }

  @Test
  void reset_clears_all_states() {
    var registry = new CaseRecoveryStateRegistry();
    UUID caseId = UUID.randomUUID();
    registry.getOrCreate(caseId);
    assertThat(registry.find(caseId)).isNotNull();

    ((Resettable) registry).reset();

    assertThat(registry.find(caseId)).isNull();
  }
}
```

- [ ] **Step 6: Run test to verify it fails**

Run: `mvn test -pl runtime-core -Dtest=CaseRecoveryStateRegistryResetTest -q`
Expected: FAIL — `CaseRecoveryStateRegistry` does not implement `Resettable`

- [ ] **Step 7: Add `Resettable` to `CaseRecoveryStateRegistry`**

Add `implements Resettable` to the class declaration and the `reset()` method:

```java
@Override
public void reset() {
  states.clear();
}
```

The class declaration becomes:
```java
public class CaseRecoveryStateRegistry implements Resettable {
```

Add import: `import io.casehub.engine.common.spi.Resettable;`

- [ ] **Step 8: Run test to verify it passes**

Run: `mvn test -pl runtime-core -Dtest=CaseRecoveryStateRegistryResetTest -q`
Expected: PASS

- [ ] **Step 9: Run full runtime-core tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime-core -q`
Expected: all tests pass — adding `Resettable` is purely additive

- [ ] **Step 10: Commit**

```bash
git add runtime-core/src/main/java/io/casehub/engine/runtime/work/PendingWorkRegistry.java
git add runtime-core/src/main/java/io/casehub/engine/runtime/recovery/CaseRecoveryStateRegistry.java
git add runtime-core/src/test/java/io/casehub/engine/runtime/work/PendingWorkRegistryResetTest.java
git add runtime-core/src/test/java/io/casehub/engine/runtime/recovery/CaseRecoveryStateRegistryResetTest.java
git commit -m "feat(#1373): make PendingWorkRegistry and CaseRecoveryStateRegistry Resettable

Both beans hold mutable per-case state in ConcurrentHashMaps that must
be cleared during simulated restart. Adding Resettable ensures
EngineResetService includes them in its reset sweep.

Refs #1373"
```

---

## Batch 2: Implementation and startup recovery wiring

After this batch: `DefaultEngineLifecycleSimulator` works — calling
`simulateRestart()` clears all Resettable beans and re-runs startup
recovery in priority order. No test profile yet.

### Task 4: Implement `DefaultEngineLifecycleSimulator`

**Files:**
- Create: `runtime-core/src/main/java/io/casehub/engine/runtime/engine/DefaultEngineLifecycleSimulator.java`
- Create: `runtime-core/src/test/java/io/casehub/engine/runtime/engine/DefaultEngineLifecycleSimulatorTest.java`

**Interfaces:**
- Consumes: `EngineLifecycleSimulator` SPI, `EngineResetService`, `StartupRecoveryParticipant`
- Produces: `DefaultEngineLifecycleSimulator` — `@ApplicationScoped` bean

- [ ] **Step 1: Write failing test**

```java
package io.casehub.engine.runtime.engine;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.engine.common.spi.EngineLifecycleSimulator;
import io.casehub.engine.common.spi.Resettable;
import io.casehub.engine.common.spi.StartupRecoveryParticipant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class DefaultEngineLifecycleSimulatorTest {

  @Test
  void simulateRestart_resets_then_recovers_in_priority_order() {
    List<String> callLog = new ArrayList<>();

    Resettable r1 = () -> callLog.add("reset:a");
    Resettable r2 = () -> callLog.add("reset:b");
    var resetService = new EngineResetService(List.of(r1, r2));

    StartupRecoveryParticipant high = new StartupRecoveryParticipant() {
      @Override public int priority() { return 30; }
      @Override public void recover() { callLog.add("recover:30"); }
    };
    StartupRecoveryParticipant low = new StartupRecoveryParticipant() {
      @Override public int priority() { return 10; }
      @Override public void recover() { callLog.add("recover:10"); }
    };

    EngineLifecycleSimulator simulator =
        new DefaultEngineLifecycleSimulator(resetService, List.of(high, low));

    simulator.simulateRestart();

    assertThat(callLog).containsExactly(
        "reset:a", "reset:b",
        "recover:10", "recover:30");
  }

  @Test
  void simulateRestart_continues_on_recovery_failure() {
    List<String> callLog = new ArrayList<>();
    var resetService = new EngineResetService(List.of());

    StartupRecoveryParticipant failing = new StartupRecoveryParticipant() {
      @Override public int priority() { return 10; }
      @Override public void recover() { throw new RuntimeException("boom"); }
    };
    StartupRecoveryParticipant healthy = new StartupRecoveryParticipant() {
      @Override public int priority() { return 20; }
      @Override public void recover() { callLog.add("recover:20"); }
    };

    EngineLifecycleSimulator simulator =
        new DefaultEngineLifecycleSimulator(resetService, List.of(failing, healthy));

    simulator.simulateRestart();

    assertThat(callLog).containsExactly("recover:20");
  }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `mvn test -pl runtime-core -Dtest=DefaultEngineLifecycleSimulatorTest -q`
Expected: FAIL — class does not exist

- [ ] **Step 3: Implement `DefaultEngineLifecycleSimulator`**

```java
package io.casehub.engine.runtime.engine;

import io.casehub.engine.common.spi.EngineLifecycleSimulator;
import io.casehub.engine.common.spi.StartupRecoveryParticipant;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import java.util.Comparator;
import java.util.List;
import org.jboss.logging.Logger;

@ApplicationScoped
public class DefaultEngineLifecycleSimulator implements EngineLifecycleSimulator {

  private static final Logger LOG = Logger.getLogger(DefaultEngineLifecycleSimulator.class);

  private final EngineResetService resetService;
  private final List<StartupRecoveryParticipant> participants;

  @Inject
  public DefaultEngineLifecycleSimulator(
      EngineResetService resetService,
      Instance<StartupRecoveryParticipant> participants) {
    this.resetService = resetService;
    this.participants =
        participants.stream()
            .sorted(Comparator.comparingInt(StartupRecoveryParticipant::priority))
            .toList();
  }

  DefaultEngineLifecycleSimulator(
      EngineResetService resetService,
      List<StartupRecoveryParticipant> participants) {
    this.resetService = resetService;
    this.participants =
        participants.stream()
            .sorted(Comparator.comparingInt(StartupRecoveryParticipant::priority))
            .toList();
  }

  @Override
  public void simulateRestart() {
    LOG.info("Simulating restart — clearing in-memory state");
    resetService.reset();

    LOG.infof("Running %d recovery participants", participants.size());
    for (StartupRecoveryParticipant p : participants) {
      try {
        p.recover();
      } catch (Exception e) {
        LOG.warnf(e, "Recovery failed for %s — continuing", p.getClass().getName());
      }
    }
    LOG.info("Simulated restart complete");
  }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `mvn test -pl runtime-core -Dtest=DefaultEngineLifecycleSimulatorTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add runtime-core/src/main/java/io/casehub/engine/runtime/engine/DefaultEngineLifecycleSimulator.java
git add runtime-core/src/test/java/io/casehub/engine/runtime/engine/DefaultEngineLifecycleSimulatorTest.java
git commit -m "feat(#1373): implement DefaultEngineLifecycleSimulator

Orchestrates simulated restart: resets all Resettable beans via
EngineResetService, then re-runs StartupRecoveryParticipants in
priority order. Continues on individual recovery failure.

Refs #1373"
```

### Task 5: Wire `StartupRecoveryParticipant` into startup observers

**Files:**
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/WorkerRecoveryCoordinator.java`
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/work/PendingWorkRegistryStartup.java`

**Interfaces:**
- Consumes: `StartupRecoveryParticipant` SPI
- Produces: both observers now implement `StartupRecoveryParticipant`

- [ ] **Step 1: Add `StartupRecoveryParticipant` to `WorkerRecoveryCoordinator`**

Add `implements StartupRecoveryParticipant` to the class declaration. Add the
two interface methods that delegate to the existing `triggerRecovery()`:

```java
@Override
public int priority() {
  return 22;
}

@Override
public void recover() {
  triggerRecovery();
}
```

The class declaration becomes:
```java
public class WorkerRecoveryCoordinator implements StartupRecoveryParticipant {
```

Add import: `import io.casehub.engine.common.spi.StartupRecoveryParticipant;`

- [ ] **Step 2: Add `StartupRecoveryParticipant` to `PendingWorkRegistryStartup`**

Add `implements StartupRecoveryParticipant` to the class declaration. Add
the two interface methods:

```java
@Override
public int priority() {
  return 30;
}

@Override
public void recover() {
  registry.onStart();
}
```

The class declaration becomes:
```java
public class PendingWorkRegistryStartup implements StartupRecoveryParticipant {
```

Add import: `import io.casehub.engine.common.spi.StartupRecoveryParticipant;`

- [ ] **Step 3: Verify compilation**

Run: `mvn install -DskipTests -q`
Expected: BUILD SUCCESS

- [ ] **Step 4: Run runtime module tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -q`
Expected: all tests pass — adding an interface is additive

- [ ] **Step 5: Commit**

```bash
git add runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/WorkerRecoveryCoordinator.java
git add runtime/src/main/java/io/casehub/engine/runtime/work/PendingWorkRegistryStartup.java
git commit -m "feat(#1373): wire StartupRecoveryParticipant into startup observers

WorkerRecoveryCoordinator (priority 22) and PendingWorkRegistryStartup
(priority 30) now implement StartupRecoveryParticipant, exposing their
recovery logic through the SPI for simulated restart.

Refs #1373"
```

---

## Batch 3: Test profile, POM changes, and restart test

After this batch: a `@QuarkusTest` demonstrates a case surviving a
simulated restart with JPA-backed persistence. The harness is complete.

### Task 6: Add POM dependencies and create JPA restart test profile

**Files:**
- Modify: `runtime/pom.xml`
- Create: `runtime/src/test/java/io/casehub/engine/runtime/restart/JpaRestartTestProfile.java`
- Create: `runtime/src/test/java/io/casehub/engine/runtime/restart/H2PersistenceProducers.java`

**Interfaces:**
- Consumes: `persistence-hibernate` JPA repos, H2 datasource
- Produces: `JpaRestartTestProfile` — `QuarkusTestProfile` that enables JPA repos with H2

- [ ] **Step 1: Add `persistence-hibernate` as a test dependency to `runtime/pom.xml`**

Add inside `<dependencies>`, near the other test dependencies (after the
`casehub-engine-testing` dependency):

```xml
        <dependency>
            <groupId>io.casehub</groupId>
            <artifactId>casehub-engine-persistence-hibernate</artifactId>
            <version>${project.version}</version>
            <scope>test</scope>
        </dependency>
```

Note: `quarkus-jdbc-h2` is already a test dependency in the runtime module.

- [ ] **Step 2: Create `H2PersistenceProducers`**

The JPA repos inject `TenantContextManager` which runs PostgreSQL-specific
`SET LOCAL` SQL. For H2, we need a no-op replacement. This test bean
replaces the original `PersistenceProducers` (excluded via test profile
config).

```java
package io.casehub.engine.runtime.restart;

import io.casehub.persistence.jpa.RlsPolicySetup;
import io.casehub.persistence.jpa.TenantContextManager;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;

@ApplicationScoped
public class H2PersistenceProducers {

  @Inject EntityManager em;

  @Produces
  @ApplicationScoped
  TenantContextManager noOpTenantContextManager() {
    return new TenantContextManager(em, false) {
      @Override
      public void setTenantContext(String tenancyId) {
        // no-op: H2 does not support SET LOCAL for RLS
      }

      @Override
      public void setCrossTenantContext() {
        // no-op
      }
    };
  }

  @Produces
  @ApplicationScoped
  RlsPolicySetup noOpRlsPolicySetup() {
    return new RlsPolicySetup(null, false);
  }
}
```

- [ ] **Step 3: Create `JpaRestartTestProfile`**

```java
package io.casehub.engine.runtime.restart;

import io.quarkus.test.junit.QuarkusTestProfile;
import java.util.Map;

public class JpaRestartTestProfile implements QuarkusTestProfile {

  @Override
  public Map<String, String> getConfigOverrides() {
    return Map.of(
        "quarkus.datasource.db-kind", "h2",
        "quarkus.datasource.jdbc.url", "jdbc:h2:mem:restart-test;DB_CLOSE_DELAY=-1",
        "quarkus.hibernate-orm.database.generation", "drop-and-create",
        "quarkus.arc.exclude-types",
            "io.casehub.testing.TestCaseInstanceRepository,"
          + "io.casehub.testing.TestCaseMetaModelRepository,"
          + "io.casehub.testing.TestEventLogRepository,"
          + "io.casehub.testing.TestSubCaseGroupRepository,"
          + "io.casehub.persistence.jpa.PersistenceProducers");
  }
}
```

- [ ] **Step 4: Verify compilation**

Run: `mvn install -DskipTests -q`
Expected: BUILD SUCCESS

- [ ] **Step 5: Commit**

```bash
git add runtime/pom.xml
git add runtime/src/test/java/io/casehub/engine/runtime/restart/JpaRestartTestProfile.java
git add runtime/src/test/java/io/casehub/engine/runtime/restart/H2PersistenceProducers.java
git commit -m "feat(#1373): add JPA restart test profile with H2 backend

JpaRestartTestProfile excludes the testing module's alternative
repositories and the PostgreSQL-specific PersistenceProducers, enabling
JPA repos with an H2 in-memory database. H2PersistenceProducers provides
a no-op TenantContextManager for H2 compatibility.

Refs #1373"
```

### Task 7: Write the restart harness integration test

**Files:**
- Create: `runtime/src/test/java/io/casehub/engine/runtime/restart/EngineRestartHarnessTest.java`

**Interfaces:**
- Consumes: `EngineLifecycleSimulator.simulateRestart()`,
  `CaseHubRuntime` (start/query case), `CaseInstanceRepository` (verify persistence),
  `CaseDefinitionRegistry` (register definition)

- [ ] **Step 1: Write the restart test**

```java
package io.casehub.engine.runtime.restart;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.model.CaseStatus;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.EngineLifecycleSimulator;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(JpaRestartTestProfile.class)
class EngineRestartHarnessTest {

  @Inject EngineLifecycleSimulator simulator;
  @Inject CaseInstanceRepository repository;
  @Inject CaseInstanceCache cache;
  @Inject CaseDefinitionRegistry definitionRegistry;

  @Test
  void simulateRestart_clears_cache_but_preserves_jpa_state() {
    // Given: a case exists in both cache and JPA
    CaseInstance instance = createAndPersistCase();
    UUID caseId = instance.getUuid();
    cache.put(instance);
    assertThat(cache.get(caseId)).isNotNull();

    // When: simulate restart
    simulator.simulateRestart();

    // Then: cache is empty but JPA still has the case
    assertThat(cache.get(caseId)).isNull();
    assertThat(repository.findByUuid(caseId)).isPresent();
  }

  @Test
  void simulateRestart_preserves_case_definitions() {
    // Definitions are static and must survive restart
    int definitionCountBefore = definitionRegistry.allDefinitions().size();

    simulator.simulateRestart();

    assertThat(definitionRegistry.allDefinitions()).hasSize(definitionCountBefore);
  }

  private CaseInstance createAndPersistCase() {
    CaseInstance instance = new CaseInstance();
    instance.setUuid(UUID.randomUUID());
    instance.setState(CaseStatus.RUNNING);
    return repository.save(instance, "test-tenant");
  }
}
```

Note: This test may need adjustment based on `CaseInstance` constructor
requirements and how `CaseMetaModel` is associated. The implementer
should check `CaseInstance` construction patterns in existing tests
(e.g., `InMemoryCaseInstanceRepositoryContractTest`) and adapt. If
the test fails because JPA entity mapping requires a registered
`CaseMetaModel`, register one first.

- [ ] **Step 2: Run the test**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=EngineRestartHarnessTest -q`

Expected: PASS — cache is cleared, JPA data persists, definitions survive.

If the test fails, debug and fix. Common issues:
- Missing Hibernate entity mapping → check `persistence.xml` or entity
  annotations in `persistence-hibernate`
- H2 SQL compatibility → check if any JPA query uses PostgreSQL-specific
  syntax beyond the `TenantContextManager` (which is already no-op'd)
- Missing CDI bean → check `quarkus.arc.exclude-types` isn't too broad
- `CaseInstance` construction → check required fields

- [ ] **Step 3: Commit**

```bash
git add runtime/src/test/java/io/casehub/engine/runtime/restart/EngineRestartHarnessTest.java
git commit -m "test(#1373): add EngineRestartHarness integration test

Verifies that simulateRestart() clears the in-memory cache while
preserving JPA-persisted case state and case definitions. This is
the foundation for Phase 3 rehydration tests.

Refs #1373"
```

- [ ] **Step 4: Run full test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -q`

Expected: all tests pass — existing tests are unaffected because:
- The `persistence-hibernate` dependency is test-scoped
- `TestCaseInstanceRepository` (Alternative/Priority 1) still wins for
  all tests except those using `JpaRestartTestProfile`
- No production code changed in this task

- [ ] **Step 5: Final commit if any adjustments were made**

```bash
git add -u
git commit -m "fix(#1373): adjust restart harness test for entity mapping

Refs #1373"
```

---

## References

- `docs/specs/issue-1373-engine-restart-harness/2026-11-29-engine-restart-harness-design.md` — design spec
- `common-core/src/main/java/io/casehub/engine/common/spi/Resettable.java` — existing reset SPI
- `runtime-core/src/main/java/io/casehub/engine/runtime/engine/EngineResetService.java` — existing reset orchestrator
- `runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/WorkerRecoveryCoordinator.java:54` — startup recovery, priority 22
- `runtime/src/main/java/io/casehub/engine/runtime/work/PendingWorkRegistryStartup.java:29` — startup recovery, priority 30
- `runtime-core/src/main/java/io/casehub/engine/runtime/work/PendingWorkRegistry.java` — Resettable gap
- `runtime-core/src/main/java/io/casehub/engine/runtime/recovery/CaseRecoveryStateRegistry.java` — Resettable gap
- `persistence-hibernate/src/main/java/io/casehub/persistence/jpa/PersistenceProducers.java` — produces TenantContextManager (PostgreSQL-specific)
- GitHub #1373 — focal issue
- GitHub #1371 — parent epic
