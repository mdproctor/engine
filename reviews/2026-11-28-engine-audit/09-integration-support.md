<!-- Finding prefix: INTG. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Robustness review: integration/support slice

Everything below is from static reading; nothing was built or run, per the brief. IntelliJ MCP worked for navigation apart from one transient dumb-mode error. I also read the serverlessworkflow SDK 7.35.4 sources and `ToolUseLoop` bytecode from `~/.m2` to confirm two findings.

## 1. Coverage

**Read fully**
- `engine-support-core/src/main/java/io/casehub/engine/`: `a2a/*`, `mcp/*`, `agent/*`, `flow/*` (all 22 files), `react/*`, `inbound/*`, `work/cloudevent/*`, and all logic classes in `actorstate/*` and `queue/**`.
- Quarkus wrappers: every main class in `a2a`, `mcp`, `flow`, `react`, `queue`, `actor-state`, `casehub-engine-inbound`, `work-cloudevent`, `engine-ai`, plus `flow/pom.xml` and the flow `META-INF/services` file.
- `engine-support-spring`: `EngineSupportAutoConfiguration`, `EngineSupportAdapters`, `ActorStateController`, pom, `AutoConfiguration.imports`.
- `runtime/.../bootstrap/AgentTaskBindingResolver.java`.

**Read out of slice to confirm findings**
- `WorkerAgentInvoker`, `DefaultWorkerFunctionProviderRegistry`, `YamlCaseDefinitionConverter.convertWorkers` (partial), `CaseInstanceCacheImpl`, `JpaCaseInstanceRepository.update`.

**Skimmed or not read**
- Not read: `ActorStateResponse`, `ActorStateContributor`, the four `queue/event/CaseQueueEntry*` records, `JpaCaseQueueEntryStore`, `SpringJpaCaseQueueEntryStore`.
- Tests: file inventory only, plus `FlowWorkerIntegrationTest`, `YamlSimpleCaseHubBeanTest`, `simple.yaml`, the flow test `application.properties`, and a search of the A2A streaming tests. Other test bodies were not read.
- Poms of the wrapper modules other than `flow` and `engine-support-spring` were not read.
- Not read: the appliers behind the CloudEvent consumer (`PlanItemCompletionApplier`, `GateCompletionApplier`), `JudgmentNodeExecutor`, `WorkOrchestrator.submit`, and whatever catches exceptions thrown by handlers.

Line numbers marked `~` are approximate.

## 2. Findings

### F1 — CRITICAL — CONFIRMED (static, against SDK source)
**All YAML `do:` workers without an explicit `document:` share one cached workflow definition.**
- Where: `flow/FlowWorkerFunctionProvider.java:56-63`, `flow/FlowWorkerFunctionHandler.java:121-122`, `flow/PlaybookTriageModificationApplicator.apply`.
- What: the provider injects the same document (`namespace=generated, name=generated, version=1.0.0`) into every doc-less flow. `WorkflowApplication.workflowDefinition(workflow)` is `definitions.computeIfAbsent(WorkflowDefinitionId.of(workflow), …)`, keyed on namespace/name/version. The handler calls it on a singleton `WorkflowApplication`, and nothing upstream makes the id unique.
- Scenario: a case definition has workers A and B, both `do:` blocks with no `document`. A runs first and is cached. Every later execution of B runs A's steps and returns A's output with no error.
- Same root cause: the triage applicator builds `new Workflow(workflow.getDocument(), modifiedTasks)`, so triage skip/replace modifications are ignored when the original is cached. If the modified version is cached first, it is used for all later cases.
- Fix: do not use the id-keyed cache (`WorkflowDefinition.of(app, workflow)` held per `FlowWorkerFunction`), or generate a unique document name per worker and per triage-modified variant. Add a test with two doc-less flows on one application.

