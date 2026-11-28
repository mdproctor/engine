<!-- Finding prefix: PLAN. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Planning slice robustness audit — report

IntelliJ MCP tools worked throughout. Nothing was edited, built or run, so every finding is from code tracing; CONFIRMED means I traced the path, not that I reproduced it.

## 1. Coverage

**Read fully**
- `planning-core`:
  - plan: `PlanItem`, `DefaultCasePlanModel`, `PlanItemDefinition`, `PlanItemExecutionState`, `CompletionSemantics`
  - completion: both appliers
  - control: `PlanningStrategyLoopControl`, `CompoundLifecycleEvaluator`, `CompoundStrategyDispatcher`, all strategies, both configurers, `GoapCostEnricher`
  - handler: all 10 classes
  - registry: `BlackboardRegistry`, `PlanItemRestorer`
  - adaptation: `DefaultPlanAdaptationEvaluator`, `DeeperDecompositionHandler`, `LlmRepairStrategy`, `ForwardReplanRevision`, `GoapRepairStrategy`, `ProgressGatedTrigger`, `CostCeilingMetaReasoner`, `OnFailureTrigger`
  - decomposition: `DefaultGoalDecomposer`, `LlmDecompositionStrategy`, `GoapDecompositionStrategy`, `PortfolioDecompositionStrategy`
  - subcase: `SubCaseCompletionService`, `SubCaseExecutionHandler`, `SubCaseGroupPolicy`
  - snapshot: `PlanningCasePlanModelSnapshotProvider`
- `planning`: `PlanningBeans`, `CaseCompensationServiceImpl`, `SubCaseCompletionListener`.
- `planning-spring`: `PlanningManualConfig`.
- `api`: `DagPlan`, `GoapPlanner`, `GoapAction`, `GoapWorldState`.
- `common-core`: `DagDriver`, `NodeState`, `ExecutionStateSnapshot`, `SnapshotCapturingDagEventListener`.

**Skimmed**
- Four of the Quarkus event-bus adapters and two of the Spring adapters (bodies only).
- Out-of-slice callers, to confirm findings: `CaseContextChangedEventHandler.rules`, `WorkflowExecutionCompletedHandler` (failure tail), `WorkItemLifecycleCloudEventConsumer`, `CaseResumptionService`, `DefaultRecoveryCoordinator.escalateToLevel3`.
- Tests sampled: `CasePlanModelReplaceCompoundTest`, `CasePlanModelPromoteTest`, `CompoundPlanModelTest` (part), `DeeperDecompositionHandlerTest` (part), and a text search of `CaseCompensationServiceImplTest`.

**Not read**
- `planning-core`: `CasePlanModel` interface, `ExplicitHtnDecompositionStrategy`, `GoalDecompositionContext`, `GoalStep`, `EveryStepTrigger`, `BlackboardPlanConfigurer`, `DispatchMode`, both `planning.event` classes, `SubCaseGroupLifecycleEvent`, `store/NoOpPlanItemStore`.
- `planning`: `BlackboardEventCodecRegistrar`, `PlanningEventRegistrar`, the other six Quarkus adapters.
- `planning-spring`: the other eight Spring adapters.
- `api`: all plan DTO/snapshot/adaptation/monitoring records, `PlannerConfig`, `Condition`, `CostFunction`, `PortfolioConfig`, `PlanningConstraints`, `DagNode`, `TaskNode`.
- `common-core`: the remaining `plan.execution` records, `DagResult`, `DagEventListener`.
- The PlanItemStore implementations (JPA and in-memory).
- Most of the 17k-line test suite, including every `it/*` integration test.

## 2. Findings

### PLAN-01 — HIGH — CONFIRMED — Compounds with Primitive children can never complete or fault
- `planning-core/.../plan/DefaultCasePlanModel.java:299-300`; producers at `DefaultGoalDecomposer.java:261-264`, `DefaultPlanAdaptationEvaluator.java:383-386`, `DeeperDecompositionHandler.java:199-205`.
- `evaluateCompletion` counts structural children by definition status. `tryDefinitionTransition` has three production callers, all on compound ids, so Primitive definitions stay PENDING forever.
- Every decomposed, adapted or deepened compound is built with Primitive children plus scoped bindings under `All` semantics, so `totalTerminal == totalCount` is never true.
- **Scenario:** an LLM/GOAP-decomposed goal runs all its steps to COMPLETED. The compound stays RUNNING, no `CompoundCompletedEvent` fires, parent compounds never complete, a faulted step never faults the compound, and adaptation locks leak.
- The tests hide this: `CasePlanModelReplaceCompoundTest:187` and `CompoundPlanModelTest:376` transition the Primitive by hand.
- **Fix:** drop Primitive children from these compounds and use scoped bindings only, or drive Primitive status from the PlanItem of the matching binding.

