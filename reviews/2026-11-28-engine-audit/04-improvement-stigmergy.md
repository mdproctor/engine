<!-- Finding prefix: IMPR. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

## Robustness audit — self-improvement and stigmergy slice

Read-only. IntelliJ MCP tools worked (one transient dumb-mode retry) and all Java searches went through `ide_search_text` / `ide_find_references`.

Paths below use `RC` = `/Users/mdproctor/claude/casehub/engine/runtime-core/src/main/java/io/casehub/engine/runtime` and `ENG` = `/Users/mdproctor/claude/casehub/engine`.

### 1. Coverage

**Read fully**
- `RC/stigmergy/**`: all 11 files.
- `RC/improvement/` top level, except the files listed under "Not read".
- `RC/improvement/area/`: Abstract, Safety, Performance, CognitiveMemory, Stability, Execution, Coordination, Autonomy.
- `RC/improvement/research/**`: all 4 files.
- `RC/improvement/worker/`: ImprovementOutcomeWorkerFunction, ImprovementIntegrationWorker, ImprovementRevertWorker, CITriageWorker.
- `ENG/engine-support-core/.../pheromone/PheromoneCloudEventBridge.java` and its wiring `ENG/work-cloudevent/.../PheromoneWiring.java`.
- API models: `signal/{Signal,SignalDecay,SignalConfig}`, `stigmergy/{BehavioralFingerprint,SwarmConfig,ProvisionBudget,IntegrationPolicy,RoleDomainWeights,GatePolicy}`, `improvement/{ImprovementConfig,HealthPolicy,ImprovementBudget,RollbackPolicy,ImprovementRequest}`, `ai/{WorkerAgentInvoker,AgentInvocation,JqTransformer,DeferredAgentConfig}`, `cbr/{JqFeatureExtractor,LambdaFeatureExtractor}`, `evaluator/LambdaExpressionEvaluator`.
- Outside the slice, to confirm findings: `SignalRegistry`, `ActivityTracker`, `RuleRegistry`, `StigmergyStrategy`, `DefaultGoalFormationService`, `DefaultSignalSpace`, `runtime/.../case-templates/self-improvement.yaml`, and the relevant parts of `CaseContextChangedEventHandler`, `CaseStatusChangedHandler`, `WorkerExecutionOrchestrator`, `RuntimeBeans`, `CommonBeans`.

**Skimmed**
- `cbr/CbrConfig` (constructor validation and the start of the builder only).
- `evaluation/EvaluationCriteria`, `enforcement/TurnDecision`.
- `NoOpEngineEvolutionApi` (first 70 lines).

**Not read**
- Areas: Integration, Perception, CognitiveReasoning. `CapabilityArea` implementations were not enumerated; these three were assumed to follow the same pattern.
- Workers: CoverageGap, DependencyUpdate, LintFix, Recipe.
- Registries: ConflictStrategyRegistry, DenyPatternProviderRegistry, ImprovementProposalSourceRegistry, RegressionEvaluatorRegistry.
- `CodeEvolutionStages`, `ImprovementCaseCompleted`, `SwarmEvent`.
- All `api/spi/{improvement,stigmergy}` interfaces.
- The remaining roughly 70 pure-record models under `api/model/{stigmergy,improvement,enforcement,evaluation,event,signal,ai,cbr}`, including `JQExpressionEvaluator`, `TypedMvelExpressionEvaluator`, `CaseHubEventType`, `CbrCaseTypeRegistration`.
- No test file was opened. Test names came from an IntelliJ class listing truncated at 500 of 1000+ classes.

### 2. Findings

"Latent" means the code is wrong but currently unreachable because of F1/F2; it becomes live the moment the wiring is added.

