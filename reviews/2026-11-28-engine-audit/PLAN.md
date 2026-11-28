# casehub-engine robustness audit — triage and plan

Date: 2026-11-28. Baseline: `main` @ `e750dd014`.

## How this was produced

- Eleven parallel reviewers each read one slice of the main sources (~130k lines) and reported defects with file and line. Their raw reports are the numbered files beside this one. Finding IDs below are `<PREFIX>-<id from that report>`:

| Prefix | Report | Slice |
|---|---|---|
| LIFE | `01-lifecycle-handlers.md` | case state machine, engine handlers, startup recovery |
| EXEC | `02-worker-execution-runtime.md` | worker execution, context, schedulers, Quarkus wiring |
| ROUT | `03-routing-coordination.md` | routing, selection, convergence, observation |
| IMPR | `04-improvement-stigmergy.md` | self-improvement, stigmergy, signals |
| CORE | `05-common-core.md` | event dispatch, executor, JQ, channels, SPIs |
| DSL | `06-api-model-dsl.md` | API model, YAML converter, schema, codegen |
| PLAN | `07-planning.md` | plan items, compounds, adaptation, sub-cases, GOAP, DAG |
| PERS | `08-persistence-schedulers-ledger.md` | repositories, data stores, Quartz, db-scheduler, ledger |
| INTG | `09-integration-support.md` | flow, A2A, MCP, ReAct, queue, inbound, CloudEvents |
| SURF | `10-rest-workadapter-resilience.md` | REST, GraphQL, work-adapter, watchdog, resilience, yaml-cbr |
| SPRG | `11-annotations-spring-build.md` | annotations, generator, Spring variant, examples, build |

