<!-- Finding prefix: CORE. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Robustness audit: shared foundation slice (common-core, common, common-spring)

Read-only review; nothing was run, so CONFIRMED means traced in code, not reproduced. IntelliJ MCP tools worked. The Bash hook blocks grep/find on Java, so file reads used Read and `tail`.

## 1. Coverage

**Read fully**
- `common-core/.../internal/executor/**` (all 18 files)
- `internal/jq/**`, `internal/config/**`, `internal/channel/**`, `internal/context/**`, `internal/store/**`, `internal/signal/SignalRegistry`, `internal/worker/scope/**`, `internal/utils/**`, `internal/scheduler/**`, `internal/monitoring/**`, `internal/history/EventLog`
- `internal/model/{CaseInstance,CaseMetaModel,SubCaseGroup,PlanItemRecord,CaseKey,CaseTerminatedException,PendingActionGate}`
- `internal/event/{EventBusAddresses,CaseContextChangedEvent,SignalReceivedEvent,BulkSignalReceivedEvent,WorkerScheduleEvent,WorkflowExecutionCompleted}`
- `spi/scheduler/**`, `spi/recovery/**`, `spi/cache/**`, `spi/query/{CaseInstanceQuery,EventLogQuery}`
- `spi/{CaseInstanceRepository,EventLogRepository,CrossTenantEventLogRepository,SubCaseGroupRepository,CaseDefinitionRegistry,PlanItemStore,Resettable,WorkOrchestrator,ConductorInboxRepository,CaseMetaModelRepository,CallerRefParser,JudgmentScheduler,JudgmentScheduleRequest,HumanTaskScheduler,ActionGateScheduler}`
- `spi/event/{CaseLifecycleEvent,WorkerDecisionEvent}`
- `common/.../CommonBeans`, `WorkerBackend`; `common-spring/.../CommonManualConfig` plus the generated `CommonAutoConfiguration`

**Followed out of slice to confirm findings**
- `VertxEventDispatcher`, `SpringEventDispatcher`, three Quarkus `*EventBusAddresses` adapters, three Spring adapters
- `CaseInstanceCacheImpl`, `DefaultWorkerExecutionRecoveryService`, `QuartzRetryService`, `QuartzWorkerExecutionJob` and its listener
- `JQExpressionEngine`, `ConfigSecretManager`
- Parts of `SyncWorkerFunctionHandler`, `CaseStatusChangedHandler`, `WorkflowExecutionCompletedHandler`, `DefaultWorkerRuntime`, `RuntimeBeans`

**Not read**
- The remaining ~25 small event records in `internal/event` and `spi/event`
- `spi/{GatePolicyStore,DenyPatternStore,WatchPatternStore,ImprovementBlockStore,ArtifactManifestStore,CrossTenantCaseInstanceRepository,CrossTenantPlanItemStore,PlanAdaptationEvaluator,GoalDecomposer,Judgment* records,HumanTaskScheduleRequest,ActionGateScheduleRequest}`
- `spi/query/CaseDefinitionQuery`
- `model/{GroupStatus,PlanItemSaveRequest,PlanItemType,TargetType}`, the two qualifiers, `SyntheticAgentTaskWorker` beyond a glance
- All test sources (only listed, to identify gaps), including the `*ContractTest` classes
- The in-memory and JPA repository implementations

## 2. Findings

**F1 — HIGH — CONFIRMED — Event dispatch is at-most-once, unordered and failure-blind (Quarkus)**
- Where: `runtime/src/main/java/io/casehub/engine/runtime/quarkus/VertxEventDispatcher.java` (`dispatch`), with the contract in `EventDispatcher` and `common-core/.../internal/event/EventBusAddresses.java`.
- What: `dispatch()` is `eventBus.publish(address, event)` on the local in-memory bus. There is no persistence, ack, retry, or dead-letter. Consumers run under `@RunOnVirtualThread` or `blocking=true`, so two events for the same case run concurrently with no per-case ordering. Several addresses have two or three consumers sharing the same event object and its live `CaseInstance`.
- Scenario: `WorkflowExecutionCompletedHandler` throws (DB blip, NPE) after the worker finished. The exception is logged by Vert.x, the output is never applied, the publisher never learns, and the case sits RUNNING until a watchdog notices.
- Fix: per-case serialised dispatch (keyed ordered executor or mailbox), plus a handler-failure policy (retry, then fault the case). For state-changing events, use an outbox or log-then-dispatch.