**F1 — HIGH — CONFIRMED — the self-improvement subsystem is not reachable from a running engine**
- Where: `ENG/runtime/src/main/java/io/casehub/engine/runtime/quarkus/RuntimeBeans.java:1403-1426`, `SpiDefaultBeans.java:294`, `RC/improvement/EvolutionTicker.java:79`.
- What is wrong: `RuntimeBeans.evolutionTicker` takes `Instance<ImprovementGoalFormationStrategy>`, but nothing in production produces that bean, nor `ImprovementCircuitBreaker`, `HealthScoreTracker` or `RegressionDetector`. The improvement package has no CDI annotations and no `new` call sites outside tests. The ticker is therefore always the no-arg inactive instance and `tick()` returns "evolution subsystem not available".
- Also unwired:
  - `EngineEvolutionApi` is always `NoOpEngineEvolutionApi`, so every MCP evolution tool in `rest/.../EvolutionMcpAdapter` throws `UnsupportedOperationException`.
  - `DefaultEngineEvolutionApi`, `ConductorInboxManager`, `ImprovementCoordinator`, `ReadinessValidator`, `ResearchPipelineOrchestrator`, `EvolutionBootstrap`, `CapabilityAreaBootstrap`, every `InMemory*Store`, all areas and all workers are never instantiated.
  - `ConductorInboxManager` and `ImprovementCoordinator` have package-private constructors, so `RuntimeBeans` could not build them anyway.
- Missing links even with beans added:
  - `EvolutionTimerBackstop.sweep()` has no caller or scheduler.
  - `ImprovementBudgetEnforcer.recordStart`, `ImprovementCircuitBreaker.recordImprovementInHalfOpen` and `ImprovementSignalContext.register` have no callers.
  - `RollbackRequestedEvent` has no consumer anywhere.
  - `ImprovementConfig.effectiveCaseTemplateId()` is never read and nothing loads `case-templates/self-improvement*.yaml`.
  - `EvolutionTicker` proposes via `goalFormationService.propose("improvement-system", …)`, which is rejected as "agent not found" unless such an agent is registered (nothing registers it). The result is ignored and `ProposalGenerated` is traced regardless.
- Failure scenario: a definition declares `stigmergy.improvement` with `evolutionEnabled: true`; it parses, the handler calls `evolutionTicker.tick` on every context change, and nothing ever happens, with no warning.
- Fix direction: either fail fast or warn at definition registration when `improvement` is configured and the subsystem is inactive, or add the full producer graph plus the missing links: proposal → case start → `recordStart`, a rollback consumer, a sweep scheduler.

**F2 — HIGH — CONFIRMED — swarm provisioning, role/team detection and progress tracking are never instantiated**
- Where: `RuntimeBeans.java:1367-1401`, `RC/engine/handler/CaseContextChangedEventHandler.java:1466-1535`, `RC/stigmergy/StigmergyCoordinator.java:138`.
- What is wrong: there is no producer or `new` for `RoleTracker`, `TeamDetector` or `SwarmProgressTracker` in production (Quarkus or Spring manual config). `swarmProvisioner(...)` therefore always returns the inactive no-arg instance, and the handler's `roleTrackerInstance.isPresent()` block never runs.
- Independently broken:
  - `StigmergyCoordinator.agentJoined` is only called from `SwarmProvisioner`. Declared agents from `StigmergyStrategy.initializeCase` are stored as `declaredAgentIds` but never enter `agents`. So `activeAgents()` is empty, `detectInterestConvergence` always returns early, and `transitionWorkState` from `WorkerExecutionOrchestrator` silently no-ops.
  - `RoleTracker.setSwarmProvisioner` has no caller, so the integration delay never decrements and `evaluateDeprovisioning` would skip every agent forever.
  - `recordAgentMessage`, `recordAgentTaskCompleted`, `updateAgentWorkState` and `markDirty` have no callers, so telemetry is all zeros.
  - `SwarmProgressTracker.getLastSignal` has no caller, so CONSENSUS/DEADLOCK is computed and discarded.
  - All `SwarmEvent`s and `CoordinationEvent`s are only debug-logged in the handler; `SWARM_*` event types are never written to the EventLog.
- Failure scenario: a case configures `stigmergy.swarm` with a provision budget; agents reach consensus on `swarm:need-capacity:*`; no agent is ever provisioned and no event explains why.
- Fix direction: add the three producers and wire `setSwarmProvisioner`; register declared agents via `agentJoined`/`agentActivated` in `initializeCase`; persist swarm events.

