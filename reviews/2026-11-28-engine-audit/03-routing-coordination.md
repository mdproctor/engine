<!-- Finding prefix: ROUT. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Routing / selection / coordination / convergence / observation — robustness review

**Tooling note:** IntelliJ MCP was briefly in dumb mode, then worked for all navigation. Nothing was edited, built or run. Every finding is from reading code, not from execution.

## 1. Coverage

**Read fully**
- `runtime/.../routing/`: `EngineStrategyResolver`, `ResolutionIngestionService`, `RetrievalFeedbackObserver`, `SelectionFeedbackRecorder`
- `eidos-routing`: `EngineAwareAgentSelector`, `EidosRoutingBeans`, `pom.xml`
- `api/spi/routing`: `ComposableAgentRoutingStrategy`, `RoutingSignalAssembler`, `AgentRoutingStrategy`, `RoutingResult`, `AgentRoutingContext`, `HumanTaskCandidates`, `JqCandidateSetStrategy`
- `runtime-core/.../routing/`: `AgentCandidateFactory`, the four signal providers (Workload, Experience, Goal, Personality), `CbrRetrievalService`, `CbrCacheEvictionHandler`, `SelectionContextStore`, `ExactMatchStrategy`, `SubsumptionMatchStrategy`, `ExpressionSetStrategy`, `ConstraintHumanTaskRoutingStrategy`, `CbrHumanTaskRoutingStrategy`, the NoOp human-task and implementation strategies, `FirstSupportedRoutingStrategy`, `GoalFormationEvaluator`, `GoalRevisionEvaluator`, `DefaultGoalFormationService`, `DefaultGoalRemovalService`, `GoalAbandonmentEvaluator`, `UuidCorrelationResolver`
- `engine-support-core/.../ai/routing/`: `SemanticSignalProvider`, `EmbeddingCache`
- Convergence: `ConvergenceDetector`, `OutputConvergenceMonitor`, `BudgetEnforcer`, `ActivityTracker`, `CaseActivityState`, `SlidingWindowCounter`, `ConvergenceThresholdConfig`, `BudgetConfig`
- Observation: `ObservationRegistry`, `ContextHistoryBuffer`, `RuleRegistry`, `LocalRuleEvaluator`, `DefaultNeighborSpace`, `TemporalSequenceObserver`
- Coordination: `InMemoryMultiSwarmRegistry`, `AllConvergedEvaluator`, `NoOpCoordinationDriver`
- `JudgmentNodeExecutor`, `BindingExecutorResolver`

**Read out of slice to confirm findings**
- `CaseContextChangedEventHandler`: routing, judgment, observation, local-rule and convergence sections only
- `DefaultWorkOrchestrator.doSubmit`, `AgentRoutingEscalationHandler`, `AgentWorkerFunctionHandler` (capability path), `SpiDefaultBeans`, `RuntimeBeans` lines 1034–1226, `NoOpAgentSelector`, `NoOpWorkerProvisioner`, `TrustSignalProvider`, `InboundSignalBridge.processMapping`
- Sibling eidos checkout: `SimpleAgentSelector` (header), `EidosCoreProducer`

**Partially read**
- `GoalOutcomeRecorder`, `BehavioralComplianceRecorder`, `LlmGoalRevisionStrategy`, `ChainedActionRiskClassifier`, `ExperienceAnalyser` (lines 40–170)

