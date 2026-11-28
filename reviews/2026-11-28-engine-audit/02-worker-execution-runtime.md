<!-- Finding prefix: EXEC. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Robustness audit: worker execution, context, scheduling, recovery and Quarkus wiring

IntelliJ MCP tools worked throughout; no grep fallback was needed. Nothing was edited, built or run, so every finding below is from reading code. Paths are relative to `/Users/mdproctor/claude/casehub/engine`.

## 1. Coverage

**Read fully**
- `runtime/.../executor/*`: `SyncWorkerFunctionHandler`, `AgentWorkerFunctionHandler`, `PersistentWorkerFunctionHandler`, `DefaultWorkerExecutor`
- `runtime-core/.../executor/*`: `DefaultWorkerRuntime`, `WorkerRuntimeFactory`
- Context: `CaseContextImpl`, `WritableLayerImpl`, `InMemoryCaseContextStore`, `EpisodicLayerUpdater`
- `worker/scope/DefaultPersistentScope`, `SchedulerService`
- Recovery: `CaseRecoveryService`, `CaseRecoveryStateRegistry`, `DefaultRecoveryCoordinator`
- Work: `CaseResumptionService`, `PendingWorkRegistry`, `PendingWorkRegistryStartup`, `DefaultWorkOrchestrator`
- `MilestoneLifecycleManager` and its bus adapter, `CompositeWorkerExecutionManager`
- ACL: `WorkerGrantOrchestrator`, `WorkerIdentityResolver`
- Wiring: `RuntimeBeans`, `SpiDefaultBeans`, `VertxEventDispatcher`
- Bridges and callbacks: `QhorusMessageSignalBridge`, `WatchdogRecoveryBridge`, `CallbackWorkerProvisionerDecorator`, `CallbackActionRiskClassifier`
- All four `bootstrap/*`, `ActionGateDeploymentHealthCheck`, `identity/*`
- Memory: `AgentExperienceRecorder`, `AgentMemoryRetriever`, `CbrCaseRetainObserver`, `CaseMemoryObserver`, `ReasoningReconciliationService`
- Trust: `TrustConsolidationPhase`, `TrustEventRecorder`, `TrustEvolutionConfig`, `TrustScoreAgentTrustProvider`
- Config, marshaller, diff: `ConfigSecretManager`, `QuarkusConfigManager`, `ConfigSecretResolvingDeserializer`, `CaseHubObjectMapperProducer`, `TopLevelContextDiffStrategy`, `JsonPatchContextDiffStrategy`, `ContextDiffStrategyProducer`
- Worker defaults: `DefaultSignalSpace`, `DefaultErrorClassifier`, `DefaultFailureClassifier`, `FailureCritiqueService`, `EmptyWorkerContextProvider`, `DefaultWorkerFunctionProviderRegistry`, and the NoOp classes for provisioner, dispatch budget, plan adaptation, judgment scheduler, action gate, oversight gate and case channel

**Read partly**
- `SnapshotCaseContext` (first 150 of 350 lines)

**Followed out of slice to confirm findings**
- `WorkerExecutionOrchestrator`, `WorkerExecutionConfig`, `WorkerScheduleEvent`, `ScopedWorkerRegistry`, `CaseInstance`
- `WorkerScheduleEventHandler`, `WorkflowExecutionCompletedHandler` (lines 180–765), `ContextOutputApplier`, `MilestoneActivatedEventHandler`, `CaseCompletionTracker`, `CaseInstanceCacheImpl`
- `WorkerRecoveryCoordinator`, `DefaultWorkerExecutionRecoveryService`, `JpaCrossTenantCaseInstanceRepository`, `QuartzWorkerExecutionManager`, `CasehubDispatch`
- `javap` of `ClasspathBootstrap` in the platform bootstrap jar

**Not read**
- About 25 remaining `runtime-core/.../worker/NoOp*` classes
- `DefaultJudgmentEscalator`, `FaultEscalator`, `ReYieldEscalator`, `EvidencePresenceVerifier`, `AcceptAllVerifier`, `AllowAllWorkerExecutionGuard`
- `DefaultTriageModificationProvider`, `NoOpEvaluationProtocol`, `NoOpProtocolEnforcement`, `NoOpContextDiffStrategy`
- `MapCaseFile`, `InMemoryCaseContextStoreFactory`, `DefaultConfigContext`, `WorkCdi` (comment only), `WorkerIdentity`
- `OverlayTrustPropertyModel`, `TrustRelevantAction`, `NoOpCorpusSourceAdapter`
- Tests were not inspected beyond reference lookups.