**F3 — HIGH — SUSPECTED — Spring auto-config has a hard dependency on beans that do not exist**
- Where: `ENG/runtime-spring/target/generated-sources/spring-generator/.../RuntimeAutoConfiguration.java:890-896`.
- What is wrong: the generated `evolutionTicker` `@Bean` takes `ImprovementGoalFormationStrategy`, `ImprovementCircuitBreaker`, `HealthScoreTracker` and `RegressionDetector` as plain parameters, not `ObjectProvider`. No bean of those types exists in `runtime-spring/src/main` or the generated file.
- Failure scenario: the Spring context fails with `UnsatisfiedDependencyException`, or (if something conditional intervenes) behaviour diverges from Quarkus's inactive ticker.
- Unverified: the file is under `target/` and may be stale given the concurrent build; I did not check whether a Spring boot test passes.
- Fix direction: have the generator map `Instance<T>` to `ObjectProvider<T>` for this producer, as it already does for `caseStatusChangedHandler`.

**F4 — HIGH — CONFIRMED (state loss) / SUSPECTED (double dispatch) — stigmergy coordination state is memory-only**
- Where: `ENG/common-core/.../signal/SignalRegistry.java:39`, `StigmergyCoordinator.java:60`, `ENG/planning-core/.../control/StigmergyStrategy.java:51-59`.
- What is wrong: `SignalRegistry` and `StigmergyCoordinator.cases` are plain in-memory maps (`RuleRegistry`, `ActivityTracker` likewise) with no persistence or rebuild from the EventLog.
- Failure scenario: after a restart a running stigmergy case has zero signals and `isStigmergyCase()` is false. `DefaultAgentWriteBack.depositSignal` then returns false and `perceiveSignals` returns empty until `StigmergyStrategy.select` runs again. That call takes the "not initialised" branch and returns all eligible bindings a second time.
- Unverified: whether the planning layer filters already-run bindings out of `eligible`.
- Also: `select` is check-then-act (`isStigmergyCase` then `cases.put`), so two concurrent calls both return the full list.
- Fix direction: persist signal deposits and case-initialised state (or replay from the EventLog on recovery); use `putIfAbsent` and dispatch only on the winning call.

**F5 — MEDIUM — CONFIRMED (live in Quarkus) — outcome capture trusts `_improvement.parentCaseId` from case context**
- Where: `RC/improvement/ImprovementOutcomeEventCapture.java:73-136`.
- What is wrong: for any terminal case whose meta-model name starts with `self-improvement`, `parentCaseId` is read from worker-written context and used unvalidated. The observer appends an `IMPROVEMENT_OUTCOME` EventLog row for that UUID and calls `signalRegistry.deposit(parentCaseId, "improvement:outcome:…", 1.0, 4h, …)`. `SignalRegistry` has no tenant dimension.
- Failure scenario: a case in tenant A sets `parentCaseId` to a tenant-B case UUID and injects a strength-1.0 signal into B's running case. A completed or non-existent parent gets a `signals` (and `ActivityTracker`) entry that is never evicted.
- Parsing: `(Map<String,Object>)` and `(String)` casts, `UUID.fromString` and `OutcomeStatus.valueOf(statusStr)` all throw on malformed LLM/worker output. The caller catches and logs, so the outcome is silently dropped.
- Fix direction: resolve the parent through the case repository with the event's tenancy and reject mismatches; parse defensively and map unknown status to FAILED.

**F6 — MEDIUM — CONFIRMED (live) — NaN signal strength is accepted and becomes permanent**
- Where: `ENG/api/.../model/signal/Signal.java:34`, `SignalRegistry.java:82-125`, `RC/signal/DefaultSignalSpace.java:47`.
- What is wrong: the check `strength < 0.0 || strength > 1.0` is false for NaN. After that, `Math.max(effective, NaN)` stays NaN, and `effective < threshold` is false in `perceive`, `consensusSignals` and `findNewlyExpired`.
- Failure scenario: a worker or agent deposits a confidence computed as `0/0`. The signal never expires, is always perceived, counts toward consensus, and every later reinforcement stays NaN until the case ends.
- Fix direction: reject non-finite values in the `Signal` constructor and at `deposit`.

