## D1: Harness architecture — SPI in common-core, impl in runtime-core

**Choice:** Approach A — SPI interfaces in `common-core`, implementation in `runtime-core`, test profile in `runtime`
**Alternatives:**
- Test-only bean (no production SPI) — simpler but tightly coupled to concrete observers, not behind SPIs
- Extend Resettable with `recover()` — reuses existing SPI but conflates reset semantics with restart recovery
**Rationale:** Two focused SPIs (`EngineLifecycleSimulator` for the harness API, `StartupRecoveryParticipant` for recovery steps) keep concerns clean. Resettable stays what it is (clearing state). Recovery is a separate concern. No concrete class coupling.
**Trade-offs:** More interfaces to maintain; startup observers need to implement a second interface alongside `@Observes StartupEvent`
**Sources:** `Resettable.java`, `EngineResetService.java`, `WorkerRecoveryCoordinator.java`, issue #1373
**Exploration:** quick
**Status:** captured

## D2: Module placement

**Choice:** runtime test sources (`runtime/src/test`)
**Alternatives:**
- New test-harness module — more upfront structure, immediately reusable by other modules, but premature
- engine-support-core test sources — lacks access to runtime CDI beans, would need dependency cycle
**Rationale:** Integration tests already boot the full CDI container here. Phase 3 tests can go here too or extract to test-jar later when needed.
**Trade-offs:** Not immediately reusable by other module tests without extraction
**Sources:** existing test structure in `runtime/src/test`
**Exploration:** quick
**Status:** captured

## D3: Database backend

**Choice:** H2 in-memory
**Alternatives:**
- Testcontainers PostgreSQL — production-faithful dialect, slower startup
- DevServices H2 — similar to H2 but managed by Quarkus
**Rationale:** Fast, no external deps. H2 stays alive in the same JVM while CDI bean state is cleared — exactly the restart simulation needed. Dialect differences won't matter since this tests rehydration logic, not SQL.
**Trade-offs:** Won't catch Postgres-specific SQL issues in JPA repos
**Sources:** persistence-hibernate module, Quarkus H2 support
**Exploration:** quick
**Status:** captured

## D4: StartupRecoveryParticipant SPI shape

**Choice:** Priority method — `int priority(); void recover();` mirroring the existing `@Priority` on `@Observes StartupEvent`
**Alternatives:**
- Ordered list via CDI — no priority method, relies on CDI ordering (less explicit, harder to reason about)
- No SPI / direct calls — simulator directly injects each recovery bean (simpler but tightly coupled)
**Rationale:** Each observer already has a well-defined priority (10, 22, 30, etc.). Exposing it via the SPI lets the simulator sort and call in order. Each startup observer implements both `@Observes StartupEvent` (for real startup) AND `StartupRecoveryParticipant` (for simulated restart). Same logic, two entry points.
**Trade-offs:** Observers implement a second interface; priority values must stay in sync with `@Priority` annotations
**Sources:** `WorkerRecoveryCoordinator.java` (priority 22), `PendingWorkRegistryStartup.java` (priority 30), `DefaultCaseDefinitionRegistry.java` (priority 10)
**Exploration:** quick
**Status:** captured
