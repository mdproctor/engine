# Decisions — Issue #1390 Planning Robustness

## D1: Build order

**Choice:** Transitions → compounds → replanning → compensation
**Alternatives:**
- Parallel build — each area independently. Doesn't work because compounds depend on correct transitions, replanning depends on both, compensation depends on all three.
- Compounds first — fixing completion semantics before transitions. Compounds need state events and compound eval to fire consistently, which is exactly what transitions fixes.
**Rationale:** PlanItemTransitionService is the spine. Every other area depends on transitions routing through one place with consistent effects. Compound completion needs correct events. Replanning needs correct compound evaluation. Compensation needs correct state events from PlanItemTransitionService to advance the saga.
**Trade-offs:** Strict ordering means no parallelism in implementation. Acceptable because the areas share data structures and code paths.
**Sources:** PLAN-02, PLAN-07 (transition gaps cause compound/adaptation failures), PLAN-03 (compensation observer depends on state events), PLAN-13 (compound termination depends on consistent transition effects)
**Exploration:** quick
**Status:** captured

## D2: Adaptation ordering within PlanItemTransitionService

**Choice:** Synchronous before compound eval, in its own try/catch — preserving the current code ordering (adaptation → compound eval)
**Alternatives:**
- Adaptation after compound eval — creates a semantic regression under All semantics: compound eval fires first, finds the compound unreachable (one participant FAULTED), and faults it before adaptation can repair via replaceCompound. Identified during R1 design review.
- Async dispatch — adaptation fires as a separate event. Fully decoupled but adds ordering complexity with CONTEXT_CHANGED and the next select() cycle. The generation check that prevents double-adaptation is simpler when synchronous.
**Rationale:** Adaptation must run before compound eval so it can repair the compound structure (via replaceCompound) before unreachability evaluation faults it. The try/catch wrapper fixes PLAN-07: if adaptation throws, compound eval runs on the unmodified compound. If adaptation succeeds and replaces the compound, compound eval sees the new structure and correctly evaluates reachability. This preserves the current working ordering in PlanItemCompletionHandler (lines 134-139) and WorkerRetryExhaustionHandler (lines 118-129).
**Trade-offs:** Adaptation still blocks the handler thread (up to 120s for LLM calls). This is existing behavior. The LLM call happens inside the adaptation evaluator's semaphore, not inside the transition service. The service calls adaptation, adaptation acquires its own concurrency controls.
**Sources:** PLAN-07 (adaptation failure aborts completion), DefaultPlanAdaptationEvaluator semaphore + generation check, PlanItemCompletionHandler:130-139, R1 design review (R1-02)
**Exploration:** deep-analysis
**Status:** revised (R1 review)

## D3: Compound completion model — Primitive exclusion

**Choice:** evaluateCompletion counts scoped binding participants (via PlanItem status) and compound children (via definition status). Primitive children are structural metadata and do not participate in completion evaluation.
**Alternatives:**
- Drop Primitives from decomposition compounds entirely — loses structural plan information needed by adaptation evaluator (buildCompletedSteps, buildStepDescriptors), snapshots, and introspection.
- Drive Primitive definition status from PlanItem lifecycle — adds coupling between two independent tracking systems. The PlanItem lifecycle is managed by handlers/transition service; the definition status is managed by CompoundCompletionEvaluator for compounds. Having the transition service also drive Primitive definition status mixes concerns.
**Rationale:** The plan model has two creation paths that produce structurally different compounds. YAML compounds have scoped bindings only (no structural children) — completion works via PlanItem status. Decomposition compounds have both Primitives and scoped bindings. evaluateCompletion counts both, requiring 2N items terminal for N steps, but nothing transitions Primitive definition status. The root cause: Primitive definition status is structural metadata, not lifecycle state. Compound definition status IS lifecycle state (CompoundCompletionEvaluator drives it). The fix distinguishes between these roles.
**Trade-offs:** Primitives remain in the model but serve no completion-tracking purpose. This is acceptable — they serve structural/introspection purposes (plan visualization, adaptation context).
**Sources:** DefaultCasePlanModel.evaluateCompletion:281-320, DefaultGoalDecomposer.decomposeGoal:257-265, CompoundBlackboardPlanConfigurer (YAML path creates no children), PLAN-01
**Exploration:** deep-analysis
**Status:** captured

## D4: PlanItemTransitionService scope

