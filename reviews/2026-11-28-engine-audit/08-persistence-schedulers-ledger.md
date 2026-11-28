<!-- Finding prefix: PERS. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Robustness audit: persistence, data stores, schedulers, ledger

Read-only review; nothing was run, so every finding rests on reading code (plus the db-scheduler 16.11.0 sources jar for F1). One `ide_find_references` call failed because the IDE was in dumb mode; I used `ide_search_text` for the remaining lookups.

## 1. Coverage

**Read fully**
- persistence-hibernate: all files.
- persistence-jpa-common: all entities, `TenantContextManager`, `RlsPolicySetup`; migrations V1.1.0, V1.9–V1.14 (the rest only as a truncated dump).
- persistence-spring-jpa: `SpringJpaCaseInstanceRepository`, `PersistenceAutoConfiguration` in full; every other class by diff against its Hibernate twin.
- persistence-datastore, persistence-json (except `CaseInstanceDocument`), persistence-memory: all.
- engine-support-core `persistence/memory/**` (except `DefaultTestPrincipal`), `InMemoryCaseQueueEntryStore`.
- data-api `memory/**` and `DataCollection`; data-sqlite: all.
- scheduler-quartz, scheduler-dbscheduler: all main classes.
- ledger-core, ledger, ledger-spring: all, including the generated `LedgerAutoConfiguration` and V2000.
- SPIs: `CaseInstanceRepository`, `EventLogRepository`, `PlanItemStore`, `CrossTenantPlanItemStore`, `CaseQueueEntryStore`, `DeadLetterEntryStore`, `ExecutionSnapshotStore`, `PlanVersionStore`.
- Out-of-slice, to confirm findings: `WorkerExecutionOrchestrator`, `RetryOrchestrator`, `CaseRecoveryService`, `SnapshotRecoveryStrategy`, `SchedulerService`, parts of `CaseStatusChangedHandler`, `DefaultCaseDefinitionRegistry`, `RuntimeBeans`.

**Skimmed**
- data-api records and enums; Quartz table migration V1.0.0; `InMemoryPlanVersionStore`, `InMemoryExecutionSnapshotStore`, `InMemoryDeadLetterEntryStore`.

**Not read**
- All test sources except `DbSchedulerRetryServiceTest` (only method names of the other db-scheduler tests).
- `CaseInstanceDocument`, `DefaultTestPrincipal`, `CaseQueueEntryEntity`, `TrustRoutingPreferenceRegistrar` adapters.
- External `io.casehub.pages.data.json.JsonCollectionStore` and the casehub-ledger `LedgerEntryRepository` implementation.
- `CrossTenantCaseInstanceRepository`, `CrossTenantEventLogRepository`, `CaseMetaModelRepository`, `SubCaseGroupRepository` interfaces (implementations compared directly).

## 2. Findings

### F1 — CRITICAL — CONFIRMED — db-scheduler worker retries are silently dropped
- **Where:** `/Users/mdproctor/claude/casehub/engine/scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerRetryService.java` (`reschedule`, ~line 43) and `DbSchedulerLifecycle.java` (worker task, ~line 150).
- **What:** `WorkerExecutionOrchestrator.execute` is synchronous and calls `retryHandler.handleFailure` inside the running db-scheduler task. `reschedule` then calls `scheduler.schedule()` with the same instance id (`caseId:inputDataHash`) as the executing row. In 16.11.0, `schedule()` delegates to `scheduleIfNotExists` and ignores the `false` result (`SchedulerClient.java:429-432`). The row still exists (picked=true), so nothing is scheduled, and the completion handler then deletes it.
- **Scenario:** A worker throws once under a retry policy with attempts remaining. The log says "Retry scheduled", no retry ever runs, and no exhaustion event fires because exhaustion is only evaluated on a later failure. The plan item or case hangs.
- **Fix:** Use a fresh instance id per attempt (as `rescheduleIfCron` already does), or reschedule the current execution via a custom `FailureHandler`/`CompletionHandler`. Add a retry test against a real `Scheduler`; `DbSchedulerRetryServiceTest` mocks it.

