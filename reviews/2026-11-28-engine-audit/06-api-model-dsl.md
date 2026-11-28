<!-- Finding prefix: DSL. Raw reviewer report, static analysis only, 2026-11-28, main @ e750dd014. See PLAN.md for triage. -->

# Slice review: public API model, YAML/Java DSL, converters, schema, codegen

Root for all paths: `/Users/mdproctor/claude/casehub/engine/`. Nothing was executed (read-only, no builds); "CONFIRMED" means traced statically. IntelliJ MCP was used for navigation; it was briefly in dumb mode once, then worked.

## 1. Coverage

**Read fully**
- `api/.../model/converter/`: `YamlCaseDefinitionConverter.java`, `CaseDefinitionYamlMapper.java`, `CaseDefinitionModule.java`, `UnknownPropertyWarningHandler.java`, `yaml/JsonNodeForEachAdapter.java`.
- `api/.../model/converter/deser/`: Trigger, CaseCompletion, ExpressionEvaluator, SubCaseMapping, GoalExpression, CbrConfig, AdaptationConfig deserializers.
- `api/.../model/`: `Binding`, `JudgmentTarget`, `SubCase`, `CompoundDeclaration`, `ScheduleTrigger`, `ContextChangeTrigger`, `MemoryRetrievalConfig`, `BindingRequires`, `SubCaseMapping`, `SignalTarget`, `Milestone`, `Goal`, `AgentTaskTarget`, `GoalBasedCompletion`, `ChannelDeclaration`, `InboundSignalMapping`, `Use`, `WorkerFunctions`, `CapabilityTarget`, `HumanRoutingConfig`, `BindingTarget`, and the three `evaluator/*` classes.
- `api/.../context/`: all interfaces, `PropagationContext`, `DataRef`, and the three bridges.
- `api/.../engine/`: `CaseHub`, `YamlCaseHub`, `ExpressionEngineRegistry`; `acl/EngineWorkerActions`.
- `schema/src/main/resources/schema/CaseDefinition.yaml` and `yaml-record-mappings.yaml`, both whole.
- `codegen`: `RecordEmitter`, `SchemaParser`, `MappingParser`, `CasehubRecordCodegen`, `CasehubCodegen`, `CasehubRuleFactory`, `TypeMapping`.
- `schema/.../marshaller/WorkerMarshaller.java`, `docs/guides/yaml-dsl-conventions.md`.
- Out of slice, to confirm findings: `runtime/.../DefaultCaseDefinitionRegistry.java`, `runtime/.../bootstrap/CaseYamlRegistrar.java`, and excerpts of `CaseCompensationServiceImpl` and `PlanningStrategyLoopControl`.

**Skimmed**
- `CaseDefinition.java`: outline, constructor and `Builder.build()` read; getters/setters not.
- `HumanTaskTarget.java`: head and `build()` only.
- Generated `Yaml*` records in `api/target/generated-sources/yaml-records/`: 18 of 53 headers.

**Not read**
- `api/engine/`: `CaseHubRuntime`, `WorkerRuntime`, `LoopControl`, `PlanExecutionContext`, the `*Space` interfaces, `engine/rest/*`.
- `api/view/*`, `api/plan/PlanElement`, `marshaller/YamlMapper`.
- `api/model/`: `cbr/CbrConfig`, `AdaptationConfig`, `signal/*`, `event/*`, `enforcement/*`, `evaluation/*`, `ai/*`, `converter/AgentConverter`, and the remaining small records/enums.
- `schema/src/main/java/io/casehub/model/{Worker,ExecutionPolicy,RetryPolicy}.java`, `schema/.../ts/CaseDefinition.ts`, schema examples (one excerpt only).
- All codegen and schema tests; api tests except one quorum test excerpt.

## 2. Findings

**F-01 — HIGH — CONFIRMED — binding `requires` / compensation validators exist but are never called**
- Where: `api/src/main/java/io/casehub/api/model/Binding.java:340` (`validateCompensationBindings`) and `:397` (`validateRequiresBindings`).
- What: `ide_find_references` shows callers only in `BindingRequiresValidationTest` and `CompensationBindingValidationTest`. `DefaultCaseDefinitionRegistry.validateExpressions` (`runtime/.../DefaultCaseDefinitionRegistry.java:319`) checks none of this. Dangling, self-referential, cyclic and cross-scope references all register cleanly.
- Scenario, `requires`: `a requires [b,c]` and `b requires [a,c]`, or a typo'd name with `atLeast` equal to the list size. `PlanningStrategyLoopControl.isRequiresSatisfied` (`planning-core/.../PlanningStrategyLoopControl.java:307`) counts only COMPLETED plan items found by name, so the binding never fires and the case stalls with no error.
- Scenario, compensation: `compensatedBy: refnd-payment` (typo) is found only mid-saga at `planning/.../CaseCompensationServiceImpl.java:179`, which transitions the case to FAULTED with earlier steps already compensated.
- Fix: call both validators (plus a duplicate-binding-name check) at registration and in `CaseDefinition.Builder.build()` / the YAML converter; fail registration on any error.