**F2 — HIGH — CONFIRMED — Spring dispatch is synchronous, so a downstream handler failure re-runs a succeeded worker**
- Where: `runtime-spring/.../SpringEventDispatcher.java`, `adapter/WorkflowExecutionCompletedSpringAdapter.java` (plain `@EventListener`, no `@Async`), and `common-core/.../executor/WorkerExecutionOrchestrator.java:115-127, 332, 383`.
- What: under Spring, `publishEvent` runs the whole handler chain on the worker thread, inside the orchestrator's `try`. Any exception downstream is caught at L118 as "Worker execution failed" and sent to the retry handler.
- Scenario: the worker succeeds with side effects, then a handler throws on a persistence error. `WORKER_EXECUTION_FAILED` is recorded and the worker is rescheduled, so it executes twice. Under Quarkus the same failure is silently lost instead (F1).
- Also: the synchronous chain nests arbitrarily deep, and `SignalRegistry` uses `publisher.publishEvent` in Spring versus `fireAsync` in Quarkus, so a throwing pheromone listener breaks `deposit()` only in Spring.
- Fix: move `publishOutcome` out of the worker-failure `try`, and give both dispatchers the same async, isolated semantics.

**F3 — HIGH — CONFIRMED — A failure inside retry handling silently loses the worker**
- Where: `WorkerExecutionOrchestrator.java:122-126`; `RetryOrchestrator.java:71-87, 146-162`.
- What, part (a): any exception from `retryHandler.handleFailure` is caught and logged. That covers the failure-log append at L77, `loadOrRestoreCaseInstance` at L79, `recoveryCoordinator.handleFailure`, and the reschedule callback. `QuartzWorkerExecutionJob.execute` never throws either, so nothing reschedules and no `WorkerRetriesExhaustedEvent` fires.
- What, part (b): `resolveRetryPolicy` returns null when the definition or worker is missing, and `handleFailure` then just returns. The orchestrator's own "CaseDefinition not found" and "Worker not found" branches (L178-183, L220-225) route straight into this dead end.
- Scenario: a DB outage of a few seconds while a worker fails, or a definition not re-registered after restart. The binding stays in flight forever and the case never faults.
- Fix: on a null policy or any retry-path exception, fall through to a guaranteed exhaustion/fault dispatch; let the job throw so the scheduler can refire as a last resort.

**F4 — HIGH — CONFIRMED — `CaseInstanceCache` has no eviction, and store `evict()` methods are never called**
- Where: `common-core/.../spi/cache/CaseInstanceCache.java` (only `put/get/clear/getAll`); `runtime-core/.../cache/CaseInstanceCacheImpl.java`; `CaseStatusChangedHandler.java:201-242`.
- What: the terminal-cleanup block evicts about fifteen registries but not the instance cache. Every case ever started or loaded stays on heap with its full context.
- Also: `ExecutionSnapshotStore.evict` and `PlanVersionStore.evict` have zero production callers, so `InMemoryPlanVersionStore` (no TTL) and the JPA tables grow forever.
- Knock-on: `CaseTimeoutEnforcer` iterates `cache.getAll()`, so it scans every case ever seen. I suspect it also misses cases not yet lazily loaded after a restart, but I did not trace that.
- Fix: add `remove(caseId)` to the SPI and call it, with the two store evicts, from terminal cleanup.

