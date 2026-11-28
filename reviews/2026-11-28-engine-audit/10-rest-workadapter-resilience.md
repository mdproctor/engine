<!-- Finding prefix: SURF. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Robustness audit: external surfaces and resilience slice

All findings are from static tracing; nothing was run. IntelliJ MCP tools worked and were used for all navigation. Line numbers marked `~` are approximate because I read those files with the licence header stripped.

## 1. Coverage

**Read fully (main sources):**
- rest-core: `CaseService`, `CaseDefinitionService`, `EventLogService`, `PlanService`
- rest: all of `service/*`, `filter/*`, `exception/*`, `health/*`, the three broadcasters, plus generated `EngineCasesResource`, `EngineControlResource`, `EngineEventsResource` and `EngineControlResolver`
- graphql: `CaseEventPublisher`, `CompensationQueryService`, `CompensationGraphProjection`, `EngineModelEnricher`
- work-adapter: `WorkItemLifecycleAdapter`, `PlanItemCompletionApplier`, `HumanTaskScheduleHandler`, `JudgmentWorkItemScheduler`, `EngineAdapterBeans`, `ActionGate{CompletionApplier,WorkItemHandler,CancelledHandler}`, `HumanTaskRecoveryService`, `CallerRef`, `CaseCompensationNotifier`
- watchdog: all three classes
- resilience-core: `deadletter/*` (except the DTOs below), `poison/*`, `timeout/*`, `backoff/*`
- resilience and resilience-spring: all classes
- yaml-cbr: all classes except two small records

**Read outside the slice to confirm findings:** `CaseHubRuntimeImpl`, `CaseHubReactor` (lines 144-473), `CaseInstanceCacheImpl`, `WritableLayerImpl.getPathInternal`, `BlackboardRegistry`, `PlanItemRestorer`, `JpaCrossTenantCaseInstanceRepository`, `JpaDeadLetterEntryStore`, `CaseStatusChangedHandler.handle` (first half), `WatchdogRecoveryBridge`, `JudgmentScheduler`, `CaseInstanceQuery`, `VertxEventDispatcher.dispatch`.

**Skimmed:** rest test doubles, `CaseTimeoutEnforcerIntegrationTest`, `HumanTaskScheduleHandlerAtomicityTest` (header), one test in `WorkItemLifecycleAdapterTest`.

**Not read:**
- rest-core: `AgentDescriptorProjection`, `CoordinationPipelineProjection`, `PlanViewMapper`
- graphql: `dto/*`
- work-adapter: `CompensationSubscriptionBootstrap`, `WorkActorStateContributor`, `WorkStrategyContributor`, `CaseCompensationEvent`, `PlanItemRef`, `GateRef`
- resilience-core: `conflict/*`, `DeadLetterEntry`, `DeadLetterQuery`, `DeadLetterStatus`, `DeadLetterEntryStore`
- yaml-cbr: `GoalAlignmentEntry`, `PlaybookSelection`
- generated Plan and Definitions resources, `EnginePlanApi`, `EngineCaseDefinitionApi`
- almost all test classes in the slice
- external libraries (casehub-work `WorkItemCreator` / `GroupStatus`, platform `@ContextParam` processor, qhorus watchdog), so claims that depend on them are marked SUSPECTED

## 2. Findings

### F1 — CRITICAL — CONFIRMED — Timed-out cases skip all terminal processing
- **Where:** `/Users/mdproctor/claude/casehub/engine/resilience-core/src/main/java/io/casehub/engine/resilience/timeout/CaseTimeoutEnforcer.java` (~84-100) and `/Users/mdproctor/claude/casehub/engine/runtime-core/src/main/java/io/casehub/engine/runtime/engine/handler/CaseStatusChangedHandler.java` (~152-160).
- **What:** The enforcer calls `instance.setState(FAULTED)` directly, then dispatches `CaseStatusChanged(RUNNING→FAULTED)`. The handler calls `trySetTerminalState(FAULTED)`, which returns false because the state is already terminal, logs "Ignoring duplicate terminal transition" and returns.
- **Scenario:** A worker hangs and the budget expires. The cache and DB say FAULTED, but none of the handler's terminal work runs (completion-tracker completion, lifecycle event, and whatever cleanup follows in the half of `handle` I did not read). The hung worker keeps running. Awaiting callers and parent cases never hear about it.
- **Why tests miss it:** `CaseTimeoutEnforcerIntegrationTest` asserts only `state == FAULTED`.
- **Fix:** Do not mutate state in the enforcer. Dispatch `CaseStatusChanged` only and let the handler own the transition and persistence.

