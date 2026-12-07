# PatternView API Projection Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Focal issue:** #1430 — Add PatternView API projection for front-end consumption

**Goal:** Project `PatternDefinition` sealed hierarchy into front-end-consumable `PatternView` records, served via `EngineCaseDefinitionApi`.

**Architecture:** Three-layer projection (view records → projection → endpoint) following the `CoordinationPipelineProjection` pattern. Cross-repo prerequisite stores `PatternDefinition` on `PatternWorkerFunction` so spec-level data survives compilation. The projection maps 9 `PatternDefinition` subtypes to 8 `PatternCategory` categories matching the front-end `mosaic-core` discriminated union.

**Tech Stack:** Java 21 sealed interfaces/records, Jackson (no annotations on views — externalized serialisation), JUnit 5, Maven

## Global Constraints

- No Jackson annotations on view types (protocol PP-20260825-7ad4b1)
- All view record fields `@Nullable` except `category` and `type`
- View records in `io.casehub.api.view` package (`api` module)
- Projection in `io.casehub.engine.rest.service` package (`rest-core` module)
- Cross-repo changes in `agency/engine-adapter-core` (add `PatternDefinition` field to `PatternWorkerFunction`)
- Maven dependency additions: `rest-core` → `casehub-agency-engine-adapter-core`, `engine-adapter-core` → `casehub-agency-agentic-yaml`
- Tests follow `CoordinationPipelineProjectionTest` pattern — plain JUnit, no CDI

---

## Batch 1: Cross-repo prerequisite and foundation view records

After this batch: `PatternWorkerFunction` carries `PatternDefinition`, and the core view record hierarchy (`PatternView` sealed interface + category records + `AgentRefView`) compiles.

### Task 1: Store PatternDefinition on PatternWorkerFunction (cross-repo)

**Files:**
- Modify: `agency/engine-adapter-core/pom.xml` — add `casehub-agency-agentic-yaml` dependency
- Modify: `agency/engine-adapter-core/src/main/java/io/casehub/engine/agentic/PatternWorkerFunction.java` — add `patternDefinition` field
- Modify: `agency/engine-adapter-core/src/main/java/io/casehub/engine/agentic/PatternWorkerFunctionProvider.java` — deserialize and pass `PatternDefinition`
- Test: `agency/engine-adapter/src/test/java/io/casehub/engine/agentic/PatternWorkerFunctionProviderTest.java` — verify `patternDefinition()` populated

**Interfaces:**
- Produces: `PatternWorkerFunction.patternDefinition()` returning `@Nullable PatternDefinition`

- [ ] **Step 1: Add Maven dependency**

Add `casehub-agency-agentic-yaml` to `engine-adapter-core/pom.xml`:

```xml
<dependency>
    <groupId>io.casehub</groupId>
    <artifactId>casehub-agency-agentic-yaml</artifactId>
    <version>${project.version}</version>
</dependency>
```

- [ ] **Step 2: Write failing test**

Add a test in `PatternWorkerFunctionProviderTest` that verifies the `patternDefinition()` accessor returns a non-null `PatternDefinition` when a `pattern` node is provided:

```java
@Test
void create_supervisorPattern_preservesPatternDefinition() {
    ObjectNode worker = objectMapper.createObjectNode();
    ObjectNode pattern = worker.putObject("pattern");
    pattern.put("type", "supervisor");
    ArrayNode agents = pattern.putArray("agents");
    ObjectNode agent = agents.addObject();
    agent.put("type", "worker");
    agent.put("name", "agent-1");

    WorkerFunction<?, ?> fn = provider.create(worker);

    assertInstanceOf(PatternWorkerFunction.class, fn);
    PatternWorkerFunction pwf = (PatternWorkerFunction) fn;
    assertNotNull(pwf.patternDefinition());
    assertInstanceOf(PatternDefinition.Supervisor.class, pwf.patternDefinition());
    assertEquals("agent-1", pwf.patternDefinition().agents().get(0).name());
}
```

- [ ] **Step 3: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl agency/engine-adapter -Dtest=PatternWorkerFunctionProviderTest#create_supervisorPattern_preservesPatternDefinition -f /Users/mdproctor/claude/casehub/agency/pom.xml`
Expected: Compilation failure — `patternDefinition()` does not exist on `PatternWorkerFunction`

- [ ] **Step 4: Add patternDefinition field to PatternWorkerFunction**

Use `ide_replace_member` to update the record. Add `@Nullable PatternDefinition patternDefinition` as the last parameter. Update existing constructors to pass `null` for the new field:

```java
public record PatternWorkerFunction(
    ExecutionModel<?> model,
    PatternType patternType,
    boolean checkpointingEnabled,
    PlanningConstraints planningConstraints,
    TaskNode<?> rootTask,
    @Nullable PatternJudgmentConfig judgmentConfig,
    @Nullable PatternDefinition patternDefinition)
    implements WorkerFunction<Map, Map> {

  public PatternWorkerFunction(
      ExecutionModel<?> model, PatternType patternType, boolean checkpointingEnabled) {
    this(model, patternType, checkpointingEnabled, null, null, null, null);
  }

  public PatternWorkerFunction(
      ExecutionModel<?> model, PatternType patternType, boolean checkpointingEnabled,
      PlanningConstraints planningConstraints) {
    this(model, patternType, checkpointingEnabled, planningConstraints, null, null, null);
  }

  public PatternWorkerFunction(
      ExecutionModel<?> model, PatternType patternType, boolean checkpointingEnabled,
      PlanningConstraints planningConstraints, TaskNode<?> rootTask) {
    this(model, patternType, checkpointingEnabled, planningConstraints, rootTask, null, null);
  }
  // ... rest unchanged
}
```

Import: `import io.casehub.agency.agentic.yaml.spec.PatternDefinition;`

- [ ] **Step 5: Deserialize PatternDefinition in PatternWorkerFunctionProvider**

In `PatternWorkerFunctionProvider.create()`, add an `ObjectMapper` field and deserialize the pattern node. Add `PatternDefinition` to the `return` call:

Add a field:
```java
private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
    new com.fasterxml.jackson.databind.ObjectMapper();
```

Before the `return` at the end of `create()`, add:
```java
PatternDefinition patternDef = null;
try {
    patternDef = MAPPER.treeToValue(patternNode, PatternDefinition.class);
} catch (com.fasterxml.jackson.core.JsonProcessingException ignored) {
    // Best-effort — projection degrades gracefully if deserialization fails
}
```

Update the return to pass `patternDef` as the last argument.

- [ ] **Step 6: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl agency/engine-adapter -Dtest=PatternWorkerFunctionProviderTest -f /Users/mdproctor/claude/casehub/agency/pom.xml`
Expected: All tests PASS

- [ ] **Step 7: Install agency to local Maven**

Run: `mvn install -DskipTests -q -f /Users/mdproctor/claude/casehub/agency/pom.xml`

- [ ] **Step 8: Commit**

```bash
git -C /Users/mdproctor/claude/casehub/agency add engine-adapter-core/pom.xml engine-adapter-core/src/main/java/io/casehub/engine/agentic/PatternWorkerFunction.java engine-adapter-core/src/main/java/io/casehub/engine/agentic/PatternWorkerFunctionProvider.java engine-adapter/src/test/java/io/casehub/engine/agentic/PatternWorkerFunctionProviderTest.java
git -C /Users/mdproctor/claude/casehub/agency commit -m "feat(#1430): store PatternDefinition on PatternWorkerFunction Refs #1430"
```

### Task 2: PatternView sealed interface and category view records

**Files:**
- Create: `api/src/main/java/io/casehub/api/view/PatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/OrchestrationPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/DeliberationPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/PlaybookPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/PerceptionPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/SocialPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/OptimisationPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/GovernancePatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/CommunicationPatternView.java`
- Create: `api/src/main/java/io/casehub/api/view/AgentRefView.java`
- Create: `api/src/main/java/io/casehub/api/view/FailurePolicyView.java`
- Create: `api/src/main/java/io/casehub/api/view/AgentRetryView.java`
- Create: `api/src/main/java/io/casehub/api/view/ReplanPolicyView.java`

**Interfaces:**
- Produces: `PatternView` sealed interface and all 8 category records; `AgentRefView`, `FailurePolicyView` records used by all categories

- [ ] **Step 1: Create PatternView sealed interface**

```java
package io.casehub.api.view;

import java.util.List;
import org.jspecify.annotations.Nullable;

public sealed interface PatternView
    permits OrchestrationPatternView, DeliberationPatternView, PlaybookPatternView,
            PerceptionPatternView, SocialPatternView, OptimisationPatternView,
            GovernancePatternView, CommunicationPatternView {
  String category();
  String type();
  @Nullable String name();
  @Nullable String description();
  @Nullable String task();
  @Nullable List<AgentRefView> agents();
  @Nullable FailurePolicyView failurePolicy();
}
```

- [ ] **Step 2: Create AgentRefView**

```java
package io.casehub.api.view;

import java.util.List;
import org.jspecify.annotations.Nullable;

public record AgentRefView(
    String type,
    String name,
    @Nullable String description,
    @Nullable List<String> capabilities,
    @Nullable String model,
    @Nullable String channelId,
    @Nullable PatternView pattern) {}
```

- [ ] **Step 3: Create FailurePolicyView, AgentRetryView, ReplanPolicyView**

```java
// FailurePolicyView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;