**F5 — HIGH — CONFIRMED the builtin is loaded; exploitability depends on who may register definitions — JQ expressions can read the process environment and have no resource limits**
- Where: `common-core/.../internal/jq/JQEvaluator.java:57-58, 105-108`.
- What: `BuiltinFunctionLoader.loadFunctions(JQ_1_6, rootScope)` loads all jackson-jq builtins. `EnvFunction.class` is present in the jackson-jq jar I inspected (1.6.0; I did not resolve which version the build uses). There is no timeout, output cap, or depth limit on `query.apply`.
- Scenario: a tenant-supplied output mapping such as `{leak: env}` copies DB passwords and API keys into case context, the event log, and REST responses. `[range(1e9)]` or `repeat(.)` pins a thread or exhausts memory.
- Fix: build the root scope from an allow-list (drop `env`, `$ENV`, `input`, `debug`) and bound evaluation time and output size.

**F6 — HIGH — CONFIRMED logic; impact depends on scheduler durability — In-flight and awaiting-retry workers are skipped by restart recovery**
- Where: `WorkerExecutionOrchestrator.java:146-154` (appends `WORKER_EXECUTION_STARTED` before running); `runtime/.../recovery/DefaultWorkerExecutionRecoveryService.java:133-153`.
- What: recovery treats any `WORKER_SCHEDULED` with a later STARTED or FAILED event for the same key as already progressed.
- Scenario: a crash mid-execution, or during a retry back-off, with a non-durable scheduler (RAM job store). The worker is never rescheduled and the case is stuck.
- Fix: only COMPLETED, or FAILED plus an exhaustion marker, should count as progressed.

**F7 — MEDIUM — CONFIRMED — JQ evaluation errors are indistinguishable from "false", and `$secret`/`$config` are never wired**
- Where: `jq/ValidationResult.java:31-43`; `JQEvaluator.java:67-69`; consumer `runtime-core/.../JQExpressionEngine.java:53-55`.
- What: `eval` turns every exception into `ValidationResult.error`, and `evaluate()` returns `ok() && isTrue()` with no log. A runtime-erroring `when:` (type error, undefined variable) simply never fires.
- What: the 4-arg `eval` that injects `$secret` and `$config` has zero production callers, only tests. The documented `$secret.x.y` syntax compiles at validation and fails silently at runtime.
- What: `isTrue()` accepts only boolean `true` outputs, so a truthy string or number is false (unlike jq), and any-true wins on multi-output expressions.
- What: the Quarkus default `NoOpSecretManager` returns `Map.of()` instead of throwing `SecretNotFoundException` as the SPI javadoc requires.
- Fix: surface errors (throw or log and fault), thread `use.secrets` and `use.configMaps` through or remove the feature, and define truthiness explicitly.

**F8 — MEDIUM — CONFIRMED counting logic; reachability SUSPECTED — The retry budget is cumulative per (case, worker, inputHash, triageRound) and never resets**
- Where: `RetryOrchestrator.java:171-191`.
- What: `countFailedAttempts` counts all historical `WORKER_EXECUTION_FAILED` rows with the same hash. Successes do not reset it and separate dispatches are not distinguished.
- Scenario: a cron-triggered worker with constant input fails once a day. On day `maxAttempts` and every failure after, it is exhausted immediately with zero retries.
- Unverified: whether an identical-hash re-dispatch is deduplicated upstream.
- Also: the triage round comes from in-memory state and resets to 0 on restart; `buildRetryState` ignores the round entirely.
- Fix: scope the count to the dispatch (the `eventLogId` of the `WORKER_SCHEDULED` row), or carry an attempt counter in the task data.