**F-02 — HIGH — CONFIRMED — `spec.defaultQuorum` is silently dropped, and the model field has no consumer**
- Where: `schema/src/main/resources/schema/yaml-record-mappings.yaml:56`; `codegen/.../record/RecordEmitter.java` (`buildAnnotations`).
- What: the mapping `defaultQuorum: { name: quorum, type: YamlQuorumConfig }` renames the component with no alias. `buildAnnotations` only emits `@JsonProperty` for Java keywords, so generated `YamlCaseSpec` has a bare `YamlQuorumConfig quorum`. The schema key (`CaseDefinition.yaml:1046`) and the shipped example (`schema/src/main/resources/examples/planning-config-example.yaml:145`) use `defaultQuorum:`, which is discarded as unknown. `CaseDefinitionYamlMapperQuorumTest` passes only because it uses the non-schema key `spec.quorum:`.
- Also: `CaseDefinition.getDefaultQuorum()` has zero production references in this project, so even when set (YAML `quorum:` or Java builder) nothing applies it.
- Scenario: an author declares 2-of-3 approval per the schema; the definition loads cleanly with `getDefaultQuorum() == null` and gates run without quorum.
- Fix: make `RecordEmitter` always emit `@JsonProperty("<schemaName>")` or an alias when `override.name` differs from the schema name. Then either wire `getDefaultQuorum()` into gate creation or remove the feature.

**F-03 — HIGH — CONFIRMED (static) — unknown YAML keys are ignored with no warning; schema is not enforced at load**
- Where: `RecordEmitter.java` emits `@JsonIgnoreProperties(ignoreUnknown = true)` on every record; `api/.../converter/UnknownPropertyWarningHandler.java`; `CaseDefinitionYamlMapper.java:140-146`.
- What: with `ignoreUnknown = true`, Jackson skips unknown properties before any `DeserializationProblemHandler` is consulted, so the "Unknown YAML field … Check for typos" warning can never fire for generated records. No test references the handler. No production code validates against `CaseDefinition.yaml`, so its `required`, `oneOf`, `enum`, `minimum` and `unevaluatedProperties: false` are all advisory.
- Scenario: `outcomPolicy:`, `slaDuraton:`, `maxConcurentDispatches:` or `lifecyleScope:` load cleanly and the engine runs with defaults (no SLA, unlimited dispatch, wrong scope).
- Fix: drop `ignoreUnknown` from generated records (keep it only for `additionalProperties: true` types such as Worker) and make unknown keys an error or at least a real warning; add a test.

**F-04 — MEDIUM — CONFIRMED (validation absence) / SUSPECTED (runtime effect) — structurally invalid definitions register**
- Where: `runtime/.../DefaultCaseDefinitionRegistry.java:319-408`; `CaseDefinition.Builder.build()` (`api/.../CaseDefinition.java:1394`); `YamlCaseDefinitionConverter.java`.
- Registration validates only some expressions, unreferenced goals, CBR and `use`. Not validated anywhere:
  - Completion expressions naming undefined goals (only goal→completion is checked). `success: {allOf: [approved, typo]}` can presumably never be satisfied; evaluation not traced.
  - Duplicate binding, capability or milestone names. Duplicate workers silently last-win in the `workerIndex` map (`converter:512`). Duplicate goals fail only by accident via `Collectors.toMap`.
  - Bindings whose `capability` is undeclared: `resolveTarget` (`converter:886-892`) fabricates `Capability.of(name, ".", ".")`, so a typo yields a binding no local worker serves.
  - `compounds[].scopedBindings` keys, `contingency` capability names, and `produces`/`consumes` channel names against their declarations.
  - Goals with a null condition or kind: the converter calls `new Goal(...)` directly (`converter:301`), bypassing `Goal.Builder`'s null checks.
- Fix: one `CaseDefinitionValidator` in api, invoked from both `Builder.build()` and the YAML converter and again at registration, covering referential integrity and uniqueness.

