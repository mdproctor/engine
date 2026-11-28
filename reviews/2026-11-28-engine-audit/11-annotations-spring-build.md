<!-- Finding prefix: SPRG. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Reviewer report — annotations, generator, Spring variant, examples, build health

The Spring variant cannot run a case as wired, annotated `@Case` definitions are never registered with the engine, and main has been red since 26 Nov. Nothing was run or edited; every Spring finding is from reading code, including spring-generator output already in `target/`.

IntelliJ MCP tools worked and were used for navigation. Bean and observer inventories came from two read-only scripts in the scratchpad (`r11/parity.py`, `r11/unsat.py`).

## 1. Coverage

**Read fully**
- `annotations/deployment`: `EngineAnnotationsProcessor`, `AnnotationValidationStep`.
- `annotations/runtime`: `CaseDefinitionRecorder`, `AnnotationWorkerFunction`, `WorkerScopeProducer`, `GoalConditionParser`, and the annotation definitions for Worker, Bind, Customize, Judgment, SubCase, Compound, Case, Requires, Capability, Completion.
- `runtime-spring`: `RuntimeManualConfig`, generated `RuntimeAutoConfiguration` (897 lines), `SpringEventDispatcher`, both broadcasters.
- `persistence-spring-jpa`: `PersistenceAutoConfiguration`, `DisplacementTest`. `common-spring`: `CommonManualConfig`. `resilience-spring`: `ResilienceManualConfig`, generated `ResilienceAutoConfiguration`.
- `spring-integration-test`: all three files. All `AutoConfiguration.imports` files.
- `generator`: `CaseHubSchemaGenerator`, `GenerateSchema`, `SchemaDriftTest`.
- `testing`: `TestWorkerProvisioner`, `WorkResultSubmitter`, `TestCaseInstanceRepository`.
- Root `pom.xml`, `publish.yml`, `retest.yml`, `rebase.yml`, the installed `casehub-parent` pom (key sections).
- `examples/**`: all main classes and tests, read by a sub-agent. It read 5 of 24 poms in full and 2 of 6 `application.properties`.

**Skimmed**
- `SchemaPostProcessor` (1709 lines, method outline only), generated `PlanningAutoConfiguration` and `CommonAutoConfiguration`, 3 of about 35 Spring adapters, all module poms (by script).

**Not read**
- `PlanningManualConfig`, `EngineSupportAutoConfiguration`, `EngineSupportAdapters`, `EngineExceptionHandler`, `SpringCaseScopeExtractor`, ledger-spring classes other than `TrustRoutingPreferenceRegistrarSpringAdapter`, generated REST/GraphQL controllers.
- The seven generator `module/*` classes and the generator tests other than `SchemaDriftTest`.
- Annotation deployment tests other than `EngineAnnotationsProcessorTest`; the remaining annotation descriptors and annotation definitions.
- `doc-freshness.yml`, `generate-api-docs.yml`, the 15 files under `examples/yaml`.

## 2. Findings

**F1 — CRITICAL — CONFIRMED — Spring has no implementation of the engine's core beans**
- Where: `runtime-spring/pom.xml` (`casehub-engine` is `provided` scope); `RuntimeManualConfig.java:305`; generated `RuntimeAutoConfiguration`.
- `CaseHubRuntime`, `CaseDefinitionRegistry`, `ExpressionEngineRegistry`, `WorkerExecutor` and `WorkerExecutionRecoveryService` are each implemented only in the Quarkus-only `runtime` module. `CaseRecoveryStateRegistry` is a class-level `@ApplicationScoped` bean in runtime-core that the generator ignores. No Spring config supplies any of them.
- `CaseDefinitionRegistry` alone is a hard constructor dependency of 32 Spring beans.
- Scenario: a Spring Boot app adds `casehub-engine-runtime-spring` and fails at startup with `UnsatisfiedDependencyException`. With excludes it boots but has no way to start a case.
- Fix: move these implementations into `*-core` (they use `@Inject`, `Instance` and `StartupEvent`, so they need constructor refactoring), or hand-write Spring equivalents. Teach the generator to cover class-level beans.
- Unverified: `StrategyResolver`, `JobScheduler`, `LedgerTraceIdProvider`, `CurrentPrincipal` may be supplied by platform Spring modules.

