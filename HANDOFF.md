# HANDOFF — casehub-engine

## Last Session

Completed #1393 (case rehydration) and #1394 (startup recovery). Both are marked done in the queue.

**#1393 — final batch:** Wrote 7 integration tests (`CaseRehydrationRestartTest`) that uncovered a real persistence bug — `propagationContext` and `contextSnapshot` were never written to the JPA entity in `save()`/`update()`. Fixed in both Hibernate and Spring JPA. Also fixed 6 pre-existing test failures from the previous session's loader migration (`CaseCancelSuspendResumeTest` expected `IllegalArgumentException` → now `CaseNotFoundException`; `DefaultWorkerExecutionRecoveryServiceTest` mocked `load()` → now `require()`).

**#1394 — full implementation:** Designed, planned, and implemented all 4 tasks across 3 batches. `EarlyDefinitionBootstrap` at `@Priority(15)` loads YAML definitions before recovery. `DefaultWorkerExecutionRecoveryService` rewritten with bounded per-case queries, RUNNING/WAITING state filter, and `SideEffectClassification`-based STARTED-without-outcome recovery. `WorkerRecoveryCoordinator` timeout fixed with `shutdownNow()`. `CaseRecoveryStartup` at `@Priority(160)` triggers case re-evaluation at real boot. Code review caught two bugs: hardcoded `CaseStatus.RUNNING` as `expectedOldStatus` (failed for WAITING cases), and Spring JPA `findNonTerminal()` not overridden (empty default silenced all recovery).

## Active Item

#1395 — Plan-model-durability. Not started. No branch created yet.

## Queue State

#1393 and #1394 are done on this branch, waiting to land. #1395 is active but unstarted. Next after #1395: #1398 (Durable-scheduler-DataStore-repo), #1397 (Eviction-and-queue-labels).

## Pre-existing Issues

- `persistence-hibernate` module CDI deployment failure (6 unsatisfied dependencies) — from loader/recovery migration, needs test profile exclusion updates
- `planning` module has 21 test failures — pre-existing, not from this session
- Follow-up issues #1450 (dual-path recovery) and #1451 (remaining bypass callers) are open

## References

- `docs/specs/issue-1394-startup-recovery/2026-12-14-startup-recovery-design.md` — startup recovery spec
- `specs/issue-1394-startup-recovery/plans/2026-12-14-startup-recovery.md` — implementation plan (workspace)
- `docs/specs/issue-1393-case-rehydration/2026-12-14-case-rehydration-design.md` — rehydration spec
- `runtime/src/main/java/io/casehub/engine/runtime/bootstrap/EarlyDefinitionBootstrap.java` — definition ordering fix
- `runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/DefaultWorkerExecutionRecoveryService.java` — rewritten recovery
- `runtime/src/main/java/io/casehub/engine/runtime/engine/recovery/CaseRecoveryStartup.java` — boot re-evaluation
- `docs/blog/2026-12-15-mdp01-recovery-that-actually-recovers.md` — diary entry
