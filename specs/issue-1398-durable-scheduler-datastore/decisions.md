## D1: DataStore persistence module scope

**Choice:** Self-contained DataStore persistence module — create DataStoreEventLogRepository, fix DataStoreCaseInstanceRepository to append events and refresh snapshots, map all missing fields, wire optimistic locking via DataStore version parameter.
**Alternatives:**
- Fix repo but depend on external EventLogRepository — simpler but defeats standalone purpose; DataStore for cases would still require JPA for events
- Minimal fix (repo only, no DataStoreEventLogRepository) — defers event log gap; not production-grade
**Rationale:** Production-grade parity means the module stands alone. The DataStore API already supports insert/query/count, and EventLog schema is straightforward. Someone choosing DataStore persistence shouldn't need to wire a second persistence technology.
**Trade-offs:** More code to maintain in persistence-datastore; EventLogRepository implementation needs to handle all query methods (findByCase, findByWorker, findSchedulingEvents, etc.)
**Sources:** PERS-F3 audit finding; DataStore SPI (data-api/DataStore.java); InMemoryCaseInstanceRepository and JpaCaseInstanceRepository for parity reference
**Exploration:** quick
**Status:** captured

## D2: Durable scheduler datasource strategy

**Choice:** Config property with H2 fallback — add `casehub.engine.scheduler.dbscheduler.datasource-name` to name a Quarkus-managed datasource. If set, look it up from CDI. If unset, fall back to in-memory H2. Add startup warning log if Quartz `clustered=false` with `store-type=jdbc-cmt`.
**Alternatives:**
- Default to application's main datasource — more correct for production but breaking change for apps without a datasource configured
- Named datasource with cascading fallback (dbscheduler → default → H2) — implicit magic, harder to reason about which datasource is active
**Rationale:** Explicit config is backward compatible with no magic. Apps opt in to durable scheduling with one property; apps that don't change nothing. The Quartz warning catches a dangerous misconfiguration without breaking existing deployments.
**Trade-offs:** Existing apps remain non-durable by default; requires conscious opt-in. The H2 fallback means silently losing timers is still the default — but that's the current behavior and changing it would break existing apps.
**Sources:** PERS-F15 audit finding; DbSchedulerLifecycle.createDataSource() (scheduler-dbscheduler module); Quartz config in persistence-hibernate META-INF/microprofile-config.properties
**Exploration:** quick
**Status:** captured

## D3: CaseMetaModel resolution in DataStore mapper

**Choice:** Store all meta fields in the DataStore record — expand the mapper to persist and restore all CaseMetaModel fields (id, dsl, definition, createdAt, tenancyId). The record is self-contained with no registry dependency at read time.
**Alternatives:**
- Registry lookup on read — store only namespace+name+version, resolve full CaseMetaModel from CaseDefinitionRegistry on fromRecord. Avoids duplicating definition data but fragile during recovery when the registry may not be populated yet.
**Rationale:** Self-contained records are more robust, especially during restart recovery. The extra storage cost is negligible. No ordering dependency on registry population.
**Trade-offs:** Definition data duplicated per case instance in the DataStore. For thousands of instances of the same definition, this is redundant — but DataStore records are JSON documents, and the definition blob is small.
**Sources:** CaseInstanceMapper.java (persistence-datastore); JPA CaseInstanceMapper.java (persistence-jpa-common) for parity reference; CaseMetaModel fields
**Exploration:** quick
**Status:** captured

## D4: Optimistic locking for DataStore updates

**Choice:** Use CaseInstance.version for optimistic locking — pass instance.getVersion() to DataCollection.update() and increment on write. Concurrent updates fail fast where the backend supports it; ignored by backends that don't.
**Alternatives:**
- Skip optimistic locking (keep OptionalInt.empty()) — last-writer-wins. Simpler but the audit finding (PERS-F19) flags this as a gap for multi-node deployments.
**Rationale:** One-line change that gets locking where the backend supports it, with no harm where it doesn't. Aligns with JPA's @Version semantics.
**Trade-offs:** Backends that don't implement version checking silently ignore it — the caller doesn't know if locking is actually enforced. Acceptable because the alternative (no locking anywhere) is strictly worse.
**Sources:** PERS-F19 audit finding; DataCollection.update() version parameter; CaseInstance.version field
**Exploration:** quick
**Status:** captured