**F7 — MEDIUM — CONFIRMED (live) — signal sources never age and decayed signals are merged, not reset**
- Where: `SignalRegistry.java:85-105, 114, 252`, `RC/stigmergy/SwarmProvisioner.java:453-458`.
- What is wrong: `Signal.expired` is never set to true anywhere (`markExpired` removes the entry instead). `deposit` treats any still-present signal as live and unions `sources`. Expiry sweeping only happens inside `CaseContextChangedEventHandler.observations` (line 1266).
- Failure scenarios:
  - Agent A deposits `swarm:need-capacity:x`; the case goes quiet and the signal decays to about zero but is not swept. Hours later agent B deposits once; sources become {A,B} and `consensusSignals(minSources=2)` reports consensus that never existed concurrently.
  - Even with sweeping, one reinforcing agent keeps every past depositor counted forever.
  - A hundred decayed, unswept signals cause new deposits to be dropped at the cap, and `DefaultSignalSpace.deposit` discards the boolean result.
  - `isProvisioningSignalReinforced` tests `!expired()`, which is always true.
- Fix direction: in `deposit`, compute effective strength and reset sources when below threshold; track per-source last-deposit time for consensus; sweep before the cap check.

**F8 — MEDIUM — CONFIRMED (live) — pheromone CloudEvents are never emitted**
- Where: `ENG/work-cloudevent/.../quarkus/PheromoneWiring.java:29-42`.
- What is wrong: `bridge` is assigned only inside the `@Produces` method, and no class injects `PheromoneCloudEventBridge`. The producer is never invoked (ArC likely removes it as unused).
- Failure scenario: every `PheromoneStateChangedEvent` hits `if (bridge != null)` and is dropped silently. There is no Spring equivalent at all.
- Fix direction: build the bridge in `@PostConstruct` or the constructor from `Event<CloudEvent>` and drop the producer indirection.

**F9 — HIGH (latent) — CONFIRMED — the self-modification deny list and repo allow-list fail open**
- Where: `RC/improvement/ImprovementGoalFormationStrategy.java:145-155, 166-185`, `CodeEvolutionDenyPatternProvider.java:73-96`, `CodeEvolutionMetadata.java:28-35`.
- What is wrong:
  - Deny and conflict checks are skipped entirely when `request.domainId() == null`.
  - `isDenied` inspects only the `target-paths` metadata; when absent, the path list is empty and nothing is denied, even if `request.target()` names `ImprovementBudgetEnforcer`.
  - The allow-list is skipped when `repo == null`.
  - `matchesGlob` escapes only `.` and `*`, so a `deniedPaths` entry containing `(`, `[` or `+` throws `PatternSyntaxException` or mis-matches.
- Failure scenario: a proposal source emits `ImprovementRequest("operational","lint-fix","RegressionDetector.java",5,Map.of(),null)` and it passes every safety filter.
- Fix direction: deny when domain, paths or repo are missing; also match patterns against `target`; build globs with `Pattern.quote` or `PathMatcher`.

**F10 — HIGH (latent) — CONFIRMED — RegressionDetector re-fires rollback every tick**
- Where: `RC/improvement/RegressionDetector.java:99-102, 131-141, 163-187`.
- What is wrong:
  - Any `current.score() < baseline.score()` (no epsilon, a single sample) calls `onMetricsDegraded`.
  - The monitor is not removed after a rollback request, so `RegressionDetectedEvent` and `RollbackRequestedEvent` are re-emitted on every tick for the whole regression window. Event-driven ticks run on every context change.
  - `checksRemaining`, `sustainedFailureCount`, `pauseCategoryOnRegression` and `requireReviewForRevert` are never read.
  - `onOutcome` reads metadata key `targetPaths`, but the codec writes `target-paths` and `ImprovementOutcomeEventCapture` passes `Map.of()`, so rollback requests always carry empty paths.
- Failure scenario: one merged improvement followed by a 0.001 health dip produces hundreds of duplicate rollback requests and `RollbackHistory` entries.
- Fix direction: remove or flag the monitor once a rollback is requested, require N consecutive degraded checks, honour the policy flags, and fix the key.

