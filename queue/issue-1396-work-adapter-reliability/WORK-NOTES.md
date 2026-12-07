# Work Notes — #1396 Work-adapter reliability

## Session 2026-12-07

### Completed

**Batch 1 (CDI+Result):**
- Task 1: `CompletionResult` enum added. `PlanItemCompletionApplier.apply()` returns it. Terminal case guard rejects late completions. `HumanTaskRecoveryService` uses the return value.
- Task 2: 6 POJOs converted to `@ApplicationScoped` CDI beans. `Consumer<T>` lambdas replaced with `EventDispatcher`/`Event<T>`. Producer methods removed from `EngineAdapterBeans`.

**Batch 2 (Gate+Retry) — partial:**
- Task 3: `GateRef` group events now route to `ActionGateCompletionApplier.applyGroupCompletion`. `GroupStatus` enum only has IN_PROGRESS, COMPLETED, REJECTED — the spec's assumption of additional terminal statuses was wrong.
- Task 4 (partial): `.tenancyId()` added to `WorkItemCreateRequest` builders. Test tenant aligned to `DEFAULT_TENANT_ID` (the platform's `mockCurrentPrincipal` wins CDI resolution via `@DefaultBean`).

**Other:** Fixed pre-existing `AgentCardBridge` compile error (missing 14th arg for `AgentCapability`).

**Code review fix:** Added `VALIDATION_FAILED` to `CompletionResult`. Normalized FQ annotation style.

### Not started (remaining batches)

**Task 4 remainder:** Bounded dispatch retries (needs `dispatchAttempts` field on `PlanItemSaveRequest`/`PlanItemRecord`) and save-failure compensation (needs `WorkItemLifecycle` as handler dependency).

**Batch 3 (Reconcile+Cancel):** `DelegatedItemReconciler` (Quartz periodic job), `TerminalCaseWorkItemCanceller` (CaseLifecycleEvent observer).

**Batch 4 (CloudEvent):** Persist-first ordering + deterministic IDs in `CloudEventHumanTaskScheduler`/`CloudEventJudgmentScheduler`/`CloudEventActionGateScheduler`. Consumer tenant verification + bounded retry in `WorkItemLifecycleCloudEventConsumer`.

**Batch 5 (PlanningCore):** Terminal case guard in `io.casehub.engine.planning.completion.PlanItemCompletionApplier` (the CloudEvent consumer path).

### Next session must know

- Plan is at `.notes/plans/2026-12-07-work-adapter-reliability.md`
- Spec is at `docs/specs/issue-1396-work-adapter-reliability/2026-12-07-work-adapter-reliability-design.md`
- `InMemoryWorkItemStore.scanAll()` filters by `CurrentPrincipal.tenancyId()`. The platform's `mockCurrentPrincipal` (`@DefaultBean`) returns `DEFAULT_TENANT_ID`. When setting tenancyId on a `WorkItemCreateRequest`, the test's `TENANCY_ID` constant must match the principal's tenant, not `"test-tenant"`.
- `GroupStatus` has only 3 values (IN_PROGRESS, COMPLETED, REJECTED). The spec's §4 assumed FAULTED/EXPIRED/CANCELLED existed — they don't. The `applyGroupStatus` switch already covers all terminal values.
- All 132 work-adapter tests pass.