**F2 — CRITICAL — CONFIRMED — generated config turns optional dependencies into hard ones**
- Where: `RuntimeAutoConfiguration.java:891` (`evolutionTicker`), `:725` (`improvementOutcomeEventCapture`); `RuntimeManualConfig.java:362` (`swarmProvisioner`). Compare `runtime/.../quarkus/RuntimeBeans.java:1367-1426`, `:1025`.
- The Quarkus producers take `Instance<>` and return a no-op variant when unresolvable, or build collaborators inline. The Spring versions demand `ImprovementGoalFormationStrategy`, `ImprovementCircuitBreaker`, `HealthScoreTracker`, `RegressionDetector`, `ImprovementOutcomeRecorder`, `ImprovementSignalProjector`, `ImprovementCbrProjector`, `ImprovementBudgetEnforcer`, `RoleTracker`, `TeamDetector` and `SwarmProgressTracker` as beans. No Spring config provides any of them.
- Scenario: the failure cascades through `evolutionTimerBackstop` into `caseStatusChangedHandler` and `caseContextChangedEventHandler`.
- The plugin's `verify-drift` goal passed in CI while main was green, so it does not catch this.
- Fix: generate `ObjectProvider` plus the same fallback, or hand-write these beans.
- For the runtime owner: `RoleTracker`, `TeamDetector` and `ImprovementGoalFormationStrategy` are never instantiated in production code in this repo, so on Quarkus `SwarmProvisioner` and `EvolutionTicker` are always the no-op variants.

**F3 — HIGH — CONFIRMED — resilience-spring registers a class that does not exist**
- Where: `resilience-spring/src/main/resources/META-INF/spring/...AutoConfiguration.imports`.
- It lists `io.casehub.resilience.spring.ResilienceManualConfig`; the class is `io.casehub.engine.resilience.spring.ResilienceManualConfig`.
- Scenario: either Boot fails on the missing class (my expectation, not run), or `ResilienceManualConfig` never loads. In the second case `ResilienceAutoConfiguration.deadLetterQueue` and `poisonPillWorkerExecutionGuard` fail for lack of `DeadLetterEntryStore` and `PoisonPillDetector`.
- `spring-integration-test/src/test/resources/application.properties` excludes the same wrong name, which hides the problem.
- Fix: correct the FQCN in both files and add a test that loads the module without excludes.

**F4 — HIGH — CONFIRMED — Spring event adapters are never registered; async and scheduling are never enabled**
- Where: `runtime-spring/.../adapter/*` (22 files), both broadcasters, `planning-spring/*SpringAdapter` (10), `resilience-spring/*SpringAdapter` (3).
- They are `@Component` classes, but only `ledger-spring/LedgerManualConfig` has a `@ComponentScan`. Nothing imports the rest, so they exist only if the application happens to scan `io.casehub.engine.*`.
- No `@EnableAsync` or `@EnableScheduling` exists in the engine Spring modules or in the `casehub-platform-spring` jar.
- Scenario: events from `SpringEventDispatcher` have no listener, so nothing schedules workers. Even when scanned, `CaseTimeoutScheduledSpringAdapter` and `DeadLetterAutoReplayScheduledSpringAdapter` never fire and `@Async` listeners run inline.
- Fix: `@Import` the adapters from the auto-configurations and enable async and scheduling there.

**F5 — HIGH — mechanism CONFIRMED, impact SUSPECTED — Spring dispatch is synchronous where Quarkus is asynchronous**
- Where: `SpringEventDispatcher.java:29`; `WorkerScheduleSpringAdapter`, `CaseContextChangedSpringAdapter`, `WorkflowExecutionCompletedSpringAdapter` and others have no `@Async`.
- Quarkus publishes on the Vert.x event bus and each consumer runs on its own virtual thread. Spring calls `publishEvent` inline, and generated `fireAsync` call sites become `publisher.publishEvent`.
- Scenario: context-changed → worker-schedule → execution-completed → context-changed runs as nested calls on one stack, inside whatever lock or transaction the publisher holds. I expect re-entrancy against `CaseEvaluationSerializer`, deep recursion on long cases, and a listener exception propagating into the publisher.
- Fix: dispatch through an executor-backed multicaster or have the dispatcher submit to the virtual-thread executor.

