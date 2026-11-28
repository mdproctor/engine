<!-- Finding prefix: LIFE. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Robustness audit: case lifecycle and engine handlers

All findings are from code reading only; nothing was run. IntelliJ MCP tools worked throughout. Paths are relative to `/Users/mdproctor/claude/casehub/engine`.

## 1. Coverage

**Read fully**
- `runtime/.../engine/`: `CaseHubReactor`, `CaseHubRuntimeImpl`, `MvelExpressionEngine`
- `runtime-core/.../engine/`: `CaseEvaluationSerializer`, `QuiescenceTracker`, `SignalSettlementTracker`, `CaseCompletionTracker`, `ChoreographyLoopControl`, `JQExpressionEngine`, `LambdaExpressionEngine`, `EngineResetService`, `cache/CaseInstanceCacheImpl`
- `runtime-core/.../engine/handler/`: `CaseContextChangedEventHandler`, `WorkflowExecutionCompletedHandler`, `WorkerScheduleEventHandler`, `CaseStatusChangedHandler`, `GoalReachedEventHandler`, `ContextOutputApplier`, `WorkerRetriesExhaustedEventHandler`
- `runtime/.../engine/handler/`: `CaseStartedEventHandler`, and five adapters (`WorkflowExecutionCompleted`, `CaseContextChanged`, `CaseStatusChanged`, `ContextSignal`, `ActionGateApproved`)
- `runtime/.../engine/recovery/`: `DefaultWorkerExecutionRecoveryService`, `EventLogReplayRecoveryStrategy`, `SnapshotRecoveryStrategy`, `WorkerRecoveryCoordinator`
- `runtime/.../internal/recovery/DefaultStallClassifier`

**Read all logic, skipped only imports and field declarations**
- `SignalReceivedEventHandler`, `DefaultCaseDefinitionRegistry`, `DefaultExpressionEngineRegistry`
- `ActionGateApproved/Rejected/ExpiredHandler`, `JudgmentCompleted/Escalation/ExpiredHandler`
- `Milestone{Activated,Completed,SLAViolated}EventHandler`, `ScopedWorkerOutputHandler`, `ScopedWorkerTerminationHandler`, `ContextSignalEventHandler`, `AgentRoutingEscalationHandler`

**Followed out of slice to confirm findings**
- `CaseInstance`, `CaseContextImpl`, `VertxEventDispatcher`, `CaseResumptionService`, `CaseRecoveryService`, `MilestoneLifecycleManager`, `WorkerOutcomeResolvedHandler`
- Parts of `JpaCaseInstanceRepository`, `JpaCrossTenantCaseInstanceRepository`, `JpaEventLogRepository`, `WorkerExecutionOrchestrator`, `RuntimeBeans`

**Not read**
- `DefaultCaseEventRecorder`, `CaseHubRegistry`, `DefaultCaseQueryService`, `RuntimeEventCodecRegistrar`, `WorkerRecoveryHealthCheck`, `RecoveryStatus`
- `ExpectationValidator`, `ExpectationValidationResult`, `CapabilityTagHelper`, `CommandContent`
- The other 15 one-method event-bus adapters. I inferred their threading annotation from the `@ConsumeEvent` line and file length only.
- `WritableLayerImpl` and the context stores, `RetryOrchestrator`, the planning and sub-case handlers.
- Tests: I only listed file names; I did not read test bodies, so "no test" statements below are based on file names.

## 2. Findings

### F1 — CRITICAL — CONFIRMED — Predicate-based completion is never evaluated
- **Where:** `runtime-core/.../handler/GoalReachedEventHandler.java:109-112`; builder at `api/.../CaseDefinition.java:1040`; validation at `DefaultCaseDefinitionRegistry.java:346`.
- **What:** `evaluateCompletion` returns immediately unless the completion is a `GoalBasedCompletion`. `PredicateBasedCompletion` (`completion("<jq>")` / YAML `doneWhen:`) is validated at registration and shown by REST. No engine code evaluates it; the only `getDoneWhen()` evaluation is in `rest-core/CaseService` for display.
- **Scenario:** a definition with `completion: {doneWhen: ".approved == true"}` runs its workers, the predicate becomes true, and the case stays RUNNING forever.
- **Fix:** evaluate `doneWhen` in the context-changed evaluation after goals and dispatch `CaseStatusChanged(COMPLETED)`.

