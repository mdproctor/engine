# Durable Scheduler and DataStore Repo Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1398-durable-scheduler-datastore/2026-12-16-durable-scheduler-datastore-design.md`
**Focal issue:** #1398 — Durable scheduler and DataStore repo
**Issue group:** #1398

**Goal:** Make the persistence-datastore module a production-grade, self-contained
persistence option (CaseInstance + EventLog) and make the db-scheduler datasource
configurable for durable scheduling.

**Architecture:** Fix DataStoreCaseInstanceRepository to actually append events
and refresh snapshots. Create DataStoreEventLogRepository for self-contained event
persistence. All DataStore data lives under a synthetic system tenant; real tenant
isolation is a data-level filter. Db-scheduler gets a config property to name a
Quarkus datasource; H2 fallback is preserved.

**Tech Stack:** Java 21, Quarkus 3.39.3, DataStore SPI (data-api), db-scheduler,
Quartz

## Global Constraints

- Inject repos by SPI interface, never concrete class
- Test classes must be `*Test.java`, never `*IT.java`
- All DataCollection calls use `SYSTEM_CTX = new DataContext("__engine__", "engine")`
- Tenant-scoped methods add `Filter("tenancyId", EQ, tenancyId)` to queries
- Cross-tenant methods omit the tenancyId filter
- `PendingActionGateMapper` goes in `common-core` (public), replaces package-private copies in `persistence-jpa-common` and `persistence-spring-jpa`
- Use `java.util.logging.Logger` in common-core (framework-agnostic), not JBoss Logger

---

## Batch 1: Foundation — PendingActionGateMapper extraction + EventLog schema and mapper

### Task 1: Extract PendingActionGateMapper to common-core

**Files:**
- Create: `common-core/src/main/java/io/casehub/engine/common/internal/model/PendingActionGateMapper.java`
- Modify: `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PendingActionGateMapper.java` — replace body with delegation to common-core
- Modify: `persistence-spring-jpa/src/main/java/io/casehub/persistence/spring/PendingActionGateMapper.java` — replace body with delegation to common-core
- Test: `common-core/src/test/java/io/casehub/engine/common/internal/model/PendingActionGateMapperTest.java`

**Interfaces:**
- Consumes: `PendingActionGate` record (common-core), `PlannedAction` (worker-api) — both already dependencies of common-core
- Produces: `PendingActionGateMapper.toJson(PendingActionGate): String`, `PendingActionGateMapper.fromJson(String): PendingActionGate` — used by Task 3 (CaseInstanceMapper)

- [ ] **Step 1: Write failing tests for PendingActionGateMapper**

Create `common-core/src/test/java/io/casehub/engine/common/internal/model/PendingActionGateMapperTest.java`. Test round-trip serialization: construct a `PendingActionGate` with all fields populated, call `toJson`, call `fromJson`, assert all fields match. Test null input returns null. Test malformed JSON returns null (not exception). Copy the test logic from `persistence-hibernate/src/test/java/io/casehub/persistence/jpa/PendingActionGateMapperTest.java` — adapt package and imports.

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=PendingActionGateMapperTest -q`
Expected: compilation failure — class doesn't exist yet.

- [ ] **Step 3: Create PendingActionGateMapper in common-core**

Create `common-core/src/main/java/io/casehub/engine/common/internal/model/PendingActionGateMapper.java`. Copy the logic from `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PendingActionGateMapper.java`. Changes from the original:
- Make `public final class` (not package-private)
- Replace `org.jboss.logging.Logger` with `java.util.logging.Logger`
- Replace `LOG.warnf(...)` with `LOG.warning(String.format(...))`
- Package: `io.casehub.engine.common.internal.model`

- [ ] **Step 4: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=PendingActionGateMapperTest -q`
Expected: PASS

- [ ] **Step 5: Update JPA copies to delegate to common-core**

In `persistence-jpa-common/.../PendingActionGateMapper.java`: replace the method bodies of `toJson` and `fromJson` with one-line delegations to `io.casehub.engine.common.internal.model.PendingActionGateMapper.toJson()` and `.fromJson()`. Keep the class package-private — existing callers within the package aren't affected.

