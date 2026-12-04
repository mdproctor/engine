# Work Notes — #1411 Case evaluation CI latency

## Session 2026-12-03/04

### What was done

**Root cause identified and fixed:** The 19s CI latency in `CheckpointIntegrationTest` (agency/engine-adapter) was caused by dead code in `QuartzWorkerExecutionManager.submit()` — a `findById(eventLogId)` lookup whose result was never used. The EventLog entry wasn't visible to the Quartz virtual thread because it was in a different transaction context. The fix: removed the lookup (3 deleted lines).

**Robustness improvement:** `DirectDispatchRegistrar` now uses `Instance<>` for optional handler beans (`CbrCacheEvictionHandler`, `MilestoneLifecycleManager`, `ActionGateApprovedHandler`, etc.). Core handlers (`CaseContextChangedEventHandler`, `GoalReachedEventHandler`, `CaseStatusChangedHandler`) remain required `@Inject`. This prevents the entire registrar from failing when optional beans aren't on the classpath.

**Investigation findings:** The premature output mapping bug described in the issue body does NOT reproduce in the current codebase. Both CDI and CloudEvent paths correctly guard against non-terminal events. Tested in standalone engine, reactor with real work module, and reactor without human task completion.

**Diagnostic instrumentation:** EVAL-TIMING and EVAL-WAIT logging added to `CaseContextChangedEventHandler.evaluateAndDispatch()`. Logs per-step timing when evaluation exceeds 50ms. Should be removed or promoted to permanent observability before merging.

### What blocks completion

- **casehubio/engine#1428**: `PatternWorkerFunctionHandler` in agency doesn't implement the current `WorkerFunctionHandler.execute()` signature. The EventLog fix allows the Quartz job to schedule, but execution fails with `AbstractMethodError`. The `CheckpointIntegrationTest` can't fully pass until #1428 is fixed.
- **Instrumentation cleanup**: The EVAL-TIMING/EVAL-WAIT code in `CaseContextChangedEventHandler` is diagnostic — decide whether to keep it as permanent observability or remove before merge.

### What the next session must know

- The issue body's described symptoms (output mapping at CREATED time, 142ms premature completion) are outdated — both code paths have terminal guards that work correctly.
- The actual error was `EventLog not found: id=5` in `QuartzWorkerExecutionManager`, visible only in the casehub-all reactor where Quartz is on the classpath.
- The "No message codec" error the issue reported was a suppressed exception inside Awaitility's timeout stack, not the root cause.
- Run `CheckpointIntegrationTest` from `casehub-all/agency` (not standalone agency) to verify — standalone passes with the in-memory execution manager.

### Branch state

- Branch: `issue-1411-case-eval-ci-latency`
- 7 commits ahead of main
- All 1636 engine runtime tests pass
- All 29 scheduler-quartz tests pass