### F2 — CRITICAL — CONFIRMED — Worker-completion handler swallows mid-way failures and strands the case
- **Where:** `WorkflowExecutionCompletedHandler.java:192-397` (catch at 391); `ContextOutputApplier.java:56-62`.
- **What:** the whole success path sits in one `try { … } catch (Exception) { LOG.error }`. Anything thrown after the worker has finished leaves the case with no settlement record, no quiescence decrement, no `WORKER_EXECUTION_COMPLETED`, no `CONTEXT_CHANGED`, and no fault.
- **Scenario A (normal operation):** a binding uses conflict strategy `FAIL` and the worker writes an existing key. `ContextOutputApplier` throws `IllegalStateException`, the handler logs it, and the case stays RUNNING forever. Re-dispatch is then blocked by the idempotency skip (F4).
- **Scenario B:** `eventLogRepository.append` (line 337) fails transiently after the output was already applied in memory. Context and event log diverge and nothing re-evaluates.
- **Scenario C:** `handleSemanticFailure` throws mid-way (classifier, critique service, or a `_diagnostics` cast). No `WorkerOutcomeResolvedEvent` or fault is emitted.
- **Fix:** on exception, always release the trackers and dispatch `CaseStatusChanged(FAULTED)` with the cause; make "apply output + append log + publish" atomic or compensating.

### F3 — HIGH — CONFIRMED — Other catch-and-log sites leave cases stuck with no fault or retry
- **`CaseStartedEventHandler.java:88-162`:** any failure (channel open, log append, trigger registration, `update`) is swallowed. `startCase` still returns the UUID, and the case sits in STARTING/RUNNING without the initial `CONTEXT_CHANGED`. Separately, `CaseHubReactor.java:262-263` puts the instance in the cache before `save`, so a failed save leaves a phantom entry with `tenancyId == null`.
- **`GoalReachedEventHandler.java:70-106`:** if the `GOAL_REACHED` append or `findByCaseAndTypes` fails, completion is not evaluated. Goals are only re-detected on the next context change, and for the final worker there is none.
- **`WorkerScheduleEventHandler.java:120-202`:**
  - A bridge or input failure silently drops the dispatch.
  - If `submit` throws after `appendAndReturnId` (line 308 then 322), `WORKER_SCHEDULED` is persisted but the worker never runs, and later dispatches hit SKIP.
  - If `dispatchCommand` throws after a successful submit, quiescence is decremented although the worker is running.
- **`CaseContextChangedEventHandler.java:294-312`:** an exception in `rules()` skips `goals()`, observations and convergence for that cycle.
- **Fix:** route handler failures to a per-case fault or retry path rather than only logging; evaluate goals independently of rule dispatch.

### F4 — HIGH — CONFIRMED (not checked against tests) — Idempotency skip blocks retry and reroute to the same worker
- **Where:** `WorkerScheduleEventHandler.java:212-226, 353-375`; `RuntimeBeans.java:781` (`casehub.idempotency.window` is optional and unset by default).
- **What:** `decideAction` skips whenever any prior SCHEDULED/STARTED/COMPLETED event has the same input hash, ignoring later failed/declined/expired outcomes. With no window, this covers the whole case lifetime. The reroute path deliberately clears transient exclusions (`CaseContextChangedEventHandler.java:613-642`) so the same agent can be retried, but the retry is then skipped.
- **Scenario:** a single worker with an `inputProjection` returns `Failed` (transient). On reroute the same worker and same hash produce SKIP: no execution, no event, no fault. The same happens to a legitimate loop that re-invokes a worker with identical projected input.
- **Caveat:** without a projection the hash covers the whole working layer including `_diagnostics`, so it changes and the retry goes through.
- **On SKIP:** the settlement `expected` count (incremented at `CaseContextChangedEventHandler.java:786`) is never completed, so `signalAndAwait` runs to timeout.
- **Fix:** treat a terminal non-success outcome as releasing the idempotency key; settle the signal on SKIP.