**F6 — HIGH — CONFIRMED — the Spring tests prove almost nothing about the engine**
- `SpringBootCompositionTest` excludes `RuntimeManualConfig`, `RuntimeAutoConfiguration`, both Planning configs, both Resilience configs, `EngineSupportAutoConfiguration`, `EngineSupportAdapters`, `LedgerAutoConfiguration`, `LedgerManualConfig` and `CommonAutoConfiguration`.
- What it proves: four common beans and four JPA repositories exist, `/actuator/health` returns UP, and an `ObjectMapper` is injectable. It never constructs a runtime bean or starts a case.
- The two runtime-spring tests cover only the broadcasters. `DisplacementTest` asserts that classes are non-null and checks `@Bean` return types by reflection.
- planning-spring, resilience-spring, ledger-spring, common-spring and engine-support-spring have no tests.

**F7 — HIGH — CONFIRMED — annotated `@Case` definitions are never registered with the engine**
- Where: `EngineAnnotationsProcessor.java:119-125`; `runtime/.../DefaultCaseDefinitionRegistry.java:84,113`.
- The processor emits one unqualified synthetic `CaseDefinition` bean per `@Case`. The registry only auto-registers `Instance<CaseHub>`. No production code in the repo injects `Instance<CaseDefinition>` or `List<CaseDefinition>`.
- Scenario: starting an annotated case by name fails as unknown unless the application registers it manually. With two `@Case` types, `@Inject CaseDefinition` is ambiguous.
- No test starts an annotated case.
- Fix: have the registry consume `Instance<CaseDefinition>`, or have the recorder register definitions at startup.

**F8 — HIGH — CONFIRMED — annotated worker invocation fails for common method shapes**
- Where: `AnnotationWorkerFunction.java:53-70`; `CaseDefinitionRecorder.java:110-122`; `EngineAnnotationsProcessor.java:468,483-486`.
- A `WorkerScope` parameter is dropped from the descriptor, so `getMethod` throws `NoSuchMethodException`.
- A primitive parameter fails in `loadClass("int")`.
- A `String`, number, boolean or `List` return fails in `convertValue(result, Map.class)`.
- A worker with no mapped parameters gets `noFunction()`, so its default body never runs.
- A `Map` return is written under the key `"map"`. Seventeen example workers in six modules return `Map`, so their output would not land on the keys their bindings and goals read (downstream effect SUSPECTED).
- Failures are reported with `e.getMessage()`, which is null for `InvocationTargetException`.
- Fix: carry the full parameter list, handle primitives, wrap scalars under the effect key, and reject unsupported shapes at build time.

**F9 — HIGH — CONFIRMED — annotation attributes are accepted and silently dropped**
- `@Judgment(candidateGroups, candidateUsers)` reach the descriptor but the recorder never sets them (`CaseDefinitionRecorder.java:399-404`). The human task has no candidates.
- `@Worker(timeoutMs, maxRetries, capabilities)`, `@Bind(capability, listenLayer)`, `@Capability(description)` and `@Customize("binding")` are never read. `@Bind(event=…)` alone fails validation as "no trigger".
- On `@SubCase` and `@Judgment` methods only the first `@Bind`'s `contextChange` and `when` are used (`EngineAnnotationsProcessor.java:288-301,322-335`). A `cron` or `scopeActivated` trigger becomes `contextChange "true"`.
- `@Compound.workers` is not validated against workers or binding names.
- `DriftProtectionTest` only asserts that the attributes exist.
- Fix: wire each attribute or fail the build when it is set.

**F10 — HIGH — CONFIRMED — recorder failures only log a warning**
- Where: `CaseDefinitionRecorder.java:102-109, 236-238, 265-271, 315-317, 347-349`.
- A throwing `@Completion`, `@Customize` or `@Cost` method, or a missing `AgentProvider` for `@SystemPrompt`, produces a WARN and the definition is built without that piece.
- Scenario: a `@Completion` method throws at startup and the case has no completion. The sub-agent traced `GoalReachedEventHandler.java:110-112` returning early on a null completion, so such a case would not reach a terminal status that way.
- Fix: fail startup.