## 2. Findings

### R5-01 — CRITICAL — CONFIRMED — every worker on a restored case hits an NPE
- **Where:** `runtime-core/.../worker/EmptyWorkerContextProvider.java:65`; `common-core/.../executor/WorkerExecutionOrchestrator.java:285-289`; `runtime-core/.../handler/WorkerScheduleEventHandler.java:336`; `persistence-hibernate/.../JpaCrossTenantCaseInstanceRepository.java:60-85`.
- **What:** `CaseInstance.setPropagationContext` has exactly one production caller, `CaseHubReactor.buildInstance`, at case start. `DefaultWorkerExecutionRecoveryService.loadOrRestoreCaseInstance` restores only the case context. The orchestrator then always calls the 4-arg `buildContext(..., instance.getPropagationContext())`, and the default provider does `parentContext.createChild()` unguarded.
- **Scenario:** JPA deployment restarts with a RUNNING case. Any recovered or newly dispatched worker throws NPE, goes through `retryHandler.handleFailure`, exhausts retries and faults the case. `dispatchCommand` NPEs the same way after `submit()`, so quiescence is decremented for a worker that is actually running. The case deadline and budget are also lost, because `CaseTimeoutEnforcer` skips a null context.
- **Fix:** Persist and restore `PropagationContext` with the instance, and null-guard both call sites.

### R5-02 — HIGH — ordering CONFIRMED, firing race SUSPECTED — recovery and schedulers start before YAML definitions exist
- **Where:** `runtime/.../engine/recovery/WorkerRecoveryCoordinator.java:54` (`@Priority(22)`); `QuartzWorkerExecutionManager:95` (20); `DbSchedulerLifecycle:93` (10); `runtime/.../bootstrap/CaseHubClassRegistrar.java:35` (150); platform `ClasspathBootstrap.onStart` has no `@Priority`, so 2500.
- **What:** `CaseYamlRegistrar` only runs inside `ClasspathBootstrap` at default priority. Recovered jobs are scheduled at priority 22 and can execute on scheduler threads while the main thread is still walking startup observers.
- **Scenario:** A recovered job for a YAML-defined case fires early. `WorkerExecutionOrchestrator:176-184` sees a null definition and burns a retry as "CaseDefinition not found". Worse, `loadOrRestoreCaseInstance` → `resolveFactory` logs "Falling back to volatile recovery" and caches that instance, so a case with a durable context store keeps the replay-derived context for the JVM's lifetime.
- **Unverified:** Whether Quartz or db-scheduler actually fires before the priority-2500 observer finishes.
- **Fix:** Run definition registration at a priority below 10, or gate recovery and scheduler start on a "definitions loaded" signal.

### R5-03 — HIGH — CONFIRMED logic, backend compensation unverified — crash recovery drops in-flight workers and ignores case state
- **Where:** `runtime/.../engine/recovery/DefaultWorkerExecutionRecoveryService.java:128-154`; `WorkerRecoveryCoordinator.java:58-70`.
- **What:** Only `WORKER_SCHEDULED` logs with no later event are rescheduled. A `WORKER_EXECUTION_STARTED` log marks the key as progressed, so a worker that was mid-execution at the crash is never re-run. The selection has no case-state filter, and `executeWorker` has none either. `findByTypes(RELEVANT_RECOVERY_EVENTS)` loads the full cross-tenant history on every boot.
- **Scenario:** JVM dies during a 30-second agent call. After restart the binding is never re-dispatched and the case stays RUNNING forever. Separately, a job scheduled just before a cancel is re-run after restart. On a large log the 60-second timeout sets status FAILED and the application starts anyway.
- **Unverified:** Whether a durable Quartz or db-scheduler job store re-fires the in-flight job on its own.
- **Fix:** Treat STARTED-without-terminal as recoverable (subject to side-effect classification), filter by case state, and bound the query to non-terminal cases.