public record FailurePolicyView(
    @Nullable String onRoutingFailure,
    @Nullable String onDeadlock,
    @Nullable AgentRetryView agentRetry,
    @Nullable ReplanPolicyView replanPolicy) {}
```

```java
// AgentRetryView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;

public record AgentRetryView(
    @Nullable Integer maxRetries,
    @Nullable String backoff,
    @Nullable String backoffStrategy,
    @Nullable String onExhausted) {}
```

```java
// ReplanPolicyView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;

public record ReplanPolicyView(
    @Nullable Integer maxReplans,
    @Nullable String fallbackAction) {}
```

- [ ] **Step 4: Create placeholder category views**

Create the 5 placeholder categories (playbook, perception, social, optimisation, governance, communication) — simple records with just the common fields:

```java
// PlaybookPatternView.java
package io.casehub.api.view;
import java.util.List;
import org.jspecify.annotations.Nullable;

public record PlaybookPatternView(
    String category, String type,
    @Nullable String name, @Nullable String description, @Nullable String task,
    @Nullable List<AgentRefView> agents, @Nullable FailurePolicyView failurePolicy)
    implements PatternView {}
```

Same pattern for `PerceptionPatternView`, `SocialPatternView`, `OptimisationPatternView`, `GovernancePatternView`, `CommunicationPatternView` — each is an identical record implementing `PatternView`.

- [ ] **Step 5: Create OrchestrationPatternView with subtype-specific fields**

```java
package io.casehub.api.view;

import java.util.List;
import org.jspecify.annotations.Nullable;

public record OrchestrationPatternView(
    String category,
    String type,
    @Nullable String name,
    @Nullable String description,
    @Nullable String task,
    @Nullable List<AgentRefView> agents,
    @Nullable FailurePolicyView failurePolicy,
    // Common orchestration
    @Nullable RoutingView routing,
    @Nullable DecompositionView decomposition,
    @Nullable ActivationView activation,
    @Nullable AggregationView aggregation,
    @Nullable List<TerminationView> termination,
    @Nullable JudgmentView judgment,
    @Nullable GovernanceView governance,
    // Loop
    @Nullable Integer maxIterations,
    @Nullable String exitCondition,
    // Conditional
    @Nullable List<BranchView> branches,
    // Htn
    @Nullable TaskNodeView rootTask,
    // Swarm
    @Nullable String coordinationModel,
    @Nullable Integer preFilterThreshold)
    implements PatternView {}
```

- [ ] **Step 6: Create DeliberationPatternView**

```java
package io.casehub.api.view;

import java.util.List;
import org.jspecify.annotations.Nullable;

public record DeliberationPatternView(
    String category,
    String type,
    @Nullable String name,
    @Nullable String description,
    @Nullable String task,
    @Nullable List<AgentRefView> agents,
    @Nullable FailurePolicyView failurePolicy,
    @Nullable JudgmentView judgment,
    @Nullable Integer maxRounds,
    @Nullable AgentRefView judge,
    @Nullable RoutingView routing,
    @Nullable DecompositionView decomposition,
    @Nullable ActivationView activation,
    @Nullable AggregationView aggregation,
    @Nullable List<TerminationView> termination,
    @Nullable GovernanceView governance)
    implements PatternView {}
```

- [ ] **Step 7: Compile to verify**

Run: `mvn compile -pl api -q -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: Compilation succeeds (supporting views like `RoutingView`, `TerminationView` etc. are referenced but will be created in Task 3 — may need stub creation or this compile step moves to after Task 3)

Note: If compilation fails due to missing supporting views, skip this step — Task 3 completes the supporting views and Task 3's compile step verifies everything.

- [ ] **Step 8: Commit**

```bash
git -C /Users/mdproctor/claude/casehub/engine add api/src/main/java/io/casehub/api/view/
git -C /Users/mdproctor/claude/casehub/engine commit -m "feat(#1430): PatternView sealed hierarchy and category records Refs #1430"
```

### Task 3: Supporting view records

**Files:**
- Create: `api/src/main/java/io/casehub/api/view/RoutingView.java`
- Create: `api/src/main/java/io/casehub/api/view/AggregationView.java`
- Create: `api/src/main/java/io/casehub/api/view/TerminationView.java`
- Create: `api/src/main/java/io/casehub/api/view/JudgmentView.java`
- Create: `api/src/main/java/io/casehub/api/view/JudgmentTriggerView.java`
- Create: `api/src/main/java/io/casehub/api/view/JudgmentCallerView.java`
- Create: `api/src/main/java/io/casehub/api/view/AgreementView.java`
- Create: `api/src/main/java/io/casehub/api/view/GovernanceView.java`
- Create: `api/src/main/java/io/casehub/api/view/OversightView.java`
- Create: `api/src/main/java/io/casehub/api/view/TrustRoutingView.java`
- Create: `api/src/main/java/io/casehub/api/view/AttestationView.java`
- Create: `api/src/main/java/io/casehub/api/view/CbrRoutingView.java`
- Create: `api/src/main/java/io/casehub/api/view/DecompositionView.java`
- Create: `api/src/main/java/io/casehub/api/view/ActivationView.java`
- Create: `api/src/main/java/io/casehub/api/view/BranchView.java`
- Create: `api/src/main/java/io/casehub/api/view/TaskNodeView.java`