### F2 — CRITICAL — CONFIRMED (static; no test contradicts it)
**Quarkus: `casehub:dispatch`, `casehub:judgment` and `casehub:agent` are never registered, and `CasehubFlowContext` is never initialised.**
- Where: `flow/src/main/java/io/casehub/engine/flow/quarkus/FlowBeans.java:72-84, 88-101, 106-123`; `flow/CasehubFlowContext.java`; `flow/CasehubCallableTaskBuilder.java:50-58`.
- What: `register()` and `CasehubFlowContext.init()` run only as side effects of three `@ApplicationScoped` producer methods. No production code injects `CasehubDispatch`, `CasehubJudgment` or `CasehubAgentDispatch` (reference search across all `src/main`). Unused beans are removed by ArC, and even if retained, the producers are lazy.
- Scenario: any flow with `call: casehub:dispatch` (or agent/judgment) fails with `IllegalStateException: CasehubFlowContext not initialized`. If init happened but one dispatcher did not, the error is `UnsupportedOperationException: No dispatcher registered`. `CasehubFlow.dispatch` from the Java DSL fails the same way.
- Why tests miss it: `FlowWorkerIntegrationTest` injects `CasehubDispatch` but only asserts the proxy is non-null. `simple.yaml` uses only `set:`. The test header notes that end-to-end dispatch is deferred to #206.
- Fix: register eagerly in a `@Observes StartupEvent` bean that injects all three, and replace the static holder with startup wiring. Add a `@QuarkusTest` that runs a YAML flow with each `call:` type.

### F3 — HIGH — CONFIRMED
**Spring: the flow callable path is not wired at all.**
- Where: `engine-support-spring/.../EngineSupportAutoConfiguration.java` (~124-170).
- What:
  - `casehubDispatch()` calls `register()` but never `CasehubFlowContext.init(...)`; the only call site is the Quarkus `FlowBeans`.
  - There is no `CasehubAgentDispatch` bean.
  - There is no `PlaybookExecutionListener` bean, so step results are never recorded and partial-failure detection is dead.
  - There is no `AgentWorkerFunctionProvider` bean (it is CDI-annotated only).
  - No `WorkflowApplication` bean is defined in any `*spring*` module; the only default producer is the CDI `io.casehub.engine.flow.FlowBeans`.
  - The `CallableTaskBuilder` ServiceLoader file lives only in the Quarkus `flow` module; `engine-support-core` has no `src/main/resources`.
- Scenario: a Spring app either fails to start (no `WorkflowApplication`) or `call: casehub:*` steps never reach `CasehubCallableTaskBuilder`.
- Fix: move the services file into `engine-support-core`, add the missing beans and the init call, and add a Spring context test. `engine-support-spring` has no tests.

### F4 — HIGH — CONFIRMED (JPA path)
**`CaseLabelEvaluator` writes back a stale full `CaseInstance`, a lost update on case state and context.**
- Where: `queue/label/CaseLabelEvaluator.onCaseLifecycle` (~75-125); `persistence-hibernate/.../JpaCaseInstanceRepository.java:86-108`.
- What: the evaluator runs on `@ObservesAsync CaseLifecycleEvent`. It loads the instance with `findByUuid` (a detached copy), changes labels, and calls `caseInstanceRepository.update(instance, tenancyId)`. The JPA `update` overwrites `state`, `contextSnapshot`, `waitingForWorkId`, `pendingActionGate`, `parentPlanItemId` and `exchangeHeaders` from that copy, with no version check.
- Scenario: the engine persists RUNNING→COMPLETED or a new context snapshot between the evaluator's read and write. The evaluator then reverts the row. After a restart the case is recovered as RUNNING with old context.
- The in-memory repository returns the live object, so this is invisible in in-memory tests. `CaseLabelReconciler.reconcileCase` uses the same pattern.
- Fix: add a narrow `updateLabels(caseId, tenancyId, labels)` to the SPI, or use optimistic versioning.

### F5 — HIGH — CONFIRMED
**YAML `react:` workers are created with a null model and can never run.**
- Where: `react/ReActWorkerFunctionProvider.java:49`.
- What: `new ReActWorkerFunction(null, systemPrompt, tools, maxCycles)` is the only production construction site. `ToolUseLoop.run` calls `config.model().chat(...)` unguarded (checked in bytecode).
- Scenario: every YAML ReAct worker throws an NPE, which the handler maps to `WorkerResult.failed(null)`.
- Related stubs in the same class:
  - Tools are built as `new Capability(name, ".", ".", name)`, so they have no parameters, and the tool name is reused as the worker name.
  - An empty tool list becomes a "passthrough" placeholder tool.