### R5-04 — HIGH — CONFIRMED — `DefaultWorkOrchestrator` futures and WAITING cases can never complete
- **Where:** `runtime/.../orchestration/DefaultWorkOrchestrator.java:139-284`; `runtime-core/.../work/PendingWorkRegistry.java`; `CaseResumptionService.java:46`.
- **What:** `PendingWorkRegistry.complete` has one caller, on the success path of `WorkflowExecutionCompletedHandler:339`. There is no failure or timeout completion. Four ways to hang:
  - **Worker fails, expires or declines:** the future never completes, and `submitAndWait` leaves the case WAITING.
  - **Idempotency skip:** `WorkerScheduleEventHandler.decideAction` returns SKIP when the same input hash already exists. With `casehub.idempotency.window` unset that means all history, so a repeat `casehub:dispatch` with unchanged projected input never executes and never completes.
  - **Hash mismatch:** the orchestrator hashes with the first binding's `ct.inputProjection()` on a snapshot taken at submit (lines 222-236). The handler hashes with `capability.inputProjection()` on a later snapshot, because the event carries a null override. A binding-level projection or a concurrent context write produces a different key.
  - **Unguarded state change:** `waitMode` sets WAITING without checking current state, so a terminal case can be overwritten. Persistence failures for both `WORK_SUBMITTED` and WAITING are caught and ignored (lines 244-270).
- **Scenario:** A flow step runs `casehub:dispatch`, the worker times out, and `CasehubDispatch.dispatch`'s `CompletableFuture` never resolves.
- **Fix:** Compute the correlation key once and carry it on `WorkerScheduleEvent`. Complete the future, exceptionally where appropriate, from the failure, exhausted and skip paths. Guard the WAITING transition and propagate persistence failures.

### R5-05 — HIGH — CONFIRMED — Qhorus DECLINE/FAILURE is dropped under JPA and is not authenticated
- **Where:** `runtime/.../bridge/QhorusMessageSignalBridge.java:155-199`.
- **What:** The bridge loads the instance with `CrossTenantCaseInstanceRepository.findByUuid`, not the cache or `loadOrRestoreCaseInstance`. The JPA `fromEntity` never sets `caseContext`. `WorkflowExecutionCompletedHandler.handleSemanticFailure:512` then dereferences `getCaseContext().snapshot()`, and the resulting NPE is swallowed by the handler's catch-all after quiescence and settlement were already decremented. The in-memory repository returns the live object, so tests pass.
- **Second problem:** The event log is looked up by a numeric `correlationId` with no check that it belongs to the channel's case or tenant, is a `WORKER_SCHEDULED` entry, or that the sender is the assigned worker.
- **Scenario:** An external agent posts FAILURE on `case-{id}/worker:x`. Under JPA nothing happens and the binding hangs until some other timeout. Separately, any channel participant can fail an arbitrary binding by guessing a sequential event-log id.
- **Fix:** Resolve the instance through `loadOrRestoreCaseInstance`, and validate `eventLog.caseId`, tenancy, event type and sender.

### R5-06 — HIGH — CONFIRMED — a null `bindingName` aborts the whole completion handler
- **Where:** `runtime-core/.../memory/AgentExperienceRecorder.java:134,149`, called from `WorkflowExecutionCompletedHandler:212-221`.
- **What:** `storeReasoning` puts `bindingName` into a `HashMap` unguarded (`capabilityName` is guarded), then calls `Map.copyOf`, which throws on null values. The call sits outside any local try and before the outcome fork.
- **Scenario:** A worker dispatched through `DefaultWorkOrchestrator` (no binding name) returns reasoning while a `CaseMemoryStore` is present and `casehub.reasoning.enabled` is at its default of true. The handler's outer catch logs and returns. Output is never applied, no event log is written, no `CONTEXT_CHANGED` fires, quiescence is never decremented, and the case stalls.
- **Fix:** Guard the null, and wrap recorder calls so observability failures cannot abort result application.