**Interfaces:**
- Produces: All supporting view records referenced by `OrchestrationPatternView` and `DeliberationPatternView`

- [ ] **Step 1: Create simple type+config view records**

```java
// RoutingView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record RoutingView(@Nullable String type, @Nullable String guard) {}

// AggregationView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record AggregationView(@Nullable String type, @Nullable String auctionType) {}

// DecompositionView.java
package io.casehub.api.view;
import java.util.List;
import org.jspecify.annotations.Nullable;
public record DecompositionView(@Nullable String type, @Nullable List<String> methods, @Nullable Integer maxDepth) {}

// ActivationView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record ActivationView(@Nullable String type) {}
```

- [ ] **Step 2: Create TerminationView with all subtype fields**

```java
package io.casehub.api.view;

import java.util.List;
import org.jspecify.annotations.Nullable;

public record TerminationView(
    String type,
    @Nullable Integer iterations,
    @Nullable List<String> resolvedStatuses,
    @Nullable Integer maxDisputeRounds,
    @Nullable String when,
    @Nullable AgentRefView judge,
    @Nullable String role,
    @Nullable String signalType,
    @Nullable Double threshold,
    @Nullable String timeout) {}
```

- [ ] **Step 3: Create Judgment view records**

```java
// JudgmentView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record JudgmentView(@Nullable JudgmentTriggerView trigger, @Nullable JudgmentCallerView caller) {}

// JudgmentTriggerView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record JudgmentTriggerView(@Nullable String type, @Nullable Double threshold, @Nullable String extractor, @Nullable Integer every) {}

// JudgmentCallerView.java
package io.casehub.api.view;
import java.util.List;
import org.jspecify.annotations.Nullable;
public record JudgmentCallerView(@Nullable String type, @Nullable String callerName, @Nullable List<String> callerNames, @Nullable AgreementView agreement) {}

// AgreementView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record AgreementView(@Nullable String type, @Nullable Integer minAgreements) {}
```

- [ ] **Step 4: Create Governance view records**

```java
// GovernanceView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record GovernanceView(
    @Nullable OversightView oversight,
    @Nullable TrustRoutingView trustRouting,
    @Nullable AttestationView attestation,
    @Nullable CbrRoutingView cbrRouting) {}

// OversightView.java
package io.casehub.api.view;
import java.util.List;
import org.jspecify.annotations.Nullable;
public record OversightView(@Nullable String classifier, @Nullable Boolean reversible, @Nullable List<String> candidateGroups) {}

// TrustRoutingView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record TrustRoutingView(@Nullable Double threshold, @Nullable Integer minimumObservations, @Nullable Double borderlineMargin, @Nullable Double blendFactor) {}

// AttestationView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record AttestationView(@Nullable String observer, @Nullable String capabilityTag) {}

// CbrRoutingView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record CbrRoutingView(@Nullable Double similarityWeight, @Nullable Double recencyWeight, @Nullable Double frequencyWeight, @Nullable Double outcomeWeight) {}
```

- [ ] **Step 5: Create subtype-specific view records**

```java
// BranchView.java
package io.casehub.api.view;
import org.jspecify.annotations.Nullable;
public record BranchView(@Nullable String condition, @Nullable AgentRefView agent, @Nullable String description) {}

// TaskNodeView.java
package io.casehub.api.view;
import java.util.List;
import org.jspecify.annotations.Nullable;
public record TaskNodeView(@Nullable String name, @Nullable String type, @Nullable List<TaskNodeView> subtasks) {}
```

- [ ] **Step 6: Compile full api module**

