# Decisions — issue-1388-db-scheduler-retry

## D1: Fresh instance id strategy for retry (F1)

**Choice:** Append epoch millis to instance id: `caseId:inputDataHash#<epochMillis>`
**Alternatives:**
- Attempt counter — requires threading attempt number through WorkerTaskData; more coupling for no practical benefit
**Rationale:** Matches the pattern `rescheduleIfCron` already uses. No new state to pass through. The instance id just needs to be unique per scheduling attempt.
**Trade-offs:** Millisecond-precision collisions are theoretically possible but practically irrelevant (retries have delay).
**Sources:** DbSchedulerRetryService.java:42-51, DbSchedulerLifecycle.java:214-232 (rescheduleIfCron pattern), 08-persistence-schedulers-ledger.md F1
**Exploration:** quick
**Status:** captured

## D2: Align cancel/exists/schedule semantics (F14)

**Choice:** Prefix-based SQL lookup for cancel/exists; delete-then-schedule for replace semantics; case-state guard in rescheduleIfCron
**Alternatives:**
- In-memory logical-to-physical id mapping — adds mutable state that can drift from the database
- Throw on duplicate schedule — breaks callers that expect idempotent re-registration
**Rationale:** Prefix-based lookup mirrors what `cancelGroup` already does. Delete-then-schedule matches Quartz replace semantics. Case-state guard prevents cron chains outliving their case.
**Trade-offs:** Prefix-based `LIKE` queries are slightly broader than exact match — a carefully crafted instance id could collide. Practically safe because the prefix format is controlled.
**Sources:** DbSchedulerJobScheduler.java:69-91 (cancel), :128-143 (exists), DbSchedulerLifecycle.java:214-232 (rescheduleIfCron), 08-persistence-schedulers-ledger.md F14
**Exploration:** quick
**Status:** captured

## D3: Align failure semantics (F15)

**Choice:** Configure `OnFailureRemove` on all OneTimeTask definitions in DbSchedulerLifecycle
**Alternatives:**
- OnFailureReschedule with max retries — adds scheduler-level retry on top of application-level retry, complex to reason about
**Rationale:** Worker retry is handled by RetryOrchestrator at the application level. db-scheduler's default OnFailureRetryLater(5m) creates unintentional double-retry. Matching Quartz behavior: a failed one-shot is gone.
**Trade-offs:** A bug in task execution code that throws before reaching the orchestrator loses the task. Acceptable because the event log already records the dispatch, and recovery replays from it.
**Sources:** DbSchedulerLifecycle.java:166-212 (createTasks), RetryOrchestrator.java, 08-persistence-schedulers-ledger.md F15
**Exploration:** quick
**Status:** captured

## D4: Align active-work accounting (F21)

**Choice:** Replace CopyOnWriteArraySet<UUID> with AtomicInteger counters keyed by `workerId:caseId`
**Alternatives:**
- Track individual task instance ids — more complex, allows listing but not needed for the current API which only returns count and case ids
**Rationale:** Fixes the two bugs: (1) two tasks for same worker+case now count independently, (2) first-to-finish no longer clears the entry for a still-running peer. The `getActiveCaseIds` method needs a slight adjustment — track case ids separately from counts.
**Trade-offs:** Loses the ability to list individual task instances per case, but no caller needs that.
**Sources:** DbSchedulerWorkerExecutionManager.java:52-55 (activeWork), :188-197 (trackStart/trackComplete), 08-persistence-schedulers-ledger.md F21
**Exploration:** quick
**Status:** captured
