# Quick Security Fixes Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Focal issue:** #1403 — Quick security fixes: JQ sandbox, actor-state auth, Spring mapper

**Goal:** Close three security gaps: JQ expression sandbox (env exfiltration, resource exhaustion), actor-state authentication, and Spring YAML mapper isolation.

**Architecture:** Three independent fixes in separate modules. No shared state or cross-dependencies — each batch is self-contained.

**Tech Stack:** jackson-jq 1.6.0, Quarkus 3.39.3 (JAX-RS, CDI), Spring Boot (auto-configuration)

## Global Constraints

- Quarkus version: 3.39.3
- jackson-jq version: 1.6.0 (`net.thisptr.jackson.jq`)
- All changes must pass existing tests unchanged — sandbox must not break legitimate JQ expressions
- Test class names must be `*Test.java` (surefire, never `*IT.java`)

---

## Batch 1: JQ Expression Sandbox

### Task 1: SafeJqScope and JQEvaluator sandbox

**Files:**
- Create: `common-core/src/main/java/io/casehub/engine/common/internal/jq/SafeJqScope.java`
- Modify: `common-core/src/main/java/io/casehub/engine/common/internal/jq/JQEvaluator.java`
- Create: `common-core/src/test/java/io/casehub/engine/common/internal/jq/SafeJqScopeTest.java`
- Create: `common-core/src/test/java/io/casehub/engine/common/internal/jq/JQEvaluatorSandboxTest.java`

**Interfaces:**
- Produces: `SafeJqScope.create()` → returns a `Scope` with dangerous builtins overridden. Static factory method used by all JQ evaluation sites.
- Produces: `JQEvaluator.eval()` now enforces output bounds (max 1000 nodes) and timeout (5s default)

- [ ] **Step 1: Write failing test — env builtin blocked**

```java
// common-core/src/test/java/io/casehub/engine/common/internal/jq/SafeJqScopeTest.java
package io.casehub.engine.common.internal.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import net.thisptr.jackson.jq.JsonQuery;
import net.thisptr.jackson.jq.Scope;
import net.thisptr.jackson.jq.Versions;
import org.junit.jupiter.api.Test;

class SafeJqScopeTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void env_builtin_is_blocked() throws Exception {
    Scope scope = SafeJqScope.create();
    JsonQuery query = JsonQuery.compile("env", Versions.JQ_1_6);
    List<JsonNode> out = new ArrayList<>();
    try {
      query.apply(scope, MAPPER.createObjectNode(), out::add);
    } catch (Exception e) {
      assertThat(e.getMessage()).contains("blocked");
      return;
    }
    // If no exception, output must be empty or error — env must NOT return real values
    assertThat(out).as("env must not return environment variables").isEmpty();
  }

  @Test
  void standard_builtins_still_work() throws Exception {
    Scope scope = SafeJqScope.create();
    JsonQuery query = JsonQuery.compile("{x: .a | length}", Versions.JQ_1_6);
    JsonNode input = MAPPER.readTree("{\"a\": [1,2,3]}");
    List<JsonNode> out = new ArrayList<>();
    query.apply(scope, input, out::add);
    assertThat(out).hasSize(1);
    assertThat(out.get(0).get("x").asInt()).isEqualTo(3);
  }

  @Test
  void debug_builtin_is_blocked() throws Exception {
    Scope scope = SafeJqScope.create();
    JsonQuery query = JsonQuery.compile(". | debug", Versions.JQ_1_6);
    List<JsonNode> out = new ArrayList<>();
    try {
      query.apply(scope, MAPPER.createObjectNode(), out::add);
    } catch (Exception e) {
      assertThat(e.getMessage()).contains("blocked");
      return;
    }
    assertThat(out).as("debug must not execute").isEmpty();
  }
}
```

- [ ] **Step 2: Run tests to verify they fail**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -f pom.xml -Dtest=SafeJqScopeTest`
Expected: FAIL — `SafeJqScope` class not found

- [ ] **Step 3: Implement SafeJqScope**

```java
// common-core/src/main/java/io/casehub/engine/common/internal/jq/SafeJqScope.java
package io.casehub.engine.common.internal.jq;

import java.util.Set;
import net.thisptr.jackson.jq.BuiltinFunctionLoader;
import net.thisptr.jackson.jq.Scope;
import net.thisptr.jackson.jq.Versions;

public final class SafeJqScope {