### R5-07 — HIGH — `true` return CONFIRMED, resulting hang SUSPECTED — Level-3 "replan" reports success having done nothing
- **Where:** `runtime/.../recovery/DefaultRecoveryCoordinator.java:235-289, 385-400`.
- **What:** `DefaultRecoveryCoordinator` is a plain `@ApplicationScoped` bean, so it is always active; `NoOpRecoveryCoordinator` never is. `escalateToLevel3` marks replan attempted, sets all PENDING plan items OBSOLETE, calls `goalDecomposer.decompose` (a no-op `@DefaultBean` without the planning module) and returns `true`. The caller at `WorkflowExecutionCompletedHandler:700-705` then returns without dispatching `WorkerOutcomeResolvedEvent(EXHAUSTED)` or a fault.
- **Further defects in the same method:**
  - Check-then-act on `isReplanAttempted`, so two concurrent failures both replan.
  - A `decompose` exception leaves items obsoleted and the flag set.
  - `snapshotPlanVersion` stores a null snapshot and empty delta, with a racy `getLatest + 1`.
  - `findBinding` NPEs on a null binding name.
- **Scenario:** `recoveryPolicy.enabled`, no decomposer, a binding exhausts reroutes with a non-transient failure. The failure is swallowed and the case stays RUNNING with the binding marked `REROUTES_EXHAUSTED`.
- **Unverified:** Whether the published `CONTEXT_CHANGED` re-fires that binding.
- **Fix:** Return true only when the decomposer actually produced work, make the replan flag a CAS, and undo on failure.

### R5-08 — HIGH — CONFIRMED — timed-out workers are never cancelled, and late or duplicate results are applied
- **Where:** `runtime/.../executor/SyncWorkerFunctionHandler.java:138-165`; `AgentWorkerFunctionHandler.java:268-294`; `runtime/.../bridge/WatchdogRecoveryBridge.java:121-141`; `WorkflowExecutionCompletedHandler.handle:192-397`; `ContextOutputApplier.apply`.
- **What:**
  - **No cancellation:** On `TimeoutException` the handlers return `expired` but never call `future.cancel(true)`. The function or LLM call keeps running, and for REINVOKED bindings the binding lock is released while it does.
  - **No guard on the consumer:** The completion handler and `ContextOutputApplier` have no idempotency check and no case-state check, and events are consumed concurrently on virtual threads.
- **Scenario A:** Timeout triggers a retry or reroute while the orphan continues `spawnCase`, external calls and token spend, so side effects run twice.
- **Scenario B:** The watchdog publishes a synthetic `Expired` with a null hash without stopping the worker. The real result arrives later and is merged into the context after the binding was rerouted, or after the case was cancelled.
- **Fix:** Cancel or interrupt on timeout, give each execution an attempt id, and drop completions whose attempt is superseded or whose case is terminal.

### R5-09 — HIGH (gap) — CONFIRMED — the worker-facing stigmergy API is permanently a no-op
- **Where:** `runtime-core/.../executor/WorkerRuntimeFactory.java:106-166`.
- **What:** The 6-arg `create(...)` that builds real `SignalSpace`, `InterestSpace`, `NeighborSpace`, `RuleSpace` and `MetricsSpace` has zero references in production or tests. All three callers (`SyncWorkerFunctionHandler:126`, `DefaultPersistentScope:78`, and the 3-arg overload) get the NOOP spaces.
- **Scenario:** A worker calls `scope.signals().deposit(...)` or `interests()`. Nothing is recorded and nothing fails.
- **Fix:** Have the handlers call the full overload with worker and binding name, and add an integration test that perceives a deposited signal.

### R5-10 — MEDIUM — CONFIRMED — per-dispatch worker credentials are minted but never delivered or revoked
- **Where:** `runtime-core/.../acl/WorkerGrantOrchestrator.java:62-159`; `CaseContextChangedEventHandler:793-844`; `WorkflowExecutionCompletedHandler:198-209`; `WorkerExecutionOrchestrator.publishOutcome:383-395`.
- **What:**
  - **Token is dropped:** `WorkerScheduleEvent.workerCredentialToken()` is never read anywhere, and `publishOutcome` passes null. The token never reaches an in-process worker and `revokeForWorker` never runs.
  - **Wrong actor if it did run:** The handler passes `worker.name()` as `actorId`, not the credential's actor (`serviceAccountId` or `agent:worker-…`), so `revokeBatch` would target the wrong principal.
  - **No enforcement in-process:** `DefaultWorkerRuntime` performs no permission checks on `spawnCase`, `execute(workerName)` or `createChannel`, so `permissionIntent` is not enforced for in-process workers.