**F9 — MEDIUM — SUSPECTED — `CaseInstance` is a shared, unsynchronised mutable object**
- Where: `internal/model/CaseInstance.java`; `DefaultWorkerExecutionRecoveryService.java:72-95`.
- What: one cached instance is passed by reference in every event to concurrent virtual-thread handlers. `state` is non-volatile; only `trySetTerminalState` locks, while `setState`/`getState` do not. `exchangeHeaders` is a plain `LinkedHashMap` mutated by `mergeExchangeHeaders` while `Exchange.of` copies it at `WorkerExecutionOrchestrator.java:268`. `labels`, `types`, `version`, and `pendingActionGate` are plain fields.
- What: `loadOrRestoreCaseInstance` is check-then-act, so two timers firing after restart can build two distinct instances for one case and updates on the loser are lost.
- Unverified: I did not trace specific racing handler pairs.
- Fix: per-case serialisation (see F1) or a properly synchronised aggregate; use `computeIfAbsent`-style loading.

**F10 — MEDIUM — CONFIRMED — `InMemoryExecutionSnapshotStore` defects**
- Where: `common/.../CommonBeans.java:132-136`; `internal/store/InMemoryExecutionSnapshotStore.java`.
- What: the Quarkus producer is `@Produces @DefaultBean` with no scope, so it is `@Dependent`. `ExecutionStateBroadcaster` and `RestServiceBeans` each get a separate empty store. `InMemoryPlanVersionStore` right above it is correctly `@ApplicationScoped`; the Spring bean is a singleton.
- What: the 60-minute idle TTL sweep drops snapshots of live cases that are merely waiting, for example on a human task.
- What: no production code in this repo calls `storeDagPlan`, `storeDecomposition`, or `storeDagResult`, or constructs `SnapshotCapturingDagEventListener`.
- Fix: add `@ApplicationScoped`, and evict on case termination rather than by idle TTL.

**F11 — MEDIUM — CONFIRMED — `DataChannelRegistry` scope and execution cleanup is dead, and it leaks**
- Where: `internal/channel/DataChannelRegistry.java:70-115`.
- What: `trackScope` has no production caller, so `closeByScope` (called by `ScopedWorkerTerminationHandler:52`) never closes anything.
- What: `closeByExecution` is never called, while `trackExecution` is (`DefaultWorkerRuntime:198`). `executionIndex` gains an entry per channel-creating task and nothing removes it, including `closeByCase`.
- What: both indexes are keyed by `executionId`/`scopeId` alone and ignore the `caseId` parameter.
- Fix: wire `trackScope`, call `closeByExecution` at task end, key by `(caseId, id)`, and purge indexes in `closeByCase`.

**F12 — MEDIUM — CONFIRMED — `InMemoryDataChannel` blocks indefinitely by default**
- Where: `internal/channel/InMemoryDataChannel.java:44-83`; default `casehub.engine.channel.send-timeout-ms=0` in `CommonBeans.java:140` and `CommonManualConfig`.
- What: with timeout 0, `send()` on a full 1024-slot buffer loops until the channel closes. `receive()` has no timeout at all. Given F11, close only happens at case termination.
- What: a send timeout throws `ChannelClosedException`, so callers cannot tell a timeout from a close.
- Fix: a non-zero default, a distinct timeout exception, and a timed `receive`.

**F13 — MEDIUM — CONFIRMED — Scoped-worker sessions are never created**
- Where: `internal/worker/scope/ScopedWorkerRegistry.java`; `ScheduledTriggerOrchestrator.java:183-190, 213-251`; `SyncWorkerFunctionHandler.java:112-123, 152-161`.
- What: `ScopedWorkerRegistry.register` and the `Persistent`/`Reinvoked` constructors have no production callers. `handleScopedWorker` is unreachable and REINVOKED `accumulatedState` is always empty.
- What: `executionLock()` creates an entry per (case, binding), but `terminateByCase` only removes locks for keys that have a session, so these entries leak.
- What: `terminateByScope` removes a lock that may be held, so the next caller gets a fresh lock and runs concurrently.
- What: `mailbox.offer(...)` results are ignored at L224, so a SHUTDOWN or context event would be dropped on a full bounded mailbox.
- Fix: finish or remove the feature; clean locks by case-id prefix.