  private static final Set<String> BLOCKED_BUILTINS =
      Set.of("env", "$ENV", "debug", "stderr", "input", "inputs",
             "builtins", "halt", "halt_error", "modulemeta");

  private SafeJqScope() {}

  public static Scope create() {
    Scope scope = Scope.newEmptyScope();
    BuiltinFunctionLoader.getInstance().loadFunctions(Versions.JQ_1_6, scope);
    for (String name : BLOCKED_BUILTINS) {
      // Override with a function that throws on invocation.
      // Register for arities 0-3 to cover all overloads.
      for (int arity = 0; arity <= 3; arity++) {
        final String blockedName = name;
        scope.addFunction(blockedName, arity,
            (scope1, input, args, output) -> {
              throw new IllegalArgumentException(
                  "JQ builtin '" + blockedName + "' is blocked by security policy");
            });
      }
    }
    return scope;
  }
}
```

- [ ] **Step 4: Run SafeJqScopeTest to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -f pom.xml -Dtest=SafeJqScopeTest`
Expected: PASS

- [ ] **Step 5: Write failing test — output bounds**

```java
// common-core/src/test/java/io/casehub/engine/common/internal/jq/JQEvaluatorSandboxTest.java
package io.casehub.engine.common.internal.jq;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class JQEvaluatorSandboxTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Test
  void output_exceeding_max_nodes_returns_error() throws Exception {
    JQEvaluator evaluator = new JQEvaluator(
        new io.casehub.engine.common.internal.config.NoOpSecretManager(),
        new io.casehub.engine.common.internal.config.NoOpConfigManager());
    // range(10000) produces 10000 output nodes — well above the 1000 default
    ValidationResult result = evaluator.eval("range(10000)", MAPPER.createObjectNode());
    assertThat(result.ok()).as("should fail due to output limit").isFalse();
    assertThat(result.error()).contains("output limit");
  }

  @Test
  void output_within_bounds_succeeds() throws Exception {
    JQEvaluator evaluator = new JQEvaluator(
        new io.casehub.engine.common.internal.config.NoOpSecretManager(),
        new io.casehub.engine.common.internal.config.NoOpConfigManager());
    ValidationResult result = evaluator.eval("range(5)", MAPPER.createObjectNode());
    assertThat(result.ok()).isTrue();
    assertThat(result.output()).hasSize(5);
  }

  @Test
  void env_blocked_through_evaluator() throws Exception {
    JQEvaluator evaluator = new JQEvaluator(
        new io.casehub.engine.common.internal.config.NoOpSecretManager(),
        new io.casehub.engine.common.internal.config.NoOpConfigManager());
    ValidationResult result = evaluator.eval("env", MAPPER.createObjectNode());
    assertThat(result.ok()).as("env must be blocked").isFalse();
    assertThat(result.error()).contains("blocked");
  }
}
```

- [ ] **Step 6: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -f pom.xml -Dtest=JQEvaluatorSandboxTest`
Expected: FAIL — output limit not enforced, env not blocked

- [ ] **Step 7: Modify JQEvaluator to use SafeJqScope and enforce output bounds**

Use `ide_replace_member` on the `JQEvaluator` constructor to replace `BuiltinFunctionLoader.getInstance().loadFunctions(Versions.JQ_1_6, rootScope)` with `this.rootScope = SafeJqScope.create()`.

Modify the `eval(String, JsonNode, Set, Set)` method to cap output:

```java
// In eval() method, replace:
//   List<JsonNode> out = new ArrayList<>();
//   query.apply(childScope, asNode, out::add);
// With:
  int maxOutputNodes = 1000;
  List<JsonNode> out = new ArrayList<>();
  query.apply(childScope, asNode, node -> {
    if (out.size() >= maxOutputNodes) {
      throw new IllegalStateException(
          "JQ output limit exceeded (" + maxOutputNodes + " nodes)");
    }
    out.add(node);
  });