- **Scenario:** A long case with ephemeral identities accumulates a new ACL actor and grant on each dispatch. They live until expiry (up to one hour) or the terminal sweep.
- **Fix:** Carry the token through the event log and completion event, revoke using the credential's own actor id, and enforce the intent inside `WorkerRuntime`.

### R5-11 — MEDIUM — CONFIRMED — `unfault` is unreachable and broken on a cache miss
- **Where:** `runtime-core/.../recovery/CaseRecoveryService.java:82-119`.
- **What:**
  - **No callers:** No production code calls it; only tests do.
  - **Cache-miss path poisons the cache:** After a restart it loads a context-less, propagation-less instance from the cross-tenant repository and puts it in the cache. The cache never evicts, so every later handler NPEs on that case.
  - **Non-atomic state change:** State is set before `update`, with no CAS or lock, so a persistence failure leaves the cached instance RUNNING and the row FAULTED.
  - **Side effects:** It re-registers delay triggers that already fired, and leaks a tracker future.
- **Fix:** Load through `loadOrRestoreCaseInstance`, make the transition atomic, and expose it through an admin API with a tenancy check.

### R5-12 — MEDIUM — CONFIRMED — reasoning reconciliation duplicates traces and skips entries
- **Where:** `runtime/.../memory/ReasoningReconciliationService.java:59-112`.
- **What:**
  - **No dedupe:** It re-stores every reasoning trace after the watermark without checking whether the inline store succeeded, so each trace is stored at least twice.
  - **Full replay on restart:** The watermark is in memory, so each restart, and each node, replays the whole cross-tenant log with an unbounded query. `batchSize` is not pushed to the repository.
  - **Skipped entries:** `maxId` is advanced before the `batchSize` break and before a failed `store`, so the break-entry and any failed entry are never retried, despite the "will retry next cycle" log.
- **Fix:** Use a persistent watermark or a deterministic memory id with upsert, advance the watermark only past stored entries, and bound the query.

### R5-13 — MEDIUM — CONFIRMED — projection failures fail open and raw worker output is merged
- **Where:** `runtime/.../executor/DefaultWorkerExecutor.java:86-104`; `runtime/.../worker/scope/DefaultPersistentScope.java:105-121`; `DefaultWorkOrchestrator.transformAsMap:340-351` (falls back to `Map.of()`).
- **What:** Any exception in output projection, including a non-object result failing `convertValue` to `Map`, is logged or swallowed and the unprojected output is returned.
- **Scenario:** A JQ typo or a scalar projection result causes the worker's entire raw output, with keys the definition meant to drop, to be written into the working layer and trigger bindings.
- **Fix:** Treat projection failure as a worker failure.

### R5-14 — MEDIUM — CONFIRMED — persistent and reinvoked scoped workers are fragile and not durable
- **Where:** `runtime/.../executor/PersistentWorkerFunctionHandler.java:126-193`; `SyncWorkerFunctionHandler.java:110-123`; `ScopedWorkerRegistry`.
- **What:**
  - The handler thread catches `Exception` only, so an `Error` kills it with no completion event.
  - `publishCompletion` can itself throw from inside the catch block, because `loadOrRestoreCaseInstance` throws rather than returning null. The `freshInstance == null` branch is dead code.
  - Sessions, mailboxes and REINVOKED `accumulatedState` are in memory only.
- **Scenario:** After a restart a recovered PERSISTENT dispatch throws "Pre-registered persistent session not found", retries and faults. A REINVOKED worker silently restarts with empty state.
- **Fix:** Catch `Throwable`, guard completion publishing, and persist or explicitly rebuild scoped sessions on recovery.

### R5-15 — MEDIUM — CONFIRMED — faulted cases never reach case memory
- **Where:** `runtime/.../memory/CaseMemoryObserver.java:35-36`.
- **What:** The observer captures `"CaseFailed"`, but `CaseStatusChangedHandler:341` emits `"CaseFaulted"`.
- **Fix:** Use a shared constant.