**F11 — MEDIUM (latent) — CONFIRMED — the improvement budget cannot limit anything and proposals repeat unbounded**
- Where: `RC/improvement/ImprovementBudgetEnforcer.java:47-99`, `EvolutionTicker.java:113-129`.
- What is wrong: `recordStart` is never called, so `activeImprovements` and `dailyCounts` stay empty and `maxConcurrent`/`maxPerDay` never deny. State is one global set, not per case or tenant (`check` ignores `caseId`), so one tenant's cooldown would block all tenants. The ticker has no memory of what it already proposed.
- Failure scenario: the same consensus signal yields the same proposal on every context-changed event, limited only by the 10-goal cap in `DefaultGoalFormationService` — after which the agent is at "capacity exceeded" permanently, because nothing removes goals.
- Fix direction: reserve budget atomically at proposal time, key by tenant and case, and dedup proposals by `category:target`.

**F12 — MEDIUM (latent) — CONFIRMED — the circuit breaker can get stuck and loses manual resets**
- Where: `RC/improvement/ImprovementCircuitBreaker.java:58-60, 87-97, 110-123, 173-176`, `DefaultEngineEvolutionApi.java:195-197`, `area/SafetyCapabilityArea.java:55-58`, `HealthScoreTracker.java:57`.
- What is wrong:
  - HALF_OPEN closes only when `halfOpenCount >= max`, but nothing increments it.
  - `resetCircuitBreaker(caseId)` calls the deprecated overload with a null tenancy, so `emitEventLog` skips; after a restart `restoreFromEventLog` restores OPEN.
  - `restored.putIfAbsent` is set before the restore, so a failed restore is never retried.
  - `SafetyCapabilityArea` scores `1/(1+all-time violations)` and counts `CIRCUIT_BREAKER_TRIPPED`, so each trip permanently lowers health.
  - `computeScore` returns 0.0 with no registered or non-ABSENT areas, which opens the breaker immediately.
- Fix direction: increment on outcome, pass tenancy through the API, window the violation count, and treat "no data" as neutral.

**F13 — MEDIUM (latent) — CONFIRMED — approval gates do not gate**
- Where: `RC/improvement/ResearchPipelineOrchestrator.java:86-111, 143-145`, `ConductorInboxManager.java:69-91`, `worker/ImprovementIntegrationWorker.java:31`, `self-improvement.yaml:72-77`.
- What is wrong:
  - Only `RESEARCH_SCOPE` is evaluated; hypothesis-approval, implementation-plan and pr-review are declared `gateCheckpoint=true` but never checked.
  - `resolve()` only rewrites the inbox entry; nothing resumes the pipeline (`executeFromScope` has no caller).
  - `resolve()` accepts already-resolved entries and a `PENDING` outcome.
  - `buildContext` passes an all-null `EscalationContext`, so category rules, watch patterns and confidence can never escalate.
  - `gateTimeoutMinutes` and `timeoutMinutes` are never enforced.
  - In the template, `integrate` is guarded only by `reviewOutcome == 'approved'` in the working context, which any worker can write. `ImprovementBudget.requireReview` is never read and `verifyReviewGate` has no caller.
- Fix direction: persist checkpoints and resume on resolve; make resolve a compare-and-set from PENDING; enforce the review gate inside the integrate worker from EventLog evidence.

**F14 — MEDIUM (latent) — CONFIRMED — only successes are recorded and unknown status defaults to MERGED**
- Where: `self-improvement.yaml:17, 79-83`, `RC/improvement/worker/ImprovementOutcomeWorkerFunction.java:37-47`.
- What is wrong: `record-outcome` fires only after `integrate`, so rejected or failed runs never write `_improvement` and the observer skips them. Both the YAML (`.status // "MERGED"`) and the Java function map anything other than "rejected" (including null) to MERGED.
- Failure scenario: failures and rejections never reach the category tracker, the outcome store or `recordCompletion`, so suppression and failure-rate filtering never engage and concurrency slots would leak.
- Fix direction: record the outcome on every terminal path and default unknown status to FAILED.