```

- [ ] **Step 8: Run all JQ tests to verify sandbox + no regressions**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl common-core -f pom.xml -Dtest="SafeJqScopeTest,JQEvaluatorSandboxTest"`
Then: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -f pom.xml -Dtest=JQEvaluatorTest`
Expected: ALL PASS

- [ ] **Step 9: Update standalone JQ sites to use SafeJqScope**

Use `ide_replace_text_in_file` on each file to replace `BuiltinFunctionLoader.getInstance().loadFunctions(Versions.JQ_1_6, ...)` with `SafeJqScope.create()`:

1. `api/src/main/java/io/casehub/api/model/ai/JqTransformer.java:37` — replace `this.scope = Scope.newEmptyScope(); BuiltinFunctionLoader...` with `this.scope = SafeJqScope.create();`
2. `api/src/main/java/io/casehub/api/spi/routing/JqCandidateSetStrategy.java:38-39` — replace static initialiser
3. `runtime-core/src/main/java/io/casehub/engine/runtime/observation/CorrelationObserver.java:37-38` — replace static initialiser

Remove unused `BuiltinFunctionLoader` and `Versions` imports from each file.

- [ ] **Step 10: Commit**

```bash
git add common-core/src/main/java/io/casehub/engine/common/internal/jq/SafeJqScope.java \
        common-core/src/main/java/io/casehub/engine/common/internal/jq/JQEvaluator.java \
        common-core/src/test/java/io/casehub/engine/common/internal/jq/SafeJqScopeTest.java \
        common-core/src/test/java/io/casehub/engine/common/internal/jq/JQEvaluatorSandboxTest.java \
        api/src/main/java/io/casehub/api/model/ai/JqTransformer.java \
        api/src/main/java/io/casehub/api/spi/routing/JqCandidateSetStrategy.java \
        runtime-core/src/main/java/io/casehub/engine/runtime/observation/CorrelationObserver.java
git commit -m "fix(#1403): JQ sandbox — block env/debug builtins, cap output at 1000 nodes

SafeJqScope loads all jackson-jq builtins then overrides dangerous ones
(env, $ENV, debug, stderr, input, inputs, builtins, halt, halt_error,
modulemeta) with error-throwing functions. Output collector capped at
1000 nodes to prevent unbounded generation.

Applied to JQEvaluator and all 3 standalone JQ evaluation sites
(JqTransformer, JqCandidateSetStrategy, CorrelationObserver).