Do the same in `persistence-spring-jpa/.../PendingActionGateMapper.java`.

- [ ] **Step 6: Run full build to verify no regressions**

Run: `mvn install -DskipTests -q`
Expected: BUILD SUCCESS

- [ ] **Step 7: Commit**

```
git add common-core/src/main/java/io/casehub/engine/common/internal/model/PendingActionGateMapper.java \
       common-core/src/test/java/io/casehub/engine/common/internal/model/PendingActionGateMapperTest.java \
       persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PendingActionGateMapper.java \
       persistence-spring-jpa/src/main/java/io/casehub/persistence/spring/PendingActionGateMapper.java
git commit -m "refactor(#1398): extract PendingActionGateMapper to common-core"
```

### Task 2: Create EventLogSchema, EventLogMapper, and DataStoreEventLogRepository

**Files:**
- Create: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/EventLogSchema.java`
- Create: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/EventLogMapper.java`
- Create: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/DataStoreEventLogRepository.java`
- Test: `persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/DataStoreEventLogRepositoryTest.java`

**Interfaces:**
- Consumes: `DataStore`, `DataCollection`, `DataContext`, `Query`, `Filter`, `FilterOp`, `SortField` (data-api); `EventLog` (common-core); `CaseHubEventType`, `EventStreamType` (common-core enums)
- Produces: `DataStoreEventLogRepository` implementing `EventLogRepository` and `CrossTenantEventLogRepository` — used by Task 3 (PersistenceDataStoreBeans wiring) and Task 4 (DataStoreCaseInstanceRepository)

- [ ] **Step 1: Create EventLogSchema**

Create `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/EventLogSchema.java`:
```java
public final class EventLogSchema {
    public static final String COLLECTION = "event_logs";
    private EventLogSchema() {}
    public static CollectionDescriptor descriptor() {
        // Fields: id (LONG), seq (LONG), caseId (STRING), eventType (STRING),
        // streamType (STRING), workerId (STRING), timestamp (STRING),
        // tenancyId (STRING)
        // Indexes: idx_case_id on caseId, idx_worker_id on workerId,
        //          idx_id on id, idx_seq on seq, idx_tenancy on tenancyId
        // StorageHint: HYBRID
    }
}
```
Follow the pattern from `CaseInstanceSchema.java` exactly.

- [ ] **Step 2: Create EventLogMapper**

Create `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/EventLogMapper.java`:
```java
public final class EventLogMapper {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private EventLogMapper() {}
    public static ObjectNode toRecord(EventLog eventLog) { ... }
    public static EventLog fromRecord(ObjectNode node) { ... }
}
```
Map all `EventLog` fields: `id`, `seq`, `caseId` (as UUID string), `eventType` (enum name), `streamType` (enum name), `workerId`, `timestamp` (ISO-8601 string), `payload` (JsonNode), `metadata` (JsonNode), `tenancyId`. Handle null payload/metadata.

- [ ] **Step 3: Create DataStoreEventLogRepository**

Create `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/DataStoreEventLogRepository.java`:
```java
public class DataStoreEventLogRepository implements EventLogRepository, CrossTenantEventLogRepository {
    private static final DataContext SYSTEM_CTX = new DataContext("__engine__", "engine");
    private final DataCollection collection;
    private final AtomicLong idSeq;
    private final AtomicLong seqCounter;