### R5-16 — MEDIUM — CONFIRMED — the default watchdog action for CONVERSATION_STALL does nothing
- **Where:** `runtime/.../bridge/WatchdogRecoveryBridge.java:88-97,123-141`.
- **What:** `ConversationStallContext.correlationIds()` is used as agent ids and matched against `PlanItemRecord.executorName`, so `CANCEL_AFFECTED` matches nothing. Cases are resolved only from the in-memory cache.
- **Fix:** Map correlation ids to event log, then worker and binding.

### R5-17 — MEDIUM — CONFIRMED — `SchedulerService` mutates the shared definition and silently skips targets
- **Where:** `runtime-core/.../scheduler/SchedulerService.java:97-118`.
- **What:**
  - For `AgentTaskTarget` it calls `definition.getWorkers().add(...)`. `CaseDefinition.Builder.workers(Worker...)` stores `List.of(...)` (`CaseDefinition.java:957`), so that path throws `UnsupportedOperationException` during case start.
  - On the `ArrayList` path it synchronises on the list while every other reader streams unsynchronised.
  - Schedule bindings targeting SubCase, Judgment, Extension or HumanTask are parsed and then only logged at WARN.
  - One bad trigger (`IllegalArgumentException`) aborts registration of the remaining bindings.
- **Fix:** Resolve synthetic workers without mutating the definition, and reject unsupported schedule targets at definition validation.

### R5-18 — MEDIUM — CONFIRMED race — milestones can activate twice
- **Where:** `runtime-core/.../milestone/MilestoneLifecycleManager.java:104-138`; `MilestoneActivatedEventHandler:128-156`.
- **What:** Status is read from the context and activation is dispatched asynchronously. `CONTEXT_CHANGED` consumers run concurrently on virtual threads, so two events can both see PENDING. The activation handler only skips terminal states.
- **Scenario:** Two close context changes produce two `MILESTONE_ACTIVATED` logs, reset `activatedAt` and `slaDeadline`, and schedule the SLA job twice.
- **Also:** One throwing milestone expression aborts evaluation of the others on that event.
- **Fix:** Use an atomic PENDING→ACTIVE `compareAndSet` on the context before dispatch, with a per-milestone try/catch.

### R5-19 — LOW/MEDIUM — mechanics CONFIRMED, impact SUSPECTED — `CaseContextImpl` concurrency and fidelity
- **Where:** `runtime/.../context/CaseContextImpl.java:52,126-135,604-642`; `WritableLayerImpl.java`.
- **What:**
  - `layers` is a plain `LinkedHashMap` mutated by `computeIfAbsent` on the read path, concurrently with `snapshot()` and `asJsonNode()` iteration.
  - `snapshot()` and `fromLayerDocument()` reset every layer version to 0 and drop the frozen flag.
  - `get` and `getData` hand out live nested maps and lists that `setPath` and `EpisodicLayerUpdater` mutate in place.
  - `layer(name)` returns the writable implementation for semantic and episodic layers.
  - `applyDiff` does a non-atomic clear-then-putAll on durable stores.
- **Fix:** Use a concurrent map, carry version and frozen state into copies, and return deep or immutable views.

### R5-20 — LOW — CONFIRMED unless noted — smaller items
- **`AgentWorkerFunctionHandler:282-290`:** `Map.of` with boxed token counts NPEs if any is null. The `(Map)` cast of `inputData` is unchecked. `DefaultWorkerRuntime.execute:224` and `CbrCaseRetainObserver:359` call `agent.invoker()` unguarded. That it is null for deferred agents is SUSPECTED; if so, CBR retention is silently skipped for those cases.
- **`CallbackWorkerProvisionerDecorator:84-97`:** `terminate` resolves callbacks by `currentPrincipal.tenancyId()` and ignores its `tenancyId` argument. It fans out to all registrations, and the first exception aborts the rest.
- **`DefaultWorkerRuntime.awaitCase:285-313`:** Any waiter's `finally` removes the shared tracker future, so a second waiter never completes. A child absent from the cache waits to timeout even if it already completed.
- **`CaseYamlRegistrar:82-86`:** A malformed YAML definition is logged and the application boots without it.
- **`SnapshotCaseContext:114-126`:** `getList` always returns empty and `getPath` always returns null. `Map.copyOf` NPEs on a snapshot containing null values.
- **`TrustConsolidationPhase:172`:** `(int)(halfLife * negMultiplier)` can be 0, producing NaN or 0 decay. `ConsolidationConfig.overlayProperty` is never read.
- **`TrustEventRecorder`:** The ledger entry and its attestations are written without a transaction inside an `@ObservesAsync` observer.

