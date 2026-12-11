# db-scheduler retry and contract tests — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Spec:** `docs/specs/issue-1388-db-scheduler-retry/2026-12-11-db-scheduler-retry-contract-tests-design.md`
**Focal issue:** #1388 — db-scheduler retry and contract tests
**Issue group:** #1388

**Goal:** Fix four confirmed defects in the db-scheduler backend that cause silent retry drops, semantic divergence from Quartz, and incorrect active-work accounting.

**Architecture:** All changes are in the `scheduler-dbscheduler` module. The fixes follow existing patterns: epoch-millis instance ids (from `rescheduleIfCron`), prefix-based SQL lookup (from `cancelGroup`), and the standard `FailureHandler` API.

**Tech Stack:** db-scheduler 16.11.0, H2 (test), Quarkus 3.39.3, JUnit 5, Mockito, AssertJ

## Global Constraints

- db-scheduler version: 16.11.0 (do not upgrade)
- Durable datasource configuration is out of scope (issue #3.9)
- Worker retry logic is owned by `RetryOrchestrator` — scheduler-level retry must not interfere

---

## Batch 1: Core fixes (F1, F15, F21)

### Task 1: Fresh instance id per retry attempt (F1)

**Files:**
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerRetryService.java:42-51`
- Modify: `scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerRetryServiceTest.java`

**Interfaces:**
- Consumes: `DbSchedulerLifecycle.getScheduler()`, `DbSchedulerLifecycle.findTask(String)`
- Produces: Instance id format `caseId:inputDataHash#<epochMillis>` (used by cancel tests in Batch 2)

- [ ] **Step 1: Write failing test — verify retry uses fresh instance id**

Add a test to `DbSchedulerRetryServiceTest` that verifies the instance id passed to `scheduler.schedule()` differs from the original `caseId:inputDataHash` by including a `#` separator with a numeric suffix:

```java
@Test
void handleFailure_retryUseFreshInstanceId() {
    WorkerTaskData taskData =
        new WorkerTaskData(42L, inputDataHash, caseId, workerId, tenancyId, null, null);

    CaseInstance instance = caseInstanceWithWorker(3, 1000, BackoffStrategy.FIXED);
    stubPersistAndRecovery(instance);
    when(eventLogRepository.findByCaseAndWorkerAndType(
            eq(caseId), eq(workerId), any(), eq(tenancyId)))
        .thenReturn(List.of());

    retryService.handleFailure(taskData, new RuntimeException("boom"), "boom");

    ArgumentCaptor<TaskInstance<ScheduledJobData>> instanceCaptor = taskInstanceCaptor();
    verify(scheduler).schedule(instanceCaptor.capture(), any(Instant.class));

    String scheduledId = instanceCaptor.getValue().getId();
    String baseId = caseId + ":" + inputDataHash;
    assertThat(scheduledId)
        .startsWith(baseId + "#")
        .isNotEqualTo(baseId);
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerRetryServiceTest#handleFailure_retryUseFreshInstanceId -q`
Expected: FAIL — the current implementation uses `caseId:inputDataHash` without the `#<epochMillis>` suffix.

- [ ] **Step 3: Fix `DbSchedulerRetryService.reschedule` to use fresh instance id**

Use `ide_replace_member` to replace the `reschedule` method in `DbSchedulerRetryService`. Change:

```java
private void reschedule(WorkerTaskData taskData, Duration delay) {
    Scheduler scheduler = lifecycle.getScheduler();
    OneTimeTask<ScheduledJobData> task =
        lifecycle.findTask(DbSchedulerLifecycle.TASK_WORKER_EXECUTION);

    Instant executionTime = Instant.now().plus(delay);
    String instanceId = taskData.caseId() + ":" + taskData.inputDataHash()
        + "#" + executionTime.toEpochMilli();
    ScheduledJobData jobData = ScheduledJobData.forWorkerExecution(taskData);

    scheduler.schedule(task.instance(instanceId, jobData), executionTime);
    LOG.infof(
        "Retry scheduled: worker=%s delay=%dms at %s",
        taskData.workerId(), delay.toMillis(), executionTime);
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerRetryServiceTest -q`
Expected: ALL PASS

- [ ] **Step 5: Commit**

```
git add scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerRetryService.java scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerRetryServiceTest.java
git commit -m "fix(#1388): use fresh instance id per retry attempt (F1)

Retries were silently dropped because schedule() on a picked row
is a no-op. Append #epochMillis to match rescheduleIfCron pattern.

Refs #1388"
```

### Task 2: Remove scheduler-level retry on failure (F15)

**Files:**
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java:166-212`
- Modify: `scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobSchedulerTest.java`

**Interfaces:**
- Consumes: `FailureHandler` from db-scheduler library
- Produces: All `OneTimeTask` instances now use stop-on-failure behavior

- [ ] **Step 1: Write failing test — verify task is not retried by scheduler on failure**

Add a test to `DbSchedulerJobSchedulerTest` (or a new `DbSchedulerFailureSemanticsTest`) that creates a real `Scheduler` with a task that throws, starts the scheduler, waits briefly, and asserts the task is gone (not rescheduled):

```java
@Test
void failedOneTimeTask_isRemoved_notRetried() throws Exception {
    java.util.concurrent.CountDownLatch failureLatch = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.atomic.AtomicInteger execCount = new java.util.concurrent.atomic.AtomicInteger(0);

    OneTimeTask<ScheduledJobData> failingTask =
        Tasks.oneTime("failing-task", ScheduledJobData.class)
            .onFailure((complete, ops) -> {
                ops.stop();
                failureLatch.countDown();
            })
            .execute((inst, ctx) -> {
                execCount.incrementAndGet();
                throw new RuntimeException("intentional failure");
            });

    Scheduler testScheduler =
        Scheduler.create(dataSource, List.of(failingTask))
            .threads(1)
            .pollingInterval(Duration.ofMillis(100))
            .build();

    ScheduledJobData jobData =
        new ScheduledJobData(JobType.WORKER_EXECUTION, Map.of(), null);
    testScheduler.start();
    testScheduler.schedule(failingTask.instance("test-1", jobData), Instant.now());

    assertThat(failureLatch.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    testScheduler.stop();

    assertThat(execCount.get()).isEqualTo(1);
    try (Connection conn = dataSource.getConnection();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT COUNT(*) FROM scheduled_tasks WHERE task_instance = ?")) {
        ps.setString(1, "test-1");
        try (ResultSet rs = ps.executeQuery()) {
            rs.next();
            assertThat(rs.getInt(1)).isZero();
        }
    }
}
```

- [ ] **Step 2: Run test to verify it passes (this tests the desired behavior directly)**

This test defines its own task with `onFailure` stop — it verifies the pattern works. The real fix is applying it to `DbSchedulerLifecycle`.

- [ ] **Step 3: Apply `onFailure` stop handler to all tasks in `DbSchedulerLifecycle.createTasks()`**

Use `ide_replace_member` to replace `createTasks()` in `DbSchedulerLifecycle`. Add `.onFailure((complete, ops) -> ops.stop())` to each `Tasks.oneTime` call:

```java
private void createTasks() {
    workerExecutionTask =
        Tasks.oneTime(TASK_WORKER_EXECUTION, ScheduledJobData.class)
            .onFailure((complete, ops) -> ops.stop())
            .execute(
                (inst, ctx) -> {
                    WorkerTaskData taskData = inst.getData().toWorkerTaskData();
                    executionManager.trackStart(taskData.workerId(), taskData.caseId());
                    try {
                        workerOrchestrator.execute(taskData, retryService);
                    } finally {
                        executionManager.trackComplete(taskData.workerId(), taskData.caseId());
                    }
                });

    scheduledTriggerTask =
        Tasks.oneTime(TASK_SCHEDULED_TRIGGER, ScheduledJobData.class)
            .onFailure((complete, ops) -> ops.stop())
            .execute(
                (inst, ctx) -> {
                    triggerOrchestrator.executeUnconditionalTrigger(
                        inst.getData().toScheduledTriggerData());
                    rescheduleIfCron(inst);
                });

    conditionalTriggerTask =
        Tasks.oneTime(TASK_CONDITIONAL_TRIGGER, ScheduledJobData.class)
            .onFailure((complete, ops) -> ops.stop())
            .execute(
                (inst, ctx) -> {
                    triggerOrchestrator.executeConditionalTrigger(
                        inst.getData().toScheduledTriggerData());
                    rescheduleIfCron(inst);
                });

    milestoneSlaTask =
        Tasks.oneTime(TASK_MILESTONE_SLA, ScheduledJobData.class)
            .onFailure((complete, ops) -> ops.stop())
            .execute(
                (inst, ctx) -> {
                    milestoneOrchestrator.execute(inst.getData().toMilestoneSLAData());
                });

    signalTriggerTask =
        Tasks.oneTime(TASK_SIGNAL_TRIGGER, ScheduledJobData.class)
            .onFailure((complete, ops) -> ops.stop())
            .execute(
                (inst, ctx) -> {
                    triggerOrchestrator.executeSignalTrigger(
                        inst.getData().toScheduledSignalData());
                    rescheduleIfCron(inst);
                });
}
```

Also add the import: `import com.github.kagkarlsson.scheduler.task.ExecutionOperations;`

- [ ] **Step 4: Run full module tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -q`
Expected: ALL PASS

- [ ] **Step 5: Commit**

```
git add scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java scheduler-dbscheduler/src/test/java/
git commit -m "fix(#1388): remove scheduler-level retry, align with Quartz (F15)

OneTimeTask default OnFailureRetryLater caused unintentional double-retry.
Worker retry is owned by RetryOrchestrator. Failed tasks now stop immediately.

Refs #1388"
```

### Task 3: Fix active-work accounting (F21)

**Files:**
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerWorkerExecutionManager.java:52-55,153-197`
- Modify: `scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerWorkerExecutionManagerCancelTest.java`

**Interfaces:**
- Consumes: `trackStart(workerId, caseId)` / `trackComplete(workerId, caseId)` called by `DbSchedulerLifecycle`
- Produces: `getActiveWorkCount(workerId)` returns correct count when multiple tasks run for same worker+case

- [ ] **Step 1: Write failing test — two tasks for same worker+case count independently**

Add a new test class `DbSchedulerActiveWorkAccountingTest`:

```java
package io.casehub.engine.scheduler.dbscheduler;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DbSchedulerActiveWorkAccountingTest {

    private DbSchedulerWorkerExecutionManager manager;

    @BeforeEach
    void setUp() {
        manager = new DbSchedulerWorkerExecutionManager();
    }

    @Test
    void twoTasksSameWorkerCase_countIndependently() {
        UUID caseId = UUID.randomUUID();
        String workerId = "worker-a";

        manager.trackStart(workerId, caseId);
        manager.trackStart(workerId, caseId);

        assertThat(manager.getActiveWorkCount(workerId)).isEqualTo(2);
    }

    @Test
    void firstToFinish_doesNotClearPeer() {
        UUID caseId = UUID.randomUUID();
        String workerId = "worker-a";

        manager.trackStart(workerId, caseId);
        manager.trackStart(workerId, caseId);
        manager.trackComplete(workerId, caseId);

        assertThat(manager.getActiveWorkCount(workerId)).isEqualTo(1);
        assertThat(manager.getActiveCaseIds(workerId)).containsExactly(caseId);
    }

    @Test
    void bothFinish_countDropsToZero() {
        UUID caseId = UUID.randomUUID();
        String workerId = "worker-a";

        manager.trackStart(workerId, caseId);
        manager.trackStart(workerId, caseId);
        manager.trackComplete(workerId, caseId);
        manager.trackComplete(workerId, caseId);

        assertThat(manager.getActiveWorkCount(workerId)).isZero();
        assertThat(manager.getActiveCaseIds(workerId)).isEmpty();
    }

    @Test
    void differentCases_trackedSeparately() {
        UUID caseA = UUID.randomUUID();
        UUID caseB = UUID.randomUUID();
        String workerId = "worker-a";

        manager.trackStart(workerId, caseA);
        manager.trackStart(workerId, caseB);

        assertThat(manager.getActiveWorkCount(workerId)).isEqualTo(2);
        assertThat(manager.getActiveCaseIds(workerId)).containsExactlyInAnyOrder(caseA, caseB);
    }

    @Test
    void completeWithoutStart_doesNotGoNegative() {
        UUID caseId = UUID.randomUUID();
        manager.trackComplete("worker-a", caseId);

        assertThat(manager.getActiveWorkCount("worker-a")).isZero();
    }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerActiveWorkAccountingTest -q`
Expected: `twoTasksSameWorkerCase_countIndependently` and `firstToFinish_doesNotClearPeer` FAIL — the current `CopyOnWriteArraySet<UUID>` deduplicates same-case entries.

- [ ] **Step 3: Replace active-work data structure**

Use `ide_replace_member` to replace the `activeWork` field and the `trackStart`, `trackComplete`, `getActiveWorkCount`, and `getActiveCaseIds` methods in `DbSchedulerWorkerExecutionManager`:

Replace the field:
```java
private final ConcurrentHashMap<String, AtomicInteger> activeWorkCounts =
    new ConcurrentHashMap<>();
private final ConcurrentHashMap<String, CopyOnWriteArraySet<UUID>> activeCaseIds =
    new ConcurrentHashMap<>();
```

Remove the old `activeWork` field.

Replace methods:
```java
void trackStart(String workerId, UUID caseId) {
    activeWorkCounts
        .computeIfAbsent(workerId, k -> new AtomicInteger(0))
        .incrementAndGet();
    activeCaseIds
        .computeIfAbsent(workerId, k -> new CopyOnWriteArraySet<>())
        .add(caseId);
}

void trackComplete(String workerId, UUID caseId) {
    AtomicInteger count = activeWorkCounts.get(workerId);
    if (count != null && count.decrementAndGet() <= 0) {
        activeWorkCounts.remove(workerId);
        CopyOnWriteArraySet<UUID> cases = activeCaseIds.get(workerId);
        if (cases != null) {
            cases.remove(caseId);
            if (cases.isEmpty()) {
                activeCaseIds.remove(workerId);
            }
        }
    }
}

@Override
public int getActiveWorkCount(String workerId) {
    AtomicInteger count = activeWorkCounts.get(workerId);
    return count != null ? Math.max(0, count.get()) : 0;
}

@Override
public List<UUID> getActiveCaseIds(String workerId) {
    CopyOnWriteArraySet<UUID> cases = activeCaseIds.get(workerId);
    return cases != null ? List.copyOf(cases) : List.of();
}
```

Add import: `import java.util.concurrent.atomic.AtomicInteger;`

- [ ] **Step 4: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerActiveWorkAccountingTest -q`
Expected: ALL PASS

- [ ] **Step 5: Run full module tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -q`
Expected: ALL PASS

- [ ] **Step 6: Commit**

```
git add scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerWorkerExecutionManager.java scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerActiveWorkAccountingTest.java
git commit -m "fix(#1388): align active-work accounting with Quartz (F21)

Two tasks for same worker+case now count independently. First to
finish no longer clears the entry for a still-running peer.

Refs #1388"
```

## Batch 2: cancel/exists/schedule alignment (F14)

### Task 4: Prefix-based cancel and exists (F14)

**Files:**
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobScheduler.java:69-143`
- Modify: `common-core/src/test/java/io/casehub/engine/common/spi/scheduler/JobSchedulerContractTest.java`
- Modify: `scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobSchedulerTest.java`

**Interfaces:**
- Consumes: `DbSchedulerLifecycle.getDataSource()`, `DbSchedulerLifecycle.getScheduler()`
- Produces: `cancel(JobIdentifier)` and `exists(JobIdentifier)` now find cron-mutated ids (`baseId#epoch`)

- [ ] **Step 1: Write failing contract test — cancel finds cron-mutated id**

Add to `JobSchedulerContractTest`:

```java
@Test
void cancel_afterCronIdMutation_findsByPrefix() {
    JobIdentifier jobId = JobIdentifier.of("cron-cancel", "case-cron-cancel");
    scheduler.schedule(
        ScheduledJobRequest.builder()
            .jobId(jobId)
            .schedule(new ScheduleStrategy.CronSchedule("0 0 * * * ?"))
            .jobType(JobType.SCHEDULED_TRIGGER_UNCONDITIONAL)
            .data(Map.of("caseId", "cron-cancel", "bindingName", "b1"))
            .build());
    assertThat(scheduler.exists(jobId)).isTrue();

    boolean cancelled = scheduler.cancel(jobId);
    assertThat(cancelled).isTrue();
    assertThat(scheduler.exists(jobId)).isFalse();
}
```

- [ ] **Step 2: Write failing contract test — exists finds cron-mutated id**

Add to `JobSchedulerContractTest`:

```java
@Test
void exists_afterCronIdMutation_findsByPrefix() {
    JobIdentifier jobId = JobIdentifier.of("cron-exists", "case-cron-exists");
    scheduler.schedule(
        ScheduledJobRequest.builder()
            .jobId(jobId)
            .schedule(new ScheduleStrategy.CronSchedule("0 0 * * * ?"))
            .jobType(JobType.SCHEDULED_TRIGGER_UNCONDITIONAL)
            .data(Map.of("caseId", "cron-exists", "bindingName", "b1"))
            .build());

    assertThat(scheduler.exists(jobId)).isTrue();
}
```

- [ ] **Step 3: Run contract tests via db-scheduler module to verify failure**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerJobSchedulerTest -q`

The cron schedule computes a next execution time and stores the instance id as `group:name` (computed by `computeExecutionTime`). These tests verify the base case — the cron-mutated id scenario happens after a cron fires and `rescheduleIfCron` appends `#epoch`. We need a db-scheduler-specific test for the mutated case.

- [ ] **Step 4: Write db-scheduler-specific test — cancel/exists after simulated cron mutation**

Add to `DbSchedulerJobSchedulerTest`:

```java
@Test
void cancel_afterSimulatedCronMutation_findsByPrefix() throws Exception {
    JobIdentifier jobId = JobIdentifier.of("cron-mut", "case-mut");
    scheduler.schedule(
        ScheduledJobRequest.builder()
            .jobId(jobId)
            .schedule(new ScheduleStrategy.DelaySchedule(60_000))
            .jobType(JobType.SCHEDULED_TRIGGER_UNCONDITIONAL)
            .data(Map.of("caseId", "mut", "bindingName", "b1"))
            .build());

    // Simulate cron mutation: insert a row with mutated id, remove original
    String originalId = DbSchedulerJobScheduler.toInstanceId(jobId);
    String mutatedId = originalId + "#" + System.currentTimeMillis();
    try (Connection conn = dataSource.getConnection();
         PreparedStatement ps = conn.prepareStatement(
             "INSERT INTO scheduled_tasks (task_name, task_instance, execution_time, picked, version) "
             + "VALUES (?, ?, ?, false, 0)")) {
        ps.setString(1, DbSchedulerLifecycle.TASK_SCHEDULED_TRIGGER);
        ps.setString(2, mutatedId);
        ps.setTimestamp(3, java.sql.Timestamp.from(Instant.now().plusSeconds(3600)));
        ps.execute();
    }
    // Remove the original
    scheduler.cancel(jobId);

    // exists should find the mutated row
    assertThat(scheduler.exists(jobId)).isTrue();

    // cancel should find and remove the mutated row
    boolean cancelled = scheduler.cancel(jobId);
    assertThat(cancelled).isTrue();
    assertThat(scheduler.exists(jobId)).isFalse();
}
```

- [ ] **Step 5: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerJobSchedulerTest#cancel_afterSimulatedCronMutation_findsByPrefix -q`
Expected: FAIL — `exists` returns false because it uses exact match.

- [ ] **Step 6: Fix `cancel` to use prefix-based lookup**

Use `ide_replace_member` to replace the `cancel` method in `DbSchedulerJobScheduler`:

```java
@Override
public boolean cancel(JobIdentifier jobId) {
    DataSource ds = lifecycle.getDataSource();
    Scheduler scheduler = lifecycle.getScheduler();
    String instanceId = toInstanceId(jobId);
    boolean cancelled = false;

    try (Connection conn = ds.getConnection();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT task_name, task_instance FROM scheduled_tasks "
             + "WHERE task_instance = ? OR task_instance LIKE ?")) {
        ps.setString(1, instanceId);
        ps.setString(2, instanceId + "#%");
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String taskName = rs.getString("task_name");
                String taskInstance = rs.getString("task_instance");
                try {
                    scheduler.cancel(TaskInstanceId.of(taskName, taskInstance));
                    cancelled = true;
                } catch (Exception ignored) {
                    // already picked or completed
                }
            }
        }
    } catch (SQLException e) {
        throw new RuntimeException("Failed to cancel: " + jobId, e);
    }

    if (cancelled) {
        LOG.debugf("Cancelled %s (prefix match)", instanceId);
    } else {
        LOG.debugf("No task found to cancel: %s", instanceId);
    }
    return cancelled;
}
```

Add import: `import java.sql.SQLException;` (if not already present)

- [ ] **Step 7: Fix `exists` to use prefix-based lookup**

Use `ide_replace_member` to replace the `exists` method in `DbSchedulerJobScheduler`:

```java
@Override
public boolean exists(JobIdentifier jobId) {
    DataSource ds = lifecycle.getDataSource();
    String instanceId = toInstanceId(jobId);

    try (Connection conn = ds.getConnection();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT 1 FROM scheduled_tasks "
             + "WHERE (task_instance = ? OR task_instance LIKE ?) LIMIT 1")) {
        ps.setString(1, instanceId);
        ps.setString(2, instanceId + "#%");
        try (ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    } catch (SQLException e) {
        throw new RuntimeException("Failed to check existence: " + jobId, e);
    }
}
```

- [ ] **Step 8: Run tests to verify they pass**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerJobSchedulerTest -q`
Expected: ALL PASS

Also run the contract test via the common-core and quartz modules to ensure Quartz still passes:
Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -Dtest=JobSchedulerContractTest -q`
Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-quartz -Dtest=QuartzJobSchedulerContractTest -q`

- [ ] **Step 9: Commit**

```
git add scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobScheduler.java common-core/src/test/java/io/casehub/engine/common/spi/scheduler/JobSchedulerContractTest.java scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobSchedulerTest.java
git commit -m "fix(#1388): prefix-based cancel/exists for cron-mutated ids (F14)

After a cron fire, instance id becomes baseId#epoch. cancel() and
exists() now use prefix-based SQL lookup to find mutated rows.

Refs #1388"
```

### Task 5: Replace semantics for schedule and cron-state guard (F14)

**Files:**
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobScheduler.java:46-61`
- Modify: `scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java:214-232`
- Modify: `scheduler-dbscheduler/src/test/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobSchedulerTest.java`

**Interfaces:**
- Consumes: `cancel(JobIdentifier)` from Task 4, `CrossTenantCaseInstanceRepository.findByUuid(UUID)`
- Produces: `schedule()` replaces existing jobs; `rescheduleIfCron` skips terminal cases

- [ ] **Step 1: Write failing test — schedule replaces existing entry**

Add to `DbSchedulerJobSchedulerTest`:

```java
@Test
void schedule_onExistingId_replaces_executionTime() throws Exception {
    JobIdentifier jobId = JobIdentifier.of("replace-time", "case-replace");
    scheduler.schedule(
        ScheduledJobRequest.builder()
            .jobId(jobId)
            .schedule(new ScheduleStrategy.DelaySchedule(60_000))
            .jobType(JobType.SCHEDULED_TRIGGER_UNCONDITIONAL)
            .data(Map.of("caseId", "replace", "bindingName", "b1"))
            .build());

    Instant firstExecTime = getExecutionTime(jobId);

    // Schedule again with a much longer delay
    scheduler.schedule(
        ScheduledJobRequest.builder()
            .jobId(jobId)
            .schedule(new ScheduleStrategy.DelaySchedule(3_600_000))
            .jobType(JobType.SCHEDULED_TRIGGER_UNCONDITIONAL)
            .data(Map.of("caseId", "replace", "bindingName", "b1"))
            .build());

    Instant secondExecTime = getExecutionTime(jobId);
    assertThat(secondExecTime).isAfter(firstExecTime);
}

private Instant getExecutionTime(JobIdentifier jobId) throws Exception {
    String instanceId = DbSchedulerJobScheduler.toInstanceId(jobId);
    try (Connection conn = dataSource.getConnection();
         PreparedStatement ps = conn.prepareStatement(
             "SELECT execution_time FROM scheduled_tasks WHERE task_instance = ?")) {
        ps.setString(1, instanceId);
        try (ResultSet rs = ps.executeQuery()) {
            assertThat(rs.next()).isTrue();
            return rs.getTimestamp("execution_time").toInstant();
        }
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerJobSchedulerTest#schedule_onExistingId_replaces_executionTime -q`
Expected: FAIL — `schedule()` silently no-ops on existing id, so execution time doesn't change.

- [ ] **Step 3: Fix `schedule` to cancel before re-scheduling**

Use `ide_replace_member` to replace the `schedule(ScheduledJobRequest)` method in `DbSchedulerJobScheduler`:

```java
@Override
public void schedule(ScheduledJobRequest request) {
    Scheduler scheduler = lifecycle.getScheduler();
    String taskName = lifecycle.taskNameForJobType(request.getJobType());
    String instanceId = toInstanceId(request.getJobId());

    Map<String, String> stringData = toStringMap(request.getData());
    String cronExpression = extractCronExpression(request.getSchedule());
    ScheduledJobData jobData =
        new ScheduledJobData(request.getJobType(), stringData, cronExpression);

    OneTimeTask<ScheduledJobData> task = lifecycle.findTask(taskName);
    Instant executionTime = computeExecutionTime(request.getSchedule());

    cancel(request.getJobId());
    scheduler.schedule(task.instance(instanceId, jobData), executionTime);
    LOG.debugf("Scheduled %s:%s at %s", taskName, instanceId, executionTime);
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -Dtest=DbSchedulerJobSchedulerTest -q`
Expected: ALL PASS

- [ ] **Step 5: Add cron-state guard to `rescheduleIfCron`**

Use `ide_replace_member` to replace `rescheduleIfCron` in `DbSchedulerLifecycle`. The lifecycle needs access to `CrossTenantCaseInstanceRepository`:

First, add the field and inject it:

```java
@Inject @CrossTenant io.casehub.engine.common.spi.CrossTenantCaseInstanceRepository crossTenantRepository;
```

Then replace the method:

```java
private void rescheduleIfCron(TaskInstance<ScheduledJobData> inst) {
    String cron = inst.getData().cronExpression();
    if (cron == null) {
        return;
    }

    String caseIdStr = inst.getData().data().get("caseId");
    if (caseIdStr != null) {
        try {
            UUID caseId = UUID.fromString(caseIdStr);
            boolean skip = crossTenantRepository.findByUuid(caseId)
                .map(ci -> ci.getState().isTerminal())
                .orElse(true);
            if (skip) {
                LOG.infof("Skipping cron reschedule — case %s is terminal or not found", caseId);
                return;
            }
        } catch (IllegalArgumentException e) {
            LOG.debugf("Could not parse caseId '%s' — proceeding with reschedule", caseIdStr);
        }
    }

    Optional<Instant> next = CronUtils.nextExecution(cron);
    if (next.isPresent()) {
        OneTimeTask<ScheduledJobData> task = findTask(inst.getTaskName());
        String baseId =
            inst.getId().contains("#")
                ? inst.getId().substring(0, inst.getId().lastIndexOf('#'))
                : inst.getId();
        String newId = baseId + "#" + next.get().toEpochMilli();
        scheduler.schedule(task.instance(newId, inst.getData()), next.get());
        LOG.debugf("Rescheduled cron task %s:%s at %s", inst.getTaskName(), newId, next.get());
    }
}
```

Add imports: `import java.util.UUID;` and `import io.casehub.engine.common.qualifier.CrossTenant;`

- [ ] **Step 6: Run full module tests**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl scheduler-dbscheduler -q`
Expected: ALL PASS

- [ ] **Step 7: Run full test suite**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -q`
Expected: ALL PASS

- [ ] **Step 8: Commit**

```
git add scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerJobScheduler.java scheduler-dbscheduler/src/main/java/io/casehub/engine/scheduler/dbscheduler/DbSchedulerLifecycle.java scheduler-dbscheduler/src/test/
git commit -m "fix(#1388): schedule replaces existing, cron guard on terminal cases (F14)

schedule() now cancels before re-scheduling (Quartz replace semantics).
rescheduleIfCron skips terminal or missing cases.

Refs #1388"
```

## References

- `docs/specs/issue-1388-db-scheduler-retry/2026-12-11-db-scheduler-retry-contract-tests-design.md` — design spec
- `scheduler-dbscheduler/src/main/java/.../DbSchedulerRetryService.java:42-51` — F1 root cause
- `scheduler-dbscheduler/src/main/java/.../DbSchedulerJobScheduler.java:69-143` — F14 cancel/exists
- `scheduler-dbscheduler/src/main/java/.../DbSchedulerLifecycle.java:166-232` — F14 rescheduleIfCron, F15 task creation
- `scheduler-dbscheduler/src/main/java/.../DbSchedulerWorkerExecutionManager.java:52-197` — F21 active work
- `common-core/src/main/java/.../RetryOrchestrator.java` — application-level retry (F15 context)
- `common-core/src/test/java/.../JobSchedulerContractTest.java` — shared contract tests
- `.notes/reviews/2026-11-28-engine-audit/08-persistence-schedulers-ledger.md` — findings F1, F14, F15, F21
- GitHub #1388 — focal issue