### PLAN-02 — HIGH — CONFIRMED — Many PlanItem transitions never propagate to the compound, adaptation or `requires` logic
Each path below changes status and then stops:
- `PlanItemCompletionApplier.apply` (`:133-172`), the only path for human-task and judgment completions. It never calls `CompoundCompletionEvaluator` or adaptation, and emits no `PlanItemStateChangedEvent` for COMPLETED or CANCELLED.
- `JudgmentPlanItemHandler.onFault` (`:98-128`).
- `ActionGateRejectedPlanItemHandler` and `ActionGateExpiredPlanItemHandler`. Their javadoc says "enabling CompoundCompletionEvaluator to proceed", but neither calls it. The two classes are also identical consumers of the same event.
- `SubCaseExecutionHandler.faultPlanItem` (`:175-181`) and the fire-and-forget `markCompleted` (`:169-171`): bare transitions with no event at all.
- `SubCaseCompletionService.cancelPlanItemOnRejected` (`:266-278`).
- `WorkerOutcomeResolvedHandler` on REROUTE (`:116-123`), and it never calls `PlanAdaptationEvaluator`, so on-failure replanning only runs on the Quartz retry-exhaustion path.

**Scenario:** a compound's last participant is a human task. The human completes it; the item goes COMPLETED but the compound is never evaluated and stays RUNNING. A `requires … onThresholdReached: CANCEL` gate satisfied by a human completion never cancels the rest. A sub-case whose definition is missing gets a silent FAULTED item with no case signal.

**Fix:** route every status change through one `PlanItemTransitionService` that does CAS, emits the state event, runs adaptation, evaluates the compound and dispatches CONTEXT_CHANGED.

### PLAN-03 — HIGH — CONFIRMED — Compensation is a no-op that reports COMPENSATED, and can hang
- `planning/.../compensation/CaseCompensationServiceImpl.java:134-150, 210, 262-297`; `CaseEvictionHandler.java:35`.
- `compensate()` requires the case to be COMPLETED, but `CaseEvictionHandler` evicts the plan model on any terminal status. `getOrCreate` then returns an empty plan, so `completedItems` is empty and the case is marked COMPENSATED with nothing run.
- If the plan were present, a CapabilityTarget compensating item is put in DISPATCHING and nothing moves it to RUNNING. `PlanItemCompletionHandler` only completes RUNNING or DELEGATED, so the saga stalls in COMPENSATING.
- A JudgmentTarget compensating item completes via the applier, which emits no COMPLETED event (PLAN-02), so the observer never advances.
- The unit tests pre-populate the plan and set states by hand.
- **Fix:** source compensable items from the PlanItemStore or EventLog, not the evicted model; mark capability items RUNNING and index them; cover with an end-to-end test.

### PLAN-04 — HIGH — CONFIRMED — Spring has no wiring for sub-case completion, requires-threshold or compensation
- `planning-spring/.../PlanningManualConfig.java:275-308`; Quarkus counterparts at `SubCaseCompletionListener.java:32` and `PlanningBeans.java:356-361`.
- Spring creates the `SubCaseCompletionService` and `RequiresThresholdEvaluator` beans, but no Spring listener calls `handleCompletion(CaseLifecycleEvent)` or `onPlanItemStateChanged`. A project-wide search found only the Quarkus callers.
- `CaseCompensationServiceImpl` lives in the Quarkus-only module and uses the Vert.x EventBus; I found no Spring implementation.
- **Scenario:** on Spring, a parent with a `waitForCompletion` sub-case stays WAITING forever, and `requires` cancel/unreachable logic never runs.
- **Fix:** add the two Spring adapters, move compensation to core behind `EventDispatcher`, and add a parity test that enumerates Quarkus observers against Spring listeners.