    public DataStoreEventLogRepository(DataStore dataStore) {
        dataStore.register(EventLogSchema.descriptor());
        this.collection = dataStore.collection(EventLogSchema.COLLECTION);
        // Initialize counters from max(id) and max(seq) queries
        this.idSeq = new AtomicLong(initCounter("id"));
        this.seqCounter = new AtomicLong(initCounter("seq"));
    }
}
```

Implement all `EventLogRepository` methods (tenant-scoped with `Filter("tenancyId", EQ, tenancyId)`):
- `append(EventLog, String)` — assign id/seq from counters, set tenancyId on EventLog, insert via SYSTEM_CTX
- `appendAndReturnId(EventLog, String)` — same as append, return id
- `findById(Long, String)` — query by id + tenancyId filter
- `findSchedulingEvents(UUID, String, Instant, String)` — caseId + workerId + tenancyId filters, optional timestamp GT filter
- `findByCaseAndTypes(UUID, Collection<CaseHubEventType>, String)` — caseId + IN(types) + tenancyId
- `findByCaseAndWorkerAndType(UUID, String, CaseHubEventType, String)` — compound filter
- `deleteByCaseAndWorkerAndType(UUID, String, CaseHubEventType, String)` — query matching, delete each
- `findByWorkerAndType(String, CaseHubEventType, String)` — workerId + type + tenancyId
- `findByCaseWithFilters(UUID, Collection<CaseHubEventType>, Collection<EventStreamType>, String)` — compound filter
- `query(EventLogQuery, String)` — translate to DataStore Query with sort by timestamp+seq
- `count(EventLogQuery, String)` — same filters, return count

Implement all `CrossTenantEventLogRepository` methods (no tenancyId filter, same SYSTEM_CTX):
- `findByTypes(Collection<CaseHubEventType>)` — IN(types), no tenancyId
- `findByCaseAndTypes(UUID, Collection<CaseHubEventType>)` — caseId + IN(types), no tenancyId
- `findSubmittedWorkWithoutCompletion()` — query WORKER_EXECUTION_STARTED, query WORKER_EXECUTION_COMPLETED, set difference on workerId
- `findById(Long)` — by id, no tenancyId
- `findByCaseAndWorkerAndType(UUID, String, CaseHubEventType)` — no tenancyId
- `findByWorkerAndTypeAcrossTenants(String, CaseHubEventType)` — no tenancyId

- [ ] **Step 4: Write tests for DataStoreEventLogRepository**

Create `persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/DataStoreEventLogRepositoryTest.java`. Use `InMemoryDataStore` as the backing store. Tests:
- `append_and_findById_roundTrip` — append event, find by id, assert all fields match
- `appendAndReturnId_returnsAssignedId` — verify returned id matches the event's id
- `findByCaseAndTypes_filtersCorrectly` — append events with different types, query subset
- `findSchedulingEvents_withAfterFilter` — append events at different timestamps, verify `after` filter
- `findSchedulingEvents_withoutAfterFilter` — verify null after returns all matching
- `findByWorkerAndType_filtersCorrectly` — compound filter test
- `findByCaseAndWorkerAndType_filtersCorrectly` — compound filter test
- `deleteByCaseAndWorkerAndType_removesMatching` — delete, verify gone, verify others remain
- `findByCaseWithFilters_eventTypeAndStreamType` — compound filter test
- `query_pagination` — append 10 events, query page 0 size 3, verify 3 results
- `count_returnsCorrectTotal` — verify count matches appended events
- `crossTenant_findByTypes_returnsBothTenants` — append events for tenants A and B, verify cross-tenant query returns both
- `crossTenant_findById_noTenantFilter` — verify findById(Long) works regardless of tenant
- `crossTenant_findSubmittedWorkWithoutCompletion` — append STARTED and COMPLETED, verify only incomplete workers returned
- `restart_simulation_countersContinue` — create repo, append N events, create NEW repo on same DataStore, verify counter starts above N, verify all N events findable

- [ ] **Step 5: Run tests to verify they pass**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-datastore -Dtest=DataStoreEventLogRepositoryTest -q`
Expected: PASS

- [ ] **Step 6: Commit**

```
git add persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/EventLogSchema.java \
       persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/EventLogMapper.java \
       persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/DataStoreEventLogRepository.java \
       persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/DataStoreEventLogRepositoryTest.java
git commit -m "feat(#1398): DataStoreEventLogRepository with full SPI coverage"
```

---