**F-05 — MEDIUM — CONFIRMED — YAML path bypasses validations the Java builder enforces**
- Where: `YamlCaseDefinitionConverter.convert` (`:180`) uses `new CaseDefinition(...)` plus setters; the checks live in `CaseDefinition.Builder.build()` (`CaseDefinition.java:1448-1494`).
- The builder rejects duplicate signal names, inbound mappings that reference undeclared signals, and `workerServiceAccountIds` that do not resolve to `ActorType.AGENT`. The same content in YAML is accepted.
- Namespace, name and version are null-checked only in the builder, so YAML with a missing `name` yields a definition with a null key.
- Fix: route the converter through the builder, or move the checks into the shared validator from F-04.

**F-06 — MEDIUM — CONFIRMED — YAML properties parsed and then dropped**

Each row was checked by reading the conversion method and/or reference search.

| YAML property | Where it is lost |
|---|---|
| `on.schedule.timezone` (schema :690) | `TriggerDeserializer.deserializeSchedule` reads only `cron`/`every`; `ScheduleTrigger` has no timezone field, so cron runs in the JVM zone |
| `subCase.completionStrategy` | in `YamlSubCaseTarget`, never read by `convertSubCase` (`converter:904`); `SubCase.completionStrategy()` also has zero production consumers |
| Worker `serviceAccountId` (schema :943) | neither `YamlWorker.serviceAccountId()` nor the raw key is read anywhere; only `spec.workerServiceAccountIds` works |
| `memoryRetrieval.caseScopedDomains`, `maxCaseMemories` (schema :1194-1200) | absent from the `YamlMemoryRetrievalConfig` mapping (`mappings:445`) |
| `humanTask.quorum` | mapped (`mappings:166`), never read in `convertHumanTaskToJudgment` |
| `judgment.callerConfig` | mapped (`mappings:428`), never read in `convertJudgment` |
| `goapActions[].capability`, `softDependency` | mapped, dropped by `convertGoapAction` (`converter:1376`); the helper `toTrueBooleanMap` (`:1575`) is unused |
| `compounds[].children` | mapped, dropped by `convertCompound` (`:1383`) |
| `milestones[].sla.breachPolicy` | never read |
| Root `definitions` | stored; `CaseDefinition.getDefinitions()` has zero consumers |

Fix: for each, wire it through or delete it from the schema and mappings. A codegen-time check that every record component is read by the converter would stop recurrence.

**F-07 — MEDIUM — CONFIRMED (static) — partial `memoryRetrieval` blocks either fail load or silently disable retrieval**
- Where: `converter:1309` does `MAPPER.convertValue(ym, MemoryRetrievalConfig.class)`, mapping boxed nulls onto primitive record components.
- Scenario: `memoryRetrieval: {enabled: true}` gives `maxMemories = 0`, and the constructor throws "maxMemories must be >= 1". `memoryRetrieval: {maxMemories: 5}` gives `enabled = false` although the schema default is `true`. `domains` becomes empty rather than the `defaults()` set.
- Fix: convert explicitly, starting from `MemoryRetrievalConfig.defaults()`, as `convertRecoveryPolicy` does.

**F-08 — MEDIUM — CONFIRMED — `requires` without `atLeast` throws a bare NPE at load**
- Where: `converter:866-873`. `yb.requires().atLeast()` is `Integer` and is unboxed into `BindingRequires(…, int atLeast, …)`. The schema does not require `atLeast`.
- Scenario: `requires: {bindings: [a, b]}` (natural reading "all") throws an NPE with no binding name; `CaseYamlRegistrar` logs it and the definition is absent.
- Fix: default `atLeast` to `bindings.size()` and wrap errors with the binding name.