### F5 — HIGH — CONFIRMED — Failed/Declined/Expired outcomes are only acted on by the planning module
- **Where:** `WorkflowExecutionCompletedHandler.java:737-739`; `planning-core/.../WorkerOutcomeResolvedHandler.java:60-63`.
- **What:** the default `OutcomePolicy` is REROUTE ×3. The handler writes `_diagnostics` via `context.set` (no `CONTEXT_CHANGED`) and dispatches `WorkerOutcomeResolvedEvent`. The only consumer is the planning adapter, and it returns immediately when the case has no plan.
- **Scenario:** in a deployment without planning (the documented `ChoreographyLoopControl` mode), or for a case without a plan, a worker returns `Failed`. Nothing re-evaluates bindings and nothing faults the case; it stays RUNNING forever. The same holds for EXHAUSTED when `recoveryCoordinator` returns false.
- **Fix:** have the completion handler itself dispatch `CONTEXT_CHANGED` for REROUTE and fault or escalate for EXHAUSTED.

### F6 — HIGH — CONFIRMED — Terminal transition mutates memory before persistence and cleanup is unguarded
- **Where:** `CaseStatusChangedHandler.java:159-270`.
- **What:** `trySetTerminalState` flips the in-memory state, then `updateStateAndAppendEvent` runs with no try/catch. After that come about 20 cleanup calls in sequence, none individually guarded.
- **Scenario A:** the DB write fails. Memory says COMPLETED, the DB says RUNNING, no cleanup runs, and no `CaseCompletedEvent` reaches parents or observers. A retry is rejected as a "duplicate terminal transition". After restart the case is RUNNING again.
- **Scenario B:** `caseChannelProvider.listChannels/closeChannel` (external) throws. Triggers are not cancelled, scoped workers not terminated, registries not evicted, outcome observers not fired, and `CaseCompletedEvent`/`CaseFaultedEvent` never dispatched.
- **Fix:** persist first (or roll back the in-memory state on failure) and wrap each cleanup step so the terminal events always fire.

### F7 — HIGH — CONFIRMED — Non-terminal `setState` can overwrite a terminal state
- **Where:** `CaseStatusChangedHandler.java:166-168`; `CaseResumptionService.java:53-63`; `CaseInstance.java:136`; `CaseHubReactor.java:398-436`.
- **What:** only terminal transitions take `stateLock`. SUSPENDED/RUNNING/WAITING use a plain `setState` with no check of the current state or of the event's `oldStatus`. The reactor checks then publishes, and `CASE_STATUS_CHANGED` consumers run concurrently (`blocking = true`, unordered).
- **Scenario:** `suspendCase` passes its RUNNING check while a goal completes the case. COMPLETED is processed and cleanup runs; then the SUSPENDED event sets and persists SUSPENDED. A later `resumeCase` moves it to RUNNING and re-evaluates bindings on a case whose channels, triggers and stores are closed. The same shape applies to `resumeIfWaiting` racing a cancel.
- **Fix:** one guarded compare-and-set transition on `CaseInstance` that validates the expected old state and rejects any transition out of a terminal state.

### F8 — HIGH — CONFIRMED — Worker completions are unserialized; `_diagnostics` updates can be lost; late completions mutate finished cases
- **Where:** `WorkflowExecutionCompletedHandler.java:192-397, 530-642, 960-993`.
- **What:**
  - Only binding evaluation goes through `CaseEvaluationSerializer`. Completions run on independent virtual threads.
  - `_diagnostics` is read, deep-copied and written back with no lock in three places.
  - There is no case-state check anywhere in the handler.
  - `WorkerExecutionManager` has no cancel method, so cancel/fault never stops in-flight workers.
- **Scenario A:** two parallel bindings fail concurrently. One's attempts, history and `excludedAgents` are overwritten, so reroute counting and exclusion are wrong.
- **Scenario B:** a case is cancelled while a worker runs. The late completion applies output to the closed context and appends `WORKER_EXECUTION_COMPLETED` after `CASE_CANCELLED`. A `Failed` outcome with a FAULT policy dispatches FAULTED on a cancelled case.
- **Scenario C:** a worker completes while the case is SUSPENDED. Its `CONTEXT_CHANGED` is dropped; resume publishes `changedLayer = null`, so bindings with `listenLayer` set miss the change.
- **Fix:** run all per-case mutations through the per-case serializer, check state on entry, and add worker cancellation on terminal transitions.