## Batch 2: DataStoreCaseInstanceRepository — full field mapping and event appending

### Task 3: Fix CaseInstanceMapper to map all fields

**Files:**
- Modify: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/CaseInstanceMapper.java`
- Modify: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/CaseInstanceSchema.java`
- Modify: `persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/CaseInstanceMapperTest.java`

**Interfaces:**
- Consumes: `PendingActionGateMapper` (from Task 1), `CaseInstance` (common-core), `CaseMetaModel` (common-core), `PendingActionGate` (common-core)
- Produces: Updated `CaseInstanceMapper.toRecord(CaseInstance): ObjectNode` and `CaseInstanceMapper.fromRecord(ObjectNode): CaseInstance` — used by Task 4

- [ ] **Step 1: Write failing tests for new mapped fields**

Add tests to `CaseInstanceMapperTest.java`:
- `toRecord_includesTenancyId` — set tenancyId, assert present in record
- `toRecord_includesPendingActionGate` — set a PendingActionGate, assert JSON string in record
- `toRecord_includesPropagationContext` — set raw propagation context JSON, assert in record
- `toRecord_includesId` — set numeric id, assert in record
- `toRecord_includesReachedGoalNames` — set reached goal names, assert JSON array in record
- `toRecord_includesFullCaseMetaModel` — set all meta fields, assert dsl/definition/createdAt/tenancyId in record
- `toRecord_excludesMetaId` — assert no `metaId` field in record
- `toRecord_excludesVersion` — assert no user-data `version` field in record (D9)
- `fromRecord_restoresAllFields` — build a record with all fields, call fromRecord, assert every field matches
- `fromRecord_readsVersionFromSystemField` — put `_version` in record, verify instance.version matches

- [ ] **Step 2: Run tests to verify they fail**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-datastore -Dtest=CaseInstanceMapperTest -q`
Expected: FAIL — new fields not mapped yet.

- [ ] **Step 3: Update CaseInstanceMapper.toRecord**

Add to `toRecord(CaseInstance)`:
- `node.put("tenancyId", instance.tenancyId)` (required for data-level tenant isolation)
- `node.put("pendingActionGate", PendingActionGateMapper.toJson(instance.getPendingActionGate()))` if gate is non-null
- `node.set("propagationContext", instance.getRawPropagationContextJson())` if non-null — use `set` not `put` since it's a JsonNode
- `node.put("id", instance.id)` — the numeric instance ID
- Reached goal names as a JSON array: `ArrayNode goals = node.putArray("reachedGoalNames"); for (String g : instance.getReachedGoalNames()) goals.add(g);`
- Full CaseMetaModel fields: `node.put("metaDsl", meta.getDsl())`, `node.put("metaDefinition", meta.getDefinition())`, `node.put("metaCreatedAt", meta.getCreatedAt().toString())` if non-null, `node.put("metaTenancyId", meta.getTenancyId())`
- **Remove** the existing `node.put("version", instance.getVersion())` line (D9 — `_version` system field is authoritative)

- [ ] **Step 4: Update CaseInstanceMapper.fromRecord**

Add to `fromRecord(ObjectNode)`:
- Read `tenancyId` from record, set on instance
- Read `pendingActionGate` JSON string, call `PendingActionGateMapper.fromJson()`, set on instance
- Read `propagationContext` JsonNode, set raw JSON on instance
- Read `id` from record, set on instance (not from AtomicLong)
- Read `reachedGoalNames` JSON array, convert to `Set<String>`, set on instance
- Read `_version` system field (integer), set as `instance.version` — this is the optimistic lock token
- Build full CaseMetaModel from stored fields: set `dsl`, `definition`, `createdAt` (parse ISO-8601), `tenancyId`; leave `id` (metaId) null

- [ ] **Step 5: Update CaseInstanceSchema**

Add `tenancyId` and `id` to the schema's field descriptors and indexes (needed for tenant-scoped filtering and startup max(id) query).

- [ ] **Step 6: Run tests to verify they pass**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-datastore -Dtest=CaseInstanceMapperTest -q`
Expected: PASS