### F2 — CRITICAL under JPA — CONFIRMED — Work-adapter and DLQ replay use a context-less CaseInstance
- **Where:**
  - `/Users/mdproctor/claude/casehub/engine/work-adapter/src/main/java/io/casehub/work/engine/PlanItemCompletionApplier.java` (findByUuid ~96; snapshot :173, :301; null guard :203)
  - `/Users/mdproctor/claude/casehub/engine/work-adapter/src/main/java/io/casehub/work/engine/WorkItemLifecycleAdapter.java:134`
  - `/Users/mdproctor/claude/casehub/engine/resilience-core/src/main/java/io/casehub/engine/resilience/deadletter/DeadLetterReplayService.java` (~113)
  - `/Users/mdproctor/claude/casehub/engine/persistence-hibernate/src/main/java/io/casehub/persistence/jpa/JpaCrossTenantCaseInstanceRepository.java:60-85`
- **What:** These classes load the instance through `CrossTenantCaseInstanceRepository.findByUuid` instead of `CaseInstanceCache`. The JPA `fromEntity` never sets `caseContext`, `propagationContext` or `version`. The in-memory repository returns the live object, which is why tests pass.
- **Scenario (JPA):** A human completes a WorkItem. The plan item is marked COMPLETED in memory, output mapping is silently skipped by the null guard, then `instance.getCaseContext().snapshot()` throws NPE. `CONTEXT_CHANGED` is never published, so the case never re-evaluates and the human's answer is lost.
- **DLQ replay:** It dispatches a `WorkerScheduleEvent` carrying the same detached, context-less instance.
- **Fix:** Resolve via `CaseInstanceCache` (or a single rehydrating accessor) everywhere. Never hand repository-loaded instances to engine events.

### F3 — HIGH — CONFIRMED — Four REST/GraphQL read endpoints always fail against the real runtime
- **Where:** `/Users/mdproctor/claude/casehub/engine/rest-core/src/main/java/io/casehub/engine/rest/service/CaseService.java:211, 281` and `/Users/mdproctor/claude/casehub/engine/runtime-core/src/main/java/io/casehub/engine/runtime/context/WritableLayerImpl.java:734-736`.
- **What:** `runtime.query(caseId, ".")` reaches `getPathInternal(".")`. `".".split("[.]")` yields an empty array, so `parts[0]` throws `ArrayIndexOutOfBoundsException`. `evaluateGoals` additionally casts the result to `CaseContext`, which `getPath` never returns.
- **Scenario:** `getCaseContext`, `getCaseWithContext`, `getCaseOverview` and `getGoals` return 500 for every case.
- **Why tests miss it:** `TestCaseHubRuntime.query` ignores the path and returns a `MapCaseContext`.
- **Fix:** Add a runtime API that returns the context or its JSON snapshot and use it; add one REST test against the real `CaseHubRuntimeImpl`.

### F4 — HIGH — CONFIRMED — WorkItem completions are at-most-once and reconciled only at startup
- **Where:** `/Users/mdproctor/claude/casehub/engine/work-adapter/src/main/java/io/casehub/work/engine/EngineAdapterBeans.java` (`onWorkItemLifecycle` `@ObservesAsync`, `onStartupRecovery`) and `.../recovery/HumanTaskRecoveryService.java`.
- **What:** Any exception in the observer (for example F2, or a DB blip) drops the event with no retry. Reconciliation runs once, at `StartupEvent`.
- **Scenario:** A completion fails to apply on a running node. The plan item stays DELEGATED until the next restart.
- **Related defects in recovery:**
  - `tryRecover` returns true and logs "recovered" even when `applier.apply` did nothing (item or instance not found).
  - There is no try/catch per item, so one `findByCallerRef` failure (work service down at boot) aborts recovery and probably startup.
  - Gate WorkItems (`GateRef`) are never reconciled; an approval during downtime is lost.