- Fix: resolve the `ChatModel` (and real capabilities/workers) at build or execution time, and fail definition load when unresolvable.

### F6 — HIGH — CONFIRMED by construction
**Labels are evaluated from the event's snapshot, and async events are unordered.**
- Where: `queue/label/CaseLabelEvaluator.onCaseLifecycle`.
- What: the per-case lock serialises but does not order. Labels come from `event.contextSnapshot()` even though the instance was just loaded.
- Scenarios:
  - Events E1 then E2 are delivered as E2 then E1; the labels reflect E1 until another event arrives.
  - The terminal event is processed, labels are cleared and the lock removed. A late non-terminal event then re-adds labels and a queue entry for a finished case. The reconciler only scans active statuses, so it is never repaired.
- Also: `caseLocks.remove` while others hold or wait on the old lock lets two threads into the critical section. The lock is JVM-local.
- Fix: evaluate against the freshly loaded instance's working context and state, and ignore non-terminal events once the instance is terminal.

### F7 — HIGH — CONFIRMED
**A flow timeout does not stop the workflow, and the default timeouts are mismatched.**
- Where: `flow/FlowWorkerFunctionHandler.java:124-140`; `flow/CasehubJudgment.java` (`DEFAULT_TIMEOUT` 4h); `api/.../WorkerAgentInvoker.java:37` (120s).
- What: on `TimeoutException` the handler calls `future.cancel(true)` on a `CompletableFuture`, which neither interrupts nor propagates. It then removes the registry entry and returns `expired`. The in-flight step keeps running. Later `casehub:*` steps die only because `registry.get` throws; non-casehub steps (HTTP calls, `set`) keep executing.
- Scenario: a flow worker with no `timeoutMs` (default 30s) contains a `casehub:agent` step (120s LLM timeout) or a `casehub:judgment` step (4h). The worker expires at 30s, the engine may retry, and the original LLM call, sub-worker or human judgment continues, so side effects are duplicated.
- Also: the handler thread blocks for the whole flow, and `FlowExecutionRegistry` is in-memory, so in-flight flows are lost on restart.
- Fix: cancel the `WorkflowInstance` itself, derive the flow timeout from the step types, and propagate cancellation into the dispatch futures.

### F8 — HIGH (security) — CONFIRMED
**`GET /actors/{actorId}/state` is `@PermitAll` with no tenant or identity check.**
- Where: `actorstate/ActorStateResource.java`; `engine-support-spring/.../ActorStateController.java`.
- What: any caller can pass any `actorId` and receive that actor's work item titles and ids, commitments, active case UUIDs and trust scores. The engine and ledger contributors query by `actorId` only, with no tenancy.
- Also:
  - `ActorStateAggregator.forActor` does `allOf(...).join()` with no timeout, so one hung contributor hangs the request.
  - Spring uses a plain virtual-thread executor with no context propagation, although the stores are documented as tenant-scoped "via security context" (SUSPECTED consequence).
- Fix: require authentication, restrict to self or an admin role, pass tenancy explicitly to contributors, and add a per-contributor timeout.

### F9 — HIGH — CONFIRMED
**`InboundSignalBridge`'s index is built once and never updated.**
- Where: `inbound/InboundSignalBridge.java:86-108`.
- What: `indexDefinition` is called only from `init()` in the constructor, although the Javadoc claims incremental updates.
  - Quarkus: the bean is lazy, so the index is a snapshot at first inbound message.
  - Spring: the bean is built during context creation, probably before definitions are registered (timing SUSPECTED).
- Scenario: inbound connector messages for definitions registered after bridge construction are dropped with no log.
- Also:
  - A mapping whose `signalName` matches no declared signal is skipped silently (`continue`).
  - The index values are plain `ArrayList`s.
  - There is no deduplication of redelivered messages, so a redelivery signals twice.
  - Mapping failures are logged and dropped, with no retry or dead-letter.
  - Mappings are keyed by `connectorType` only, so tenant isolation rests entirely on the `CaseCorrelationResolver`.
- Fix: subscribe to definition registration (or look up per message), fail the definition on an unknown signal name, and add an idempotency key.

