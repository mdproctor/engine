# Work Notes — #1390 Planning Robustness

## 2026-12-13 — Batch 1 complete (Spine)

### What was finished

**Task 1 (prior session):** `PlanItemTransitionService` with effect matrix protocol.
One service, one protocol. CAS → persist → state event → adaptation (try/catch) →
compound eval → CONTEXT_CHANGED. Which effects fire is determined by the target
status and `TransitionContext`, not by the trigger.

**Task 2 (this session):** Migrated all 11 handlers to delegate to the transition
service. Each handler now does routing/lookup only — determines which PlanItem and
which transition, then calls `transitionService.transition()`.

Handlers migrated: PlanItemCompletionHandler, PlanItemCompletionApplier,
WorkerOutcomeResolvedHandler, WorkerRetryExhaustionHandler,
ActionGateRejectedPlanItemHandler, ActionGateExpiredPlanItemHandler,
PlanItemEscalationHandler, JudgmentPlanItemHandler, SubCaseExecutionHandler,
SubCaseCompletionService, RequiresThresholdEvaluator.

Also added:
- `Optional<QuiescenceTracker>` to transition service (accurate quiescence tracking)
- Adaptation terminal guard in `DefaultPlanAdaptationEvaluator`
- CDI producers in PlanningBeans and Spring config in PlanningManualConfig

### Key decisions

- **PlanItemCompletionApplier** applies output mapping *before* calling the
  transition service, so CONTEXT_CHANGED carries the updated context. If CAS
  fails, the output mutation is harmless.
- **SubCaseExecutionHandler/SubCaseCompletionService** had tenancyId threaded
  through — previously they had no events at all.
- **JudgmentPlanItemHandler** keeps `planItemStateChangedEvents` for `onReDispatch`
  (dispatch lifecycle, not an outcome transition). Only `onFault` delegates.

---

## 2026-12-13 — Batches 2 + 3 complete (Compounds + Replanning)

### What was finished

**Task 3: evaluateCompletion + evaluateUnreachability**
- `evaluateCompletion` now excludes Primitive children and counts only COMPLETED
- `evaluateUnreachability` added — detects when completion threshold is impossible
- `CompoundCompletionEvaluator.evaluate()` wired to call both: completion → COMPLETED, unreachability → FAULTED
- `CompoundCompletionEvaluatorTest` rewritten to use scoped bindings for counting, Primitive children for parent traversal
- Removed hasAnyFaultedParticipant-based faulting in favour of unified unreachability

**Task 4: terminateCompound cascading**
- New `CompoundCompletionEvaluator.terminateCompound(caseId, tenancyId, plan, compoundId, targetStatus)`
- Cascades through nested compounds, cancels all non-terminal children
- Uses `PlanItemTransitionService.transition()` with `withinCascade` context (review fix — original used direct `markCancelled()`)
- Circular dependency broken via `setTransitionService()` setter injection
- Callers migrated: `applyConcession`, `terminateRunningCompounds`
- `CompoundLifecycleEvaluator` updated with 3-arg constructor (+ `CompoundCompletionEvaluator`)

**Task 5: ReadWriteLock + atomic replaceCompound**
- `ReentrantReadWriteLock` on `DefaultCasePlanModel`
- Read lock: `evaluateCompletion`, `evaluateUnreachability`, `getAllCompounds`, `getCompoundsByStatus`
- Write lock: `replaceCompound`, `promoteToCompound`
- `replaceCompound` saves compound execution state, recursively removes nested compound definitions (including scoped binding parentIndex entries), obsoletes all non-terminal displaced items, restores saved state after re-registration
- `removeChildDefinitionsRecursively` cleans up nested compound scoped binding entries (review fix)

**Task 6 (partial): promoteToCompound + tryDecompose safety**
- `promoteToCompound` handles binding name ≠ Primitive definition ID by looking up parent via parentIndex first
- `WorkerOutcomeResolvedHandler.onWorkerOutcomeResolved` wraps `tryDecompose` in try/catch

---

## 2026-12-13 — Batch 4 complete (Compensation) + branch close

### What was finished

**Task 7: Compensation fixes**
- `CaseCompensationServiceImpl.fireNextCompensationStep` now queries `PlanItemStore.findByCaseId()` instead of `plan.getAllPlanItems()` — fixes empty-result bug after plan model eviction
- `buildReverseTopologicalOrder` refactored to work with `PlanItemRecord` directly (PlanItem.restore() refuses COMPLETED status, correctly)
- Already-compensated tracking uses two-source check: store records with compensating binding name in COMPLETED, plus in-session plan model for items created during the current run
- `dispatchCompensatingBinding` transitions CapabilityTarget items PENDING → RUNNING directly (skips DISPATCHING), JudgmentTarget items PENDING → DISPATCHING → DELEGATED
- Compensation PlanItems saved to `PlanItemStore` immediately after dispatch with full record metadata
- 12 compensation tests pass, including 3 new tests (store-based sourcing, item reaches RUNNING, store persistence)

**Review fixes (post-review):**
- Removed dead code: `faultCompound` and `hasAnyFaultedParticipant` from `CasePlanModel` interface and `DefaultCasePlanModel`
- Deleted `CasePlanModelFaultCompoundTest` (tested removed methods)
- `terminateCompound` null fallback replaced with ISE — a null transition service is a wiring bug
- `TerminateCompoundTest` updated with mock transition service
- `CompoundPlanModelTest` updated for COMPLETED-only counting semantics
- `DefaultPlanAdaptationEvaluatorTest` updated for replaceCompound displaced-item semantics

**Review finding filed:**
- casehubio/engine#1449 — Verify PLAN-09 binding resolution and PLAN-10 dispatch budget timing

### Branch state

All 4 batches complete. 653 tests pass (34 planning-core + 619 planning). 24 commits ahead of main.

### Items not addressed

- casehubio/engine#1449 — PLAN-09 and PLAN-10 may be unimplemented. Needs investigation.
- Compensation initial dispatch bypasses PlanItemTransitionService — intentional, compensation items should not trigger adaptation/compound eval effects
- `replaceCompound` displaced items not persisted as OBSOLETE — architectural constraint, plan model layer doesn't depend on handler layer