**Not read**
- `AgentGoalCompletionMarker`, `PersonalitySignalRecorder`, `LlmGoalFormationStrategy`, `NoOpWorkloadDataProvider`
- `CorrelationObserver`, `SignalStrengthObserver`, `ThresholdObserver`, `DefaultInterestSpace`, `DefaultRuleSpace`
- `CentralisedTopologyProvider`, `NoOpAgentCapabilityGuard`, `NoOpAgentWorkStateNotifier`
- `SyntheticAgentTaskWorker`, the judgment exception classes, `CbrCacheEvictionEventBusAdapter`, `LangChain4jAgentEmbeddingProvider`, `AgentEmbeddingProvider`
- All of `api/spi/{mesh,judgment,recovery,event,enforcement,evaluation,improvement,stigmergy,observation,coordination}` and the top-level `api/spi` files other than `ChainedActionRiskClassifier`
- `api/model/{coordination,routing}`
- Remaining `api/spi/routing` records: `TrustRoutingPolicy*`, `RoutingPromptAssembler`, `RetrievedExperience`, `StaticSetStrategy` and the plain DTOs
- `EngineAwareAgentSelectorTest`

## 2. Findings

All handler line numbers refer to `/Users/mdproctor/claude/casehub/engine/runtime-core/src/main/java/io/casehub/engine/runtime/engine/handler/CaseContextChangedEventHandler.java` unless another file is named.

### R-01 — HIGH — CONFIRMED — Any exception in the routing path is swallowed and the binding is never dispatched
- **Where:** handler lines 294–312 (catch-all), 674–676 (lazy strategy resolve), 680 (`s.single()`), 775–778 (unknown worker); `AgentCandidateFactory.java:62-64`.
- **What:** `evaluateAndDispatch` wraps rules, goals, observations, local rules and convergence in one `catch (Exception) { LOG.errorf }`. The `agentRouting`, `candidateMatching` and `humanTaskRouting` ids are resolved only at dispatch time; no reference to `getAgentRouting()` or `getCandidateMatching()` exists at definition registration. `EngineStrategyResolver.resolve` throws `IllegalArgumentException` on an unknown id. A throwing `CapabilityHealth.probe`, a multi-assignment result or an unknown `executorId` end the same way.
- **Scenario:** A definition sets `candidateMatching: subsumption` (the id `SubsumptionMatchStrategy` advertises but which is never registered, see R-06). The first dispatch throws, one error line is logged, no outcome event is emitted, and goals and convergence are skipped for that cycle. The case stays RUNNING forever.
- **Fix:** Validate strategy ids when the definition is registered. Catch per binding and convert a routing failure into `WorkerOutcomeResolvedEvent(EXHAUSTED)` or a fault. Do not let a rules failure skip goal and convergence evaluation.

### R-02 — HIGH — CONFIRMED — `RoutingResult.Escalated` is a dead end
- **Where:** handler lines 726 and 847–863; `AgentRoutingEscalationHandler.java:36-58`.
- **What:** Escalation dispatches `AgentRoutingEscalationEvent`. The handler posts a QUERY to the oversight channel, or, when no oversight channel exists, logs "escalation absorbed … PlanItem remains ESCALATED. engine#383 tracks response handling". No code consumes a human answer, re-routes, times out or faults the binding. The default `NoOpCaseChannelProvider` is expected to take the "absorbed" branch; I did not open it.
- **Scenario:** The ledger module is present with `bootstrapEscalationRequired` and a new deployment has no trust history. `TrustSignalProvider` emits `Escalate(NO_QUALIFIED_AGENT)` for every candidate, so the first capability binding of every case escalates and the case hangs.
- **Fix:** Give escalation a terminal path: a timeout that leads to EXHAUSTED or a fault, plus a resume API that re-dispatches with a human-chosen worker.

### R-03 — HIGH — CONFIRMED — Human-task routing `Escalated` is logged, then the task goes to the unfiltered candidates
- **Where:** handler lines 968–985; `ConstraintHumanTaskRoutingStrategy.java:66-75`; `HumanTaskCandidates.java:35-46`.
- **What:** Two defects compound.
  - On `HumanTaskRoutingResult.Escalated` the handler only warns, then schedules the judgment with the original groups and users. An Exclude constraint that removes every candidate is therefore ignored.
  - The handler builds candidates with `HumanTaskCandidates.of(groups, users)`, so `groupMembership` is always empty. Group-based Exclude and Prefer never affect users, and a group-only assignment has an empty `allUsers()`. Whenever any constraint is configured, the strategy returns `Escalated("all candidates excluded…")` before it gets to remove excluded groups.