- **Evidence level.** The reviews are static reading; no reviewer ran code. Each finding is labelled CONFIRMED (path traced) or SUSPECTED in its report. I re-read the code for these and they hold: LIFE-F1, PERS-F1 (our side; the db-scheduler `schedule()` behaviour rests on the reviewer's reading of the 16.11.0 sources), INTG-F1 (same caveat for the SDK cache key), INTG-F2, SURF-F1, SURF-F3, SURF-F13/SPRG-F3, EXEC-R5-15, and the context-less `fromEntity` behind LIFE-F10/EXEC-R5-05/SURF-F2. Everything else is as reported. **Every work item below therefore starts with a failing test that reproduces the defect**; a finding that cannot be reproduced is closed as invalid rather than "fixed".
- **Not covered.** Each report lists what it did not read. Largest unread areas: most test sources, `api/spi` interfaces outside routing, ~70 pure records under `api/model`, `SchemaPostProcessor` (1.7k lines, outline only), seven generator `module/*` classes, some small NoOp classes. Sibling repos (work, ledger, qhorus, eidos, platform) were not reviewed.

## Baseline (what runs today)

1. `mvn install` on main **fails** at `casehub-engine-api`: enforcer `DependencyConvergence` on `org.jspecify:jspecify` 1.0.0 (pinned in `api/pom.xml`) vs 1.0.1 (via `casehub-platform-agent-api` → `langchain4j-core:1.19.0`). CI has been red since 2026-11-26, so nothing has been published since (SPRG-F11).
2. With the enforcer skipped, `engine-support-core` fails one test: `CasehubAgentDispatchTest.dispatch_missingAgentId_throws`. `CasehubAgentDispatch.dispatch` throws `IllegalArgumentException` synchronously; the test expects a failed future. Code from `0b6930b3a`.
3. Full-suite result with both made non-fatal: see "Baseline test run" at the end of this file.

## The five root causes

About 200 findings reduce to five structural causes. Fixing the cause closes most of the list; fixing findings one at a time would not.

**A. Handler failures are logged, not handled.** Most engine handlers wrap their body in `catch (Exception) { LOG.error }`. Events are at-most-once on an in-memory bus. Any exception after a worker finishes leaves the case RUNNING forever with no fault, no retry and no signal to waiters. (LIFE-F2, F3, F6; CORE-F1, F3; ROUT-R-01; EXEC-R5-06; PLAN-07)

**B. Per-case work is not serialised, and state transitions are unguarded.** Only binding evaluation goes through `CaseEvaluationSerializer`. Completions, status changes, milestones, gates, timeouts and label evaluation run concurrently against one shared mutable `CaseInstance`. Non-terminal `setState` can overwrite a terminal state; late or duplicate worker results are applied to finished cases; timed-out workers are never cancelled. (LIFE-F7, F8, F19; CORE-F9; EXEC-R5-08, R5-18; SURF-F1; INTG-F4, F6)

**C. There is no single way to load a case.** At least four code paths build a `CaseInstance` from the repository, each restoring a different subset (none restores `PropagationContext`; the cross-tenant path restores no context at all), and several cache the partial result permanently. Lookups in gate/judgment handlers and the public API are cache-only. In-memory repositories return the live object, so no test sees any of it. Consequence: after a restart under JPA, workers NPE, human decisions are discarded, and context snapshots are stale. (LIFE-F9, F10, F11, F13; EXEC-R5-01, R5-02, R5-03, R5-05, R5-11; SURF-F2; PERS-F2, F4; PLAN-11)

**D. Definitions are not validated when they load.** Unknown YAML keys are ignored, the schema is advisory, reference validators exist but are never called, strategy ids and most expressions are only resolved at first use, and several declared properties are parsed and dropped. Typos become cases that hang. (DSL-F-01 to F-12; ROUT-R-01, R-06; LIFE-F1, F17; PLAN-07, PLAN-17; SPRG-F9, F10)

**E. Built-but-unwired subsystems.** Several features have models, YAML, unit tests and docs but no production wiring: self-improvement, swarm provisioning, scoped worker sessions, worker-facing stigmergy spaces, DAG execution, yaml-cbr, poison-pill quarantine, YAML ReAct, flow `casehub:*` callables on Quarkus, annotated `@Case` registration, and most of the Spring variant. They are tested only by hand-wired unit tests, so the gap is invisible. (IMPR-F1, F2; CORE-F11, F13; EXEC-R5-09; PLAN-20; SURF-F11, F19; INTG-F2, F5; SPRG-F1, F2, F4, F7)

## Why the tests did not catch this

1. **In-memory repositories hand back live objects.** A field that is never persisted, or an instance that is never rehydrated, still "works". Making `InMemoryCaseInstanceRepository` (and the plan-item and queue stores) return detached copies would turn the existing 1,700+ runtime tests into detectors for cause C at near-zero cost. This is the single highest-leverage change in the plan.
2. **Hand-wired unit tests for wiring-dependent features.** Nothing boots CDI and asserts that a dispatcher, strategy id, or subsystem is actually reachable.
3. **Test doubles that ignore arguments** (`TestCaseHubRuntime.query` ignores the path, hiding SURF-F3).
4. **No restart test** against JPA, and no failure-injection test for handlers.
5. **Examples are structure-only**: none starts a case (SPRG-F14).

## Plan

Ordered by what a user hits first. Each phase is an epic; each numbered item is one issue. Scale/complexity are estimates.

### Phase 0 — Green main (do first; unblocks everything, including publishing)

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 0.1 | Fix jspecify convergence. Preferred: manage `org.jspecify:jspecify` in `casehub-parent` `dependencyManagement`, drop the version in `api/pom.xml`. Stop-gap: pin in engine root `dependencyManagement`. | SPRG-F11 | XS | Low |
| 0.2 | Decide the `casehub:agent` error contract (recommend: argument validation returns a failed future, so all dispatchers share one error channel) and fix code or test. | baseline #2, INTG-F17 | XS | Low |
| 0.3 | Nothing further: the full run shows no other failures. | baseline #3 | — | — |
| 0.4 | Correct CLAUDE.md drift: Quarkus and `version.io.casehub` values, ledger V2001, Flyway statement. | SPRG-F20, PERS gaps | XS | Low |

### Phase 1 — Test harness that makes the rest provable

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 1.1 | In-memory repositories and stores return detached copies (case instance, plan item, queue entry, sub-case group). Expect a wave of newly failing tests; that wave is the worklist for Phase 3. | cause C | M | Med |
| 1.2 | `EngineRestartHarness`: JPA-backed `@QuarkusTest` support that runs a case, clears every in-memory registry/cache (simulated restart), and resumes. | cause C | M | Med |
| 1.3 | Failure-injection helpers: a repository/dispatcher decorator that throws on the Nth call, for handler failure-path tests. | cause A | S | Med |
| 1.4 | Wiring smoke test (`@QuarkusTest`): every built-in strategy id resolves, every `casehub:*` callable is registered, every bootstrap registrar ran, no ambiguous/unsatisfied default beans. | cause E; ROUT-R-06, R-07, R-09; INTG-F2; #1364 | S | Low |
| 1.5 | One REST test class against the real `CaseHubRuntimeImpl`. | SURF-F3 | S | Low |

### Phase 2 — A case must never hang silently (single node, no restart)

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 2.1 | **Handler failure policy.** Replace catch-and-log with: release trackers, then fault the case with the cause (or retry where the step is idempotent). Covers worker-completion, case-start, worker-schedule, goal-reached, status-changed cleanup, retry-path failures, null retry policy. Evaluate goals independently of rule dispatch. | LIFE-F2, F3, F6, F12(b); CORE-F3; ROUT-R-01; EXEC-R5-06, R5-13; CORE-F14, F16 | L | High |
| 2.2 | **Per-case serialisation and a guarded state machine.** Route every per-case mutation (completion, status change, milestone, gate, signal apply, timeout) through the per-case serialiser. One compare-and-set transition on `CaseInstance` that validates the expected old state and refuses to leave a terminal state. `CaseTimeoutEnforcer` dispatches only; it does not mutate. | LIFE-F7, F8, F19, F22; CORE-F9; SURF-F1, F14; EXEC-R5-18, R5-19; ROUT-R-16 | L | High |
| 2.3 | **Execution attempt identity and cancellation.** Each dispatch carries an attempt id; completions for superseded attempts or terminal cases are dropped; timeouts cancel the running work; add `cancel` to `WorkerExecutionManager` and call it on terminal transitions; cancel worker/retry scheduler jobs at case end. | EXEC-R5-08; LIFE-F8; PERS-F13; INTG-F7; SURF-F10 | L | High |
| 2.4 | Predicate completion: evaluate `doneWhen` in the evaluation cycle and complete the case. | LIFE-F1 | S | Low |
| 2.5 | Failure outcomes without planning: completion handler re-evaluates on REROUTE and faults/escalates on EXHAUSTED itself; idempotency key released by a terminal non-success outcome; scope the retry budget per dispatch. | LIFE-F4, F5; CORE-F8; EXEC-R5-07 | M | High |
| 2.6 | Settlement, quiescence and pending-work accounting balanced on every exit path; `signal()` surfaces rejection; `PendingWorkRegistry` futures complete on failure/skip/timeout; one correlation key computed once. | LIFE-F20; EXEC-R5-04 | M | Med |
| 2.7 | db-scheduler retry: fresh instance id per attempt (retries are currently dropped); align cron cancel/exists/replace semantics with Quartz; add a real-`Scheduler` contract test shared by both backends. | PERS-F1, F14, F15, F21 | M | Med |
| 2.8 | Flow: unique workflow definition per worker and per triage variant (doc-less `do:` workers currently share one cached definition); eager registration of `casehub:dispatch/judgment/agent`; null guards and load-time validation of call names, `agentId`, JQ. | INTG-F1, F2, F17, F18, F19 | M | Med |
| 2.9 | Planning — compound completion: drive Primitive children from the bound PlanItem (or drop them), so decomposed/adapted compounds can complete or fault; fix MOfN/FirstWins counting; one `terminateCompound` that cascades. | PLAN-01, 12, 13 | M | High |
| 2.10 | Planning — one `PlanItemTransitionService` for every status change (CAS, state event, compound evaluation, CONTEXT_CHANGED); adaptation runs after compound evaluation in its own try/catch. | PLAN-02, 07, 18, 21 | L | High |
| 2.11 | Planning — replanning safety: atomic `replaceCompound` under a per-case plan lock, preserve status, obsolete in-flight items explicitly; resolve revised steps to real bindings; fix `promoteToCompound` lookup; dispatch budget applied before the CAS. | PLAN-06, 08, 09, 10, 17 | L | High |
| 2.12 | Sub-cases: a faulted/cancelled child fails the parent step instead of completing it; write SUBCASE_STARTED before starting the child; load parent on cache miss. | PLAN-05, 14 | M | Med |
| 2.13 | Signal/goal loops and semantics: no re-publish when a signal or rule write changes nothing; dedupe GOAL_REACHED; rule writes go to the live context; compute `changedKeys` once per cycle; per-binding try/catch around lambda/JQ/MVEL evaluation with JQ errors surfaced. | LIFE-F15, F16, F17, F18; ROUT-R-10, R-11; CORE-F7 | M | Med |
| 2.14 | Compensation: source compensable items from the store, not the evicted plan model; make compensating items reach RUNNING; end-to-end test. | PLAN-03 | M | High |

### Phase 3 — Survive a restart (JPA)

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 3.1 | **One `CaseInstanceLoader`.** `computeIfAbsent`-style, fully rehydrating (context, propagation context, pending gate, labels, types, headers, version). All handlers, bridges, the reactor's `requireInstance`, work-adapter, DLQ replay and `unfault` use it. Nothing else may put into the cache. One shared entity↔model mapper for all four JPA repositories. | LIFE-F10, F11; EXEC-R5-01, R5-05, R5-11; SURF-F2; PERS-F2, F6, F18, F19 | L | High |
| 3.2 | Persist and restore `PropagationContext`; derive child budgets from the persisted deadline. | EXEC-R5-01; DSL-F-13; SURF-F14 | S | Med |
| 3.3 | Context durability: refresh the snapshot in the same transaction as every context-mutating event append, or replay events newer than the snapshot. Persist binding `contextWrite` and `_diagnostics`. | LIFE-F9; PERS-F4 | M | High |
| 3.4 | Startup recovery: definitions registered before schedulers/recovery start; STARTED-without-outcome executions recovered per side-effect classification; kick an evaluation for every non-terminal case; filter by case state; bounded query; timeout that actually bounds. | LIFE-F13; EXEC-R5-02, R5-03; CORE-F6 | L | High |
| 3.5 | Plan model durability: hydrate inside `getOrCreate`; persist/replay compound structure and the completion index; `PlanItemEntity` keeps type, parent compound, semantics; restorer rebuilds judgment targets. | PLAN-11; PERS-F9; SURF-F7 | L | High |
| 3.6 | Work-adapter reliability: periodic reconciliation of DELEGATED items and pending gates (not startup-only); cancel open WorkItems on terminal transition; ignore completions for terminal cases; route quorum gate group events; set tenancy on human-task create; bounded create retries then fault. | SURF-F4, F5, F6, F8; INTG-F10, F15 | L | High |
| 3.7 | Eviction: `CaseInstanceCache.remove`, serializer/lock/tracker/store eviction on terminal; snapshot and plan-version stores evicted by case end, not idle TTL. | LIFE-F14; CORE-F4, F10; IMPR-F16; ROUT-R-16; PLAN-21 | M | Med |
| 3.8 | Queue labels: narrow `updateLabels` write instead of full-instance update; evaluate against freshly loaded state; ignore post-terminal events; reconciler forwards view events and isolates failures; entry cleanup on terminal. | INTG-F4, F6, F14, F16 | M | Med |
| 3.9 | Durable scheduler defaults: db-scheduler datasource configurable (currently hard-coded in-memory H2); Quartz clustered setting documented/guarded. | PERS-F15 | S | Med |
| 3.10 | `DataStoreCaseInstanceRepository`: append the event, refresh the snapshot, map every field. | PERS-F3 | M | Med |

### Phase 4 — Definitions fail at load, not at run

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 4.1 | One `CaseDefinitionValidator` in `api`, invoked from `Builder.build()`, the YAML converter and registration: referential integrity (`requires`, `compensatedBy`, goals in completion, capabilities, compounds, channels), uniqueness, strategy ids, every reachable expression compiled, schedule targets supported, `mOfN` bounds. Route the YAML converter through the builder. | DSL-F-01, F-04, F-05, F-08, F-12; ROUT-R-01; PLAN-12, 17; EXEC-R5-17 | L | Med |
| 4.2 | Unknown YAML keys are errors: drop `ignoreUnknown` from generated records; `RecordEmitter` emits `@JsonProperty`/alias when a field is renamed (fixes `defaultQuorum`). A test loads every shipped example and asserts each declared property reaches the model. | DSL-F-02, F-03, F-15, F-17 | M | Med |
| 4.3 | Parsed-but-dropped properties: for each row of DSL-F-06 and DSL-F-10, wire it or delete it from schema and mappings. Includes `routingSignalWeights` and `defaultQuorum`. | DSL-F-06, F-07, F-10; ROUT-R-08 | M | Med |
| 4.4 | YAML/Java parity: `agentTask`, `ruleConfig`, `stigmergyConfig` in YAML; schema catches up with converter; consistent expression-language handling; builder-vs-YAML equivalence test. | DSL-F-09, F-11, F-14, F-16 | L | Med |
| 4.5 | Bootstrap failures fail startup (configurable strict mode, default strict): YAML registration, annotation recorder, `AgentTaskBindingResolver`. | DSL-F-18; SPRG-F10; INTG-F18 | S | Low |
| 4.6 | Annotations: register `@Case` definitions with the engine; fix worker invocation shapes (`WorkerScope`, primitives, scalar/Map returns); wire or reject every dropped attribute; annotated-vs-DSL equivalence test; examples start a case. | SPRG-F7, F8, F9, F14, F19 | L | Med |

### Phase 5 — Security and tenancy

Kept deliberately brief here; details are in the reports. Recommend tracking these privately rather than as public issues until fixed.

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 5.1 | JQ: allow-listed builtins (no `env`), evaluation time and output bounds. Related to open #942 (MVEL). | CORE-F5 | S | Med |
| 5.2 | Actor-state endpoint requires authentication and tenant scoping. | INTG-F8 | S | Low |
| 5.3 | Validate ownership before acting on inbound correlation ids and worker-written case ids (Qhorus bridge, CloudEvent consumer, improvement outcome capture). | EXEC-R5-05; INTG-F15; IMPR-F5 | M | Med |
| 5.4 | Tenant predicates on every JPA write path; DLQ tenancy; in-memory stores honour tenancy so tests can catch violations; RLS table coverage and shared definitions. | PERS-F7, F8; SURF-F15, F18 | M | Med |
| 5.5 | Spring YAML mapper must not become the default `ObjectMapper`. | SPRG-F12 | S | Low |
| 5.6 | ACL: filter actually discovers `@AclCheck` on generated resources; gallery adapter checks; consistent definition resource ids; worker credential delivery/revocation. | SURF-F18; EXEC-R5-10 | M | Med |

### Phase 6 — External surfaces

| # | Item | Findings | Scale | Cx |
|---|---|---|---|---|
| 6.1 | REST: context/goals/overview endpoints work against the real runtime; pagination (offset, totals, `hasMore`, latest-N ordering); error mapping (client errors → 4xx, internal `IllegalStateException` not → 409). | SURF-F3, F16, F17; PERS-F20 | M | Low |
| 6.2 | Watchdog: single owner for alert handling; ESCALATE reaches a human; RETRY/CANCEL act on the real execution. | SURF-F9, F10; EXEC-R5-16 | M | Med |
| 6.3 | DLQ: replay lineage and attempt counts survive re-exhaustion; un-replayable entries discarded; atomic claim; JPA store off the event loop. | SURF-F12, F15 | M | Med |
| 6.4 | Ledger: per-case sequence without races, event-time ordering, retry/outbox on capture failure, real transaction boundaries (producer-returned POJOs are not intercepted). | PERS-F5, F16 | M | High |
| 6.5 | Routing: escalation has a terminal path and a resume API; human-task `Escalated` is not dispatched; `maxDispatches` enforced; convergence has a timer backstop; resolver default precedence; composable scoring does not reward missing data; health probe gets the task domain; one routing service for both dispatch paths. | ROUT-R-02 to R-05, R-07, R-09, R-12 to R-15, R-17, R-18; #1364 | L | High |
| 6.6 | A2A/MCP: tolerant response parsing against the target spec version, permanent vs transient error split, connect timeouts, cancel on timeout, client eviction, lazy/tolerant MCP discovery, env passthrough, execution policy on discovered workers. | INTG-F11, F12, F13 | M | Med |
| 6.7 | LLM output parsing hardened (fences, non-object JSON, missing completion) in `WorkerAgentInvoker` and decomposition. | IMPR-F17; PLAN-21 | S | Low |
| 6.8 | Signals: reject non-finite strength; decayed signals reset rather than merge; sweep before cap. | IMPR-F6, F7 | S | Low |
| 6.9 | Data stores: SQLite typed filter operators and typed binding; in-memory SQLite connection lifetime. Siblings of #1348/#1349. | PERS-F11, F12 | S | Low |

### Phase 7 — Decisions: wire it or remove it

Each of these is built but unreachable. Carrying them costs review and maintenance effort and misleads users whose YAML parses cleanly and then does nothing. For each: either finish the wiring with an integration test, or remove it (models, schema, docs) and keep an issue for later. Until decided, **definition load should reject configuration for an inactive subsystem** (small, do now under 4.1).

| Subsystem | Findings | Recommendation |
|---|---|---|
| Self-improvement / evolution (ticker, breaker, budget, rollback, gates, MCP evolution tools) | IMPR-F1, F9 to F15 | **Defer and gate off.** Largest surface (~5k lines), self-modifying, and its safety checks fail open (IMPR-F9, F13). Not safe to switch on without a dedicated design pass. |
| Swarm provisioning, role/team detection | IMPR-F2, F18 | Defer with self-improvement; shares the gaps. |
| Stigmergy core (signals, coordinator) persistence | IMPR-F4; CORE-F18 | **Wire.** It is live today and loses state on restart. |
| Worker-facing stigmergy spaces (`scope.signals()` etc.) | EXEC-R5-09 | **Wire.** One call-site change plus a test. |
| Scoped worker sessions / channel scope cleanup | CORE-F11, F12, F13; EXEC-R5-14 | Decide; half-live (locks leak today). If kept, needs durability. |
| DAG execution (`DagDriver`, contingencies) | PLAN-20 | Remove or wire; dependencies and contingencies are computed then discarded. |
| Poison-pill quarantine | SURF-F11 | Wire with corrected scoping (tenant + definition + worker), deferring rather than faulting. |
| yaml-cbr (step-file dispatcher, selector, recorder) | SURF-F19, F20 | Decide; module is not published. |
| YAML `react:` workers | INTG-F5 | Wire (resolve the model) or reject at load. |
| Pheromone CloudEvents | IMPR-F8 | Wire; small. |
| Output convergence monitor, CBR feedback recorders, expression rule conditions | ROUT gaps | Wire or reject at load. |
| `unfault` | EXEC-R5-11 | Expose via admin API after 3.1, or remove. |

### Phase 8 — Spring variant

As wired today a Spring Boot app cannot start a case: the runtime, registries, worker executor and recovery service exist only in the Quarkus module; generated config demands beans nobody provides; event adapters are not registered; async and scheduling are not enabled; `resilience-spring` registers a class name that does not exist; dispatch is synchronous where Quarkus is asynchronous. The one integration test excludes every engine configuration. (SPRG-F1 to F6, F13, F17; CORE-F2; PLAN-04; INTG-F3, F20; PERS-F6, F17; SURF-F13)

**Recommendation: mark the Spring modules experimental and stop publishing them until one test starts and completes a case on Spring.** Then do the parity work as its own epic after Phases 2–3, because those phases move behaviour into `*-core`, which is exactly what Spring needs. Doing Spring parity first would mean porting code that is about to change.

The alternative, fixing Spring in parallel now, is right only if there is a Spring consumer waiting; I have no evidence of one.

## Sequencing

```
Phase 0 ──► Phase 1 ──► Phase 2 ──► Phase 3 ──► Phase 6
                 │          │
                 │          └──► Phase 4 (independent of 3; can run alongside)
                 └──► Phase 5 (5.1, 5.2, 5.5 are small and independent: do early)
Phase 7 decisions: needed before 4.1 lands its "inactive subsystem" rejections
Phase 8: after 2 and 3
```

2.1, 2.2 and 2.3 are the architectural core and should be designed together (one brainstorm/spec), because the per-case serialiser, the failure policy and attempt identity constrain each other. An outbox-style durable event log (CORE-F1) is the fuller answer to at-most-once dispatch; I recommend **not** taking that on in Phase 2. Per-case serialisation plus fault-on-failure plus restart recovery (3.4) gets to "no silent hangs" without a new persistence mechanism; revisit the outbox once that is in.

## Open decisions

1. **Spring** — experimental + defer (recommended), or fix now.
2. **Dormant subsystems** — accept the per-row recommendations in Phase 7, or override.
3. **Security findings** — the repo is public. Recommended: private tracking (GitHub security advisories or a private repo) for Phase 5, public issues for everything else.
4. **Issue creation** — one epic per phase with a child issue per numbered item (about 60 issues). Recommended, but not created yet.

## Baseline test run

`mvn install -fae -Denforcer.skip=true -Dmaven.test.failure.ignore=true`, 2026-11-28, 12m59s, all modules built.

- 6,302 tests run, 1 failure, 0 errors, 4 skipped.
- The single failure is `CasehubAgentDispatchTest.dispatch_missingAgentId_throws` (item 0.2).
- So item 0.3 is empty: once 0.1 and 0.2 land, main is green.

A green suite alongside this many findings is itself the point of Phase 1: the suite does not exercise restart, JPA rehydration, handler failure, or production wiring.