### F10 — HIGH — CONFIRMED in slice (downstream effect SUSPECTED)
**CloudEvent schedulers emit before persisting, over a non-durable bus, and drop requests silently.**
- Where: `work/cloudevent/CloudEventJudgmentScheduler.java`, `CloudEventHumanTaskScheduler.java`, `CloudEventActionGateScheduler.java`.
- What:
  - They fire the CREATE CloudEvent via `fireAsync` / `publishEvent`, then call `planItemStore.save(DELEGATED)` and `markDelegated()`. If the save throws, the work item exists but the plan item stays DISPATCHING, and a re-dispatch creates a duplicate (the event id is a fresh random UUID).
  - If the process dies or the async observer fails, the plan item is DELEGATED with no work item, permanently.
  - When the plan or plan item is missing they `warn` and return. When called from `CasehubJudgment` with an arbitrary `binding`, the executor then appears to wait its full timeout (unverified; `JudgmentNodeExecutor` not read).
  - Quorum gates are skipped with only a warning in both the gate scheduler (`:48-53`) and the judgment scheduler's `scheduleGate`. The gate is never created, and the gated action presumably waits forever.
- Fix: persist DELEGATED and an outbox record in one transaction with a deterministic event id from `callerRef`; throw on unsupported or missing targets so the caller can fault the item.

### F11 — HIGH — CONFIRMED for code paths, SUSPECTED for SDK behaviour
**A broken MCP client is never evicted, and `initialize()` runs outside the timeout.**
- Where: `mcp/McpWorkerFunctionHandler.java` (~75-100), `mcp/McpClientRegistry.java`.
- What:
  - Eviction happens only when the cause chain contains an `IOException`. Timeouts and non-IO SDK errors leave the client cached. For a dead stdio child process, every later call would then hang to timeout until restart (SDK behaviour not verified).
  - `clientRegistry.getOrCreate` runs `client.initialize()` on the caller thread, inside `ConcurrentHashMap.computeIfAbsent`, before the timeout future exists. A slow server blocks beyond `timeoutMs` and blocks other keys in the same bin.
  - Exceptions from `getOrCreate` escape unmapped.
- Fix: evict on timeout and on any transport-level failure, and create the client inside the timed task with a per-key lock.

### F12 — MEDIUM — CONFIRMED
**MCP configuration and discovery gaps.**
- Where: `mcp/McpTransportFactory.java`, `mcp/McpWorkerFunctionProvider.java`, `api/.../YamlCaseDefinitionConverter.java:543-556`.
- What:
  - Stdio `env:` is parsed into `McpTransport.Stdio.env` but never passed to `ServerParameters`. It still takes part in `equals`, so two workers with the same command and different env throw "transport conflict".
  - `discoverWorkers` does a live `initialize` + `listTools` during YAML conversion with no try/catch in the caller. An MCP server that is down at startup fails the whole case definition load.
  - If the tool filter matches nothing, discovery returns empty, the converter falls through to `createFunction`, and `create()` throws `UnsupportedOperationException`.
  - Discovered workers are rebuilt without the YAML `executionPolicy` or description, so `timeoutMs` and retry settings on MCP workers are ignored.
  - HTTP auth with a type but no `tokenConfigKey` sends unauthenticated; an unknown auth type maps to `NONE`. The token is read once at transport creation.
- Fix: pass env through; make discovery lazy or tolerant with retry; carry the execution policy onto discovered workers; reject unknown or incomplete auth at load.

### F13 — MEDIUM/HIGH — parsing CONFIRMED, spec mismatch SUSPECTED
**A2A response handling is brittle and may not interoperate with spec-compliant agents.**
- Where: `a2a/A2AClient.java:72-170`, `a2a/A2AWorkerFunctionHandler.java:164-247`.
- CONFIRMED:
  - `parseTaskResult` and the streaming loop dereference `status`, `state`, `error.message`, `part.type` and `parts[0].text` without null checks. A response with a missing field or a `Message` instead of a `Task` becomes an NPE and `WorkerResult.failed(null)`.
  - A non-JSON 200 body throws `JsonProcessingException`, which is an `IOException`. `awaitResult` rethrows it as `RuntimeException`, the transient path, as are 401 and 403.
  - Non-terminal sync states (`working`, `submitted`) map to "Unknown A2A state" failure, and there is no polling.
  - The `HttpClient` has no connect timeout.
  - A sync timeout never sends `tasks/cancel`.
  - Only lines starting `data: ` (with a space) are accepted.
  - A missing `endpoint` in YAML is an NPE; an unknown auth type silently becomes `NONE`.
  - Agent card validation blocks definition load for up to 5s per worker.
  - Two workers on one endpoint with different auth throw from `getOrCreate` at execution time, outside the mapped path.