### PLAN-05 — HIGH — CONFIRMED — A faulted or cancelled ungrouped sub-case is treated as success
- `planning-core/.../subcase/SubCaseCompletionService.java:214-254`.
- `handleUngroupedCompletion` computes `childStatus` and only logs it. For FAULTED and CANCELLED children it still applies the output mapping from the failed child's context, resumes the parent with `SUBCASE_COMPLETED`, and dispatches `SubCaseExecutionCompleted`, which marks the parent PlanItem COMPLETED.
- **Scenario:** the child faults mid-way; the parent continues as if it succeeded, with partial child data merged in.
- **Fix:** branch on `childStatus`: fault or cancel the PlanItem, skip the mapping, and surface the failure through the outcome policy.

### PLAN-06 — HIGH — CONFIRMED — Replanning orphans in-flight work and resets compound state
- `DefaultCasePlanModel.replaceCompound:340-385`; `DefaultPlanAdaptationEvaluator.applyRevision:356-392`.
- **In-flight items removed.** `replaceCompound` removes every non-terminal item that is not RUNNING, which includes DELEGATED, SUSPENDED, DISPATCHING and ESCALATED. The rebuilt compound only re-scopes COMPLETED and RUNNING bindings. An open human task or waiting sub-case disappears with no OBSOLETE event; its later completion logs "PlanItem not found" and the output is lost.
- **Stale lists.** The pending and running lists are captured before a revision call that can take up to 120 s. An item dispatched in that window is marked OBSOLETE in the store, stays RUNNING in memory, and loses its parent, so its completion never reaches the compound.
- **State reset.** `registerDefinition` creates a fresh PENDING state, so a RUNNING compound re-activates on the next select, re-fires `CompoundActivatedEvent`, and re-collects its ScopeActivated bindings.
- **Not atomic.** Between steps 3 and 4 a concurrent `select()` or `CompoundCompletionEvaluator` gets `IllegalArgumentException: Unknown planItemId`. Only direct children are removed, so nested compounds leak.
- **Fix:** do the replace under a per-case plan lock, re-snapshot inside it, preserve compound status, keep or explicitly obsolete every non-terminal item, and remove descendants recursively.

### PLAN-07 — HIGH — CONFIRMED — An adaptation failure aborts completion handling before the compound is evaluated
- `PlanItemCompletionHandler.java:130-139, 169-184`; `WorkerRetryExhaustionHandler.java:118-129`; `DefaultPlanAdaptationEvaluator.java:137-139, 236-261, 392-443`.
- `evaluateAdaptation` runs synchronously after `markCompleted` and before `compoundCompletionEvaluator.evaluate`, the state event and the second CONTEXT_CHANGED. Only `revision.revise` is inside a try/catch.
- These all throw out of the handler:
  - a null definition (`definition.getAdaptationConfig()` NPE);
  - an unknown trigger, meta-reasoner or repair strategy id;
  - `planItemStore.save` or `eventLogRepository.append`;
  - the `replaceCompound` race in PLAN-06.
- **Scenario:** `adaptation.trigger: progres` (typo). Every step completion inside a compound throws, the compound is never evaluated, and no state events are emitted.
- The handler thread also blocks for up to 30 s on the semaphore plus the full LLM call while holding the per-compound lock.
- **Fix:** evaluate the compound and emit events first; run adaptation afterwards in its own try/catch, ideally async; validate strategy ids when the definition loads.

### PLAN-08 — HIGH — CONFIRMED — Deeper decomposition throws on any engine-built compound, leaving the item RUNNING
- `DefaultCasePlanModel.promoteToCompound:395-398`; `DeeperDecompositionHandler.java:209`; `WorkerOutcomeResolvedHandler.java:79-82`.
- `promoteToCompound(bindingName, …)` looks up `definitions.get(bindingName)`. The decomposer registers Primitives under `goal-step-i` and adaptation under `<compound>-adapted-i`, so the lookup returns null and throws.
- The call is outside any try/catch and happens before `markFaulted()`.
- **Scenario:** a Knowledge failure reaches EXHAUSTED in a decomposed goal; the strategy returns two or more sub-steps; the exception escapes; the PlanItem stays RUNNING forever with no CONTEXT_CHANGED.
- `DeeperDecompositionHandlerTest` and `CasePlanModelPromoteTest` only pass because they use a Primitive id equal to the binding name.
- **Fix:** key the lookup by binding via `parentIndex`, and wrap `tryDecompose` so any failure falls through to the fault path.