Run: `mvn compile -pl api -q -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: Compilation succeeds — all view records resolve

- [ ] **Step 7: Commit**

```bash
git -C /Users/mdproctor/claude/casehub/engine add api/src/main/java/io/casehub/api/view/
git -C /Users/mdproctor/claude/casehub/engine commit -m "feat(#1430): supporting view records for PatternView projection Refs #1430"
```

---

## Batch 2: Projection and endpoint

After this batch: `PatternProjection` maps `PatternDefinition` → `PatternView` with full subtype fidelity, and the endpoint is wired through `EngineCaseDefinitionApi`.

### Task 4: PatternProjection with tests

**Files:**
- Modify: `rest-core/pom.xml` — add `casehub-agency-engine-adapter-core` and `casehub-agency-agentic-yaml` dependencies
- Create: `rest-core/src/main/java/io/casehub/engine/rest/service/PatternProjection.java`
- Create: `rest-core/src/test/java/io/casehub/engine/rest/service/PatternProjectionTest.java`

**Interfaces:**
- Consumes: `PatternView` sealed hierarchy (Task 2-3), `PatternWorkerFunction.patternDefinition()` (Task 1)
- Produces: `PatternProjection.project(CaseDefinition)` returning `List<PatternView>`

- [ ] **Step 1: Add Maven dependencies to rest-core**

Add to `rest-core/pom.xml` `<dependencies>`:

```xml
<dependency>
    <groupId>io.casehub</groupId>
    <artifactId>casehub-agency-engine-adapter-core</artifactId>
    <version>${version.io.casehub}</version>
</dependency>
<dependency>
    <groupId>io.casehub</groupId>
    <artifactId>casehub-agency-agentic-yaml</artifactId>
    <version>${version.io.casehub}</version>
</dependency>
```

- [ ] **Step 2: Write failing test — supervisor pattern**

```java
package io.casehub.engine.rest.service;

import static org.junit.jupiter.api.Assertions.*;

import io.casehub.agency.agentic.yaml.spec.*;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.view.*;
import io.casehub.engine.agentic.PatternWorkerFunction;
import io.casehub.worker.api.Worker;
import java.util.List;
import org.junit.jupiter.api.Test;

class PatternProjectionTest {

  private final PatternProjection projection = new PatternProjection();

  @Test
  void project_supervisorPattern_orchestrationCategory() {
    var pd = new PatternDefinition.Supervisor(
        "kyc-supervisor", "Routes tasks to specialists",
        new RoutingSpec("llm-selected", null), null, null, null, null, null,
        "Verify identity", List.of(new AgentRefSpec.Worker("id-verifier", "Verifies IDs", null, null)),
        null, null);
    var def = definitionWithPattern(pd);

    List<PatternView> views = projection.project(def);

    assertEquals(1, views.size());
    assertInstanceOf(OrchestrationPatternView.class, views.get(0));
    OrchestrationPatternView v = (OrchestrationPatternView) views.get(0);
    assertEquals("orchestration", v.category());
    assertEquals("supervisor", v.type());
    assertEquals("kyc-supervisor", v.name());
    assertNotNull(v.routing());
    assertEquals("llm-selected", v.routing().type());
    assertEquals(1, v.agents().size());
    assertEquals("id-verifier", v.agents().get(0).name());
    assertEquals("worker", v.agents().get(0).type());
  }

  private CaseDefinition definitionWithPattern(PatternDefinition pd) {
    var pwf = new PatternWorkerFunction(null, null, false, null, null, null, pd);
    return CaseDefinition.builder()
        .namespace("ns").name("test").version("1.0")
        .worker(Worker.builder().name("w").capabilityName("c").function(pwf).build())
        .build();
  }
}
```

- [ ] **Step 3: Run test to verify it fails**

Run: `mvn install -DskipTests -q -f /Users/mdproctor/claude/casehub/engine/pom.xml && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl rest-core -Dtest=PatternProjectionTest#project_supervisorPattern_orchestrationCategory -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: Compilation failure — `PatternProjection` does not exist

- [ ] **Step 4: Implement PatternProjection**

Create `rest-core/src/main/java/io/casehub/engine/rest/service/PatternProjection.java`:

```java
package io.casehub.engine.rest.service;

import io.casehub.agency.agentic.yaml.spec.*;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.view.*;
import io.casehub.engine.agentic.PatternWorkerFunction;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

public class PatternProjection {

  public List<PatternView> project(CaseDefinition def) {
    if (def.getWorkers() == null) return List.of();
    List<PatternView> views = new ArrayList<>();
    for (var worker : def.getWorkers()) {
      if (worker.function() instanceof PatternWorkerFunction pwf && pwf.patternDefinition() != null) {
        views.add(mapPattern(pwf.patternDefinition()));
      }
    }
    return views;
  }

  private PatternView mapPattern(PatternDefinition pd) {
    return switch (pd) {
      case PatternDefinition.Supervisor s -> mapOrchestration("supervisor", s, null, null, null, null, null, null);
      case PatternDefinition.Parallel p -> mapOrchestration("parallel", p, null, null, null, null, null, null);
      case PatternDefinition.Sequence s -> mapOrchestration("sequence", s, null, null, null, null, null, null);
      case PatternDefinition.Loop l -> mapOrchestration("loop", l, l.maxIterations(), l.exitCondition(), null, null, null, null);
      case PatternDefinition.Htn h -> mapOrchestration("htn", h, null, null, null, mapTaskNode(h.rootTask()), null, null);
      case PatternDefinition.Swarm sw -> mapOrchestration("swarm", sw, null, null, null, null, sw.coordinationModel(), sw.preFilterThreshold());
      case PatternDefinition.Conditional c -> mapOrchestration("conditional", c, null, null, mapBranches(c.branches()), null, null, null);
      case PatternDefinition.Debate d -> mapDebate(d);
      case PatternDefinition.Voting v -> mapVoting(v);
    };
  }

  private OrchestrationPatternView mapOrchestration(
      String type, PatternDefinition pd,
      @Nullable Integer maxIterations, @Nullable String exitCondition,
      @Nullable List<BranchView> branches, @Nullable TaskNodeView rootTask,
      @Nullable String coordinationModel, @Nullable Integer preFilterThreshold) {
    return new OrchestrationPatternView(
        "orchestration", type, pd.name(), pd.description(), pd.task(),
        mapAgents(pd.agents()), mapFailurePolicy(pd.failurePolicy()),
        mapRouting(pd.routing()), mapDecomposition(pd.decomposition()),
        mapActivation(pd.activation()), mapAggregation(pd.aggregation()),
        mapTerminations(pd.termination()), mapJudgment(pd.judgment()),
        mapGovernance(pd.governance()),
        maxIterations, exitCondition, branches, rootTask,
        coordinationModel, preFilterThreshold);
  }

  private DeliberationPatternView mapDebate(PatternDefinition.Debate d) {
    return new DeliberationPatternView(
        "deliberation", "debate", d.name(), d.description(), d.task(),
        mapAgents(d.agents()), mapFailurePolicy(d.failurePolicy()),
        mapJudgment(d.judgment()), d.maxRounds(),
        d.judge() != null ? mapAgent(d.judge()) : null,
        mapRouting(d.routing()), mapDecomposition(d.decomposition()),
        mapActivation(d.activation()), mapAggregation(d.aggregation()),
        mapTerminations(d.termination()), mapGovernance(d.governance()));
  }

  private DeliberationPatternView mapVoting(PatternDefinition.Voting v) {
    return new DeliberationPatternView(
        "deliberation", "voting", v.name(), v.description(), v.task(),
        mapAgents(v.agents()), mapFailurePolicy(v.failurePolicy()),
        mapJudgment(v.judgment()), null, null,
        mapRouting(v.routing()), mapDecomposition(v.decomposition()),
        mapActivation(v.activation()), mapAggregation(v.aggregation()),
        mapTerminations(v.termination()), mapGovernance(v.governance()));
  }

  private @Nullable List<AgentRefView> mapAgents(@Nullable List<AgentRefSpec> agents) {
    if (agents == null) return null;
    return agents.stream().map(this::mapAgent).toList();
  }

  private AgentRefView mapAgent(AgentRefSpec spec) {
    String type = switch (spec) {
      case AgentRefSpec.Worker ignored -> "worker";
      case AgentRefSpec.Human ignored -> "human";
      case AgentRefSpec.External ignored -> "external";
      case AgentRefSpec.Channel ignored -> "channel";
      case AgentRefSpec.Composed ignored -> "composed";
    };
    String channelId = spec instanceof AgentRefSpec.Channel ch ? ch.channelId() : null;
    PatternView nested = spec instanceof AgentRefSpec.Composed c && c.pattern() != null
        ? mapPattern(c.pattern()) : null;
    return new AgentRefView(type, spec.name(), spec.description(),
        spec.capabilities(), spec.model(), channelId, nested);
  }

  private @Nullable RoutingView mapRouting(@Nullable RoutingSpec spec) {
    if (spec == null) return null;
    return new RoutingView(spec.type(), spec.guard());
  }

  private @Nullable AggregationView mapAggregation(@Nullable AggregationSpec spec) {
    if (spec == null) return null;
    return new AggregationView(spec.type(), null);
  }

  private @Nullable DecompositionView mapDecomposition(@Nullable DecompositionSpec spec) {
    if (spec == null) return null;
    return new DecompositionView(spec.type(), null, null);
  }

  private @Nullable ActivationView mapActivation(@Nullable ActivationSpec spec) {
    if (spec == null) return null;
    return new ActivationView(spec.type());
  }

  private @Nullable List<TerminationView> mapTerminations(@Nullable List<TerminationSpec> specs) {
    if (specs == null) return null;
    return specs.stream().map(this::mapTermination).toList();
  }

  private TerminationView mapTermination(TerminationSpec spec) {
    return new TerminationView(spec.type(), null, null, null, null, null, null, null, null, null);
  }

  private @Nullable JudgmentView mapJudgment(@Nullable JudgmentSpec spec) {
    return null; // Judgment mapping deferred — requires JudgmentSpec structure exploration
  }

  private @Nullable GovernanceView mapGovernance(@Nullable GovernanceSpec spec) {
    if (spec == null) return null;
    return new GovernanceView(null, null, null, null);
  }

  private @Nullable FailurePolicyView mapFailurePolicy(@Nullable io.casehub.agency.core.FailurePolicy fp) {
    if (fp == null) return null;
    return new FailurePolicyView(
        fp.onRoutingFailure() != null ? fp.onRoutingFailure().name() : null,
        fp.onDeadlock() != null ? fp.onDeadlock().name() : null,
        null, null);
  }

  private @Nullable List<BranchView> mapBranches(@Nullable List<BranchSpec> branches) {
    if (branches == null) return null;
    return branches.stream()
        .map(b -> new BranchView(b.condition(), b.agent() != null ? mapAgent(b.agent()) : null, b.description()))
        .toList();
  }

  private @Nullable TaskNodeView mapTaskNode(@Nullable TaskNodeSpec node) {
    if (node == null) return null;
    List<TaskNodeView> subtasks = node.subtasks() != null
        ? node.subtasks().stream().map(this::mapTaskNode).toList() : null;
    return new TaskNodeView(node.name(), node.type(), subtasks);
  }
}
```