**F15 — MEDIUM (latent) — CONFIRMED — category suppression is permanent**
- Where: `RC/improvement/ImprovementCategoryTracker.java:54-68, 85-86`.
- What is wrong: `failureCount` resets only on MERGED, which cannot happen while suppressed. `rejectionCount` never resets. There is no time decay and state is lost on restart.
- Fix direction: time-window the counters or add a probation retry.

**F16 — MEDIUM — CONFIRMED — per-case state is never evicted, and stores ignore tenancy**
- Live today:
  - `DefaultAgentWriteBack.observationLocks` holds one lock per `case:agent` forever.
  - `writeObservation` appends to an ever-growing list with an O(n) copy per write and no stigmergy-case guard (`RC/stigmergy/DefaultAgentWriteBack.java:63-75`).
  - Late deposits re-create `SignalRegistry` and `ActivityTracker` entries after eviction; `ActivityTracker.getState` creates on read.
- Latent: `HealthScoreTracker.history` (1000 snapshots per case), `TickTraceBuffer`, the four circuit-breaker maps, `RegressionDetector.monitors`, `RollbackHistory`, `ImprovementCategoryTracker.states`, `ReadinessValidator.cachedLevels`, `ImprovementOutcomeStore` (unbounded lists) and `RoleTracker.originalCentroids` have no `evictByCase` hook in `CaseStatusChangedHandler`.
- Tenancy: every `InMemory*Store` and `InMemoryConductorInboxRepository` accepts `tenancyId` and ignores it. `ImprovementOutcomeStore.failureRate` is global across tenants. There is no durable implementation of any of these SPIs.
- Fix direction: add a single improvement-eviction hook, key stores by `(tenancyId, caseId)`, and add JPA implementations before enabling.