- [ ] **Step 7: Commit**

```
git add persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/CaseInstanceMapper.java \
       persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/CaseInstanceSchema.java \
       persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/CaseInstanceMapperTest.java
git commit -m "feat(#1398): CaseInstanceMapper maps all fields including pendingActionGate and propagationContext"
```

### Task 4: Fix DataStoreCaseInstanceRepository — event appending, snapshot refresh, versioning, cross-tenant

**Files:**
- Modify: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/DataStoreCaseInstanceRepository.java`
- Modify: `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/quarkus/PersistenceDataStoreBeans.java`
- Create: `persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/DataStoreCaseInstanceRepositoryTest.java`
- Modify: `persistence-datastore/src/test/java/io/casehub/engine/persistence/datastore/DataStoreCaseInstanceRepositoryContractTest.java`

**Interfaces:**
- Consumes: `EventLogRepository` (from Task 2), `Instance<CaseContextRecoveryStrategy>` (common-core SPI), `DataStore` (data-api), `CaseInstanceMapper` (from Task 3)
- Produces: `DataStoreCaseInstanceRepository` implementing `CaseInstanceRepository` and `CrossTenantCaseInstanceRepository`

- [ ] **Step 1: Write failing tests for the new behaviors**

Create `DataStoreCaseInstanceRepositoryTest.java`. Use `InMemoryDataStore`. Construct `DataStoreEventLogRepository` on the same store. Construct `DataStoreCaseInstanceRepository` with the event log repo. Tests:
- `updateStateAndAppendEvent_appendsEvent` — save case, call updateStateAndAppendEvent with an EventLog, query the EventLogRepository, assert event is found
- `updateStateAndAppendEvent_refreshesSnapshot` — save case with a CaseContext, set up a mock/stub CaseContextRecoveryStrategy, call updateStateAndAppendEvent, verify onContextChanged was called
- `save_setsVersionToOne` — save a case, verify instance.version == 1
- `update_incrementsVersion` — save, then update, verify instance.version == 2
- `update_rejectsStaleVersion` — save, update (version now 2), set instance.version back to 1, attempt update, verify exception (if DataStore supports it; InMemoryDataStore may not — verify behavior)
- `findNonTerminal_returnsActiveExcludesTerminal` — save cases in RUNNING, COMPLETED, FAULTED states, call findNonTerminal, verify only RUNNING returned
- `crossTenant_findByUuid_findsAcrossTenants` — save case for tenant A, call findByUuid(uuid) without tenancyId, verify found
- `crossTenant_findNonTerminal_returnsBothTenants` — save RUNNING cases for tenants A and B, verify findNonTerminal returns both
- `tenantIsolation_findAll` — save cases for tenants A and B, verify findAll("A") returns only A's cases
- `tenantIsolation_findByUuid_wrongTenant` — save case for tenant A, verify findByUuid(uuid, "B") returns empty
- `restart_simulation_idContinues` — save N cases, create new repo on same DataStore, save another case, verify its id > N

- [ ] **Step 2: Run tests to verify they fail**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-datastore -Dtest=DataStoreCaseInstanceRepositoryTest -q`
Expected: FAIL — constructor signature doesn't match yet.

- [ ] **Step 3: Rewrite DataStoreCaseInstanceRepository**