### PLAN-09 — HIGH — CONFIRMED where binding and capability names differ — Adaptation uses binding names as capability names, with no validation of revised plans
- `DefaultPlanAdaptationEvaluator.java:383-387, 522-557`; `GoapRepairStrategy.java:56-78`.
- `buildCompletedSteps` and `buildStepDescriptors` put the binding name into `capabilityName`. `applyRevision` then scopes `step.capabilityName()` as a binding. `DefaultGoalDecomposer` maps capability to binding through `findBindingsByCapability`; adaptation does not.
- **Effects:**
  - Revised steps name capabilities (possibly hallucinated ones) that match no binding, so those participants never get a PlanItem and the compound cannot complete.
  - The real bindings lose their compound scope and run ungated.
  - GOAP repair's completed filter and failed-action blacklist compare binding names to action names, so the failed action is re-planned.
  - A revised step that repeats a COMPLETED binding is silently dropped by `addPlanItemIfAbsent`.
- **Fix:** resolve and validate every revised step against the definition, reject or skip unknown ones, and carry binding name and capability name as separate fields.

### PLAN-10 — HIGH — CONFIRMED (cross-slice) — Dispatch budget truncation strands items already marked RUNNING or DISPATCHING
- `runtime-core/.../CaseContextChangedEventHandler.java:372-373, 430-463` with `PlanningStrategyLoopControl.filterAndIndexForDispatch:246-279`.
- `select()` CAS-marks items RUNNING or DISPATCHING. `applyDispatchBudget` then drops the tail of the list or returns empty, and nothing reverts the dropped items.
- **Scenario:** `maxConcurrentDispatches: 2` with three eligible human-task bindings. The third stays DISPATCHING forever, because `tryMarkDispatching` fails on every later select. Capability bindings stay RUNNING unless their lifecycle scope is COMPOUND or CASE.
- **Fix:** apply the budget inside the loop control before the CAS, or return the dropped bindings so they can be reverted.

### PLAN-11 — HIGH — CONFIRMED — Plan state is not durable, and partial restore can lose DELEGATED work
- `BlackboardRegistry.java:86-116`; `DefaultCasePlanModel.java:32-34`.
- **Hydration is skipped.** Lazy hydration only runs on a `get()` miss. After a restart, if any context change calls `select()` first, `getOrCreate` installs an empty entry and later `get()` calls never hydrate. The human-task completion is then dropped as "not found" and the binding is re-dispatched as a duplicate task.
- **No rebuild.** The javadoc says "rebuilt from EventLog on engine recovery"; no such code exists. The only readers of GOAL_DECOMPOSED, PLAN_ADAPTED and PLAN_DEEPENED are their writers and one metrics area. After a restart:
  - compound definitions, statuses and generations are gone, and decomposed bindings run ungated;
  - the completion index is gone, so a sub-case completing after restart never completes its DELEGATED item;
  - COMPLETED items are gone, so case-scoped ScopeActivated bindings fire again.
- Concurrent hydration can also install two PlanItem objects for one id.
- **Fix:** hydrate inside `getOrCreate`'s `computeIfAbsent`, and persist or replay compound structure and the completion index.

### PLAN-12 — MEDIUM — CONFIRMED — MOfN and FirstWins count failures as wins; unreachable M is never detected
- `DefaultCasePlanModel.java:315-319`; `CompoundCompletionEvaluator.java:47-52`; `CompoundBlackboardPlanConfigurer.parseCompletionSemantics`.
- Completion counts any terminal status, and FAULTED is only applied for `All`. With `firstWins`, the first participant to fault completes the compound as COMPLETED and triggers scoped-worker termination of the healthy siblings.
- `mOfN(m)` with m greater than the participant count, or with too many faults to reach m, never completes and is never rejected.
- **Fix:** count COMPLETED toward the threshold, fault when the remaining participants cannot reach it, and validate m when the definition is configured.