### F9 — HIGH — CONFIRMED — Restart recovery can restore a stale context
- **Where:** `SnapshotRecoveryStrategy.java:48-57`; `JpaCaseInstanceRepository.java:86-108, 129-147`; `WorkflowExecutionCompletedHandler` (no `update` on the success path).
- **What:** the snapshot is refreshed only in `updateStateAndAppendEvent`, i.e. on status transitions. JPA `update()` copies whatever is already on the instance, while the in-memory repository refreshes in both methods. Worker outputs and signals only append event logs. `recover()` prefers any non-null snapshot over replay.
- **Scenario:** a case goes WAITING → RUNNING (snapshot taken), two more workers complete, then the process crashes. On restart the context is the WAITING-era snapshot and the later outputs are gone. Their `WORKER_EXECUTION_COMPLETED` events block re-execution (F4).
- **Also not persisted or replayed:** binding `contextWrite` values and `_diagnostics`.
- **Fix:** refresh the snapshot in the same transaction as every context-mutating event append, or replay events newer than the snapshot.

### F10 — HIGH — CONFIRMED — Restored instances are incomplete, can poison the cache, and can be duplicated
- **Where:** `CaseHubRuntimeImpl.java:176-183, 297-304`; `DefaultWorkerExecutionRecoveryService.java:72-95`; `JpaCrossTenantCaseInstanceRepository.java:60-85`.
- **What:**
  - Cross-tenant `fromEntity` sets no `caseContext`, `propagationContext`, `pendingActionGate`, labels or exchange headers.
  - The typed `signal` and `validateTenancy` paths put that bare instance straight into the cache.
  - `loadOrRestoreCaseInstance` then returns it on cache hit. When it does restore, it sets only the context.
  - `loadOrRestoreCaseInstance` is check-then-act with no lock.
- **Scenario A:** after restart a client calls `cancelCase(id, tenant)`. The context-less instance is cached and the status handler throws an NPE at `getCaseContext().snapshot()` (line 194) after persisting CANCELLED, with no cleanup. Every later handler for that case also NPEs.
- **Scenario B:** on a properly restored case, `WorkerScheduleEventHandler.java:336` NPEs on `getPropagationContext()` after the worker was already submitted. The deadline budget is also lost.
- **Scenario C:** two recovered workers start concurrently, each loads its own `CaseInstance` and the last `put` wins. Events then carry different objects for one case and state and context diverge.
- **Fix:** a single `computeIfAbsent`-style loader that fully rehydrates the instance; never cache a repository instance directly.

### F11 — HIGH — CONFIRMED — Post-restart lookups are cache-only, so human decisions are discarded and API calls fail
- **Where:** `ActionGateApprovedHandler.java:67-73`, `ActionGateRejectedHandler.java:75-81`, `ActionGateExpiredHandler.java:70-76`, `JudgmentCompletedHandler.java:71-77`, `WorkerRetriesExhaustedEventHandler.java:54-55`, `CaseHubReactor.java:438-444`.
- **What:** the gate and judgment handlers log "not in cache — discarding" and return. `WorkerRetriesExhaustedEventHandler` NPEs on the same miss, which is swallowed. `requireInstance` throws for signal, cancel, suspend, resume and query; this also makes the handler's own recovery branch (`SignalReceivedEventHandler.java:134-137`) unreachable from the API.
- **Scenario:** an approval or judgment WorkItem is resolved after a restart. The decision is dropped and the case stalls forever. Until some worker event happens to load the case, every signal or cancel fails with "Case instance not found".
- **Stale doc:** the `CaseInstance.pendingActionGate` javadoc still says the gate is not persisted; JPA does persist it, but the restore path does not map it (F10).
- **Fix:** use `loadOrRestoreCaseInstance` (fixed per F10) in all these lookups.

### F12 — HIGH — event-loop execution CONFIRMED, resulting failure SUSPECTED — Gate approval runs on the Vert.x event loop and can lose the deferred output
- **Where:** `runtime/.../handler/ActionGateApprovedEventBusAdapter.java:29`; `ActionGateApprovedHandler.java:111-126`.
- **What:** this is the only adapter with neither `blocking = true` nor `@RunOnVirtualThread`, so it runs on the event loop. The handler calls `@Transactional` JPA `update` and `append`. I expect Quarkus to reject a JTA transaction on an IO thread, but did not run it; at minimum it blocks the event loop.
- **Ordering problem (CONFIRMED):** the handler clears the gate in memory, then persists, then writes the log, then re-fires completion, with no try/catch. A failure at persist or log leaves the gate cleared and the deferred worker output never applied. The Rejected and Expired handlers do guard their log write.
- **Also silent drops:** a resolution-validation failure (lines 98-108) or worker-not-found (131-136) discards the output without faulting the case.
- **Fix:** add `@RunOnVirtualThread`; re-fire before or atomically with clearing the gate; fault the case on discard.

