# Work Notes — #1396 Work-adapter reliability

## Session 2026-12-07

### Completed

**Batch 1 (CDI+Result):**
- Task 1: `CompletionResult` enum added. `PlanItemCompletionApplier.apply()` returns it. Terminal case guard rejects late completions. `HumanTaskRecoveryService` uses the return value.
- Task 2: 6 POJOs converted to `@ApplicationScoped` CDI beans. `Consumer<T>` lambdas replaced with `EventDispatcher`/`Event<T>`. Producer methods removed from `EngineAdapterBeans`.

**Batch 2 (Gate+Retry):**
- Task 3: `GateRef` group events now route to `ActionGateCompletionApplier.applyGroupCompletion`. `GroupStatus` enum only has IN_PROGRESS, COMPLETED, REJECTED — the spec's assumption of additional terminal statuses was wrong.
- Task 4: `.tenancyId()` added to `WorkItemCreateRequest` builders. Test tenant aligned to `DEFAULT_TENANT_ID`. Bounded dispatch retries via `PlanItemStore.incrementDispatchAttempts()` SPI method (default on interface, in-memory + JPA implementations). After 3 failed create attempts, plan item is faulted. Save-failure compensation cancels orphaned WorkItem via `WorkItemLifecycle.cancel()`. Same pattern applied to `JudgmentWorkItemScheduler`.

**Other:** Fixed pre-existing `AgentCardBridge` compile error (missing 14th arg for `AgentCapability`).

**Code review fix:** Added `VALIDATION_FAILED` to `CompletionResult`. Normalized FQ annotation style.

## Session 2026-12-07 (continued)

### Completed

**Batch 3 (Reconcile+Cancel):**
- Task 5: Enhanced `HumanTaskRecoveryService` with `@Scheduled` periodic reconciliation (default PT5M, configurable). Added per-item fault isolation. Runs both at startup and periodically.
- Task 6: `TerminalCaseWorkItemCanceller` observes `CaseLifecycleEvent` via `EngineAdapterBeans`. Cancels active WorkItems for DELEGATED plan items when case reaches terminal state.

**Batch 4 (CloudEvent):**
- Task 7: Persist-first ordering (save+markDelegated before emit) in `CloudEventHumanTaskScheduler` and `CloudEventJudgmentScheduler`. Deterministic CloudEvent IDs derived from callerRef. Quorum gates throw `UnsupportedOperationException` instead of silently skipping.
- Task 8: Tenant verification via `CrossTenantCaseInstanceRepository` in `WorkItemLifecycleCloudEventConsumer` for all ref types. Bounded retry wrapper (3 attempts) around applier calls. Updated Spring and Quarkus wiring.

**Batch 5 (PlanningCore):**
- Task 9: Terminal case guard in `planning-core/PlanItemCompletionApplier.apply()` — returns early when case is terminal.

**Infrastructure:**
- Flyway migration `V1.17.0__Add_Plan_Item_Dispatch_Attempts.sql` for the new `dispatch_attempts` column.

### Design decisions during implementation

- **dispatch_attempts on SPI, not records:** Instead of adding `dispatchAttempts` to `PlanItemSaveRequest`/`PlanItemRecord` (29 call sites), added `incrementDispatchAttempts` as a `default` method on `PlanItemStore` with real implementations in InMemory/JPA stores. Same durability, 0 blast radius on callers.
- **Enhanced existing service vs new class:** Kept `HumanTaskRecoveryService` and added `@Scheduled` periodic reconciliation instead of creating a new `DelegatedItemReconciler` class — avoids unnecessary abstraction.

### Key findings

- `persistence-hibernate` uses Flyway + schema `validate` — adding a column to `PlanItemEntity` requires a matching migration (not just `drop-and-create`).
- `WorkItemLifecycle` has 2 abstract methods (cancel + complete) — not a functional interface.
- `CaseInstance.tenancyId` is a public field, not a getter.
- All 9 plan tasks complete. Full test suite green.