### F2 — HIGH — CONFIRMED — `unfault()` after restart wipes labels, types, exchange headers and the pending action gate
- **Where:** `/Users/mdproctor/claude/casehub/engine/persistence-hibernate/src/main/java/io/casehub/persistence/jpa/JpaCrossTenantCaseInstanceRepository.java:75-100`; `JpaCaseInstanceRepository.update` :86-108; Spring twins; caller `runtime-core/.../recovery/CaseRecoveryService.java:85,106`.
- **What:** The cross-tenant `fromEntity` maps only state, parent ids, waitingForWorkId, createdAt, meta and (Hibernate only) contextSnapshot. `update()` then unconditionally writes labels, types, exchangeHeaders and pendingActionGate from that partial object.
- **Scenario:** After a restart the cache is cold; an admin unfaults a FAULTED case. Its labels and types are deleted, headers nulled and gate nulled in the database. Queue membership derived from labels disappears and a pending approval is orphaned.
- **Fix:** Share one complete entity-to-model mapper across all four repositories.

### F3 — HIGH — CONFIRMED — `DataStoreCaseInstanceRepository` discards events and loses fields
- **Where:** `/Users/mdproctor/claude/casehub/engine/persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/DataStoreCaseInstanceRepository.java:83-86,50-56,120-153`; `CaseInstanceMapper.java`.
- **What:**
  - `updateStateAndAppendEvent` calls `update()` and never appends the `EventLog`. Status-change, waiting, timeout and sub-case events passed through this method are lost.
  - It never calls `CaseContextRecoveryStrategy.onContextChanged`, so `contextSnapshot` is never refreshed.
  - The mapper omits `pendingActionGate` and `id`. `id` comes from an in-process `AtomicLong` that restarts at 1 and is null on read.
  - `fromRecord` builds a stub `CaseMetaModel` (no id, definition or dsl) with no registry lookup, unlike the JSON cache.
  - The free-text filter runs after paging, so pages come back short (sibling of #1348).
- **Scenario:** With this module, a case reaching COMPLETED leaves no CASE_COMPLETED row; replay-based recovery and retry counting see an incomplete history.
- **Fix:** Take `EventLogRepository` and the recovery strategy as constructor dependencies and do both writes; map every field; resolve meta via the registry.
- **Related gap:** `PersistenceDataStoreBeans` defaults `DataStore` to `InMemoryDataStore`, so the module is silently non-durable unless the app supplies its own.

### F4 — HIGH — CONFIRMED on the persistence side — context snapshot is only written on status transitions
- **Where:** `JpaCaseInstanceRepository.java:144-147` and `SpringJpaCaseInstanceRepository.java:143-147`. These and `InMemoryCaseInstanceRepository.save` are the only `onContextChanged` callers (searched).
- **What:** `SnapshotRecoveryStrategy.recover` returns the stored snapshot whenever it is non-null and only falls back to event-log replay when it is null. Context changes between transitions are never snapshotted.
- **Scenario:** A RUNNING case completes several workers and the node crashes. Recovery restores the context as of the last status change; those workers' outputs are gone and bindings re-fire or stall.
- **Unverified:** Whether another slice replays later events on top of the snapshot. `SnapshotRecoveryStrategy` itself does not.
- **Fix:** Persist the snapshot wherever context mutations are committed, or replay events newer than the snapshot.

### F5 — HIGH — CONFIRMED (race); outcome depends on the external ledger schema — ledger sequence race, capture-time ordering, lost entries
- **Where:** `/Users/mdproctor/claude/casehub/engine/ledger-core/src/main/java/io/casehub/ledger/service/CaseLedgerEventCapture.java:43-67`; `WorkerDecisionEventCapture.java:54-95`.
- **What:**
  - Sequence is `findLatestBySubjectId + 1`, computed in independent async observers. Two near-simultaneous events for a case (worker decision plus lifecycle event) read the same latest value.
  - `occurredAt` and the sequence are assigned at capture time, not event time. Async delivery order is arbitrary, so the ledger can record "completed" before "started".
  - A failed capture is logged at best and never retried. The `e -> lifecycleEvents.fireAsync(e)` consumer at `RuntimeBeans.java:1306` does not even log.
- **Scenario:** A worker completes. Either two entries share a sequence number, or one hits a unique violation and is dropped. Both break a tamper-evident chain.
- **Fix:** Serialise per case (per-subject lock or DB sequence), carry an event timestamp in `CaseLifecycleEvent`, and retry or outbox failed captures.

### F6 — HIGH — CONFIRMED — Spring JPA parity holes
- **Dead letters are in-memory.** There is no `SpringJpaDeadLetterEntryStore`; `resilience-spring/.../ResilienceManualConfig.java:35-37` falls back to `InMemoryDeadLetterEntryStore`. Dead letters vanish on restart even with spring-jpa.
- **`update()` skips contextSnapshot.** `SpringJpaCaseInstanceRepository.update` (:88-109) does not write it; Hibernate does at :106.
- **Cross-tenant read skips contextSnapshot.** `SpringJpaCrossTenantCaseInstanceRepository.fromEntity` omits `setContextSnapshot`, so cross-tenant reads in Spring return no snapshot (also `unfault`'s cache-miss path, F2).
- **`since` is ignored.** `SpringJpaEventLogRepository.query/count` ignore `EventLogQuery.since()`; Hibernate applies it. `InMemoryEventLogRepository` also ignores it and pages without ordering.
- **Fix:** Move repository bodies into shared framework-neutral classes in persistence-jpa-common so they cannot drift.

### F7 — HIGH — SUSPECTED — RLS breaks shared definitions and covers only 5 tables
- **Where:** `/Users/mdproctor/claude/casehub/engine/persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/RlsPolicySetup.java:29-30`; `JpaCaseInstanceRepository.java:116,171,188,205`.
- **What:**
  - `case_meta_model` is under RLS, but `DefaultCaseDefinitionRegistry` caches one meta row per definition key regardless of tenant. All case-instance reads use `JOIN FETCH ci.caseMetaModel`, an inner join.
  - `plan_version`, `execution_snapshot`, `case_queue_entry`, `dead_letter_entry`, `case_instance_label`, `case_instance_type` and `subcase_group_children` have no RLS.
- **Scenario:** With `casehub.rls.enabled=true`, tenant A registers a definition and tenant B starts a case from it. B's `findByUuid` returns empty because RLS hides A's meta row.
- **Unverified:** Not executed; I did not check whether a two-tenant RLS test exists.
- **Fix:** Exempt or system-scope definitions under RLS, and extend the table list.

### F8 — MEDIUM — CONFIRMED — tenant scoping missing on JPA write paths
- `JpaPlanItemStore.updateStatus` (`JpaPlanItemStore.java:~53-70`, and the Spring twin): `UPDATE ... WHERE planItemId = :planItemId` with no tenancy predicate. With RLS off (the default) any tenant id updates any plan item. The in-memory store ignores it too.
- `JpaDeadLetterEntryStore.toEntity` hard-codes `entity.tenancyId = "default"`, and every read is cross-tenant. The DLQ, including `inputContext` payloads, is not tenant-partitioned.
- `JpaCaseQueueEntryStore.claimIfPending/delete/deleteByCaseId/findById` take no tenancy and set no tenant context. `upsertByCaseAndView` overwrites `tenancyId` on an existing row.
- `TenantContextManager.setCrossTenantContext` uses `SET LOCAL ROLE`, which stays elevated for the rest of any joined outer transaction.
- In-memory `SubCaseGroup`, `PlanVersion` and `ExecutionSnapshot` stores ignore tenancy entirely, so tests cannot catch tenant bugs.

### F9 — MEDIUM — CONFIRMED — `PlanItemEntity` drops fields the in-memory store keeps
- **Where:** `persistence-hibernate/.../JpaPlanItemStore.java` `toRecord`; `PlanItemEntity`.
- **What:** `planItemType` always reads back as `PRIMITIVE` and `repeatable` as `false`. `planningStrategy`, `completionSemantics`, `dispatchMode`, `parentCompoundId` and `variantId` read back null.
- **Scenario:** Compound structure is unrecoverable after restart.
- **Related:** `save` is a plain insert (unique violation on re-save; in-memory upserts). `description`, `executor_description` and `output_mapping_expression` are capped at 1000 characters; a longer value will fail the insert.

### F10 — MEDIUM — SUSPECTED — check-then-insert races
- `JpaSubCaseGroupRepository.getOrCreate`: select then persist against a unique `(parent_case_id, group_id)`. The in-memory version uses `computeIfAbsent`. The loser gets a constraint violation instead of the existing group.
- `JpaCaseQueueEntryStore.upsertByCaseAndView`: same shape against `uq_cqe_case_view`.
- `JpaExecutionSnapshotStore.findOrCreate`: same shape on the primary key. The entity has no `@DynamicUpdate` or `@Version`, so concurrent `storeDagPlan` and `storeDagResult` can overwrite each other's column.
- `DefaultCaseDefinitionRegistry` `findByKey` then `save`: two nodes starting together collide. A null namespace never matches `m.namespace = :ns` and PostgreSQL's unique constraint ignores NULLs, so a duplicate row is inserted on every startup.
- `incrementCompleted/incrementRejected` call `em.clear()`, which detaches everything in a joined outer transaction.
- **Unverified:** Whether the engine actually issues these calls concurrently.

### F11 — MEDIUM — CONFIRMED by reading (SQLite semantics from memory, not executed) — `SqliteTypedDataCollection` filter bugs (siblings of #1349)
- **Where:** `/Users/mdproctor/claude/casehub/engine/data-sqlite/src/main/java/io/casehub/data/sqlite/SqliteTypedDataCollection.java:126-162`.
- **What:**
  - `EXISTS` and `IN` hit `default -> {}`, leaving a bare `AND json_extract(data,'$.f')` truthiness test. `EXISTS` on a non-numeric string is false; `IN` ignores its list.
  - Every value is bound as `toString()`. Against a JSON number or boolean, `EQ` never matches and `GT`/`LT` are constant, since SQLite orders INTEGER below TEXT with no affinity. The in-memory store compares `asText()` and matches.
  - `CONTAINS` uses unescaped `LIKE`, case-insensitive; in-memory is case-sensitive.
  - Sort is native in typed, lexicographic in document and in-memory.
- **Fix:** Bind typed values, implement `IS NOT NULL` and `IN (?,…)`, and throw on unsupported operators.

### F12 — MEDIUM — SUSPECTED — in-memory SQLite store loses everything when Hikari recycles the connection
- **Where:** `/Users/mdproctor/claude/casehub/engine/data-sqlite/src/main/java/io/casehub/data/sqlite/SqliteDataStoreFactory.java:27-43`.
- **What:** `jdbc:sqlite::memory:` with pool size 1 and default `maxLifetime` (30 minutes). Each new connection is a fresh empty database, so the pool's replacement connection has no `data_records` table.
- **Mitigating:** No production caller in this repo (only the factory itself).
- **Fix:** `setMaxLifetime(0)`, or a shared-cache URI.
- **Related:** There is no file-backed typed factory (`createTyped(path)`). Insert on a duplicate id throws in SQLite but overwrites in memory. `InMemoryDataCollection.update` is non-atomic.

### F13 — MEDIUM — CONFIRMED — pending worker and retry jobs are never cancelled at case end
- **Where:** `runtime-core/.../scheduler/SchedulerService.java:185-188` cancels group `case-<uuid>`. Worker jobs use group `<uuid>` (`QuartzWorkerSchedulerService.java:~34`) or instance id `<uuid>:hash` (`DbSchedulerWorkerExecutionManager`).
- **What:** Neither scheduler's `cancelGroup` matches worker jobs, and `WorkerExecutionOrchestrator.executeWorker` has no terminal-state guard.
- **Scenario:** A worker fails with 60-second backoff and the case is cancelled. The retry still fires and runs the worker with its side effects against a dead case.
- **Fix:** Cancel both groups on terminal state, and guard in the orchestrator.

### F14 — MEDIUM — CONFIRMED — db-scheduler cron and re-schedule semantics diverge from Quartz
- **Where:** `DbSchedulerLifecycle.rescheduleIfCron`; `DbSchedulerJobScheduler.schedule/cancel/exists`.
- **What:**
  - After the first cron fire the instance id becomes `group:name#<epoch>`. `cancel(jobId)` and `exists(jobId)` look for the bare id and no longer find it.
  - `schedule()` on an existing id is a silent no-op, whereas Quartz replaces. A re-registered timer keeps its old time; re-registering a live cron creates a second parallel chain.
  - If `cancelGroup` runs while a cron task is executing, the cancel is swallowed and the task then schedules its successor. `rescheduleIfCron` has no case-state check, so the chain keeps firing for the dead case.

### F15 — MEDIUM — CONFIRMED — db-scheduler is never durable; failure semantics differ per backend
- **Where:** `DbSchedulerLifecycle.createDataSource` (`jdbc:h2:mem:dbscheduler`, hard-coded, no config hook).
- **What:**
  - All SLA timers, delayed triggers, cron chains and pending retries are lost on restart. Only worker executions are recoverable, via the event log.
  - `OneTimeTask` default `OnFailureRetryLater(5m)` retries a throwing trigger or SLA task every five minutes without limit.
  - The Quartz jobs wrap failures in `JobExecutionException` with no refire, so a one-shot SLA or delay timer that fails once is gone.
  - Quartz ships `quarkus.quartz.clustered=false` in `persistence-hibernate/.../META-INF/microprofile-config.properties` with a JDBC store, so two nodes on one database will double-fire unless overridden.
- **Related:** `QuartzWorkerExecutionJob` constructs `WorkerTaskData` with a null bindingName and signalId, ignoring the values `QuartzRetryService` stored in the job data map. It is harmless today because the orchestrator re-derives both from the event log.

### F16 — MEDIUM — SUSPECTED — `@Transactional` on producer-created POJOs is not applied in Quarkus
- **Where:** `ledger/.../LedgerBeans.java`. `CaseLedgerEventCapture`, `WorkerDecisionEventCapture` and `CaseLedgerEntryRepository` are returned from `@Produces` methods via `new`, with no `InterceptionProxy` anywhere in main sources.
- **What:** CDI does not intercept producer-returned objects, so the sequence read and the save are not one transaction, widening F5. `CaseLedgerEntryRepository` queries run with no transaction and will fail off a request thread. `TrustSignalProvider.doEvaluate`'s `REQUIRES_NEW` is also a self-invocation.
- **Unverified:** Runtime behaviour; relies on the CDI/ArC rule, not a test.
- **Fix:** Put the annotation on the adapter beans, or use `QuarkusTransaction`/`InterceptionProxy`.

### F17 — MEDIUM — SUSPECTED — Spring ledger wiring gaps
- No `@EnableAsync` anywhere in main sources, so the `@Async @EventListener` adapters run synchronously in the publisher thread and a ledger failure propagates into engine handlers.
- No `@EntityScan` for `io.casehub.ledger.model`.
- V2000 lives only in the Quarkus `ledger` jar, which ledger-spring depends on at `provided` scope, so the tables are not created.
- ledger-spring has no test directory.

### F18 — MEDIUM — SUSPECTED — `PendingActionGateMapper` loses gates on (de)serialisation trouble
- **Where:** `persistence-hibernate/.../PendingActionGateMapper.java` (and the Spring copy).
- **What:**
  - `toJson` catches `JsonProcessingException` and returns null, so the gate is persisted as absent.
  - `MAPPER.valueToTree` throws `IllegalArgumentException`, which is not caught. The mapper is a bare `ObjectMapper` with no JavaTimeModule, so a `deferredOutput` containing `Instant` or `LocalDate` makes `update()` throw.
  - `fromJson` returns null on any error.
  - A null `idempotency` or `workerId` round-trips as the string `"null"`.

### F19 — MEDIUM — CONFIRMED — no optimistic locking; `updateStateAndAppendEvent` persists a subset
- No entity has `@Version`; `CaseInstance.version` is unmapped in JPA. A second node, or any non-shared instance, gets last-writer-wins on state.
- JPA `updateStateAndAppendEvent` does not write labels, types or exchangeHeaders; in-memory stores the whole object. Headers merged in `WorkflowExecutionCompletedHandler:941` reach the database only if some later `update()` happens.
- The in-memory repositories hold live references, so no test using them can detect a field that was never persisted.

### F20 — LOW — CONFIRMED — query and paging divergences
- JPA `CaseInstance` and `CaseMetaModel` `query()` page with no `ORDER BY`. `EventLog.query` orders by `timestamp` only, with no `seq` tie-break.
- JPA free-text uses case-sensitive `LIKE` with unescaped `%` and `_`; in-memory lower-cases.
- "Not found" on `update` differs: `NoResultException` (JPA), `IllegalStateException` (memory), `RecordNotFoundException` (DataStore).
- `InMemoryExecutionSnapshotStore` evicts after 60 idle minutes; JPA never does. A case waiting more than an hour on a human task loses its DAG snapshots in memory mode.

### F21 — LOW — CONFIRMED — active-work accounting differs per backend
- Quartz `getActiveWorkCount/getActiveCaseIds` scan every job in the scheduler per call, with one lookup per job on a JDBC store.
- db-scheduler counts only currently executing tasks, in a `Set<caseId>`. Two tasks for the same worker and case count as one, and the first to finish clears the entry.

## 3. Gaps

**Unimplemented or stubbed**
- `QuartzWorkerExecutionManager.scheduleScheduledTrigger`, `scheduleConditionalTrigger`, `cancelScheduledTrigger`, `cancelAllScheduledTriggers` are documented "planned, unwired".
- `QuartzWorkerExecutionJobListener` is a registered no-op with dead `createEventLog/persistEventLog` helpers.
- `JsonCollectionCaseInstanceCache`:
  - The `toDocument` argument list has no waitingForWorkId, pendingActionGate or exchangeHeaders.
  - `fromDocument` never rebuilds `caseContext` from `contextSnapshot`.
  - Tenant comes from the ambient `CurrentPrincipal`, so background threads may look in the wrong tenant.
  - `put` is a non-atomic get-then-create/update.
- CLAUDE.md says the ledger ships V2000/V2001 and that there is no Flyway. Only V2000 exists, and persistence-hibernate actually ships Flyway, `db/migration/V1.*` and `schema-management.strategy=validate`.

**Missing tests for critical paths**
- db-scheduler retry through a real `Scheduler` (F1).
- The four db-scheduler `JobScheduler` behaviours in F14: cancel/exists after a cron fire, duplicate schedule, the cancel-during-execution race and re-registration.
- Any ledger-spring test at all.

**Not checked for tests** (test sources were not read):
- JPA `unfault` with a cold cache (F2).
- Spring versus Hibernate repository parity.
- RLS with two tenants sharing one definition.
- Concurrent `getOrCreate`/upsert.
- Concurrent ledger capture for one case.
- SqliteTyped `EXISTS`/`IN` and numeric filters.

## 4. Checked and fine

- **Quartz retry from inside the running job:** `rescheduleJob` on the executing trigger is safe; both RAM and JDBC stores re-check `nextFireTime` before deleting it.
- **Quartz misfire defaults:** one-shot and cron triggers fire once on restart with a JDBC store.
- **`SqliteDocumentDataCollection.update` leaving autoCommit off:** Hikari resets connection state on return, and pool size 1 serialises the read-modify-write.
- **SQLite injection:** field names are whitelisted by regex and values are bound parameters.
- **`TenantContextManager` SQL concatenation:** rejects `'` and `\`; safe under `standard_conforming_strings`.
- **Sub-case counters:** `incrementCompleted/incrementRejected/markPolicyTriggered` are atomic UPDATE/CAS, so threshold detection is race-safe. `registerChild` inserts single collection rows with no lost update.
- **`claimIfPending`:** correctly uses `PESSIMISTIC_WRITE`.
- **V2000 versus ledger entities:** all columns match `CaseLedgerEntry` and `WorkerDecisionEntry`.
- **JPA tenant filters:** every JPA CaseInstance, EventLog, SubCaseGroup, PlanVersion and ExecutionSnapshot query carries an explicit `tenancyId` predicate, apart from the cases in F8.
- **`cancelAllTriggers`:** called on every terminal transition, and matches cron `#`-suffixed ids via `LIKE`.