**Choice:** The service handles outcome transitions: COMPLETED, FAULTED, CANCELLED, REJECTED, OBSOLETE, ESCALATED, SUSPENDED. Dispatch transitions (PENDING → RUNNING/DISPATCHING, → DELEGATED) stay in the select() loop in PlanningStrategyLoopControl.
**Alternatives:**
- All transitions through the service — includes dispatch transitions. Over-abstraction: dispatch transitions are internal to the planning loop and don't need post-transition effects (no compound eval, no adaptation, no state event). Routing them through the service adds overhead and complexity with no benefit.
- Only terminal transitions — excludes ESCALATED and SUSPENDED. Misses the ESCALATED exit path fix (PLAN-18) and future suspend/resume handling.
**Rationale:** Outcome transitions are "things that happened to a plan item" — they need consistent post-transition effects (state event, compound eval, adaptation, CONTEXT_CHANGED). Dispatch transitions are "decisions about what should happen next" — they're internal to the planning loop. This maps to the state machine's semantic boundary: outcomes are externally triggered, dispatch is internally driven.
**Trade-offs:** Dispatch transitions remain in PlanningStrategyLoopControl. The PLAN-10 fix (dispatch budget before CAS) is internal to that code path, not part of the transition service.
**Sources:** PlanningStrategyLoopControl.filterAndIndexForDispatch, handler survey showing 13 handlers with inconsistent outcome handling, PLAN-10 (dispatch budget is a select() concern)
**Exploration:** deep-analysis
**Status:** captured

## D5: terminateCompound cascading semantics