- **Scenario:** A conflict-of-interest constraint excludes the only candidate user. Routing escalates and the task is still offered to that user.
- **Fix:** Treat `Escalated` as non-dispatch (escalate or fault). Resolve group membership, or make the strategy operate on groups when membership is unknown.

### R-04 — HIGH — CONFIRMED — Convergence can only be detected while the case is still receiving events
- **Where:** `ConvergenceDetector.java:31-69`; sole call site at handler line 1580; lines 280–281 record an evaluation cycle and a context mutation on every call.
- **What:** `evaluate()` needs two calls at least `stabilityWindow` apart (default 30s) with all rates under threshold. It is only invoked from a context-changed event. There is no timer or backstop in this path. I did not open `StigmergyCoordinator`, which may have its own.
- **Scenario:** A swarm case goes quiet. The first quiet evaluation sets `firstQuietCycle`; no later event arrives, so `evaluate` is never called again and `_converged` never fires. Convergence is only reachable with a slow trickle of events (under 6 per minute, at least 30s apart).
- **Fix:** Schedule a one-shot timer at `firstQuietCycle + stabilityWindow` (durable, per case) that re-evaluates.

### R-05 — HIGH — CONFIRMED — `maxDispatches` budget is never enforced
- **Where:** `ActivityTracker.java:37`; handler lines 1556–1561.
- **What:** `recordDispatch` has no production caller; a search of every `*/src/main` for `recordDispatch` found only its definitions. `totalDispatches()` is always 0 and `dispatchRate` is always 0.
- **Scenario:** `budget.maxDispatches: 50` is set as a runaway guard and the case dispatches without bound. Convergence also treats the dispatch dimension as permanently quiet.
- **Fix:** Call `recordDispatch` in `scheduleWorker` or at `WorkerScheduleEvent`.
- **Related:** Counters are in-memory per JVM, so budgets reset on restart and are per-node in a cluster. The budget check runs after `rules()` has already dispatched for that cycle. The FAULTED `CaseStatusChanged` is re-dispatched on every later event with no latch.

### R-06 — HIGH — CONFIRMED — `UuidCorrelationResolver` and `SubsumptionMatchStrategy` are never registered as beans
- **Where:** `/Users/mdproctor/claude/casehub/engine/runtime-core/src/main/java/io/casehub/engine/runtime/routing/UuidCorrelationResolver.java`, `SubsumptionMatchStrategy.java` in the same directory; consumer at `/Users/mdproctor/claude/casehub/engine/engine-support-core/src/main/java/io/casehub/engine/inbound/InboundSignalBridge.java:139-142`.
- **What:** Neither class is instantiated anywhere in `*/src/main` (Quarkus or Spring), and neither has CDI annotations. `InboundSignalBridge` resolves `CaseCorrelationResolver` through the strategy resolver, so with no consumer-supplied resolver it throws for a null id ("No default strategy") or for `"uuid"`. The per-mapping catch logs a warning and skips.
- **Scenario:** Every inbound connector message is dropped at WARN in a default deployment. `candidateMatching: subsumption` fails as in R-01.
- **Fix:** Produce both beans, making the UUID resolver the default. Add a `@QuarkusTest` that resolves every built-in strategy id.