### F13 — HIGH — CONFIRMED — Startup recovery is narrow, unbounded, and its timeout does not bound anything
- **Where:** `DefaultWorkerExecutionRecoveryService.java:128-154`; `WorkerRecoveryCoordinator.java:58-71`.
- **What:**
  - Any non-SCHEDULED event marks the key as progressed. A worker that was STARTED at crash time is never re-run or failed.
  - Nothing re-publishes `CONTEXT_CHANGED` for RUNNING cases after restart.
  - `findByTypes` loads every scheduling and milestone event for all cases and tenants ever.
  - There is no terminal-state filter in this method. I did not check whether `schedulePersistedEvent` filters downstream.
  - The 60s timeout sits inside try-with-resources on a virtual-thread executor. `close()` waits for the task, so startup blocks until recovery finishes and the status is still reported FAILED.
- **Scenario:** crash while a worker is mid-execution. After restart the case is RUNNING with a STARTED event and nothing ever advances it.
- **Fix:** recover STARTED-without-outcome executions, kick an evaluation for every non-terminal case, scope the query to non-terminal cases, and use `shutdownNow` on timeout.

### F14 — HIGH — CONFIRMED — Per-case state is never evicted
- **Where:** `CaseInstanceCacheImpl.java:28` (the SPI has no remove); `CaseEvaluationSerializer.java:81`; `WorkerScheduleEventHandler.java:69`; `SignalReceivedEventHandler` `locks`; `QuiescenceTracker.java:30`.
- **What:**
  - Every `CaseInstance` and its full context stay on the heap for the JVM lifetime.
  - `CaseEvaluationSerializer.evict` has zero production callers.
  - The schedule lock map (keyed by case+worker+hash) and the signal lock map (keyed by caller-supplied path) only grow.
  - Quiescence state is created for every case and removed only if someone called `awaitQuiescence`.
- **Scenario:** a steady case throughput leads to monotonic heap growth and eventual OOM.
- **Fix:** evict cache, gate, locks and tracker state in the terminal branch of `CaseStatusChangedHandler`; add `remove` to `CaseInstanceCache`.

### F15 — MEDIUM — CONFIRMED (not checked against tests) — Local-rule context writes go to the snapshot
- **Where:** `CaseContextChangedEventHandler.java:1440-1451`.
- **What:** batched `WriteContext` actions are written into `contextSnapshot` cast to `MutableCaseContext`. For most publishers that is a deep copy (`CaseContextImpl.snapshot()`). The handler then re-dispatches that same snapshot.
- **Scenario:** a rule writes `escalate=true`. Bindings and goals fire against the snapshot, but workers read the live context (no key), and the next real change produces a snapshot without it. Nothing is logged or persisted.
- **Inconsistency:** the Judgment and ContextSignal handlers pass the live context as the "snapshot" (e.g. `ContextSignalEventHandler.java:71`), so the behaviour differs by event source and those evaluations read mutable state.
- **Fix:** apply rule writes to the live context through the normal output path, and always publish real snapshots.

### F16 — MEDIUM — CONFIRMED (choreography mode) — `SignalTarget` bindings have no idempotency
- **Where:** `CaseContextChangedEventHandler.java:522-525`; `ContextSignalEventHandler.java:44-72`; `ChoreographyLoopControl.java:34-39`.
- **What:** each evaluation where the binding is eligible dispatches a `ContextSignalEvent`. Its handler sets keys, appends `CONTEXT_SIGNAL_APPLIED`, and publishes `CONTEXT_CHANGED` unconditionally, even when the values did not change. It has no state check and no try/catch.
- **Scenario:** a binding `when: .status == "open"` targets a signal that sets `flag: true`. It loops forever with unbounded event-log growth until the case ends. This also inflates the budget counters; the only stop is a configured evaluation-cycle budget, which then faults the case.
- **Fix:** skip the publish and log when the payload produces no diff, or record fired signal bindings.

### F17 — MEDIUM — CONFIRMED — A throwing lambda aborts the cycle; JQ errors are silent
- **Where:** `LambdaExpressionEngine.java:31-33`; `CaseContextChangedEventHandler.java:331-347, 475-480`; `JQExpressionEngine.java:53-55`.
- **What:** a lambda `when`, filter or goal that throws (for example an NPE on a key not yet present) propagates out of `rules()` or `goals()`. All other bindings and all goals are skipped for that cycle. MVEL catches and warns. JQ returns false on a runtime error with no log.
- **Scenario:** one binding's lambda dereferences a key that a later worker produces. Every evaluation before that point dispatches nothing, and the case never starts its first worker.
- **Fix:** evaluate each binding and goal in its own try/catch and log failures.