- **Fix:** Run a periodic reconciliation of DELEGATED items and pending gates, isolate failures per item, and have `apply` return an applied/not-applied result.

### F5 — HIGH — CONFIRMED — Human-task and judgment WorkItems are never cancelled, and late completions are applied to finished cases
- **Where:** `ActionGateCancelledHandler` is the only caller of `WorkItemLifecycle.cancel` in the repo. `PlanItemCompletionApplier.apply` has no case-state check.
- **Scenario:** A case is cancelled, faulted or timed out with a human task open. The task stays in the user's inbox. When it is later completed, `BlackboardRegistry.get` lazily re-hydrates the DELEGATED item, output mapping writes into the finished case's context, and `CONTEXT_CHANGED` fires on a terminal case. The same applies to SUSPENDED cases.
- **Fix:** Cancel outstanding WorkItems by callerRef on terminal transition; make the applier ignore or flag completions for terminal cases.

### F6 — HIGH — CONFIRMED (drop) / SUSPECTED (consequence) — Quorum action gates never see the group outcome
- **Where:** `WorkItemLifecycleAdapter.onWorkItemGroupLifecycle` (~98-104) and `ActionGateCompletionApplier.applyGroupCompletion`.
- **What:** `ActionGateWorkItemHandler` creates multi-instance groups with a `GateRef` callerRef. The group handler returns unless the ref is a `PlanItemRef`. `applyGroupCompletion` has zero callers.
- **Consequence (unverified, depends on casehub-work):** Either the gate is approved on the first child's COMPLETED event, bypassing quorum, or it never resolves.
- **Also:** For plan-item groups, only COMPLETED and REJECTED are handled; other terminal group statuses leave the item DELEGATED. No `PlanItemStateChangedEvent` is published and no output mapping is applied.
- **Fix:** Route `GateRef` group events to `applyGroupCompletion` and suppress per-child gate routing for quorum gates.

### F7 — HIGH — CONFIRMED — Output mapping is lost for judgments after restart and for live `HumanTaskTarget` items
- **Where:** `/Users/mdproctor/claude/casehub/engine/planning-core/src/main/java/io/casehub/engine/planning/registry/PlanItemRestorer.java:33-36` and `PlanItemCompletionApplier.java:209-212` (work-adapter).
- **What:** The restorer rebuilds a target only for `TargetType.HUMAN_TASK`. `JudgmentWorkItemScheduler` persists items as `TargetType.JUDGMENT`, so they are restored with a null target. Separately, the applier only maps output for `JudgmentTarget`, so a live Java-DSL `HumanTaskTarget.outputMapping()` is persisted but never applied. YAML humanTask is converted to `JudgmentTarget` and works live.
- **Scenario:** The engine restarts while a judgment is pending. On completion the item is marked COMPLETED but the resolution never reaches the context.
- **Fix:** Restore a target for both types and handle `HumanTaskTarget` in the applier.

### F8 — HIGH — CONFIRMED — `HumanTaskScheduleHandler` scheduling failure paths
- **Where:** `/Users/mdproctor/claude/casehub/engine/work-adapter/src/main/java/io/casehub/work/engine/HumanTaskScheduleHandler.java`.
- **Defects:**
  - **Missing tenancy:** `WorkItemCreateRequest` is built without `.tenancyId(request.tenancyId())`. The judgment and gate schedulers both set it. The resulting tenant depends on the creator's default (SUSPECTED impact).
  - **Silent revert:** A create failure calls `revertDispatching()` and logs WARN. Nothing surfaces to the case. A permanently bad `templateRef` is re-attempted on every re-evaluation with no bound and no fault.
  - **Stuck DISPATCHING:** If `create` succeeds and `planItemStore.save` throws, the item is never reverted and the WorkItem is orphaned.
  - **Inert `@Transactional`:** `schedule` and `PlanItemCompletionApplier.apply` are on POJOs returned from `@Produces` methods, which CDI does not intercept. Atomicity depends entirely on the caller.
  - **Validation dead end:** A resolution that fails type validation writes `workItemValidationFailed` and returns. The WorkItem is terminal and the plan item is DELEGATED forever unless the definition reacts to that key.
