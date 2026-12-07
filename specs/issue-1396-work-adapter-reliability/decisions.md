# Decisions — #1396 Work-adapter reliability

## D1: Periodic reconciliation mechanism

**Choice:** Quartz periodic job via SPI
**Alternatives:**
- Extend HumanTaskRecoveryService with @Scheduled — simpler but ties recovery to work-adapter, less configurable
- Watchdog-style alert — reuses infrastructure but couples timing to watchdog scan frequency
**Rationale:** The engine already has Quartz-based scheduler infrastructure. A periodic job querying DELEGATED plan items and checking WorkItem status is a well-tested pattern, configurable interval, cluster-safe. Must use SPI interfaces (not direct implementations) since both db-scheduler and in-process paths exist.
**Trade-offs:** Adds a new scheduled job; reconciliation latency bounded by scan interval rather than immediate.
**Sources:** SURF-F4, HumanTaskRecoveryService.java, EngineAdapterBeans.java
**Exploration:** quick
**Status:** captured

## D2: Terminal case cancellation trigger

**Choice:** CaseLifecycleEvent observer that cancels via WorkItemLifecycle SPI
**Alternatives:**
- Guard in PlanItemCompletionApplier only — simpler but leaves stale items in user's inbox
- Both cancel + guard — belt-and-suspenders handles race conditions
**Rationale:** Same pattern as CaseCompensationNotifier. Observer reacts to terminal case transitions, queries DELEGATED plan items for that case, cancels their WorkItems via the SPI. SPI usage is mandatory — must work for both in-process and db-scheduler paths.
**Trade-offs:** A race exists where a completion arrives between case termination and cancel propagation. The reconciliation job (D1) covers this gap.
**Sources:** SURF-F5, ActionGateCancelledHandler.java (only existing cancel caller), CaseCompensationNotifier.java (pattern)
**Exploration:** quick
**Status:** captured

## D3: Bounded retries for schedule failures

**Choice:** Attempt counter on PlanItem, fault after N failures (e.g. 3)
**Alternatives:**
- Context signal on first failure — simpler but relies on definition author to handle, permanent bad data still loops
- Immediate fault on any failure — simple but transient failures (network blip) are not recoverable
**Rationale:** Tracking dispatch attempts on the PlanItem (or in PlanItemStore) lets the engine distinguish transient failures from permanent ones. After N consecutive failures, the item is faulted rather than silently retried forever.
**Trade-offs:** Requires a new field on PlanItemRecord/PlanItemSaveRequest for the attempt count.
**Sources:** SURF-F8, HumanTaskScheduleHandler.java:132-140 (silent revert), JudgmentWorkItemScheduler.java
**Exploration:** quick
**Status:** captured

## D4: CloudEvent emit ordering

**Choice:** Persist-first + deterministic event ID derived from callerRef
**Alternatives:**
- Full transactional outbox — proper at-least-once but requires new infrastructure (outbox table, poller)
- Compensate on save failure — keep emit-first but cancel on save failure; relies on cancel succeeding
**Rationale:** Reversing the order (save DELEGATED first, then emit) means a failed emit leaves the item DELEGATED with no WorkItem — the reconciliation job (D1) picks it up. Deterministic event ID from callerRef ensures the consumer can deduplicate on redelivery.
**Trade-offs:** A window exists between save and emit where the plan item is DELEGATED but no CloudEvent has been sent. Reconciliation closes this gap.
**Sources:** INTG-F10, CloudEventHumanTaskScheduler.java:112-128, CloudEventJudgmentScheduler.java:211-227
**Exploration:** quick
**Status:** captured

## D5: Consumer tenant verification and failure resilience

**Choice:** Tenant guard on all ref types + bounded retry in consumer
**Alternatives:**
- Tenant guard only, rely on reconciliation for failures — simpler consumer but failures only recovered on next sweep
- Tenant guard + dead-letter store — more observable but adds infrastructure
**Rationale:** Currently tenancyId is verified only for gates, not plan items or judgments. A forged callerRef could complete another tenant's plan item. Adding tenant verification for all ref types closes the trust gap. Bounded retry (with backoff) in the consumer handles transient applier failures; after exhausting retries, the reconciliation job (D1) covers stragglers.
**Trade-offs:** Retry adds complexity to the consumer; must ensure retries don't cause duplicate side effects (applier idempotency).
**Sources:** INTG-F15, WorkItemLifecycleCloudEventConsumer.java:89-96
**Exploration:** quick
**Status:** captured

## D6: Convert @Produces POJOs to proper CDI beans

**Choice:** Convert HumanTaskScheduleHandler, PlanItemCompletionApplier, and related POJOs to @ApplicationScoped beans with constructor injection
**Alternatives:**
- Move @Transactional to caller (EngineAdapterBeans observer methods) — less refactoring but any new caller must manage transactions
**Rationale:** @Transactional on POJOs returned from @Produces is inert — CDI doesn't intercept them. Converting to proper @ApplicationScoped beans makes @Transactional work, enables future CDI interceptors, and is cleaner than the producer pattern.
**Trade-offs:** Larger refactoring of EngineAdapterBeans; each POJO gains CDI annotations and @Inject constructors.
**Sources:** SURF-F8, EngineAdapterBeans.java:81-84 (HumanTaskScheduleHandler producer), EngineAdapterBeans.java:151-170 (PlanItemCompletionApplier producer)
**Exploration:** quick
**Status:** captured