### F18 — MEDIUM — CONFIRMED — `GOAL_REACHED` is re-recorded on every evaluation and latches forever
- **Where:** `CaseContextChangedEventHandler.java:465-485`; `GoalReachedEventHandler.java:77-101, 122-129`.
- **What:** `goals()` dispatches every goal whose condition is currently true on every context change. The handler appends a new `GOAL_REACHED` row, an episodic record and a lifecycle event each time. Completion is computed from the event log, so a goal counts as reached even if its condition later becomes false.
- **Scenario:** with `allOf(A,B)` and A true from the start, there is one duplicate row and lifecycle event per context change. If A later turns false and then B becomes true, the case still completes.
- **Fix:** dedupe against already-logged goals before dispatch; decide explicitly whether goals latch.

### F19 — MEDIUM — CONFIRMED structurally — Milestone transitions are check-then-act across threads
- **Where:** `runtime-core/.../milestone/MilestoneLifecycleManager.java:104-155`; `MilestoneActivatedEventHandler.java:128-156`; `MilestoneCompletedEventHandler.java:119-140`; `MilestoneSLAViolatedEventHandler.java:92-106`.
- **What:**
  - The manager reads status from the live context and dispatches. The handlers apply the change later on other virtual threads, with no per-case serialization.
  - `MilestoneCompleted` replaces the whole milestone map, dropping `activatedAt` and `slaDeadline`.
  - The SLA-violated handler never checks milestone or case state.
- **Scenario A:** two `CONTEXT_CHANGED` events arrive in quick succession. The result is two `MILESTONE_ACTIVATED` logs, a reset `activatedAt`, and a rescheduled SLA job.
- **Scenario B:** an activation handler interleaves with completion and overwrites COMPLETED with ACTIVE, arming an SLA job for a finished milestone.
- **Scenario C:** an SLA job fires at the completion boundary and marks a completed milestone BREACHED.
- **Fix:** run milestone evaluation and application inside the per-case serializer; use `setPath` on individual fields.

### F20 — MEDIUM — CONFIRMED — Settlement and quiescence accounting is unbalanced on several paths

| Path | Effect |
|---|---|
| Idempotency SKIP (F4) | `expected` never completed; `signalAndAwait` times out |
| Scoped / non-TRANSIENT success (`ScopedWorkerOutputHandler`, which has no tracker calls) | Neither tracker is completed; `signalAndAwait` / `awaitQuiescence` time out |
| Planned action classified Autonomous, or gate-approved re-fire (`WorkflowExecutionCompletedHandler.java:238-244, 451-455`, re-entering `handle` at 387) | `onWorkerCompleted` called twice; quiescence resolves while another worker is still running |
| `WorkerRetriesExhaustedEventHandler` | Never decrements active workers |
| Signal ignored or failed (`SignalReceivedEventHandler.java:89-112, 142-144`), or case not RUNNING at `CaseContextChangedEventHandler.java:244` | Never `markFullyDispatched`; caller blocks to timeout |

- **Related:** `signal()` returns normally when the signal was dropped (for example case SUSPENDED) or failed, so callers cannot tell.
- **Fix:** complete or abort the settlement on every exit path; make plain `signal` surface rejection.

### F21 — MEDIUM — CONFIRMED — Judgment handler defects
- **`JudgmentEscalationHandler.java:198-211`:** the binding and definition are found by scanning all definitions by binding name, ignoring `event.caseId()`. Two case types with a binding named `review` share the first one's escalator, target and `maxEscalations`.
- **`JudgmentCompletedHandler.java:152-162`:** `context.set("_diagnostics.<b>.verificationRejected", …)` creates a flat top-level key containing dots, not a nested path, so the routing code that reads `_diagnostics` never sees it.
- **`JudgmentCompletedHandler.java:178-183`:** `outputMapping` is only null-checked. The response is always written as `{decision, evidence}` under the binding name. I did not check whether the mapping is applied elsewhere.
- **Fix:** resolve the definition from the case instance; use `setPath`.