**F11 — HIGH — CONFIRMED — main has been red since 2026-11-26 18:20Z**
- Where: `api/pom.xml:58-62` is the only place `org.jspecify:jspecify:1.0.0` is pinned. Nothing manages jspecify in the root pom or in `casehub-parent`.
- `casehub-parent` now sets `langchain4j.version` 1.19.0, which brings jspecify 1.0.1 through `casehub-platform-agent-api`. The parent's `ban-dependency-typos` enforcer execution includes `dependencyConvergence`.
- CI runs on push, pull request and upstream dispatch, so it did catch this. The last green run was 26 Nov 02:31Z; the 14 most recent runs failed at `casehub-engine-api`, including the push of `e750dd014`.
- Consequence: the publish step is skipped, so downstream repos have been consuming the 26 Nov artifacts.
- Fix: add `org.jspecify:jspecify:1.0.1` to `casehub-parent` `dependencyManagement` and remove the version from `api/pom.xml`. That is preferable to a local bump, which would break again on the next upstream change. Pinning in the engine root `dependencyManagement` is the stop-gap if the parent cannot change today.

**F12 — HIGH — SUSPECTED — the Spring YAML mapper may become the application's default `ObjectMapper`**
- Where: `RuntimeManualConfig.java:408-421`.
- Quarkus isolates this mapper behind the `@YamlMapper` CDI qualifier. On Spring it is an ordinary `ObjectMapper` bean, and a Spring `@Qualifier` does not stop unqualified injection.
- If Boot's own `ObjectMapper` is `@ConditionalOnMissingBean` and backs off, every unqualified injection gets a YAML mapper whose `String` deserializer resolves `${$secret.*}` and `${$config.*}`.
- Scenario: untrusted input containing `${$secret.openai.apiKey}` is deserialized through it and the secret is stored or echoed.
- Unverified: Boot 4 auto-configuration order and which injection points use the Jackson 2 mapper.
- Fix: expose it as a dedicated wrapper type, or mark it `autowireCandidate=false` / `defaultCandidate=false`.

**F13 — MEDIUM — CONFIRMED — Spring stream broadcasters lose subscribers and leak**
- Where: `ExecutionStateSpringBroadcaster.java:76-80,107-118`; `CaseStreamSpringBroadcaster.java:57-74`.
- `stream()` adds a publisher before anyone subscribes, and `dispatch` removes any stream with zero subscribers. An event in that window removes the stream and the client never receives anything.
- Publishers are never closed, so the `isClosed()` clean-up branch is dead. Entries for finished cases stay forever and subscriptions never complete.
- A full buffer drops events silently.
- Fix: clean up on subscription cancel and close on case terminal status.

**F14 — MEDIUM — CONFIRMED — examples do not execute anything**
- All 21 example tests of case definitions are structure-only (names and counts). The only other example test, `typed-context`, is a POJO unit test. None starts a case instance.
- No test: `cbr-ensemble-annotated`, `cbr-ensemble-dsl`. `examples/yaml` is schema-validated only, and `examples/yaml/kyc-pipeline/*` is not validated at all because the listing is non-recursive.
- No test compares an annotated example with its DSL twin, and they differ. Annotated a2a, mcp, llm-decomposition, humantask, subcase and sequential have no completion where the DSL sets one. Choreography differs in triggers, guards, a milestone, the failure goal and the goal condition. goap sets `planningStrategy` on one side and `decompositionStrategy` on the other.
- `@HumanApproval` and `@RequiresQuorum` in the examples gate nothing. The engine processor never reads them and worker instances are created by reflection, so default bodies auto-approve (for example `AircraftMaintenanceCase.certify`).
- SUSPECTED: `search-rescue` and `wildfire` GOAP goals depend on effects that only a standalone `@Capability` produces, and a standalone capability gets no action.

**F15 — MEDIUM — CONFIRMED — the build depends on moving SNAPSHOTs**
- Where: root `pom.xml:6-11` and the repositories block.
- The parent pom, all `io.casehub` dependencies and the code-generating build plugins (`casehub-platform-spring-generator`, `casehub-platform-graphql-spring-generator`) are `0.4-SNAPSHOT` from GitHub Packages.
- Quarkus, Spring Boot, langchain4j and the enforcer rules can change with no commit here; F11 is an instance of this.
- Fix: release or timestamp-pin the parent and the generator plugins.

