# Work Notes — #1398 Durable Scheduler and DataStore Repo

## Session 2026-12-16 / 2026-12-17

**Status:** Done on branch `issue-1398-durable-scheduler-datastore`. Not yet landed.

### What was completed

All items from the issue:

1. **PendingActionGateMapper extraction** — moved to `common-core` as a public class with `java.util.logging`. JPA and Spring copies delegate.

2. **DataStoreEventLogRepository** — full `EventLogRepository` + `CrossTenantEventLogRepository` implementation backed by DataStore. EventLogSchema, EventLogMapper. Synthetic system tenant pattern. Startup counter init from max(id/seq).

3. **CaseInstanceMapper** — maps all fields: pendingActionGate, propagationContext, reachedGoalNames, id, tenancyId, full CaseMetaModel. Removed user-data version field (D9: _version authoritative).

4. **DataStoreCaseInstanceRepository** — implements CrossTenantCaseInstanceRepository. Event appending. Context snapshot refresh. Optimistic locking via _version. findNonTerminal. Startup ID init. PersistenceDataStoreBeans updated with concrete return types (C1 fix).

5. **Configurable db-scheduler datasource** — `casehub.scheduler.dbscheduler.datasource-name` config property. CDI lookup or H2 fallback. createSchema only on H2 path.

6. **Quartz clustered guard** — startup WARN when clustered=false with jdbc-cmt.

### Test coverage

52 tests across 5 test classes, all passing:
- DataStoreEventLogRepositoryTest (16)
- DataStoreCaseInstanceRepositoryTest (10)
- DataStoreCaseInstanceRepositoryContractTest (9)
- DataStoreCrossTenantCaseInstanceRepositoryContractTest (3)
- CaseInstanceMapperTest (14)

### What's next

Queue has #1397 (Eviction and queue labels, M/Med) as the next active item — not yet started. Separate topic (cache eviction, queue label narrowing).

### Related issues filed during design review

- #1457 — Quartz multi-node clustering (separate from restart-survival)
- #1458 — reachedGoalNames not persisted in JPA backend
- #1459 — CaseInstance.deepCopy() does not copy reachedGoalNames
- #1460 — v2: pendingActionGate JPA persistence and resolution handler obligation

### Code review notes (not filed as issues)

- I1: InMemoryDataStore doesn't enforce optimistic locking — version set/increment is tested, enforcement is backend-dependent
- I3: DbSchedulerDatasource named path test needs CDI container — annotation existence verified via reflection
- M1: findSchedulingEvents could push event type filter to DataStore query (performance, not correctness)