### R-07 — HIGH — part CONFIRMED, part SUSPECTED — `EngineStrategyResolver` default selection is wrong under either ArC behaviour
- **Where:** `/Users/mdproctor/claude/casehub/engine/runtime/src/main/java/io/casehub/engine/runtime/routing/EngineStrategyResolver.java:36-42, 59-84, 157-175`.
- **CONFIRMED:**
  - The Javadoc says the class exists because `@Any Instance<NamedStrategy>` "may not discover all beans" and that it uses `@All List`. The constructor uses `@Any Instance<…>` for every type.
  - `registerEntry` makes a `@DefaultBean` strategy overwrite an already-registered non-default strategy as the type's default (line 172). A non-default never replaces a `@DefaultBean` (`putIfAbsent`). A consumer's plain bean therefore never becomes the default for `resolve(type, null)`.
  - `DefaultWorkOrchestrator` injects `AgentRoutingStrategy` directly, where CDI gives the consumer bean. The two dispatch paths can use different strategies.
  - With several non-default beans and no `@DefaultBean`, the default is whichever iterates first.
- **SUSPECTED (ArC runtime not checked):** I recall ArC's `Instance` resolution dropping `@DefaultBean`s when a non-default bean of the type exists, and narrowing to the highest-priority alternatives. If so, `NoOpHumanTaskRoutingStrategy` (id `"default"`) is not registered at all, because `ConstraintHumanTaskRoutingStrategy` and `CbrHumanTaskRoutingStrategy` are plain beans. The human-task default would then be one of those two, order-dependent. Likewise `"composable"` would vanish once the agency module adds its strategies.
- **Verify:** Read the startup log line "EngineStrategyResolver discovered N strategies, defaults: […]".
- **Latent:** A class implementing two of the listed strategy interfaces is registered twice and trips the "Duplicate strategy id" check against itself at startup.
- **Fix:** Use `@All List<…>` or `BeanManager.getBeans`. Define precedence explicitly as consumer non-default over `@DefaultBean`, and fail on ambiguity. Add a `@QuarkusTest` asserting ids and defaults.

### R-08 — HIGH — CONFIRMED — Per-case `routingSignalWeights` and `cognitiveDemand` never reach routing
- **Where:** handler lines 664–672; `DefaultWorkOrchestrator.java:166-174`; `EngineAwareAgentSelector.java:127-130`.
- **What:** All three construct `AgentRoutingContext(…, null, null)`. `CaseDefinition.getRoutingSignalWeights()` has no reader in main code.
- **Scenario:** A YAML definition sets `routingSignalWeights: {trust: 0.9, workload: 0.1}`. Routing still blends equally. `PersonalitySignalProvider` always returns null because `demand == null`.
- **Fix:** Pass `definition.getRoutingSignalWeights()` and the binding's cognitive demand.
- **Once wired, two latent bugs in `ComposableAgentRoutingStrategy` become live:**
  - A weights map that omits a provider also disables that provider's Exclude and Escalate signals (lines 60–64).
  - All-zero weights give `0/0 = NaN`, and `Double.compareTo` ranks NaN highest.

### R-09 — MEDIUM/HIGH — CONFIRMED in source, deployment-dependent — `AgentSelector` bean wiring is fragile in every combination
- **Where:** `/Users/mdproctor/claude/casehub/engine/runtime-core/src/main/java/io/casehub/engine/runtime/worker/NoOpAgentSelector.java:26`; `/Users/mdproctor/claude/casehub/engine/eidos-routing/src/main/java/io/casehub/eidos/routing/quarkus/EidosRoutingBeans.java:32-34`; `/Users/mdproctor/claude/casehub/engine/eidos-routing/pom.xml`.
- **What:**
  - `NoOpAgentSelector` is `@DefaultBean`. Eidos docs say `SimpleAgentSelector` is also `@DefaultBean`, which is the #1364 ambiguity. The sibling eidos checkout has it as plain `@ApplicationScoped`, so the outcome depends on the resolved jar version.
  - The `EidosRoutingBeans` producer is plain `@ApplicationScoped`, although eidos docs describe it as `@Alternative @Priority(1)`. With eidos-runtime and eidos-routing both present it is ambiguous against a plain `SimpleAgentSelector`.
  - `eidos-routing/pom.xml` declares no jandex plugin (the root pom has it only under `pluginManagement`) and the module has no `beans.xml`. As a dependency jar its producer is not discovered unless the consumer adds `quarkus.index-dependency`, so the engine-aware selector silently never activates. The only test is Mockito-based.