Major changes:
1. Add `implements CrossTenantCaseInstanceRepository` to the class declaration
2. Replace `private static final APP_ID` and `ctx(tenancyId)` method with `private static final DataContext SYSTEM_CTX = new DataContext("__engine__", "engine")`
3. New constructor: `DataStoreCaseInstanceRepository(DataStore dataStore, EventLogRepository eventLogRepository, CaseContextRecoveryStrategy recoveryStrategy)` — the CDI producer handles optional injection, so the constructor takes the concrete type (nullable for the recovery strategy)
4. Startup ID init: query `max(id)` via `Query(List.of(), List.of(new SortField("id", SortDirection.DESC)), 0, 1)` on SYSTEM_CTX
5. `save`: call `onContextChanged` if recovery strategy non-null and context non-null, insert via SYSTEM_CTX, set `instance.version = 1`
6. `update`: pass `OptionalInt.of((int) instance.getVersion())`, use SYSTEM_CTX, increment `instance.version` on success
7. `updateStateAndAppendEvent`: call onContextChanged, then update, then `eventLogRepository.append(eventLog, tenancyId)` (state-first ordering per D5)
8. All `find*` methods: use SYSTEM_CTX with `Filter("tenancyId", EQ, tenancyId)` for tenant-scoped variants
9. `findByUuid(UUID)` (cross-tenant): `collection.get(uuid.toString(), SYSTEM_CTX)`, no tenancyId check
10. `findByUuid(UUID, tenancyId)`: `collection.get(uuid.toString(), SYSTEM_CTX)`, then verify tenancyId matches, return empty on mismatch
11. `findNonTerminal(int batchSize)`: query with `Filter("state", IN, List.of(non-terminal state names))` via SYSTEM_CTX, no tenancyId filter
12. `toInstances` method: no longer takes tenancyId param — tenancyId is read from the record by `CaseInstanceMapper.fromRecord`

- [ ] **Step 4: Update PersistenceDataStoreBeans**

Update the CDI producer:
```java
@Produces @DefaultBean @ApplicationScoped
EventLogRepository dataStoreEventLogRepository(DataStore dataStore) {
    return new DataStoreEventLogRepository(dataStore);
}

@Produces @DefaultBean @ApplicationScoped
CaseInstanceRepository dataStoreCaseInstanceRepository(
        DataStore dataStore,
        EventLogRepository eventLogRepository,
        Instance<CaseContextRecoveryStrategy> recoveryStrategy) {
    return new DataStoreCaseInstanceRepository(dataStore, eventLogRepository,
        recoveryStrategy.isResolvable() ? recoveryStrategy.get() : null);
}
```
Add `@io.casehub.engine.common.qualifier.CrossTenant` qualified producers for the cross-tenant interfaces if the platform uses qualifier-based injection for cross-tenant repos. Check how `InMemoryCaseInstanceRepository` is exposed — if it implements both interfaces, the same bean satisfies both, and no separate qualified producer is needed.

- [ ] **Step 5: Update the existing contract test**

Update `DataStoreCaseInstanceRepositoryContractTest.java`:
- Construct `DataStoreEventLogRepository` on the same `InMemoryDataStore`
- Pass it to `DataStoreCaseInstanceRepository` constructor along with `null` for recovery strategy
- Add a `DataStoreCrossTenantCaseInstanceRepositoryContractTest` extending `CrossTenantCaseInstanceRepositoryContractTest`

- [ ] **Step 6: Run all persistence-datastore tests**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-datastore -q`
Expected: ALL PASS

- [ ] **Step 7: Run full build to verify no regressions**

Run: `mvn install -DskipTests -q`
Expected: BUILD SUCCESS

- [ ] **Step 8: Commit**

```
git add persistence-datastore/
git commit -m "feat(#1398): DataStoreCaseInstanceRepository with event appending, versioning, and cross-tenant support"
```

---

## Batch 3: Durable scheduler — configurable datasource and Quartz guard

### Task 5: Make db-scheduler datasource configurable

**Files:**
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java`
- Test: `scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycleDataSourceTest.java`

**Interfaces:**
- Consumes: `@ConfigProperty(name = "casehub.scheduler.dbscheduler.datasource-name")` (Quarkus config), `javax.sql.DataSource` (Quarkus-managed), `ArcContainer` (Quarkus CDI)
- Produces: Configurable `createDataSource()` method — no downstream consumers; self-contained in the lifecycle bean

- [ ] **Step 1: Write failing test for datasource configuration**

Create `DbSchedulerLifecycleDataSourceTest.java`. This is a unit test (not @QuarkusTest) that tests the datasource resolution logic in isolation. Extract the datasource resolution into a package-private static method `resolveDataSource(String datasourceName, ArcContainer container): DataSource` so it can be tested without CDI.