- SUSPECTED:
  - The streaming path reads `id`, `status` and `artifact` at the top level, while the sync path unwraps a JSON-RPC `result`. Against a server that wraps stream events, the task id would be the RPC id and no terminal state would be seen.
  - The code uses the `type` part discriminator and `input_required`; I believe newer spec revisions use `kind` and `input-required`. The tests only use the bare shape.
- Fix: write a tolerant parser against the target spec version; separate permanent from transient errors (parse and auth are permanent); set a connect timeout; cancel on sync timeout.

### F14 — MEDIUM — CONFIRMED
**`CaseLabelReconciler` cannot repair missed queue events and can abort startup.**
- Where: `queue/reconcile/CaseLabelReconciler.java` (~100-155); `queue/quarkus/CaseLabelReconcilerAdapter`; Spring `CaseLabelReconcilerStartup`.
- What:
  - When labels are unchanged it calls `views.evaluateAndTrack(...)` and discards the returned events. A crash between the label update and the event emission in the evaluator is therefore never repaired.
  - Only definition lookup is in a try/catch. Any other exception (rule evaluation, update) propagates out of the startup observer or `@PostConstruct` and aborts boot.
  - It does not take the evaluator's per-case lock.
- SUSPECTED ordering: Quarkus runs at `@Priority(200)` and Spring in `@PostConstruct`. Both may run before case definitions are registered, in which case every case is skipped.
- Fix: always forward view events; isolate failures per case; run after definition bootstrap (`ApplicationReadyEvent` or a later priority).

### F15 — MEDIUM — CONFIRMED in slice, SUSPECTED downstream
**`WorkItemLifecycleCloudEventConsumer` trust and loss issues.**
- Where: `work/cloudevent/WorkItemLifecycleCloudEventConsumer.java`.
- What:
  - `tenancyId` is required but used only for gates. Plan item and judgment completions are applied from the `callerRef` alone. If CloudEvents can enter from outside the process, a forged `callerRef` completes another tenant's plan item.
  - `ESCALATED` maps to `FAULTED`. If casehub-work continues an escalated item, the eventual `COMPLETED` arrives for an already-faulted plan item (casehub-work semantics unverified).
  - Judgment completion resolves through the in-memory `BlackboardRegistry`; after a restart it may log "not found" and drop the result (rehydration unverified).
  - Applier exceptions escape the async observer with no retry, leaving the plan item stuck.
  - Redelivery idempotency depends entirely on the appliers (not read).
- Fix: verify the tenant against the case; make the applier idempotent and retried; reconsider the ESCALATED mapping.

### F16 — MEDIUM — CONFIRMED
**Queue entry lifecycle holes.**
- Where: `queue/entry/CaseQueueEntryManager.java`, `queue/service/CaseQueueService.java`, `queue/quarkus/QueueBeans.java`.
- What:
  - `CaseQueueEntryStore.deleteByCaseId` has no production caller. On case completion, CLAIMED entries become REVOKED and stay forever. Escalated entries are never removed, because REMOVED events target the original view.
  - `escalate` does not check that `targetViewId` exists or belongs to the tenant. An entry moved to an unknown or foreign view disappears from all listings.
  - `release` and `escalate` are read-modify-save and race with `claimIfPending` and revoke; the in-memory store hands out shared mutable entries.
  - `handleAdded` is check-then-insert.
  - `CaseQueueService` has no production caller, so claim/release/escalate are unreachable.
  - Quarkus `QueueBeans` produces `InMemoryCaseQueueEntryStore` unconditionally, while Spring uses `@ConditionalOnMissingBean`. With `JpaCaseQueueEntryStore` present this is either ambiguous or silently in-memory (not verified which).
- Fix: clean up on terminal, validate the escalate target, make transitions atomic in the store, and make the in-memory store a `@DefaultBean`.