- **Sibling of the same bug class:** `NoOpAgentSelector` silently picks `candidates.get(0)` with a fabricated trust score of 1.0.
- **Fix:** Make the bridge `@Alternative @Priority`, add jandex to the module, and add a `@QuarkusTest` asserting which selector resolves.

### R-10 — MEDIUM — CONFIRMED — Local rules see empty `changedKeys` whenever the case also has observers
- **Where:** handler lines 1287–1288 and 1377–1378; `ContextHistoryBuffer.java:40-41`.
- **What:** `computeChangedKeys` stores the snapshot as "last" as a side effect. `observations()` calls it, then `localRules()` calls it again in the same cycle with the same content, so the diff is empty. With zero observers, `observations()` returns early and rules get a real diff.
- **Scenario:** A rule predicate tests `changedKeys.contains("x")`. It never fires once any observer is registered on the case.
- **Fix:** Compute the diff once per cycle and pass it to both.

### R-11 — MEDIUM — mechanism CONFIRMED, absence of a downstream guard SUSPECTED — Rule `WriteContext` can sustain an event loop
- **Where:** handler lines 1440–1451.
- **What:** Any non-empty batch of rule writes dispatches a new `CaseContextChangedEvent`, with no check that a value actually changed. `maxActionsPerCycle` bounds one cycle only.
- **Scenario:** A rule "signal X > 0.5 → write flag=true" re-fires every cycle while the signal holds. The loop is bounded only by `maxEvaluationCycles`, if configured.
- **Fix:** Dispatch only when a write changed a value; add a per-case re-entrancy cap.

### R-12 — MEDIUM — CONFIRMED — Lost updates on agent goals
- **Where:** `GoalRevisionEvaluator.java:175-262`; `DefaultGoalFormationService.java:58-112`; `DefaultGoalRemovalService.java:52-73`.
- **What:** All three do `findById` → modify → `register` with no shared lock or version. Revision holds its own lock across an LLM call (up to 120s), then writes a descriptor built from its stale read.
- **Scenario:** Goal formation registers a new goal during a revision's LLM call. The revision's `register` erases it. The GOAL_FORMED audit entry remains, but the goal is gone.
- **Fix:** One per-agent lock shared by all three, or re-read and merge immediately before `register`, or optimistic versioning in `AgentRegistry`.
- **Related:**
  - The prompt offers `REPRIORITIZE` but `applyRevisions` ignores it.
  - LLM `ABANDON`/`COMPLETE` are applied with no approval gate, unlike formation's `autoApprove`.
  - The formation cooldown is consumed before the attempt, so a failure burns it.

### R-13 — MEDIUM — CONFIRMED — Composable scoring rewards missing data
- **Where:** `/Users/mdproctor/claude/casehub/engine/api/src/main/java/io/casehub/api/spi/routing/ComposableAgentRoutingStrategy.java:60-98`.
- **What:** A provider with no signal for a candidate is dropped from that candidate's normalisation instead of being imputed as neutral.
- **Scenario:** Two idle workers. A has an experience success rate of 0.9, giving (0.9 + 1.0) / 2 = 0.95. B has no history, giving 1.0. The unproven worker always wins.
- **Fix:** Impute 0.5 for abstaining providers, or normalise over the full weight set.

### R-14 — MEDIUM — CONFIRMED mismatch, impact SUSPECTED — The health probe is called with the wrong argument, and the two paths disagree on Overloaded
- **Where:** `AgentCandidateFactory.java:60,77,99`; `EngineAwareAgentSelector.java:121`.
- **What:**
  - `ProbeContext.of(String taskDomain)` is passed the case UUID. Domain-keyed checks (`Excluded.domain()`, epistemic domains) cannot match.
  - `Overloaded` is mapped to `DEGRADED` and stays routable in the engine path, but is dropped in the selector path.
  - No built-in provider reads `AgentCandidate.health()`. I checked the four engine providers plus Semantic and Trust; the remaining agency providers were not read.