## 3. Gaps

**Unimplemented or inert**
- No engine code fires `TrustRelevantAction` or produces `TrustEvolutionConfig`; the trust package does nothing unless an application supplies both.
- Seven NoOp classes have no producer in Quarkus: `NoOpActionGateScheduler`, `NoOpJudgmentScheduler`, `NoOpOversightGateService`, `NoOpStallRecoveryHandler`, `NoOpProvisionerConfigRegistry`, `NoOpAgentSelector`, `NoOpSystemPromptRenderer`.
- A `GateRequired` decision with no `ActionGateScheduler` returns from `handleGate` without applying output or faulting. `ActionGateDeploymentHealthCheck` only logs a warning, and its `isUnsatisfied()` guard is always false because `CallbackActionRiskClassifier` is itself a `@RiskClassifier` bean.
- `PendingWorkRegistry.onStart` re-registers futures that nobody holds.
- `CompositeWorkerExecutionManager.schedulePersistedEvent` drops the event with a WARN when no backend matches.
- `DefaultWorkerExecutionRecoveryService` never restores `PropagationContext` (see R5-01).

**Cross-slice observations for the owning reviewers**
- `CaseInstanceCacheImpl` never evicts.
- `ContextOutputApplier` with the `FAIL` strategy throws into the handler's catch-all, giving the same stall as R5-06.
- `handleSemanticFailure` updates `_diagnostics` with a non-atomic read-modify-write.

**Critical paths I found no test for** (reference search only, tests not read)
- Restore from JPA after restart, then execute a worker (R5-01).
- Startup recovery with YAML-only definitions (R5-02).
- A crash after `WORKER_EXECUTION_STARTED` (R5-03).
- `DefaultWorkOrchestrator.submit` or `submitAndWait` with a failing, skipped or re-projected worker (R5-04).
- `QhorusMessageSignalBridge` failure outcome against the JPA repository (R5-05).
- A real result arriving after timeout or after a watchdog synthetic Expired (R5-08).
- A signal deposited through the worker scope being perceived (R5-09).
- Credential revocation on worker completion (R5-10).
- `unfault` on a cache miss with real repositories (R5-11).

## 4. Checked and fine

- **`WritableLayerImpl`:** every public mutator and reader takes the layer lock, and `modify` and `engineUpdate` are atomic read-modify-writes. The gaps are the nested-object and layer-map issues in R5-19.
- **`EpisodicLayerUpdater`:** uses `engineUpdate`, so there are no lost increments.
- **`PendingWorkRegistry`:** register and complete are race-safe, and a double `complete` is a no-op.
- **`SyncWorkerFunctionHandler`:** it does not double-publish; the orphaned future's result is discarded, the executor's own retries and schema validation are correctly disabled, and exceptions are rethrown into the engine retry path. Its timeout is always non-null, because `WorkerExecutionConfig.withEffectiveTimeout` applies the default.
- **`CallbackActionRiskClassifier`:** fails safe to `GateRequired` when any remote classifier errors.
- **`WorkerGrantOrchestrator.grantAndMint`:** rolls back ACL grants if the credential store fails, caps TTL at one hour, and uses `SecureRandom` tokens.
- **`ConfigSecretResolvingDeserializer`:** used only for classpath YAML (`CaseYamlRegistrar`, `YamlCaseHub`), not for request input. It uses `Matcher.quoteReplacement`. Whether resolved secrets end up in a persisted `CaseMetaModel.definition` was not checked.
- **`CaseRecoveryStateRegistry`:** evicted on terminal state by `CaseStatusChangedHandler:216`.
- **`VertxEventDispatcher`:** immutable mapping, and unknown event types throw.
- **`DefaultErrorClassifier` / `DefaultFailureClassifier`:** substring heuristics only; no state.
- **`AgentMemoryRetriever`:** failures degrade to an empty list.