**F16 — MEDIUM — CONFIRMED — schema generator regeneration and drift check**
- Where: `generator/pom.xml` (exec at `process-classes`); `GenerateSchema.java:33-37`; `SchemaDriftTest.java:35-39`.
- Every build runs `GenerateSchema`. It overwrites the committed `../schema/src/main/resources/schema/CaseDefinition.yaml` using a path relative to the working directory. From the repo root that path points outside the repo, so the documented command (`mvn process-classes -pl generator`) does not regenerate the source. From inside `generator/` it silently rewrites a tracked file in a sibling module.
- `SchemaDriftTest` prints SKIP and passes if the schema resource is missing.
- SUSPECTED: about 25 definitions (HumanTask, Judgment, SubCase, RetryPolicy, Cbr, Agent, A2A, MCP and others) are hand-built in `SchemaPostProcessor`. A field added to the Java model would then not reach the schema, and the drift test would not notice.
- `generator/pom.xml` uses victools 5.0.0 while root `dependencyManagement` pins 4.38.0.

**F17 — MEDIUM — CONFIRMED — Spring cross-tenant beans are self-referential**
- Where: `RuntimeManualConfig.java:423-436`.
- Each `@ConditionalOnMissingBean` method takes a parameter of its own return type. If no such bean exists it cannot be created; if one exists it is skipped.
- The Quarkus `CrossTenantProducer` assertion on `isCrossTenantAdmin()` and the `@CrossTenant` qualifier have no Spring equivalent.

**F18 — LOW — CONFIRMED — `EngineDecouplingIT` never runs**
- Root pom sets `skipITs=true` and surefire excludes `**/*IT.java`. It is the only `*IT` file in the repo.
- No `@Disabled` or `flaky` tags in my slice.

**F19 — LOW — CONFIRMED — validation gaps in the annotation build step**
- The `-parameters` check (`AnnotationValidationStep.java:133-139`) only fires when a parameter is literally named `argN`. A missing name yields a null, passes, and the processor falls back to `"arg0"` as the context key.
- `@Case` on a class, and `@Bind` on a method with no `@Worker`, `@SubCase` or `@Judgment`, are not rejected.
- Two `@Bind` on one method both default to the method name, giving duplicate binding names.

**F20 — LOW — drift and hygiene**
- CONFIRMED: `CLAUDE.md` says Quarkus 3.32.2 via `version.quarkus.platform` and `version.io.casehub` 0.2-SNAPSHOT. Actual values are 3.39.3 via `quarkus.platform.version` from the parent, and 0.4-SNAPSHOT.
- SUSPECTED: `annotations/deployment/pom.xml:51` references `${version.quarkus.platform}`, which I could not find defined anywhere. The module does build, so something resolves it; check with `help:effective-pom`.
- CONFIRMED: root `pom.xml:134` (`mcp`) is mis-indented but valid. The module list matches disk exactly, with no missing or duplicate entries.
- CONFIRMED: CI builds on Java 26 while the project targets 21.
- CONFIRMED: spotless `apply` runs at `validate`, so the later `check` cannot fail and builds rewrite sources.
- CONFIRMED: `annotations/CAPABILITY-MATRIX.md` names two modules that do not exist (`examples/simple-case-annotated`, `examples/goap-case-annotated`).
- CONFIRMED in two files: example test properties set `quarkus.flyway.migrate-at-start`, against the no-flyway rule.
- CONFIRMED: `casehub-engine-testing` is published but has no tests and no consumers in this repo.

## 3. Quarkus vs Spring parity