**F-09 — MEDIUM — CONFIRMED — parity holes between Java and YAML**
- Java only:
  - `Binding.Builder.agentTask(AgentTaskTarget)` (added in #279/#280). `YamlBinding` has no `agentTask`, and schema `AgentTaskTarget` is an empty `$def` that Binding never references.
  - `ruleConfig` and `stigmergyConfig`. Both are consumed at runtime (`CaseContextChangedEventHandler:1368,1459`) and have schema `$defs`, but there is no spec property and no converter path. `YamlGatePolicy`, `YamlEscalationPolicy` and `YamlCategoryEscalationRules` are generated and never used.
  - `goalToEffectKeys` (used by the GOAP strategies).
  - `ExecutionPolicy.circuitBreaker`, `LabelRule.triggerEvents`, custom `SubCaseCompletionStrategy`.
- YAML only (no builder method): `dsl`, `use` (secret/configMap fail-fast validation), `definitions`, modules/import, forEach/iterations.
- Schema lags the converter: root `workers`/`bindings`/`iterations`/`modules`/`import` are rejected by root `unevaluatedProperties: false`. Binding `sideEffectClassification` and `recoveryOverride`, compound `mofnRequired`, retry `backoffStrategy`/`maxDelayMs`, `recoveryPolicy.maxTriageAttempts`, and humanTask `priority` are converter-supported but schema-invalid.

**F-10 — MEDIUM — CONFIRMED (no production references in this project) — model fields that are stored and never executed**
- `CaseDefinition.getDefaultQuorum()` (see F-02).
- `CaseDefinition.getRoutingSignalWeights()`, which is the documented example in `yaml-dsl-conventions.md`.
- `Binding.getCompensationOrder()`, documented as the tie-breaker for ambiguous compensation ordering.
- `SubCase.completionStrategy()`.
- `CaseDefinition.getDefinitions()`.
- `CaseDefinition.getChannels()` is read only for a count in `CoordinationPipelineProjection`.
- Sibling repos were not checked for consumers.

**F-11 — MEDIUM — CONFIRMED — expression language handling is inconsistent with the documented contract**

`yaml-dsl-conventions.md` says a plain string uses the definition's `expressionLang` and any expression field accepts `{lang: expr}`. Exceptions:
- `completion.doneWhen` as a string is always JQ (`CaseCompletionDeserializer.resolveExpression`).
- `cbr.problemDescription` as a string is always JQ (`CbrConfigDeserializer`).
- All `judgment:` expression fields are `String` in the record and go through `JudgmentTarget.Builder.x(String jq)`: always JQ, and a `{lang: expr}` map fails to deserialize. The equivalent `humanTask:` fields honour the default language.
- `labelRules[].when` overrides are flattened to a bare string, discarding the language key (`CaseDefinitionYamlMapper.flattenExpressionOverrides:316`). A non-JQ rule then hits `JqLabelRuleCondition.eval`, which either throws `UnsupportedOperationException` at runtime or returns `false` because every exception is swallowed (`converter:1620`). SUSPECTED on which of the two; not executed.

Scenario: a `contextType`/MVEL definition with `doneWhen: "ctx.done"` is evaluated as JQ and never completes as intended.

**F-12 — MEDIUM — CONFIRMED — most expressions are not syntax-checked at load or registration**
- `JQExpressionEvaluator` is a plain record with no compile step. `DefaultCaseDefinitionRegistry.validateExpressions` covers only binding filter/`when`, milestone criteria, goal conditions and `doneWhen`.
- Unvalidated: capability input/output projections, `inputProjectionOverride`, subCase mappings, judgment mappings/prompt/scope, compound entry/exit conditions, inbound `correlation`/`payload`, context-constraint `when`, HTN guards, `exchangeProjection.expression`.
- The JQ-only loading registry's `validate` is a no-op (`CaseDefinitionYamlMapper.java:86`).
- Scenario: a typo in `outputProjection` surfaces only after the worker has done its work, when the result is merged.
- Fix: walk every `ExpressionEvaluator` reachable from the definition at registration.

**F-13 — MEDIUM — CONFIRMED (static) — `PropagationContext` child budget can exceed the parent's deadline**
- Where: `api/.../context/PropagationContext.java`, constructor (`createdAt = Instant.now()`), `fromStorage`, `createChild`.
- `createChild` computes `remainingBudget − (now − createdAt)` and sets the child deadline to `now + childBudget`. `createdAt` is reset on every construction, including `fromStorage`, and the stored `deadline` is not used.
- Scenario: root budget 10 min at T0, restored at T0+9, child created: child budget ≈ 10 min, deadline T0+19. Budget enforcement is extended on every restore/sub-case hop.
- Fix: derive the child budget from the parent's `deadline` (`min(deadline − now, …)`), or persist `createdAt`.

**F-14 — MEDIUM — CONFIRMED — worker conversion loses data in two paths**
- Where: `converter:543-555` and `:582-612`.
- Provider-discovered workers (for example an `mcp:` block expanding to several tools) are rebuilt with only name, capability and function. The YAML worker's `executionPolicy` (timeout/retries), `description` and `definitionRef` are dropped.
- `sequence` steps are resolved from `builtWorkers`, which is seeded with no-function placeholders for sequence workers. A sequence that references a later-declared sequence captures the placeholder; self-reference and cycles are unchecked.
- With `providers == null`, sequences silently keep `noFunction`.

**F-15 — LOW/MEDIUM — CONFIRMED — hand-rolled `JsonNode` converters ignore unknown keys and coerce wrong types**
- Where: `convertStallRecoveryPolicy`, `convertObservation`, `convertSignalConfig`, `convertConvergenceThresholdConfig`, `convertOutcomePolicy`, `episodic.memory`, `judgment.human`, `CbrConfigDeserializer`, `AdaptationConfigDeserializer`.
- They use `has()` / `asInt()` / `asBoolean()`: a typo'd key is ignored and `maxHistoryEntries: ten` becomes 0.
- `TriggerDeserializer.deserializeContextChange`: a non-object value (`contextChange: ".x == 1"`) or a typo'd `filter` key yields a null filter, so the binding fires on every context change.
- `schedule` with both `cron` and `every` silently picks cron; the cron string is not validated at load.
- `resolveCandidateSet` returns null for non-array, non-string nodes.

**F-16 — LOW — CONFIRMED — schema, docs and deserializer disagree on custom goal kinds**
- `CaseCompletionDeserializer.resolveGoalKind` requires `status` on custom kinds.
- Schema `GoalExpression` has `unevaluatedProperties: false` with no `status` property.
- The doc example (`escalated: allOf: [...]`) omits it and would be rejected.
- Any `CaseStatus` name is accepted, including non-terminal ones.

**F-17 — LOW — CONFIRMED — obscure load errors**
- A binding with no target key reports "SignalTarget payload must not be empty", because the `YamlBinding` compact constructor defaults `signal` to `Map.of()` and `resolveTarget` falls through to it. The intended "must have a target" message is unreachable, and the binding is not named.
- Multiple target keys: first match wins silently (`converter:886-901`).
- Missing binding `name` or `on` gives a bare `requireNonNull` NPE.
- An empty YAML document reaches `convert(null…)` and NPEs.
- `convertJudgment` does not wrap `build()` or `Duration.parse` errors with the binding name, unlike `humanTask`.
- Enum parsing is case-sensitive for some fields (`lifecycleScope`) and case-insensitive for others (`replanAfter`).

**F-18 — LOW (outside slice, noted for the owner) — YAML registration failures are swallowed at bootstrap**
- `runtime/.../bootstrap/CaseYamlRegistrar.java:82-86` catches `IOException` and `RuntimeException` and only logs. Every load-time rejection above therefore produces a running app with the case type missing.
- `registerCaseDefinitionLocked` returns the existing entry when the key is already registered, so a changed definition under the same version is ignored.

## 3. Gaps

**Unimplemented or partial**
- Everything in F-06 and F-10.
- YAML for `agentTask`, `ruleConfig`, `stigmergyConfig`.
- `UnknownPropertyWarningHandler` is effectively dead code.
- `buildTypedSyncFunction` (`converter:641`) installs a function that always throws `UnsupportedOperationException` for `contextType` workers without a provider.

**Missing tests**
- No test loads the shipped examples (at least `planning-config-example.yaml`) and asserts every declared property reaches the model; that would have caught F-02 and F-06.
- No test for the unknown-property warning.
- No registration-level test that dangling or cyclic `requires`/`compensatedBy` is rejected; only the unwired static validators are tested.
- No Java-builder vs YAML equivalence test for the same definition.
- No test for partial `memoryRetrieval`, or for `requires` without `atLeast`.
- No codegen test asserting that a renamed field keeps its schema key.
- No test for `PropagationContext.createChild` after `fromStorage`.

## 4. Checked and fine

- `ExecutionPolicy`/`RetryPolicy` conversion: platform records take boxed `Integer`, so partial `executionPolicy` blocks do not NPE (`javap` on casehub-platform-api).
- `io.casehub.model.*` (jsonschema2pojo POJOs, `WorkerMarshaller`): not imported outside the schema module, so its lossy Worker deserializer is not on the runtime path.
- `HumanTaskTarget` is `@Deprecated(forRemoval)`; YAML `humanTask:` → `JudgmentTarget` + `HumanRoutingConfig` is deliberate (apart from the dropped `quorum`).
- `CaseDefinition` and `Binding` are mutable and expose internal lists, but no production code mutates `getBindings()`/`getWorkers()`/`getGoals()`/`getMilestones()`/`getCapabilities()` after construction. Latent risk only.
- `Binding.Builder.build()` scope/participation/mode invariants hold and are shared by YAML and Java.
- `SubCase` requires namespace/name/version; `ChannelDeclaration`, `InboundSignalMapping.Builder` and `SignalTarget` validate their own fields.
- Class-name resolution errors (`contextType`, `resolutionType`, `payloadType`, `recordType`) are wrapped with clear messages.
- `expandForEach` has a 1000-element cap. Duplicate element names in a forEach array silently last-win (`expandArray:563`); folded into F-04.
- `CasehubRuleFactory` typed-additionalProperties override and the `do` → `doBlock` keyword handling are correct. Rename-without-alias (F-02) is the only codegen defect found.
- `DataRef.fromJson` validates required fields and defers class loading.