**F14 — MEDIUM — CONFIRMED — Projection strategies throw or silently drop data**
- Where: `channel/DualWriteProjection.java:35`; `channel/CustomJqProjection.java:48-55`; `channel/FullProjection.java:38`.
- What: `DualWriteProjection` uses `Map.copyOf(bodyMap)`, which throws NPE for any null value. Worker output like `{"result": null}` is ordinary.
- What: `CustomJqProjection` returns `Map.of()` on a JQ error or non-object result, so a typo in the expression silently discards the output.
- What: `FullProjection` and `DualWriteProjection` call `convertValue(body, Map.class)`, which throws for a scalar or array body.
- Fix: a null-tolerant copy, fail loudly on projection errors, and wrap non-object bodies.

**F15 — MEDIUM — CONFIRMED (documented v1 constraint) — `pendingActionGate` is in-memory only**
- Where: `internal/model/CaseInstance.java` (field javadoc).
- What: after a restart, a pending gate's approval is discarded and the case stalls. A second gate in the same case bypasses classification.
- Fix: persist the gate.

**F16 — LOW — CONFIRMED — Null handling in orchestrators burns retries on deterministic errors**
- Where: `WorkerExecutionOrchestrator.java:187-201, 399, 416`; `MilestoneSLAOrchestrator.java:98`.
- What: metadata is null-guarded at L188 and then dereferenced unguarded at L191-201, 248, 399, and 416. `UUID.fromString` and `ExecutionMode.valueOf` on metadata are unguarded.
- What: `e.getPayload().get("milestoneName").asText()` throws NPE if any milestone event lacks that field, which aborts the SLA check for the whole case.
- Fix: validate once, and treat malformed metadata as non-retryable.

**F17 — LOW — CONFIRMED — Exponential backoff is hard-capped at 30 s**
- Where: `RetryPolicies.java:49-56`.
- What: with `delayMs=60000`, EXPONENTIAL waits 30 s on every attempt, shorter than FIXED would. The cap is not configurable.

**F18 — LOW — CONFIRMED — Minor `SignalRegistry` and `InMemoryPlanVersionStore` issues**
- Where: `signal/SignalRegistry.java:114`; `store/InMemoryPlanVersionStore.java:44-53`.
- What: signals are purely in-memory and lost on restart.
- What: the per-case cap counts decayed-but-unswept signals and is racy across different names.
- What: `getVersion` and `getLatest` read a `synchronizedList` without holding its lock, so a concurrent `store` can throw `ConcurrentModificationException`.

**F19 — LOW — SUSPECTED — `BridgeResolver` DataRef and fallback behaviour**
- Where: `context/BridgeResolver.java:86-95, 108-113`.
- What: `initialise` (live-view path) returns the unresolved `DataRef` cast to `T`, while `deserialise` resolves it. A live-view bridge with a ref payload would fail the handler's `isInstance` check and retry to exhaustion. This may be intentional; I did not check `BridgeResolverDataRefTest`.
- What: `resolveByTypeName` silently falls back to the Map bridge on `ClassNotFoundException`, which hides classloader or rename problems.

**F20 — MEDIUM — CONFIRMED — SPI contracts are loose enough for implementations to diverge**
- `CaseInstanceRepository`, `EventLogRepository`, `CaseMetaModelRepository`: `query()` and `count()` default to `List.of()` and `0`, so an implementation that forgets them returns "no data" instead of failing.
- `CaseInstanceRepository.update`: says nothing about optimistic-lock or `version` semantics.
- `EventLogRepository`: list ordering is unspecified everywhere; `findById` returns nullable here but `Optional` in the cross-tenant variant.
- `JobScheduler.schedule`: duplicate-id behaviour is "implementation-defined", yet retry rescheduling reuses the same key.
- `WorkerExecutionManager`: `schedulePersistedEvent` throws `UnsupportedOperationException` by default while `supportsRecovery()` defaults to false; whether recovery checks the flag first was not traced.
- `CaseInstanceCache`: no remove (F4) and no stated concurrency contract.
- `CrossTenantEventLogRepository.findByTypesAfterId`: the default loads everything and filters in memory.
- `ExecutionSnapshotStore` and `PlanVersionStore`: the in-memory versions ignore `tenancyId` entirely.