### F22 — LOW/MEDIUM — mixed confidence
- **`CaseEvaluationSerializer.java:148-154`** — CONFIRMED. `runEvaluator` catches `Exception`, not `Throwable`. An `Error` in a queued evaluator leaves `gate.evaluating = true` forever (case never evaluated again) and `activeEvaluations` never reaches zero, so `reset()` hangs.
- **`CaseContextChangedEventHandler.java:533-540`** — SUSPECTED. `AgentTaskTarget` appends a synthetic worker to the shared definition's worker list at runtime while parallel dispatch threads stream it unsynchronized. That worker is absent after restart, which gives "Worker not found" for recovered events and for gate re-fire.
- **`CaseContextImpl.java:52, 127-134`** — CONFIRMED structurally. `layers` is a plain `LinkedHashMap` mutated by `computeIfAbsent` while `snapshot()`/`asJsonNode()` iterate on other threads.
- **`CaseRecoveryService.unfault`** — SUSPECTED. It reuses an instance whose stores were closed and whose per-case registries were evicted at fault time; on a cache miss it caches a context-less instance (F10).

## 3. Gaps

**Unimplemented or dead**
- `PredicateBasedCompletion` is never executed (F1).
- `JudgmentExpiredEvent` is never constructed in production code, so `JudgmentExpiredHandler` and its adapter are dead. I found no judgment-expiry path in this slice.
- `CaseCompletionTracker.register` is called only from `unfault`, so `complete`/`completeExceptionally` in the status handler are no-ops for normal cases.
- `ExtensionTarget` and `HumanTaskTarget` bindings only log a warning (`CaseContextChangedEventHandler.java:526-532`).
- If no `JudgmentScheduler` is present, judgment bindings are skipped with a warning and the case waits forever (lines 872-877).
- `NoOpActionGateScheduler` accepts gates silently; the case stalls with a pending gate. The startup check only warns.
- `AgentRoutingEscalationHandler`: with no oversight channel the escalation is "absorbed" and the plan item stays ESCALATED (the log cites engine#383).
- `WorkerExecutionManager` has no cancel API (F8).
- The typed-signal and `validateTenancy` paths use a cross-tenant lookup; plain `signal`, `cancelCase(id)`, and `query` do no tenant check at all in this layer.

**Critical paths with no test, judged by test file names**
- `runtime-core/src/test/.../engine/handler` contains only `GoalReachedEventHandlerTest`, `CaseContextChangedEnsembleTest` and `CommandContentTest`. I did not list `runtime/src/test/.../engine/handler` contents or search other modules, so tests may exist elsewhere.
- No visible unit tests for:
  - `WorkflowExecutionCompletedHandler`: exception mid-handle, FAIL conflict strategy, concurrent failures, completion after terminal.
  - `CaseStatusChangedHandler`: persistence failure, cleanup failure, suspend/cancel versus completion races.
  - `WorkerScheduleEventHandler`: skip after a failed outcome, submit failure after append.
  - Gate approve/reject after restart.
  - Recovery with a stale snapshot under JPA.
  - Concurrent `loadOrRestoreCaseInstance`.
  - Predicate completion end to end.

## 4. Checked and fine
- **`CaseEvaluationSerializer`:** the gate hand-off, drain loop and reset/submit interlock are correct for `Exception`-class failures. Queued evaluators are not lost, and settlement IDs of queued events are returned by the draining thread.
- **Duplicate terminal transitions:** `trySetTerminalState` makes them idempotent (the first wins), and both the DB update and event append are in one transaction in JPA.
- **`ContextOutputApplier`:** output application is atomic per case under its own lock, and the lock is evicted on terminal.
- **`SignalSettlementTracker` and `QuiescenceTracker`:** internally consistent; the problems are in the callers (F20).
- **`MvelExpressionEngine.cachedPojo`:** a volatile immutable record keyed on identity and version; a race only causes a redundant deserialization.
- **`DefaultCaseDefinitionRegistry`:** read/write locking and the duplicate-key check are sound.
- **Parallel binding dispatch:** `allOf().join()` on virtual threads inside the serialized evaluation has no deadlock or pinning (`ReentrantLock` throughout, no `synchronized` around blocking calls except the short `defWorkers` block).
- **Late events on finished cases:** Judgment and gate handlers discard events for terminal cases, and `CaseContextChangedEventHandler` ignores non-RUNNING/WAITING cases, so late evaluations do not dispatch new work.