**Choice:** One `terminateCompound(compoundId, targetStatus)` method. Children are always CANCELLED regardless of compound target status. Cascades recursively through nested compounds. The transition service uses a cascading context to suppress per-child compound eval — the caller handles compound eval after all children are processed.
**Alternatives:**
- Children inherit the compound's status (FAULTED compound → FAULTED children) — semantically wrong. Children were stopped externally, not failed internally. CANCELLED means "terminated by external decision."
- Children cancelled individually through the transition service with full protocol — each cancellation triggers compound eval on the compound being terminated, creating circular evaluation. Cascading context avoids this.
- No cascading — only cancel direct children, not nested compounds — leaves nested RUNNING compounds active (PLAN-13).
**Rationale:** A compound termination is one coherent operation. The status of children reflects WHY they stopped: CANCELLED = stopped because the compound terminated. The cascading context keeps the transition service as the single path for all transitions while allowing the compound lifecycle to control evaluation timing.
**Trade-offs:** The cascading context adds a parameter to the transition service. Worth it to avoid circular evaluation and maintain single-path transitions.
**Sources:** PLAN-13 (exit-condition/concession/faultCompound don't propagate), CompoundLifecycleEvaluator:86-99, DefaultCasePlanModel.faultCompound:437-451, DefaultPlanAdaptationEvaluator.applyConcession:489-515
**Exploration:** deep-analysis
**Status:** captured

## D6: Replanning lock granularity

**Choice:** Per-case ReentrantReadWriteLock. Write lock for structural mutations (replaceCompound, promoteToCompound, initial configuration). Read lock for multi-map read sequences (evaluateCompletion, hasAnyFaultedParticipant, getCompoundsByStatus, CompoundCompletionEvaluator.evaluate). The existing per-compound adaptation lock stays for its own purpose (preventing double-adaptation of the same compound). LLM call happens outside the plan lock.
**Alternatives:**
- Per-compound lock only — too narrow. replaceCompound touches 7 shared maps (definitions, definitionStates, childrenIndex, parentIndex, agenda, itemsById, latestByBinding). A concurrent select() or compound eval operating on the same case can see inconsistent state between maps even if the compound-level lock is held.
- Global lock — too coarse. Different cases are independent.
- No lock, rely on ConcurrentHashMap atomicity — ConcurrentHashMap provides atomic per-key operations but NOT atomic multi-key operations. replaceCompound needs consistency across multiple maps.
**Rationale:** The plan model is per-case. All map operations within replaceCompound must be atomic from the perspective of any concurrent reader (select(), evaluateCompletion, CompoundCompletionEvaluator). A per-case lock is the natural granularity. The LLM call in adaptation (up to 120s) happens before the lock is acquired — the lock only protects the structural swap.
**Trade-offs:** Per-case lock prevents concurrent adaptation application for different compounds in the same case. This is acceptable — adaptation of compound A modifying the plan structure while compound B is being evaluated would create inconsistencies regardless. The adaptation evaluator's semaphore limits total concurrent LLM calls; the per-case lock limits concurrent plan mutations.
**Sources:** PLAN-06 (replaceCompound not atomic), DefaultCasePlanModel data structures (7 ConcurrentHashMaps), CompoundLockRegistry (exists but unused by adaptation), DefaultPlanAdaptationEvaluator.compoundLocks, R1 design review (R1-04)
**Exploration:** deep-analysis
**Status:** revised (R1 review) — upgraded from ReentrantLock to ReentrantReadWriteLock to protect concurrent readers

## D7: ESCALATED exit path

**Choice:** ESCALATED → PENDING on oversight resolution. Item returns to the agenda for re-dispatch. CONTEXT_CHANGED fires so the planning loop picks it up.
**Alternatives:**
- ESCALATED → RUNNING — skips re-dispatch, assumes the item should continue with the same routing. Wrong because the oversight resolution may change the routing decision (e.g., escalate to a different agent type, add human review).
- No exit path (current state) — ESCALATED items stay ESCALATED forever. markCompleted and markFaulted reject ESCALATED as a source state, so the item can never complete. PLAN-18.
**Rationale:** Oversight resolution is a human decision that may alter how the work should be dispatched. Returning to PENDING puts the item back through the normal dispatch path (select → implementation routing → dispatch), respecting any changes in routing config or agent availability.
**Trade-offs:** An item returning to PENDING goes through dispatch again, which may route differently than the original dispatch. This is a feature, not a bug — the whole point of oversight is to intervene in the routing.
**Sources:** PLAN-18, PlanItem.revertEscalated (exists, never called), PlanItem.markCompleted COMPLETABLE check
**Exploration:** quick
**Status:** captured

## D8: MOfN/FirstWins completion counting

**Choice:** Count COMPLETED toward thresholds, not any terminal status. When remaining live participants can no longer reach M, fault the compound immediately. Validate M ≤ participant count at definition load time.
**Alternatives:**
- Count any terminal (current behavior) — a FAULTED item under FirstWins completes the compound as COMPLETED and triggers termination of healthy siblings. PLAN-12.
- Count COMPLETED + FAULTED but not CANCELLED — no principled reason to treat FAULTED as a "win."
**Rationale:** Completion semantics answer "did enough participants succeed?" COMPLETED means success. FAULTED, CANCELLED, REJECTED, OBSOLETE mean the participant did NOT succeed. MOfN asks "did M participants succeed?" — only COMPLETED counts. The unreachability check prevents infinite waiting when enough participants have failed that M can never be reached.
**Trade-offs:** A compound with FirstWins where the first participant faults will NOT complete — the compound waits for another participant to succeed, or faults when none can. This is correct behavior: FirstWins means "first to succeed wins."
**Sources:** PLAN-12, DefaultCasePlanModel.evaluateCompletion:315-319, CompoundCompletionEvaluator:47-52
**Exploration:** quick
**Status:** captured

## D9: Compensation data source

**Choice:** PlanItemStore. Compensable items sourced from the durable store, not the evicted plan model. Compensating items route through PlanItemTransitionService so completion events fire correctly.
**Alternatives:**
- EventLog — also durable, but requires reconstructing item state from events. PlanItemStore already has status, binding name, and the compensatedBy metadata needed.
- Prevent eviction during compensation — keep the plan model alive. Adds coupling between case lifecycle and compensation lifecycle. The model is evicted on terminal status for memory management; compensation is a post-terminal operation.
**Rationale:** PlanItemStore is the durable record of what happened. It survives case eviction. It has the fields compensation needs: binding name, status (to find COMPLETED items), and the relationship to compensatedBy bindings. Compensating items go through PlanItemTransitionService, which emits PlanItemStateChangedEvent, which the compensation observer consumes to advance the saga. This fixes the observer-never-fires bug (PLAN-03 + PLAN-02 interaction).
**Trade-offs:** PlanItemStore query at compensation time instead of in-memory plan walk. Acceptable — compensation is an infrequent, non-latency-sensitive operation.
**Sources:** PLAN-03, CaseCompensationServiceImpl:134-150 (getOrCreate returns empty plan), CaseEvictionHandler:35
**Exploration:** quick
**Status:** captured