- **Fix:** Set the tenancy; fault the item after bounded attempts; compensate on save failure; put transactions on real beans.

### F9 — HIGH — CONFIRMED — Two independent recovery paths react to every `WatchdogAlertEvent`
- **Where:** `/Users/mdproctor/claude/casehub/engine/watchdog/src/main/java/io/casehub/engine/watchdog/WatchdogAlertObserver.java` and `/Users/mdproctor/claude/casehub/engine/runtime/src/main/java/io/casehub/engine/runtime/bridge/WatchdogRecoveryBridge.java:71`.
- **What:** Both are `@ObservesAsync` on the same event. They use different policies (`stallRecoveryPolicy` versus `watchdogPolicy`, which defaults to CANCEL_AFFECTED) and do not coordinate.
- **Scenario:** AGENT_STALE fires on a case with stall recovery enabled. The bridge publishes a synthetic `Expired` on `WORKER_EXECUTION_FINISHED`. Concurrently the watchdog module publishes `WORKER_OUTCOME_RESOLVED(FAULT/EXHAUSTED)` or REROUTE for the same plan item. The result is racing double outcomes and possibly a double retry.
- **Fix:** Use a single owner; have the bridge defer when a `StallRecoveryHandler` policy is enabled.

### F10 — HIGH — CONFIRMED — Stall-recovery actions do not do what they report
- **Where:** `/Users/mdproctor/claude/casehub/engine/watchdog/src/main/java/io/casehub/engine/watchdog/DefaultStallRecoveryHandler.java`.
- **ESCALATE:** It calls `JudgmentScheduler.schedule` with the stalled binding (item is RUNNING) or with "stall-recovery" (no such item). `JudgmentWorkItemScheduler` requires a DISPATCHING plan item and silently returns. The handler still writes a `STALL_RECOVERY_INITIATED` audit entry and returns true. No human is ever notified.
- **CANCEL / EXPIRE:** CANCEL updates only the store (the in-memory `PlanItem` stays RUNNING) and publishes a synthetic outcome. Neither action cancels the actual worker execution, so a late real result produces a second outcome.
- **RETRY:** It only publishes `CONTEXT_CHANGED`, which will not re-dispatch a RUNNING item. It has a 5-second debounce and no attempt cap. It writes `_stallRecovery.lastRetryAt` into the user-visible WORKING layer, which can itself trip context-change triggers.
- **State check:** Only `isTerminal()` is checked, so SUSPENDED and WAITING cases receive recovery actions.
- **Binding names:** `"_diagnostics." + bindingName` with `setPath` breaks for binding names containing a dot.
- **Fix:** Give ESCALATE a dedicated escalation path; cancel through `WorkerExecutionManager`; keep counters in recovery state rather than context; skip non-RUNNING cases.

### F11 — HIGH — CONFIRMED — Poison-pill quarantine is inert, and wrong-scoped if it were wired
- **Where:** `/Users/mdproctor/claude/casehub/engine/resilience-core/src/main/java/io/casehub/engine/resilience/poison/PoisonPillDetector.java`.
- **What:** `recordFailure` has no production caller (text search for the name across main sources, so method references are covered). Nothing is ever quarantined.
- **If wired:**
  - State is keyed by worker name only, so one tenant's or definition's failures quarantine the same-named worker for everyone.
  - A blocked dispatch emits `WorkerRetriesExhaustedEvent` (`WorkerScheduleEventHandler:143`), which faults the case and creates a DLQ entry rather than deferring.
  - There is no half-open probe.
  - `isQuarantined` does an unsynchronised get-then-remove and can delete a fresh quarantine.
- **Fix:** Wire it from the failure handler; key by tenant, definition and worker; defer instead of exhausting.