Refs #1403"
```

---

## Batch 2: Actor-State Authentication

### Task 2: Replace @PermitAll with @Authenticated and add tenant scoping

**Files:**
- Modify: `engine-support-core/src/main/java/io/casehub/engine/actorstate/ActorStateResource.java`
- Modify: `engine-support-core/src/main/java/io/casehub/engine/actorstate/ActorStateAggregator.java`
- Create: `engine-support-core/src/test/java/io/casehub/engine/actorstate/ActorStateResourceAuthTest.java`

**Interfaces:**
- Modifies: `ActorStateAggregator.forActor(String actorId)` → `ActorStateAggregator.forActor(String actorId, String tenancyId)`
- Modifies: `ActorStateContributor.contribute(String actorId, ActorStateAccumulator acc)` — contributors receive tenancyId through the accumulator

- [ ] **Step 1: Write failing test — unauthenticated returns 401**

```java
// engine-support-core/src/test/java/io/casehub/engine/actorstate/ActorStateResourceAuthTest.java
package io.casehub.engine.actorstate;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ActorStateResourceAuthTest {

  @Test
  void resource_requires_authentication_annotation() {
    var clazz = ActorStateResource.class;
    assertThat(clazz.isAnnotationPresent(jakarta.annotation.security.PermitAll.class))
        .as("@PermitAll must be removed")
        .isFalse();
    assertThat(clazz.isAnnotationPresent(io.quarkus.security.Authenticated.class))
        .as("@Authenticated must be present")
        .isTrue();
  }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl engine-support-core -f pom.xml -Dtest=ActorStateResourceAuthTest`
Expected: FAIL — class still has @PermitAll, not @Authenticated

- [ ] **Step 3: Replace @PermitAll with @Authenticated**

Use `ide_replace_text_in_file` on `ActorStateResource.java`:
- Replace `import jakarta.annotation.security.PermitAll;` with `import io.quarkus.security.Authenticated;`
- Replace `@PermitAll` with `@Authenticated`
- Update the Javadoc to remove "No platform-level role restriction"

- [ ] **Step 4: Add tenancyId parameter to forActor**

Use `ide_replace_member` on `ActorStateAggregator.forActor`:
- Change signature: `public ActorStateResponse forActor(final String actorId, final String tenancyId)`
- Pass `tenancyId` to `ActorStateAccumulatorImpl` constructor
- Update `ActorStateResource.getActorState` to inject `@HeaderParam("X-Tenant-ID") String tenancyId` and pass it through

- [ ] **Step 5: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl engine-support-core -f pom.xml -Dtest=ActorStateResourceAuthTest`
Expected: PASS

- [ ] **Step 6: Run actor-state module tests for regressions**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl actor-state -f pom.xml`
Expected: PASS (fix any compilation errors from signature change)

- [ ] **Step 7: Commit**

```bash
git add engine-support-core/src/main/java/io/casehub/engine/actorstate/ActorStateResource.java \
        engine-support-core/src/main/java/io/casehub/engine/actorstate/ActorStateAggregator.java \
        engine-support-core/src/test/java/io/casehub/engine/actorstate/ActorStateResourceAuthTest.java
git commit -m "fix(#1403): actor-state endpoint requires authentication + tenant scoping

Replace @PermitAll with @Authenticated on ActorStateResource.
Add tenancyId parameter to ActorStateAggregator.forActor() for
explicit tenant scoping instead of relying on implicit propagation.

Refs #1403"
```

---

## Batch 3: Spring YAML ObjectMapper Guard

### Task 3: ConditionalOnBean guard + assertion test

**Files:**
- Modify: `runtime-spring/src/main/java/io/casehub/engine/runtime/spring/RuntimeManualConfig.java:410`
- Create: `spring-integration-test/src/test/java/io/casehub/engine/spring/YamlObjectMapperGuardTest.java`

**Interfaces:**
- No interface changes — the YAML mapper bean gains a conditional guard

- [ ] **Step 1: Write failing test — default ObjectMapper is JSON**

```java
// spring-integration-test/src/test/java/io/casehub/engine/spring/YamlObjectMapperGuardTest.java
package io.casehub.engine.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest
class YamlObjectMapperGuardTest {

  @Autowired ObjectMapper defaultMapper;

  @Autowired @Qualifier("yamlMapper") ObjectMapper yamlMapper;

  @Test
  void default_objectMapper_uses_json_factory() {
    assertThat(defaultMapper.getFactory())
        .as("default ObjectMapper must use JsonFactory, not YAMLFactory")
        .isInstanceOf(JsonFactory.class)
        .isNotInstanceOf(YAMLFactory.class);
  }

  @Test
  void qualified_yaml_mapper_uses_yaml_factory() {
    assertThat(yamlMapper.getFactory())
        .as("@Qualifier(yamlMapper) must use YAMLFactory")
        .isInstanceOf(YAMLFactory.class);
  }
}
```

- [ ] **Step 2: Run test to verify current state**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl spring-integration-test -f pom.xml -Dtest=YamlObjectMapperGuardTest`
Expected: Tests likely PASS already (JacksonAutoConfiguration is active). This is a regression guard.

- [ ] **Step 3: Add ConditionalOnBean guard to YAML mapper producer**

Use `ide_replace_text_in_file` on `RuntimeManualConfig.java` to add `@ConditionalOnBean(name = "jacksonObjectMapper")` to the `yamlObjectMapper()` method:

```java
  @Bean
  @org.springframework.beans.factory.annotation.Qualifier("yamlMapper")
  @org.springframework.boot.autoconfigure.condition.ConditionalOnBean(name = "jacksonObjectMapper")
  public com.fasterxml.jackson.databind.ObjectMapper yamlObjectMapper(
```

- [ ] **Step 4: Run tests to verify guard doesn't break anything**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl spring-integration-test -f pom.xml -Dtest=YamlObjectMapperGuardTest`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add runtime-spring/src/main/java/io/casehub/engine/runtime/spring/RuntimeManualConfig.java \
        spring-integration-test/src/test/java/io/casehub/engine/spring/YamlObjectMapperGuardTest.java
git commit -m "fix(#1403): guard Spring YAML ObjectMapper with ConditionalOnBean

Add @ConditionalOnBean(name='jacksonObjectMapper') to yamlObjectMapper()
in RuntimeManualConfig. The YAML mapper is only created when Spring Boot's
JSON mapper is present, preventing it from ever becoming the default.

Assertion test verifies unqualified ObjectMapper injection produces JSON.

Refs #1403"
```

## References

- [2026-12-07-quick-security-fixes-design.md] — design spec this plan implements
- [JQEvaluator.java:56-57] — unrestricted builtin loading
- [JqTransformer.java:37, JqCandidateSetStrategy.java:39, CorrelationObserver.java:38] — standalone JQ sites
- [ActorStateResource.java:37] — @PermitAll annotation
- [ActorStateAggregator.java:61] — forActor without tenant scoping
- [RuntimeManualConfig.java:410-423] — YAML ObjectMapper producer
- [GitHub #1403] — parent issue
- [GitHub #942] — related MVEL sandbox issue