- **Consequence:** Degraded, overloaded, epistemically weak and violating workers are not demoted at all by default.
- **Fix:** Pass the real task domain, unify the mapping, and add a health signal provider.

### R-15 — MEDIUM — CONFIRMED — `DefaultWorkOrchestrator` routes differently from the binding path
- **Where:** `/Users/mdproctor/claude/casehub/engine/runtime/src/main/java/io/casehub/engine/runtime/orchestration/DefaultWorkOrchestrator.java:96,154-175`.
- **What:** It uses the injected `AgentRoutingStrategy`, ignores `definition.getAgentRouting()`, does not apply the `_diagnostics.excludedAgents` filter, and does not attempt provisioning when unresolvable.
- **Scenario:** A worker excluded after repeated failures on the binding path is still selected for `submit()`.
- **Fix:** Extract one routing service used by both paths.

### R-16 — MEDIUM — CONFIRMED mechanism — Parallel bindings in one cycle herd onto one worker and collide in `SelectionContextStore`
- **Where:** handler lines 399–425 (concurrent `publishByTarget`); `AgentCandidateFactory.java:113`; `SelectionContextStore.java:26-36`; removal only at `WorkflowExecutionCompletedHandler.java:366`.
- **What:**
  - Load is read before any of the concurrent dispatches is counted, so every binding picks the same least-loaded worker.
  - The store key is `caseId:workerName`, so two bindings on one worker overwrite each other's selection context.
  - There is no evict-by-case, so entries for work that never reaches the completion handler leak. SUSPECTED: I did not trace failure and timeout paths.
- **Fix:** Key by binding or dispatch id, evict on case termination, and route parallel bindings sequentially or reserve load.

### R-17 — MEDIUM — SUSPECTED — Goal abandonment can permanently blackhole an agent
- **Where:** `GoalSignalProvider.java:61-64`; `GoalAbandonmentEvaluator.java:36-55`; `GoalOutcomeRecorder.java:41-48`.
- **What:** Once every goal reaches the failure threshold (default 5; Declined and Expired count as failure), the agent gets a hard `Exclude` on every routing. Counts are only cleared or decayed by `GoalRevisionEvaluator`, which is config-gated.
- **Unverified:** Whether the deployed `GoalSignalStore` decays on its own.
- **Also:** `outcomeCounts` is queried once per goal per candidate per routing.
- **Fix:** Demote the score rather than exclude, or add time-based recovery; fetch counts once per candidate.

### R-18 — LOW/MEDIUM — CONFIRMED — Convergence arithmetic edge cases
- **Where:** `SlidingWindowCounter.java:49`; `ConvergenceThresholdConfig.java:38-51`.
- **What:**
  - `count / window.toSeconds()` divides by zero for a sub-second `rateWindow`, which validation accepts. The result is NaN or Infinity, so the case is never quiet.
  - A threshold of 0 is accepted, but the test is `rate < 0`, so it never converges.
  - The measurable rate saturates at `capacity / window`. A small `maxWindowEntries` makes a busy case look quiet and converge falsely.
- **Fix:** Validate window ≥ 1s (or use millis), threshold > 0, and capacity ≥ threshold × window.

### R-19 — LOW — CONFIRMED — `EmbeddingCache` locking
- **Where:** `/Users/mdproctor/claude/casehub/engine/engine-support-core/src/main/java/io/casehub/engine/ai/routing/EmbeddingCache.java:52-70`.
- **What:** `invalidateAll()` synchronises on `this`, while `getOrCompute` synchronises on `cache`, an access-ordered `LinkedHashMap`. The race is latent because `invalidateAll` has no caller in main. With `maxSize = 0`, `putIfAbsent` followed by `get` returns null, which then NPEs in cosine similarity.