### PLAN-13 — MEDIUM — CONFIRMED — Exit-condition and concession terminations do not propagate
- `CompoundLifecycleEvaluator.java:86-99`; `DefaultCasePlanModel.faultCompound:437-451`; `DefaultPlanAdaptationEvaluator.applyConcession:489-515`.
- Exit-condition termination only flips the status. There is no `CompoundCompletedEvent`, so scoped workers are not terminated, the parent is not evaluated, and nested RUNNING compounds stay active.
- `faultCompound` cancels only PENDING scoped items; RUNNING and DELEGATED ones continue. It emits no event, and for a top-level compound nothing tells the case.
- Not verified: whether anything outside the slice consumes PLAN_CONCEDED.
- **Fix:** one `terminateCompound(status)` that cascades to descendants and in-flight items, emits the event and evaluates the parent.

### PLAN-14 — MEDIUM — CONFIRMED (code path); impact SUSPECTED — Sub-case completion can be lost, leaving the parent WAITING
- `SubCaseExecutionHandler.java:123-152, 286-290`; `SubCaseCompletionService.java:112-120, 180-186, 221-225`.
- **Fast child.** The child is started before SUBCASE_STARTED is written, with several repository calls in between. A child that finishes immediately triggers `handleCompletion`, finds no started entry and returns; nothing retries. Not verified: how fast a trivial child can actually terminate.
- **Parent not cached.** If `caseInstanceCache.get(parent)` is null, the ungrouped path returns. The grouped path returns after `markPolicyTriggered` has already been won, so it can never be retried. Not verified: whether the cache loads through on a miss.
- **Late validation.** `totalInGroup <= 0` is checked after the child is already running.
- **Fix:** write the SUBCASE_STARTED record transactionally before starting the child, and load the parent from the repository on a cache miss.

### PLAN-15 — MEDIUM — CONFIRMED — `AdaptivePlanningStrategy` stops selecting after 2N evaluations and leaks per-case state
- `planning-core/.../control/AdaptivePlanningStrategy.java:36-37, 52-56, 80, 93-100`.
- `recordExecution` and `cleanCase` have no production callers. `replanCounts` is incremented on every `select()` that has eligible actions, not on actual replans, and is never cleared.
- **Scenario:** three GOAP actions; after seven context-change evaluations the strategy returns an empty list forever. Nothing is logged and the case stalls.
- **Fix:** derive executed actions from the plan model, bound on real replans, and clean up on eviction.

### PLAN-16 — MEDIUM — CONFIRMED — `GoapPlanningStrategy` treats every context key as TRUE and fails silently
- `GoapPlanningStrategy.java:72-76, 82-98`; `GoapPlanner.java:44-46, 55-57, 78-80, 105`.
- `buildWorldState` sets `conditions.put(key, true)` for every working-layer key, so `approved: false` reads as approved. `GoapWorldState.openWorld`, used by decomposition, honours booleans.
- `GoapPlanner.plan` returns an empty list for four different outcomes: goal satisfied, no actions, unreachable, and iteration cap. The strategy returns nothing in each case without logging.
- Action names are matched against binding names here but capability names in `GoapDecompositionStrategy`.
- **Fix:** share one world-state builder, return a typed planner result, and log or emit an event on unreachable goals.

### PLAN-17 — MEDIUM — CONFIRMED — Plan configuration is marked done before it runs
- `PlanningStrategyLoopControl.java:76-82`; `BlackboardRegistry.markConfigured:164`.
- The `configured` flag is CAS-set before the configurers and `validateCompoundScopedBindings` run. If either throws (for example a bad `completionSemantics` or `dispatchMode`), the caller logs it and every later `select()` skips configuration.
- The case then runs with no compounds or a partial set, ungated. Case-scoped ScopeActivated bindings, which are only collected on the first call, never fire.
- A concurrent second `select()` can also see `isFirstCall = false` while the first is still configuring. Not verified: whether context-change handling is serialised per case.
- **Fix:** configure inside the entry's `computeIfAbsent` or under a lock, set the flag only on success, and fault the case on a configuration error.