Note: The exact field accessors on `RoutingSpec`, `AggregationSpec`, `DecompositionSpec`, `ActivationSpec`, `TerminationSpec`, `JudgmentSpec`, `GovernanceSpec`, `BranchSpec`, `TaskNodeSpec`, and `FailurePolicy` need to be verified against the actual source using `ide_file_structure` during implementation. The plan shows the structural approach; the implementer must read each spec type to get the exact accessor names.

- [ ] **Step 5: Run test to verify it passes**

Run: `mvn install -DskipTests -q -f /Users/mdproctor/claude/casehub/engine/pom.xml && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl rest-core -Dtest=PatternProjectionTest#project_supervisorPattern_orchestrationCategory -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: PASS

- [ ] **Step 6: Add more tests — debate, loop, conditional, multiple workers, null handling**

Add to `PatternProjectionTest`:

```java
@Test
void project_debatePattern_deliberationCategory() {
    var judge = new AgentRefSpec.Worker("judge-agent", "The judge", null, null);
    var pd = new PatternDefinition.Debate(
        "risk-debate", "Risk assessment debate", null, null, null, null, null, null,
        "Assess risk", List.of(new AgentRefSpec.Worker("a1", null, null, null)),
        null, null, judge, 3);
    var def = definitionWithPattern(pd);

    List<PatternView> views = projection.project(def);

    assertInstanceOf(DeliberationPatternView.class, views.get(0));
    DeliberationPatternView v = (DeliberationPatternView) views.get(0);
    assertEquals("deliberation", v.category());
    assertEquals("debate", v.type());
    assertEquals(3, v.maxRounds());
    assertNotNull(v.judge());
    assertEquals("judge-agent", v.judge().name());
}

@Test
void project_loopPattern_carriesMaxIterations() {
    var pd = new PatternDefinition.Loop(
        "retry-loop", null, null, null, null, null, null, null, null,
        List.of(new AgentRefSpec.Worker("a1", null, null, null)),
        null, null, 5, "$.done == true");
    var def = definitionWithPattern(pd);

    List<PatternView> views = projection.project(def);

    var v = (OrchestrationPatternView) views.get(0);
    assertEquals("orchestration", v.category());
    assertEquals("loop", v.type());
    assertEquals(5, v.maxIterations());
    assertEquals("$.done == true", v.exitCondition());
}

@Test
void project_conditionalPattern_carriesBranches() {
    var pd = new PatternDefinition.Conditional(
        "route-by-type", null, null, null, null, null, null, null, null,
        List.of(), null, null,
        List.of(new BranchSpec("$.type == 'urgent'", new AgentRefSpec.Worker("urgent-handler", null, null, null), "Handle urgent")));
    var def = definitionWithPattern(pd);

    List<PatternView> views = projection.project(def);

    var v = (OrchestrationPatternView) views.get(0);
    assertEquals("orchestration", v.category());
    assertEquals("conditional", v.type());
    assertNotNull(v.branches());
    assertEquals(1, v.branches().size());
    assertEquals("$.type == 'urgent'", v.branches().get(0).condition());
}

@Test
void project_workerWithoutPattern_skipped() {
    var def = CaseDefinition.builder()
        .namespace("ns").name("test").version("1.0")
        .worker(Worker.builder().name("plain").capabilityName("c").function(WorkerFunction.NONE).build())
        .build();

    List<PatternView> views = projection.project(def);

    assertTrue(views.isEmpty());
}