Tests:
- `resolveDataSource_withNullName_returnsH2` — verify returns H2 DataSource (URL contains `h2:mem`)
- `resolveDataSource_withEmptyName_returnsH2` — same as null
- `resolveDataSource_withName_looksUpFromContainer` — mock ArcContainer to return a DataSource, verify it's returned

- [ ] **Step 2: Run tests to verify they fail**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerLifecycleDataSourceTest -q`
Expected: FAIL — method doesn't exist.

- [ ] **Step 3: Implement configurable datasource**

In `DbSchedulerLifecycle.java`:
1. Add config property:
   ```java
   @ConfigProperty(name = "casehub.scheduler.dbscheduler.datasource-name")
   Optional<String> datasourceName;
   ```
2. Modify `onStart`: replace `dataSource = createDataSource()` with:
   ```java
   dataSource = resolveDataSource();
   if (datasourceName.isEmpty() || datasourceName.get().isBlank()) {
       createSchema(dataSource);
       LOG.warn("db-scheduler using in-memory H2 — scheduled tasks will not survive a restart. " +
                "Set casehub.scheduler.dbscheduler.datasource-name to enable durable scheduling.");
   } else {
       LOG.infof("db-scheduler using datasource '%s'", datasourceName.get());
   }
   ```
3. Add `resolveDataSource()`:
   ```java
   private DataSource resolveDataSource() {
       if (datasourceName.isEmpty() || datasourceName.get().isBlank()) {
           return createDataSource(); // existing H2 fallback
       }
       // Look up Quarkus-managed datasource by name
       // Use io.quarkus.agroal.DataSource qualifier or ArcContainer lookup
   }
   ```
4. Keep `createSchema()` only on the H2 fallback path — named datasources expect pre-existing tables.

- [ ] **Step 4: Run tests to verify they pass**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerLifecycleDataSourceTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```
git add scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java \
       scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycleDataSourceTest.java
git commit -m "feat(#1398): configurable db-scheduler datasource with H2 fallback"
```

### Task 6: Quartz clustered configuration guard

**Files:**
- Create: `persistence-hibernate/src/main/java/io/casehub/persistence/jpa/QuartzClusteredGuard.java`
- Test: `persistence-hibernate/src/test/java/io/casehub/persistence/jpa/QuartzClusteredGuardTest.java`

**Interfaces:**
- Consumes: `@ConfigProperty(name = "quarkus.quartz.store-type")`, `@ConfigProperty(name = "quarkus.quartz.clustered")` (Quarkus config)
- Produces: Startup warning log — no downstream consumers

- [ ] **Step 1: Write failing test for the guard**

Create `QuartzClusteredGuardTest.java`. Unit test that constructs the guard with config values and verifies log output:
- `warn_whenJdbcCmtAndNotClustered` — store-type=jdbc-cmt, clustered=false → WARN logged
- `noWarn_whenJdbcCmtAndClustered` — store-type=jdbc-cmt, clustered=true → no WARN
- `noWarn_whenNotJdbcCmt` — store-type=ram, clustered=false → no WARN

Extract the check logic into a package-private static method `checkQuartzConfig(String storeType, boolean clustered, Logger log)` for testability.

- [ ] **Step 2: Run tests to verify they fail**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-hibernate -Dtest=QuartzClusteredGuardTest -q`
Expected: FAIL — class doesn't exist.

- [ ] **Step 3: Implement QuartzClusteredGuard**