### R-20 — LOW — CONFIRMED — Smaller items
- `/Users/mdproctor/claude/casehub/engine/runtime/src/main/java/io/casehub/engine/runtime/routing/ResolutionIngestionService.java:92-104`: `supersedeAll` then `store` with no transaction. A store failure leaves the guide superseded and absent.
- `EngineAwareAgentSelector.java:66-70,172-177`: when every candidate is unhealthy it returns `NoneQualified` without trying org escalation. Otherwise it escalates "from" the arbitrary first candidate. It throws `IllegalStateException` on multi-assignment or an unknown `executorId`.
- `CbrCacheEvictionHandler.java:30`: `CaseStatus.valueOf(event.newStatus())` throws on an unknown status string.

## 3. Gaps

**Stubs and dead code**
- `OutputConvergenceMonitor` has zero production references and `getOutputConvergenceConfig()` is never read. YAML `outputConvergenceConfig` is parsed and ignored.
- `RetrievalFeedbackObserver` and `SelectionFeedbackRecorder` are empty stubs (TODO #1081). The CBR feedback loop is not closed.
- `LocalRuleEvaluator` evaluates `RuleCondition.ExpressionCondition` as "not yet wired → false", logged at debug. Expression-based rules never fire.
- `TemporalSequenceObserver.SequenceStep.valuePredicate` is never evaluated. Steps match on key change alone.
- `AllConvergedEvaluator` is not instantiated in main. I found no explicit construction of `InMemoryMultiSwarmRegistry` either, but did not run a class-reference search. `NoOpCoordinationDriver.aggregate` always returns `Failed("no coordinator configured")`.
- Routing escalation response handling is absent (engine#383, see R-02).

**Missing tests**
- No CDI-level test that `EngineStrategyResolver` resolves each built-in id and default.
- No test of the swallowed-exception path (R-01).
- No test of human-task `Escalated` handling or group-only constraints (R-03).
- No test that a quiesced case converges (R-04).
- No test that `maxDispatches` faults a case (R-05).
- No test of `InboundSignalBridge` with the default resolver wiring (R-06).
- No Quarkus wiring test for `EidosRoutingBeans` (R-09).
- No test of local rules with observers present (R-10).

## 4. Checked and fine

- **Per-case mutable state** in `ContextHistoryBuffer` (unsynchronised `addLast`) and `ConvergenceDetector` (non-volatile fields) is only reached through `evaluationSerializer.submit(caseId, …)`. This is safe provided that serializer is truly per-case serial, which I did not verify.
- **`ObservationRegistry` and `RuleRegistry`:** list access is consistently synchronised; cap checks are atomic.
- **`RoutingSignalAssembler`:** a throwing or null provider is skipped and scores are clamped. A provider outage degrades routing instead of breaking it.
- **`CbrRetrievalService`:** every retrieval path fails soft to empty. The cache is bounded at 1000 and evicted on terminal status in both the Quarkus and Spring adapters. The ensemble analyser has a timeout.
- **`NoOpWorkerProvisioner`:** it throws `ProvisioningException`, so a no-candidate or unresolvable result does end in `EXHAUSTED` rather than a silent drop. This holds only for `ProvisioningException`; other exception types fall into R-01.
- **`JudgmentNodeExecutor`:** per-cycle timeout, `finally` cleanup, and rejection of concurrent execution for the same binding are all present. A late `enqueue` is dropped harmlessly.
- **`SlidingWindowCounter`:** ring-buffer indexing and synchronisation are correct.
- **`ComposableAgentRoutingStrategy`:** stateless and thread-safe; ties resolve to the first candidate deterministically.
- **`InMemoryMultiSwarmRegistry`:** thread-safe.