### PLAN-18 — MEDIUM — CONFIRMED — ESCALATED has no exit path in planning
- `PlanItem.java:217-229`; `PlanItemEscalationHandler.java:62`.
- `revertEscalated()` has no caller, and `TaskStatus.ESCALATED` is not referenced outside these two files.
- `markCompleted`, the `COMPLETABLE` check and `WorkerOutcomeResolvedHandler` all require RUNNING or DELEGATED. If the escalated work is later routed and finishes, the completion is skipped and the item stays ESCALATED.
- Not verified: how oversight resolution re-enters the engine.
- **Fix:** define an ESCALATED → PENDING or RUNNING transition on oversight resolution, or accept ESCALATED in the completion and fault paths.

### PLAN-19 — MEDIUM — CONFIRMED — Execution snapshot diverges from live state
- `PlanningCasePlanModelSnapshotProvider.java:64-74, 86-97`; `ExecutionStateSnapshot.java:88-110, 150-183`.
- The snapshot agenda comes from `plan.getAgenda()`, which returns PENDING items only.
- **Effects:**
  - `deriveState` can never return WAITING_FOR_AGENT or WAITING_FOR_EVENT.
  - A case with everything running reports IDLE.
  - `completedAgents` is always empty.
  - `activeAgents` lists only not-yet-started items.
- Compound progress counts structural children only, so YAML compounds (scoped bindings only) show 0/0.
- **Fix:** build the snapshot from `getAllPlanItems()` and include scoped participants in compound progress.

### PLAN-20 — MEDIUM — CONFIRMED — `DagDriver` can return while still running or hang; DAG order and contingencies are never executed
- `common-core/.../plan/DagDriver.java:139-143, 95-104, 154-167, 178-211`.
- **Hard 10-minute cap.** The streaming `latch.await` result is ignored. A longer plan returns a result with Dispatched nodes and fires `onExecutionComplete` while tasks keep running and dispatching successors.
- **Errors strand nodes.** `executeNode` catches `Exception` only. An `Error`, or a `NoSuchElementException` from `exitNodeIds().iterator().next()` inside the catch block, leaves the node Dispatched and its dependents waiting the full 10 minutes.
- **Cancel race.** If the last in-flight callback runs between `cancelSignal.set` and the Pending → Cancelled loop, nobody drains the latch and `execute()` blocks for up to 10 minutes.
- **No production caller.** `new DagDriver` appears only inside the class itself. `DefaultGoalDecomposer` discards `dependsOn` and `contingency` after its linear-chain check and builds a CHOREOGRAPHED compound from `plan.nodes().values()`, whose iteration order is unspecified. The LLM, YAML and CBR contingencies are computed and dropped.
- `DagPlan.sequentialMerge` also drops contingencies.
- **Fix:** make the timeout configurable and cancel on expiry, catch `Throwable`, drain the latch in `cancel()`, and either wire the DAG into execution or remove it.

### PLAN-21 — LOW/MEDIUM — CONFIRMED — Smaller defects
- **Dead idempotency guard.** `DefaultGoalDecomposer.java:98-103` checks `parentCompoundId != null`, but all three writers pass null. A repeated `decompose()` (Level-3 recovery or a redelivered CaseStarted) registers a second compound with a random id; the first stays RUNNING forever.
- **Ignored config.** `casehub.engine.decomposition.timeout-ms` is stored in `DefaultGoalDecomposer.timeoutMs` and never read. Decomposition runs synchronously at case start under the hard-coded 120 s LLM timeout. The same property is reused as the adaptation semaphore timeout.
- **LLM output parsing.** Markdown-fenced JSON fails `readTree`; a missing `description` or `capabilityName` throws NPE; duplicate step ids are silently overwritten by `DagPlan.fromNodes`. All are swallowed, and `DefaultGoalDecomposer.java:174-177` logs without the exception, so the case silently runs unplanned.
- **Unbounded growth.** `itemsById` and the agenda queue are never pruned. A faulted item is replaced with a new one on each retry and `getAgenda()` re-sorts the whole queue on every select. `compoundLocks` only clears on `CompoundCompletedEvent`, and `cleanLocksForCase` has no caller.
- **Completion index collisions.** The index is keyed by worker name, so two concurrent bindings on the same worker overwrite each other on the legacy lookup path.
- **Check-then-act throws.** `COMPLETABLE.contains` followed by `markCompleted()` in `PlanItemCompletionHandler`, the same pattern in `WorkerOutcomeResolvedHandler`, and `RequiresThresholdEvaluator.cancelRemaining` can all throw `IllegalStateException` under concurrent transitions.
- **Unread flag.** `Compound.repeatable` is parsed from YAML and annotations and shown in snapshots, but nothing reads it.