## 3. Gaps

**Stubs and dead code**
- Scoped-worker sessions (F13).
- Channel scope and execution cleanup (F11).
- `$secret`/`$config` JQ scope (F7).
- Snapshot-store writers (F10).
- The deprecated `HumanTaskScheduler`, `ActionGateScheduler`, and `JudgmentScheduleRequest` SPIs are still present.
- `QuartzWorkerExecutionJobListener` is a no-op shell with unused helper methods.

**Spring parity (seen in passing; this belongs to the runtime-spring owner)**
- `runtime-spring/.../adapter` has no listeners for `SubCaseScheduleEvent`, `WorkerOutcomeResolvedEvent`, `CompoundActivatedEvent`, `ExpectationViolationEvent`, `JudgmentReDispatchEvent`, `JudgmentFaultEvent`, or `ActionGateCancelledEvent`. Quarkus has consumers for most of these.
- I did not check whether `engine-support-spring/EngineSupportAdapters` covers them. If it does not, `publishEvent` drops them silently.

**Missing tests**
- `WorkerExecutionOrchestrator` (441 lines) has no unit test anywhere. Untested paths: metadata parsing, publishOutcome mode branching, a failure inside retry handling, a dispatch failure.
- `RetryOrchestrator` is only exercised through `DbSchedulerRetryServiceTest`. Untested: the null-policy silent return, cumulative counting across dispatches, the triage-round filter, the `recoveryCoordinator`-handled path.
- `JQEvaluator` has no test in common-core for the error-to-false conflation, null input, or concurrent use.
- No test covers `DualWriteProjection` with null values.
- No test compares dispatcher semantics (sync versus async, throwing listener) between Quarkus and Spring.
- No test covers the `InMemoryDataChannel` send-timeout versus close distinction.

## 4. Checked and fine

- `Worker.executionPolicy()` is never null (the record constructor defaults it), so `WorkerExecutionConfig.withEffectiveTimeout` and `resolveRetryPolicy` are safe.
- `RetryPolicies.evaluate` has no off-by-one: `maxAttempts` is total attempts, the shift is clamped, and overflow needs an absurd base delay.
- `JQEvaluator` thread safety: there is no expression cache, each eval gets a fresh child scope, and the shared root scope is read-only after construction. Recompiling on every call is a performance cost only.
- The working-layer-only rule is respected at every site I saw (`JQExpressionEngine`, `CaseLifecycleEvent.of`, `ScheduledTriggerOrchestrator`).
- `CompoundLockRegistry` is produced twice in Quarkus, but one is `@DefaultBean`; the Spring duplicate is `@ConditionalOnMissingBean`. No startup clash.
- `Exchange` defensively copies headers and properties.
- `SignalRegistry.deposit` is atomic via `compute`; `signals` is evicted on case termination.
- `CallerRefParser` is strict and returns null on malformed input.
- `ScheduleStrategy`, `JobIdentifier`, and the `Scheduled*Data` records validate their inputs. `ScheduledJobRequest`'s `Map.copyOf` will NPE on a null data value, but I found no caller passing one.
- `SecretNotFoundException` and `ConfigMapNotFoundException` messages carry only the name, never values. `BulkSignalReceivedEvent.toString` prints keys only. `SignalReceivedEvent.toString` does print the raw `value`, a minor log-leak vector.
- The Quarkus event-bus adapters use `@RunOnVirtualThread` or `blocking=true`, so handlers are not on the event loop.