| Capability (Quarkus source) | Spring status |
|---|---|
| `@Produces` beans in `RuntimeBeans`, `SpiDefaultBeans`, `CommonBeans`, `PlanningBeans`, `ResilienceBeans`, `LedgerBeans` (about 190) | Generated or hand-written; present. Conditional logic is lost (F2). |
| Engine entry point and registries: `CaseHubRuntimeImpl`, `CaseHubReactor`, `CaseHubRegistry`, `DefaultCaseDefinitionRegistry`, `DefaultExpressionEngineRegistry`, `DefaultCaseQueryService` | Missing (F1) |
| Worker execution: `DefaultWorkerExecutor`, `Sync`/`Agent`/`PersistentWorkerFunctionHandler`, `DefaultWorkerExecutionRecoveryService`, `WorkerRecoveryCoordinator`, `EventLogReplayRecoveryStrategy`, `SnapshotRecoveryStrategy`, `DefaultRecoveryCoordinator`, `WorkerRecoveryHealthCheck` | Missing. Recovery falls back to `NoOpRecoveryCoordinator`. |
| `CaseStartedEventHandler`, `SignalReceivedEventHandler` | Missing |
| Startup hooks: `CaseYamlRegistrar`, `YamlCaseHubDiscovery`, `CaseHubClassRegistrar`, `AgentTaskBindingResolver`, `PendingWorkRegistryStartup`, `ActionGateDeploymentHealthCheck` | Missing. No classpath YAML bootstrap and no pending-work rebuild after restart. |
| Startup hook `TrustRoutingPreferenceRegistrarAdapter` | Present, via `@PostConstruct` |
| Event-bus adapters (runtime 22, planning 10, resilience 3) | Counterparts exist but are unregistered (F4) and synchronous (F5) |
| `SubCaseCompletionListener` | Missing; nothing on Spring resumes the parent case when a sub-case finishes |
| `CaseCompensationServiceImpl` | Missing |
| `CompoundBlackboardPlanConfigurer`, `RequiresBlackboardPlanConfigurer` | Missing |
| Memory and feedback observers: `CaseMemoryObserver`, `CbrCaseRetainObserver`, `RetrievalFeedbackObserver`, `SelectionFeedbackRecorder`, `ResolutionIngestionService`, `TrustEventRecorder`, `TrustConsolidationPhase` | Missing; CBR retain and trust recording do not happen |
| `ReasoningReconciliationService` (`@Scheduled`) | Missing |
| `CaseTimeoutScheduledAdapter`, `DeadLetterAutoReplayScheduledAdapter` | Present but inert (F4) |
| Bridges: `WatchdogRecoveryBridge`, `QhorusMessageSignalBridge` | Missing |
| `EngineStrategyResolver`, `SystemCurrentPrincipal`, `QuarkusConfigManager`, `MvelExpressionEngine`, `CallbackActionRiskClassifier`, `DefaultWorkOrchestrator` | Missing. Config falls back to `NoOpConfigManager`, so `${$config.*}` has no source. `EngineSupportAutoConfiguration#casehubDispatch` needs `WorkOrchestrator`. |
| Default beans: `DefaultStallClassifier`, `NoOpCorpusSourceAdapter`, `TrustScoreAgentTrustProvider`, `NoOpAgentSelector`, `NoOpStallRecoveryHandler`, `NoOpSystemPromptRenderer`, `ThresholdConvergenceEvaluator`, `DefaultTriageModificationProvider`, `CaseRecoveryStateRegistry` | Missing |
| `CrossTenantProducer` | Stub (F17) |
| `CaseHubObjectMapperProducer` (`@YamlMapper`) | Differently wired (F12) |
| `VertxEventDispatcher` | `SpringEventDispatcher`, different semantics (F5) |
| JPA repositories | Present, and the only part the integration test exercises |

## 4. Gaps

- No test boots the Spring runtime, planning, resilience or ledger configurations, and none runs a case on Spring.
- No test runs an annotated case through the engine.
- Untested annotation paths: a `WorkerScope` parameter, primitive or scalar signatures, `@Judgment` candidates, `@SubCase` with a cron bind, recorder failure paths.
- No annotated-versus-DSL equivalence test, despite the stated parity principle.
- `@SystemPrompt` workers ignore the declared parameters and return type; the validator only warns.

## 5. Checked and fine

- Root `<modules>` matches the poms on disk. No published module depends on a module with `maven.deploy.skip=true` (`yaml-cbr`, `engine-ai`, `generator`).
- `CompoundLockRegistry` is defined in both `CommonAutoConfiguration` and `RuntimeAutoConfiguration`. This is safe as long as Boot's same-order sorting stays alphabetical.
- In-memory `PlanVersionStore`, `ExecutionSnapshotStore` and `PlanItemStore` fallbacks are `@ConditionalOnMissingBean` at lowest precedence, so the JPA beans win.
- The `spring.autoconfigure.exclude` entries naming non-existent classes do not themselves break the test.
- Example poms have no test-skip flags, and the surefire reports show the example tests ran.
- `getCompletion()` has no builder default, so the example `isNotNull` assertions on it are real checks.
- A zero-trigger `@Bind` fails the build; the processor's fallback branch for it is unreachable.