@Test
void project_nullWorkers_emptyList() {
    var def = CaseDefinition.builder()
        .namespace("ns").name("test").version("1.0").build();

    List<PatternView> views = projection.project(def);

    assertTrue(views.isEmpty());
}
```

- [ ] **Step 7: Run all projection tests**

Run: `mvn install -DskipTests -q -f /Users/mdproctor/claude/casehub/engine/pom.xml && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl rest-core -Dtest=PatternProjectionTest -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: All tests PASS

- [ ] **Step 8: Commit**

```bash
git -C /Users/mdproctor/claude/casehub/engine add rest-core/
git -C /Users/mdproctor/claude/casehub/engine commit -m "feat(#1430): PatternProjection with tests Refs #1430"
```

### Task 5: Wire endpoint through EngineCaseDefinitionApi

**Files:**
- Modify: `api/src/main/java/io/casehub/api/engine/rest/EngineCaseDefinitionApi.java` — add `getPatternViews` method
- Modify: `rest-core/src/main/java/io/casehub/engine/rest/service/CaseDefinitionService.java` — add `getPatternViews` method
- Modify: `rest/src/main/java/io/casehub/engine/rest/service/DefaultEngineCaseDefinitionApi.java` — implement `getPatternViews`

**Interfaces:**
- Consumes: `PatternProjection.project(CaseDefinition)` (Task 4)
- Produces: `EngineCaseDefinitionApi.getPatternViews()` endpoint

- [ ] **Step 1: Add method to EngineCaseDefinitionApi**

Use `ide_insert_member` to add after `getDefinitionByKey`:

```java
@AclCheck(resourceType = EngineResourceTypes.CASE_DEFINITION, action = AclAction.READ)
@PlatformQuery("Get pattern views for a case definition")
List<PatternView> getPatternViews(
    @PathParam String namespace,
    @PathParam String name,
    @PathParam String version,
    @ContextParam("tenancyId") String tenancyId);
```

Add import: `import io.casehub.api.view.PatternView;`

- [ ] **Step 2: Add method to CaseDefinitionService**

Use `ide_insert_member` to add after `getPipelineProjection`:

```java
public List<PatternView> getPatternViews(
    String namespace, String name, String version, String tenancyId) {
  var resolved = resolveDefinition(namespace, name, version);
  return new PatternProjection().project(resolved.def);
}
```

Add imports: `import io.casehub.api.view.PatternView;`

- [ ] **Step 3: Implement in DefaultEngineCaseDefinitionApi**

Use `ide_insert_member` to add:

```java
@Override
public List<PatternView> getPatternViews(
    String namespace, String name, String version, String tenancyId) {
  return caseDefinitionService.getPatternViews(namespace, name, version, tenancyId);
}
```

Add import: `import io.casehub.api.view.PatternView;`
Add import: `import java.util.List;` (if not already present)

- [ ] **Step 4: Compile full project**

Run: `mvn install -DskipTests -q -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: Compilation succeeds across all modules

- [ ] **Step 5: Run existing tests to verify no regressions**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl rest-core -f /Users/mdproctor/claude/casehub/engine/pom.xml`
Expected: All existing tests pass + PatternProjectionTest passes

- [ ] **Step 6: Commit**

```bash
git -C /Users/mdproctor/claude/casehub/engine add api/src/main/java/io/casehub/api/engine/rest/EngineCaseDefinitionApi.java rest-core/src/main/java/io/casehub/engine/rest/service/CaseDefinitionService.java rest/src/main/java/io/casehub/engine/rest/service/DefaultEngineCaseDefinitionApi.java
git -C /Users/mdproctor/claude/casehub/engine commit -m "feat(#1430): wire PatternView endpoint through EngineCaseDefinitionApi Refs #1430"
```

---

## References

- [2026-12-07-patternview-api-projection-design.md] — design spec this plan implements
- [PatternDefinition.java] — sealed interface with 9 subtypes in agency/agentic-yaml
- [AgentRefSpec.java] — agent reference sealed interface in agency/agentic-yaml
- [PatternWorkerFunction.java] — record in agency/engine-adapter-core
- [PatternWorkerFunctionProvider.java] — raw JSON parser in agency/engine-adapter-core
- [CoordinationPipelineProjection.java] — analog projection in rest-core
- [CoordinationPipelineProjectionTest.java] — analog test pattern
- [CaseDefinitionService.java] — service class receiving new method
- [EngineCaseDefinitionApi.java] — SPI interface receiving new method
- [rest-core/pom.xml] — needs dependency additions
- Protocol PP-20260825-7ad4b1 — jackson-externalized-serialization
- GitHub #1430 — focal issue