### PLAN-22 — MEDIUM — SUSPECTED — A faulted binding may be retried without bound
- `DefaultCasePlanModel.addPlanItemIfAbsent:86-95`; `WorkerOutcomeResolvedHandler.java:125-132`.
- A FAULTED item is neither active nor COMPLETED, so the next `select()` replaces it with a fresh PENDING item. EXHAUSTED also publishes CONTEXT_CHANGED, and the binding's trigger filter still matches because it produced no output.
- Not verified: whether the engine's reroute or attempt accounting stops this before `select()`.
- A related branch at `PlanningStrategyLoopControl.java:256-260` re-dispatches a terminal (including COMPLETED) binding whenever the case is not RUNNING, for example WAITING. The intent is unclear.

## 3. Gaps

**Unimplemented or stubbed**
- Plan-model recovery from the EventLog (PLAN-11).
- Execution of DAG dependencies and contingencies (PLAN-20).
- `repeatable` compounds.
- Cancellation of in-flight work when a PlanItem is CANCELLED or OBSOLETE by `RequiresThresholdEvaluator`, `faultCompound` or `replaceCompound`. Only the bookkeeping changes; nothing in the slice stops the worker or work item.
- Spring compensation and the Spring sub-case and requires listeners (PLAN-04).

**Missing tests for critical paths**
- A decomposed or adapted compound reaching COMPLETED or FAULTED through production handlers (PLAN-01).
- A human-task or judgment completion closing a compound or triggering `requires` (PLAN-02).
- Compensation end-to-end after a real case completion and eviction (PLAN-03).
- Any Spring test of sub-case resume.
- Ungrouped child FAULTED or CANCELLED semantics (PLAN-05).
- Adaptation while an item is DELEGATED, and adaptation racing a sibling completion (PLAN-06).
- An adaptation exception during completion (PLAN-07).
- `tryDecompose` on a compound built by `DefaultGoalDecomposer` (PLAN-08).
- Budget truncation after select (PLAN-10).
- Restart with `select()` arriving before the completion (PLAN-11).
- FirstWins or MOfN with faults (PLAN-12).
- `DagDriver` with a plan over 10 minutes, a task throwing `Error`, or cancel during the last completion.

I did not open any `it/*` integration test, so some of these may be partly covered there.

## 4. Checked and fine

- `PlanItem` transitions are CAS-based and terminal states are sticky. A double completion cannot double-apply; the worst case is the `IllegalStateException` in PLAN-21.
- `DagPlan` rejects cycles, self-dependencies, dangling `dependsOn` and empty plans at construction.
- `DagDriver` concurrent sibling completion cannot double-dispatch a join node: the `states.replace` CAS relies on record equality of `Pending`, which holds. Contingency recursion is depth-bounded at 3.
- `GoapPlanner` terminates: it has a visited set and a `maxIterations` cap, and zero-cost cycles are handled. Negative static cost is rejected. A NaN or negative `CostFunction` result is not, which is minor.
- Deeper decomposition depth is bounded (default 3) and sub-case self-recursion is bounded by `maxRecursionDepth`.
- `PortfolioDecompositionStrategy` skips itself as a delegate and applies a per-delegate timeout with cancel.
- `BlackboardRegistry` eviction is a single atomic removal, and the tenant mismatch check in `get(caseId, tenancyId)` is sound.
- Concurrent adaptation on one compound is serialised by a per-compound lock plus a generation check; the semaphore is released in `finally`.
- Grouped sub-case threshold handling is guarded against double-firing by `markPolicyTriggered`, assuming the repository implements it atomically (not read).
- `CompoundCompletionEvaluator`'s parent walk terminates. `promoteToCompound` overwrites the self-parent entry, so `computeDepth` does not loop.
- `CompoundCompletedEvent` is consumed by `ScopedWorkerTerminationHandler` in both Quarkus and Spring, so losers are terminated on the normal completion path (though see PLAN-12 and PLAN-13).