Create `persistence-hibernate/src/main/java/io/casehub/persistence/jpa/QuartzClusteredGuard.java`:
```java
@ApplicationScoped
public class QuartzClusteredGuard {
    private static final Logger LOG = Logger.getLogger(QuartzClusteredGuard.class);

    @ConfigProperty(name = "quarkus.quartz.store-type", defaultValue = "ram")
    String storeType;

    @ConfigProperty(name = "quarkus.quartz.clustered", defaultValue = "false")
    boolean clustered;

    void onStart(@Observes StartupEvent event) {
        checkQuartzConfig(storeType, clustered, LOG);
    }

    static void checkQuartzConfig(String storeType, boolean clustered, Logger log) {
        if ("jdbc-cmt".equals(storeType) && !clustered) {
            log.warn("Quartz is configured with JDBC store but clustering is disabled — " +
                     "multiple nodes sharing the same database will double-fire scheduled tasks. " +
                     "Set quarkus.quartz.clustered=true for multi-node deployments.");
        }
    }
}
```

- [ ] **Step 4: Run tests to verify they pass**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-hibernate -Dtest=QuartzClusteredGuardTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```
git add persistence-hibernate/src/main/java/io/casehub/persistence/jpa/QuartzClusteredGuard.java \
       persistence-hibernate/src/test/java/io/casehub/persistence/jpa/QuartzClusteredGuardTest.java
git commit -m "feat(#1398): Quartz clustered configuration guard warns on jdbc-cmt without clustering"
```

---

## Batch 4: Integration verification

### Task 7: Full build and cross-module test verification

**Files:**
- No new files — verification only

**Interfaces:**
- Consumes: All artifacts from Tasks 1-6
- Produces: Green build confirmation

- [ ] **Step 1: Install all modules**

Run: `mvn install -DskipTests -q`
Expected: BUILD SUCCESS

- [ ] **Step 2: Run persistence-datastore tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-datastore -q`
Expected: ALL PASS

- [ ] **Step 3: Run scheduler-dbscheduler tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -q`
Expected: ALL PASS

- [ ] **Step 4: Run persistence-hibernate tests (for Quartz guard)**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl persistence-hibernate -q`
Expected: ALL PASS

- [ ] **Step 5: Run common-core tests (for PendingActionGateMapper)**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -q`
Expected: ALL PASS

- [ ] **Step 6: Commit any fixups discovered during integration**

If any test failures require fixes, fix and commit with:
```
git commit -m "fix(#1398): <description of fix>"
```

## References

- `docs/specs/issue-1398-durable-scheduler-datastore/2026-12-16-durable-scheduler-datastore-design.md` — design spec
- `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/DataStoreCaseInstanceRepository.java` — current repo implementation
- `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/CaseInstanceMapper.java` — current mapper
- `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/CaseInstanceSchema.java` — current schema
- `persistence-datastore/src/main/java/io/casehub/engine/persistence/datastore/quarkus/PersistenceDataStoreBeans.java` — CDI producers
- `engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryEventLogRepository.java` — reference EventLogRepository
- `engine-support-core/src/main/java/io/casehub/engine/persistence/memory/InMemoryCaseInstanceRepository.java` — reference CaseInstanceRepository
- `persistence-hibernate/src/main/java/io/casehub/persistence/jpa/JpaCaseInstanceRepository.java` — JPA reference
- `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java` — scheduler lifecycle
- `common-core/src/main/java/io/casehub/engine/common/spi/EventLogRepository.java` — EventLogRepository SPI
- `common-core/src/main/java/io/casehub/engine/common/spi/CrossTenantEventLogRepository.java` — cross-tenant SPI
- `common-core/src/main/java/io/casehub/engine/common/spi/CrossTenantCaseInstanceRepository.java` — cross-tenant SPI
- `data-api/src/main/java/io/casehub/platform/api/data/DataStore.java` — DataStore SPI
- `data-api/src/main/java/io/casehub/platform/api/data/DataCollection.java` — DataCollection API
- `persistence-jpa-common/src/main/java/io/casehub/persistence/jpa/PendingActionGateMapper.java` — existing mapper to extract
- GitHub #1398 — focal issue
- GitHub #1380 — parent epic
- GitHub #1457 — Quartz multi-node clustering (tracked separately)
- GitHub #1458 — reachedGoalNames not persisted in JPA
- GitHub #1459 — CaseInstance.deepCopy() does not copy reachedGoalNames