### F17 — MEDIUM — CONFIRMED
**`CasehubAgentDispatch` failure paths and validation.**
- Where: `flow/CasehubAgentDispatch.java:89-155`.
- What:
  - `caseInstanceCache.get(...)` is not null-checked (`:103-104`), unlike `CasehubJudgment`, so a cache miss is an NPE. `CasehubDispatch` (`:87-89`) has the same gap.
  - `(String) args.get(...)` throws `ClassCastException` for non-string YAML values.
  - `with:` args are the raw static map; the step's `input` model is discarded in `CasehubCallableTaskBuilder`. Runtime expressions in `with:` are never evaluated, and flow data cannot reach the agent, which always receives the whole case context snapshot. `casehub:dispatch` likewise always submits `Map.of()`.
  - JQ projections are compiled per call, so a bad expression only surfaces at runtime.
  - `descriptor.modelFamily()` is used as the model id (SUSPECTED wrong).
  - No WORKFLOW_STEP_* event is logged for agent steps, unlike `casehub:dispatch`.
  - Nothing validates `call:` names or `agentId` at definition load, so a typo fails at first execution.
- Positive: LLM errors, empty output and non-JSON output throw `AgentException`, so the step fails rather than passing nulls.
- Fix: null-guard and type-check; validate call names, `agentId` and JQ at load; decide and document the input contract; emit step events.

### F18 — MEDIUM — CONFIRMED
**`AgentTaskBindingResolver` is "advisory" but can abort startup, and its coverage is narrow.**
- Where: `runtime/src/main/java/io/casehub/engine/runtime/bootstrap/AgentTaskBindingResolver.java:50-90`.
- What:
  - `validate()` has no try/catch. An exception from `agentRegistry.find` or `currentPrincipal.tenancyId()` inside the `StartupEvent` observer fails boot.
  - It validates only under the startup principal's tenancy.
  - It covers only `AgentTaskTarget` bindings. It does not cover `casehub:agent` `agentId`s in flows or `agent: {capability}` workers.
  - The result is only logged, and there is no Spring counterpart.
- Fix: wrap it in a try/catch, extend it to flow agent ids, and optionally add a strict mode.

### F19 — MEDIUM — CONFIRMED and SUSPECTED parts
**Flow handler wiring: triage modifications are effectively off, and playbooks are unregistered.**
- Where: Quarkus `FlowBeans.flowWorkerFunctionHandler`, Spring `flowWorkerFunctionHandler`, `flow/PlaybookWorkerFunctionProvider.java`.
- CONFIRMED:
  - Both producers use the 3-argument constructor, so `triageModProvider` is null and playbook triage modifications are never applied by those instances.
  - `PlaybookWorkerFunctionProvider` has no bean annotation and no production reference, so YAML `steps:` playbook workers have no provider.
- SUSPECTED: `engine-support-core` is Jandex-indexed and `FlowWorkerFunctionHandler` / `FlowWorkerFunctionProvider` are also `@ApplicationScoped` classes. Quarkus may therefore have two handlers and two providers, and which handler runs (with or without triage) would be order-dependent.
- Fix: one bean per type; register the playbook provider; pass the triage provider.

### F20 — LOW/MEDIUM — CONFIRMED
**Wiring parity and robustness.**
- `EngineSupportAutoConfiguration` is one unconditional block. It requires `EmbeddingModel`, `SubjectViewOrchestrator`, `WorkItemOperations`, `BlackboardRegistry` and others, so a Spring app that wants only A2A must supply all of them or fail to start.
- Quarkus `ActorStateBeans` hard-requires `TrustScoreSource`, `WorkItemStore` and `WorkerExecutionManager`; Spring uses `@ConditionalOnBean`.
- Quarkus `InboundBeans`: an ambiguous `InboundWorkItemPolicy` makes `isResolvable()` false, so the bridge is silently inert. The Javadoc says "fail-fast", and `InboundWorkItemBridgeAdapter.onStartup` is a no-op. Spring fails fast.
- `WorkIntegrationConflictDetector` checks only `HumanTaskScheduler` duplicates, not `JudgmentScheduler` or `ActionGateScheduler`.
- `ReActWorkerFunctionHandler`:
  - A failed sub-worker result is serialised to the LLM as `"null"` rather than an error.
  - Timeout metadata always reports 0 cycles.
  - The 30s default timeout covers up to 20 LLM cycles.