**F17 — MEDIUM — CONFIRMED (live) — LLM output is parsed without defensive handling**
- Where: `ENG/api/.../model/ai/WorkerAgentInvoker.java:120-141`, `AgentInvocation.java:37-40`.
- What is wrong:
  - `MAPPER.readTree(responseText)` runs on raw text, so a ```` ```json ```` fence or leading prose becomes a hard `AgentException`, with the full response embedded in the message and logs.
  - A JSON array or scalar makes `convertValue(…, MAP_TYPE)` throw `IllegalArgumentException`, which escapes the `AgentException` contract.
  - A whitespace-only response passes `isEmpty()` and yields a `MissingNode`/null output.
  - Exceptions from `plannedActionExtractor` are unwrapped.
  - A stream that ends without `InvocationComplete` is treated as success with partial text.
- Fix direction: strip fences and extract the first JSON object, require an object node, wrap all post-processing in `AgentException`, and treat a missing completion as an error.

**F18 — MEDIUM (latent) — CONFIRMED — swarm provisioning failure and cleanup paths**
- Where: `RC/stigmergy/SwarmProvisioner.java:291-359, 404-406, 645-648`.
- What is wrong:
  - Only `ProvisioningException` is caught. Any other exception from `provision` or `advisor.advise` aborts the rest of `convergenceDetection`, so the budget-exhaustion and convergence checks are skipped for that cycle (caught and logged at handler line 310).
  - `agentDeparted` runs before `terminate`; a throwing `terminate` leaves the worker running and untracked.
  - `evictByCase` drops state without terminating provisioned workers.
  - Provisioning requests `workerProvisioner.getCapabilities()` (everything) and creates no binding, so the new agent can never be dispatched to.
- Fix direction: terminate on evict, catch broadly per agent, and provision for the capability named in the consensus signal.

**F19 — LOW — mixed**
- CONFIRMED: `HealthScoreTracker` and `InMemoryArtifactManifestStore` keep an `ArrayDeque`/`ArrayList` inside a `ConcurrentHashMap` without synchronisation; a REST read (`getEvolutionState` → `delta`) concurrent with a tick's `refresh` can throw `ConcurrentModificationException`.
- CONFIRMED: `DefaultSummarizationProvider` reports `rollbackCount` as the count of ABANDONED outcomes and ignores `scope.areaId`.
- SUSPECTED: `ImprovementOutcomeRecorder` appends EventLog rows without `timestamp` or `streamType`, while the summarizer drops null-timestamp rows. I did not check whether repositories default the timestamp.
- SUSPECTED, outside my slice: `CaseStatusChangedHandler` closes the `MutableCaseContext` (line 241) before `fireOutcomeObservers` reads `getCaseContext().layer(WORKING)` (line 283).

**F20 — LOW — CONFIRMED — `DefaultAgentWriteBack.writeContext` throws `UnsupportedOperationException`**
- Where: `RC/stigmergy/DefaultAgentWriteBack.java:78-81`.
- What is wrong: it is the registered default bean for a public SPI and its message references casehubio/agency#361.

### 3. Gaps

- **Config parsed but never read:** `ImprovementConfig.{caseTemplateId, researchMethodology, gatePolicy, escalationPolicy}`, `ImprovementBudget.requireReview`, `RollbackPolicy.{requireReviewForRevert, pauseCategoryOnRegression, sustainedFailureCount}`, `GatePolicy.gateTimeoutMinutes`, `SwarmConfig.roleDetectionWindow` (hard-coded 20 in `RoleTracker:103`), `IntegrationPolicy.selfDetermination`.
- **Stubs:**
  - `DefaultResearchSearcher` returns `List.of()`, so the pipeline always yields zero hypotheses.
  - `CognitiveMemoryCapabilityArea` is a placeholder.
  - `ImprovementCbrProjector` is produced with no store, so it only logs.
  - The introspection workers build descriptors and execute nothing.
  - `ImprovementGoalFormationStrategy.propose()` returns null.
- **Coordination storm:** detected and posted to a channel, but nothing throttles.
- **Test gaps:**
  - Every improvement and stigmergy test found (about 80 in the truncated listing) is a hand-wired unit test in `runtime-core`. `SelfImprovementIntegrationTest`, `ContinuousEvolutionIntegrationTest` and `SwarmIntegrationTest` live there too and so cannot boot CDI, which is why F1/F2 go unnoticed.
  - No `@QuarkusTest` or Spring test asserts an active ticker or provisioner.
  - By symbol search, nothing covers: NaN or stale-source deposits, restart of a stigmergy case, a rollback request firing once only, deny-list behaviour with missing metadata, gate resolve-then-resume, or `PheromoneWiring` emitting an event.

### 4. Checked and fine

- **Per-case concurrency:** `RoleTracker`, `TeamDetector` and `SwarmProgressTracker` are only mutated from `convergenceDetection`, which runs under `evaluationSerializer.submit(caseId, …)`. I did not open `evaluationSerializer`; if it does not serialise per case, the unsynchronised `ArrayDeque` and `cycleCount++` become real races. Cross-thread reads go through volatile fields, a synchronized accumulator or concurrent sets.
- **`SwarmProvisioner` re-entrancy:** `tryLock` per case.
- **Null activity state:** `ActivityTracker.getState` never returns null, so `evaluateDeprovisioning` and `DefaultMetricsSpace` have no NPE.
- **Division by zero:** guarded in `SignalDecay` (sub-millisecond half-life yields 0, not NaN), `cosineSimilarity`, `RoleDomainWeights.normalized`, the `jaccard` and average helpers, `computeExplorationPace`, `computeConsensusScore`, `failureRate`, and the summarizer rates.
- **Other `Signal` validation:** negative or greater-than-1 strength and non-positive half-life are rejected; the throw inside `compute` leaves the map unchanged.
- **Runaway swarm growth:** bounded by `maxSwarmSize`, `maxProvisions`, `maxConcurrent`, a 5-cycle cooldown and the dispatch budget.
- **`CaseOutcomeObserver` exceptions:** isolated per observer in `CaseStatusChangedHandler:303-313`.
- **Small pieces:** `TickTraceBuffer` is bounded (100) and synchronized; `JqTransformer`'s shared scope is read-only after construction; `EvolutionTimerBackstop` unregisters on terminal state; `NoOpEngineEvolutionApi` fails loudly rather than silently.