### F12 — HIGH — CONFIRMED — DLQ replay bounds do not work
- **Where:** `DeadLetterReplayService.doReplay` and `DeadLetterAutoReplayJob`.
- **Defects:**
  - **Dead schedule:** After one dispatch the entry is marked REPLAYED regardless of outcome, so the `max-attempts` and `delays` schedule never advances past attempt 0.
  - **Unbounded loop:** A replay that fails again produces a new DLQ entry with `replayAttempts=0`, giving an infinite replay roughly every 30 minutes.
  - **Permanent retries:** Entries that cannot be replayed (terminal case, no event log, unknown worker) stay PENDING_REVIEW with attempts unchanged. They are retried on every scan forever and the "max-attempts reached" log can never fire.
  - **Attempts not persisted:** `entry.incrementReplayAttempts()` mutates a detached copy; `store.incrementReplayAttempts` is never called.
  - **Double dispatch:** The status check and the dispatch are not atomic, so manual plus auto replay, or two nodes, can dispatch twice.
  - **Input not recovered:** Replay passes null input despite the Javadoc saying the original input is recovered.
- **Fix:** Carry the replay lineage and attempt count onto re-exhaustion; discard un-replayable entries; claim entries with a compare-and-set status.

### F13 — HIGH — CONFIRMED (static) — Spring resilience module cannot wire
- **Where:** `/Users/mdproctor/claude/casehub/engine/resilience-spring/src/main/java/io/casehub/engine/resilience/spring/ResilienceManualConfig.java` and `/Users/mdproctor/claude/casehub/engine/resilience-spring/src/main/resources/META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
- **What:**
  - The config defines only the store, the detector and the auto-replay job.
  - `DeadLetterQueue`, `DeadLetterReplayService`, `DeadLetterEventHandler`, `CaseTimeoutEnforcer` and `PoisonPillWorkerExecutionGuard` are constructed only in the Quarkus `ResilienceBeans`.
  - The imports file names `io.casehub.resilience.spring.ResilienceManualConfig`, but the class lives in `io.casehub.engine.resilience.spring`.
  - The three `@Component` adapters are not imported.
  - The module has no tests.
- **Scenario:** A Spring app gets either a startup failure or no DLQ, timeout enforcement or guard.
- **Fix:** Complete the auto-configuration, fix the FQCN, and add a context-load test.

### F14 — MEDIUM — CONFIRMED — Timeout enforcement gaps
- **Where:** `CaseTimeoutEnforcer.scanForTimeouts`.
- **Defects:**
  - Only RUNNING cases are scanned; WAITING, SUSPENDED, STARTING and COMPENSATING never time out.
  - If `updateStateAndAppendEvent` throws, the cache says FAULTED and the DB says RUNNING. The next scan skips the case, and it resurrects as RUNNING after restart.
  - The JPA `fromEntity` does not restore `propagationContext`, so restored cases have no budget at all.
  - The state is set without `stateLock`, racing with completion.
  - `CaseInstanceCacheImpl` has no per-case removal, so the scan every second is O(all cases ever started).

### F15 — MEDIUM — SUSPECTED / CONFIRMED — DLQ persistence wiring
- **SUSPECTED:** `/Users/mdproctor/claude/casehub/engine/resilience/src/main/java/io/casehub/engine/resilience/quarkus/DeadLetterEventBusAdapter.java` uses `@ConsumeEvent` without `blocking = true`, so it runs on the event loop. With `JpaDeadLetterEntryStore` (`@Transactional`) I expect Quarkus to throw "Cannot start a JTA transaction from the IO thread", so no DLQ entry is saved. Not run.
- **CONFIRMED:**
  - `JpaDeadLetterEntryStore.toEntity` hard-codes `tenancyId = "default"`.
  - `query()` loads the whole table and filters in memory.
  - The default store is in-memory, so the DLQ is lost on restart.
  - There is no dedupe by case, worker and hash.

### F16 — MEDIUM — CONFIRMED — REST pagination and "latest" semantics are wrong
- **Where:** `CaseService.java:163-187`, `EventLogService.java:60-83`, `DefaultEngineCaseApi.whatChanged`.
- **Defects:**
  - `offset` is passed as a page index, so `offset=20` skips 400 rows.
  - `totalCount` and `X-Total-Count` are the size of the current page.
  - `hasMore` is always false.
  - ACL filtering happens after paging, giving short or empty pages.
  - `whatChanged` asks for 500 cases but the query caps at 100, with no ordering guarantee. It then issues one event query per case. Tenants with more than 100 cases silently miss changes.
  - `getLatestEvents` and the overview's "20 most recent events" use page 0 with ascending order (in both repositories), so they return the oldest N.
  - `getEventsSince` caps at 200 with `hasMore=false`.

### F17 — MEDIUM — CONFIRMED — Error mapping: client errors become 500, internal errors become 409
- **Where:** `/Users/mdproctor/claude/casehub/engine/rest/src/main/java/io/casehub/engine/rest/exception/`.
- **Client errors mapped to 500:**
  - Bad `eventTypes` or `streamTypes` (`valueOf`).
  - Missing or bad `since` (`Instant.parse`).
  - Null request body on start-case or send-signal.
  - A case that is in the DB but not in `CaseInstanceCache`: `CaseHubReactor.requireInstance` throws `IllegalArgumentException` and `query` throws `RuntimeException`. This hits every control and context endpoint after a restart or on another node, unless recovery re-populates the cache (not verified).
- **Internal errors mapped to 409:** `IllegalStateExceptionMapper` maps every `IllegalStateException` anywhere in the stack to 409 and returns the raw message.
- **Stale response:** Suspend, resume and cancel publish asynchronously and then immediately read state, so the response usually shows the old state.

### F18 — MEDIUM — CONFIRMED — ACL enforcement holes
- **Inert filter:** `AclEnforcementFilter.discoverAclCheck` inspects the generated `Engine*Resource` method and its interfaces. Generated resources delegate to `EngineCaseApi` rather than implement it, so `@AclCheck` is never found and the filter does nothing. Service-level `requireCaseAccess` still protects case-scoped operations.
- **Unprotected read:** `/Users/mdproctor/claude/casehub/engine/rest/src/main/java/io/casehub/engine/rest/service/GalleryMcpAdapter.java` has no ACL and no tenancy. It bypasses the READ check in `CaseDefinitionService.resolveDefinition`, and a null definition causes an NPE.
- **Inconsistent resource ids:** `startCaseAndMap` checks `CASE_DEFINITION` as `ns/name`; everything else uses `ns/name/version`. A per-version WRITE grant would not allow starting a case.
- **Latent cross-tenant read:** `CompensationQueryService.compensationChain` calls `ledgerRepository.findByCaseId(caseId)` with no tenant or ACL check. It has no callers today.
- **Stream leakage:** `CaseStreamBroadcaster` and `ExecutionStateBroadcaster` use one shared hot stream filtered by `caseId`; access is checked only at subscribe time.

### F19 — MEDIUM — CONFIRMED — yaml-cbr is largely unwired
- **Where:** `/Users/mdproctor/claude/casehub/engine/yaml-cbr/src/main/java/io/casehub/engine/yamlcbr/`.
- **What:**
  - `StepFileCallableDispatcher.register()` is a `@PostConstruct` on a POJO returned by a producer, so the container does not call it. The bean is `@ApplicationScoped` with no injection point, so it is never instantiated. `casehub:step-file` is never registered.
  - `YamlStepExecutionDispatcher` is never constructed, so `StepExecutionCbrBridge` never receives events.
  - `PlaybookOutcomeRecorder`, `GoalAwarePlaybookSelector`, `MindMapGoalDistanceCalculator` and `CbrPlanToStepConverter` have no callers; no hits in the engine or in the sibling repos the index covers.
- **Fix:** Wire them in or remove them; register explicitly from a startup observer.

### F20 — MEDIUM — CONFIRMED (logic) — yaml-cbr correctness once wired
- **Step failures swallowed:** `StepFileCallableDispatcher.execute` logs a failed step and returns partial output as success. An unknown plugin action silently returns empty success. It runs on `ForkJoinPool.commonPool` and passes a null action context.
- **Outcome vocabulary mismatch:** `GoalAwarePlaybookSelector.OUTCOME_WEIGHTS` uses COMPLETED/FAULTED/CANCELLED; the recorders write SUCCESS/FAILURE/PARTIAL_SUCCESS. Every recorded outcome scores 0.5, so failed playbooks rank equal to successful ones.
- **Selector ignores goals:** The per-goal score is similarity × quality × horizon weight with no goal-to-candidate term, so ranking is independent of the goals. `tenancyId` and the mind-map boost are unused.
- **Boost inversion:** `MindMapGoalDistanceCalculator` gives an unknown entity 1.0 and a known but unreachable one 0.0. Distance 4 scores 0.0 despite `MAX_DEPTH=4`.
- **Dropped steps:** `CbrPlanToStepConverter` silently drops steps whose capability is not in the catalogue.
- **Domain mismatch:** `PlaybookOutcomeRecorder` stores under `MemoryDomain(caseType)`; the bridge uses `cbrConfig.domain()`.

## 3. Gaps

**Unimplemented or dead:**
- `BackoffDelayCalculator` has no caller (real backoff is in `common-core RetryPolicies`); attempt 0 would yield a negative delay.
- The resilience `ConflictResolver` and `LastWriterWinsConflictResolver` are produced but never injected.
- `CaseEventPublisher` (GraphQL lifecycle and context streams), `EvolutionStreamBroadcaster.stream`, `ExecutionStateBroadcaster.composeInitial` and `CaseDefinitionService.getPipelineProjection` have no callers. `EngineModelEnricher.summary()` advertises subscriptions that do not exist.
- There is no circuit breaker, bulkhead or half-open logic anywhere in the resilience modules. The feature set is DLQ, poison-pill and case timeout only.
- `JudgmentWorkItemScheduler.resolveOriginRef` always returns null.
- `EvolutionMcpAdapter` and `GalleryMcpAdapter` have no generated REST or GraphQL resource, so they are MCP-only (parity gap).

**Missing tests for critical paths:**
- Any REST or GraphQL test against the real `CaseHubRuntimeImpl` (F3).
- The work-adapter completion path under JPA persistence (F2).
- Timeout followed by terminal cleanup (F1).
- DLQ replay that fails again (F12).
- Quorum gates end to end (F6).
- A judgment completing after restart (F7).
- Spring resilience context load (F13).
- ESCALATE with the real scheduler (F10).
- Both watchdog observers active together (F9).
- Pagination beyond page 0 (F16).

**For other reviewers (seen in passing, outside my slice):**
- `CaseHubRuntimeImpl.validateTenancy` and the typed-signal path put a repository-loaded, context-less instance into `CaseInstanceCache`.
- Two retry layers exist (engine `RetryPolicies` and the worker repo's `DefaultWorkerExecutor`); a possible N×M retry, not traced.
- Generated REST mutations are `@Transactional` while the reactor publishes async events before commit.

## 4. Checked and fine

- **Tenant resolution:** Generated resources and resolvers take the tenant from `currentPrincipal.tenancyId()`, never from the client. `requireCaseAccess` does a tenant-scoped lookup before the ACL check. Every `EvolutionMcpAdapter` method calls it before delegating.
- **Event fan-out:** `VertxEventDispatcher.dispatch` uses `publish`, so all three `WORKER_RETRIES_EXHAUSTED` consumers receive each event.
- **Restart ordering:** `BlackboardRegistry.get(UUID)` lazily hydrates DELEGATED items from the store, so startup recovery and late completions can find plan items. One residual risk: an empty entry created first by `getOrCreate` blocks hydration.
- **Idempotency:** Duplicate terminal WorkItem events are absorbed for plan items, via the `IllegalStateException` catch in `applyStatus`.
- **Exception leakage:** `CatchAllExceptionMapper` does not leak stack traces. The 403 body is generic.
- **Bounds:** `CaseInstanceQuery` clamps page to ≥ 0 and size to 1-100. `BackoffDelayCalculator` caps at 30 seconds with no overflow for sane inputs.
- **Thread safety:** `PoisonPillDetector.recordFailure` and `release` are synchronised.
- **Parsing:** `CallerRef.parse` is strict and null-safe.
- **Watchdog bridge:** `WatchdogAlertObserver` and `StallRecoveryDispatchHandler` re-check for a terminal case. The dispatch handler is `blocking = true`.