## 3. Gaps

**Stubbed or unimplemented**
- YAML ReAct (F5).
- Quorum gates over CloudEvent (F10).
- Playbook `steps:` provider (F19).
- A2A `input_required` and non-blocking tasks (F13).
- Queue claim/release/escalate API surface and entry cleanup (F16).
- Spring `casehub:agent` (F3).
- MCP `structuredContent` and non-text content are ignored.

**Durability**
- Flow executions, `FlowExecutionRegistry`, the CloudEvent bus (CDI `fireAsync` / Spring events) and the `InboundSignalBridge` index are all in-memory. I found no recovery path for an in-flight flow or an un-consumed CREATE event in this slice.

**Missing tests for critical paths**
- A `@QuarkusTest` executing a YAML flow with `call: casehub:dispatch`, `casehub:agent` and `casehub:judgment` (would catch F2).
- Two distinct doc-less `do:` workers on one `WorkflowApplication`, and triage-modified execution through a real application (F1).
- Any Spring context test for `engine-support-spring`.
- `CaseLabelEvaluator` against a JPA repository with a concurrent engine update (F4), and out-of-order or post-terminal events (F6).
- Reconciler with unchanged labels but missing queue entries (F14).
- Flow timeout with a still-running step (F7).
- MCP stdio process death and client reuse; MCP discovery with the server down or zero tools.
- A2A responses with missing fields, or stream events wrapped in a JSON-RPC envelope.
- `InboundSignalBridge` with a definition registered after construction.
- A ReAct worker built by `ReActWorkerFunctionProvider`; existing tests construct the function with a model directly.
- The `react` and `work-cloudevent` Quarkus modules have only `application.properties` under `src/test`, with no test classes.

## 4. Checked and fine

- **ReAct termination**: `ToolUseLoop` (bytecode) bounds cycles by `maxCycles`, checks interruption each cycle, catches tool executor exceptions and feeds them back as error results, handles unknown tool names, and catches listener exceptions. Malformed tool arguments fall back to `{"raw": …}`.
- **`WorkerAgentInvoker`**: LLM failure, empty text and invalid JSON all throw `AgentException`, with a 120s default timeout, so the `casehub:agent` future completes exceptionally rather than returning null.
- **A2A timeouts**: both paths are bounded by `future.get(timeoutMs)` with `cancel(true)` on a virtual thread. The stream handle is closed by try-with-resources. Artifact count and byte limits are enforced. `messageId` is deterministic (case, worker, input hash) for idempotent redelivery.
- **`A2AClientRegistry` / `McpClientRegistry`**: thread-safe `putIfAbsent` / `computeIfAbsent`. Shutdown hooks exist in both Quarkus (`ShutdownEvent`) and Spring (`@PreDestroy`).
- **`CallableDispatchRegistry`**: a duplicate registration throws; an unknown name throws a clear error.
- **`FlowExecutionRegistry`**: concurrent maps with a synchronized step list, and the entry is removed on every exit path of `FlowWorkerFunctionHandler.execute`.
- **`CasehubDispatch`**: `whenComplete` always logs a terminal step event, and logging failures do not alter the result.
- **`ActorStateAccumulatorImpl`**: thread-safe collections; a contributor failure is isolated, including null exception messages.
- **`InMemoryCaseQueueEntryStore.claimIfPending`**: atomic for concurrent claims. `CaseQueueService` checks tenancy on every mutating call.
- **`WorkItemLifecycleCloudEventConsumer`**: null data, a missing tenancy extension, an unparseable body, an invalid `callerRef`, and non-lifecycle or unknown types are all handled without throwing.
- **`InboundWorkItemBridge`**: policy exceptions are contained, and at-most-once delivery is documented and intentional.
- **Thin wrappers**: `a2a`, `mcp`, `react`, `queue`, `actor-state`, `inbound`, `work-cloudevent` and `engine-ai` each produce their beans, and their handlers and providers are discoverable through `Instance<WorkerFunctionHandler>` / `Instance<WorkerFunctionProvider>`. The only wiring defect I found is the lazy side-effect registration in `flow` (F2).