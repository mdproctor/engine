# Signal Rejection for Terminal Cases — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use
> subagent-driven-development (recommended) or executing-plans to
> implement this plan task-by-task. Each task follows TDD
> (test-driven-development) and uses ide-tooling for structural
> editing. Steps use checkbox (`- [ ]`) syntax for tracking.

**Focal issue:** #1419 — signal() should surface rejection for terminal cases
**Issue group:** #1419

**Goal:** Throw `SignalRejectedException` when signalling a terminal case, so callers can distinguish accepted from rejected signals. REST endpoint returns 409 Conflict.

**Architecture:** `SignalReceivedEventHandler.resolveInstanceWithRetry()` throws instead of returning null for terminal states. Exception propagates through the reactor and runtime to callers. A new `SignalRejectedExceptionMapper` maps to 409 at the REST layer.

**Tech Stack:** Quarkus 3.39.3, Jakarta REST, AssertJ

## Global Constraints

- `SignalRejectedException` already exists at `io.casehub.api.model.SignalRejectedException`
- Terminal states: COMPLETED, FAULTED, CANCELLED, COMPENSATED (via `CaseStatus.isTerminal()`)
- Non-terminal non-active states (SUSPENDED, COMPENSATING, COMPENSATION_FAULTED) retain silent-drop behavior — out of scope

---

## Batch 1: Throw and map SignalRejectedException for terminal cases

### Task 1: Handler throws SignalRejectedException for terminal cases

**Files:**
- Modify: `runtime/src/main/java/io/casehub/engine/runtime/engine/handler/SignalReceivedEventHandler.java:129-171`
- Test: `runtime/src/test/java/io/casehub/engine/SignalTerminalRejectionTest.java`

**Interfaces:**
- Consumes: `CaseInstanceCache`, `CaseHubRuntime.signal()`, `CaseStatus.isTerminal()`
- Produces: `SignalRejectedException` thrown when case is terminal (consumed by REST mapper in Task 2)

- [ ] **Step 1: Write failing integration test**

Create `runtime/src/test/java/io/casehub/engine/SignalTerminalRejectionTest.java`:

```java
package io.casehub.engine;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.casehub.api.engine.CaseHubRuntime;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.Goal;
import io.casehub.api.model.GoalExpression;
import io.casehub.api.model.GoalKind;
import io.casehub.api.model.SignalRejectedException;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class SignalTerminalRejectionTest {

  @Inject CaseHubRuntime runtime;
  @Inject CaseInstanceCache caseInstanceCache;

  @Test
  void signalToCompletedCaseThrowsSignalRejectedException() {
    CaseDefinition definition =
        CaseDefinition.builder()
            .namespace("test")
            .name("signal-rejection")
            .version("1.0")
            .goal(
                Goal.builder()
                    .name("done")
                    .kind(GoalKind.ACHIEVE)
                    .condition(".done == true")
                    .build(),
                GoalExpression.required("done"))
            .build();

    UUID caseId = runtime.startCase(definition, Map.of());

    await()
        .atMost(5, TimeUnit.SECONDS)
        .until(() -> {
          var instance = caseInstanceCache.get(caseId);
          return instance != null && instance.getState() == CaseStatus.RUNNING;
        });

    runtime.signal(caseId, "done", true);

    await()
        .atMost(5, TimeUnit.SECONDS)
        .until(() -> {
          var instance = caseInstanceCache.get(caseId);
          return instance != null && instance.getState() == CaseStatus.COMPLETED;
        });

    assertThatThrownBy(() -> runtime.signal(caseId, "afterDone", "too-late"))
        .isInstanceOf(SignalRejectedException.class)
        .hasMessageContaining("terminal");
  }

  @Test
  void bulkSignalToCompletedCaseThrowsSignalRejectedException() {
    CaseDefinition definition =
        CaseDefinition.builder()
            .namespace("test")
            .name("signal-rejection-bulk")
            .version("1.0")
            .goal(
                Goal.builder()
                    .name("done")
                    .kind(GoalKind.ACHIEVE)
                    .condition(".done == true")
                    .build(),
                GoalExpression.required("done"))
            .build();

    UUID caseId = runtime.startCase(definition, Map.of());

    await()
        .atMost(5, TimeUnit.SECONDS)
        .until(() -> {
          var instance = caseInstanceCache.get(caseId);
          return instance != null && instance.getState() == CaseStatus.RUNNING;
        });

    runtime.signal(caseId, "done", true);

    await()
        .atMost(5, TimeUnit.SECONDS)
        .until(() -> {
          var instance = caseInstanceCache.get(caseId);
          return instance != null && instance.getState() == CaseStatus.COMPLETED;
        });

    assertThatThrownBy(() -> runtime.signal(caseId, Map.of("x", "y")))
        .isInstanceOf(SignalRejectedException.class)
        .hasMessageContaining("terminal");
  }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=SignalTerminalRejectionTest -q`
Expected: FAIL — signal returns without throwing

- [ ] **Step 3: Modify handler to throw for terminal states**

In `SignalReceivedEventHandler.resolveInstanceWithRetry()`, replace the null-return for terminal states with a throw. The method has two places that return null with the "Ignoring signal" log — both the initial check (line 140) and the retry-loop check (line 163).

Change both occurrences of:
```java
LOG.warnf("Ignoring signal '%s' for caseId=%s — case is %s", label, caseId, state);
return null;
```
to:
```java
if (state.isTerminal()) {
  throw new SignalRejectedException(
      "Signal '" + label + "' rejected — case " + caseId + " is in terminal state: " + state);
}
LOG.warnf("Ignoring signal '%s' for caseId=%s — case is %s", label, caseId, state);
return null;
```

Add import: `import io.casehub.api.model.SignalRejectedException;`

- [ ] **Step 4: Propagate exception from catch blocks**

In `onSignalReceived`, `onBulkSignalReceived`, and `onTypedSignalReceived`, the `catch (Exception e)` blocks swallow all exceptions. Add re-throw for `SignalRejectedException` before the catch:

Change each method's try/catch from:
```java
} catch (Exception e) {
    LOG.errorf(e, "Failed to process signal ...", ...);
}
```
to:
```java
} catch (SignalRejectedException e) {
    throw e;
} catch (Exception e) {
    LOG.errorf(e, "Failed to process signal ...", ...);
}
```

Apply to all three methods: `onSignalReceived` (line 94), `onBulkSignalReceived` (line 107), `onTypedSignalReceived` (line 124).

- [ ] **Step 5: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -Dtest=SignalTerminalRejectionTest -q`
Expected: PASS

- [ ] **Step 6: Run full runtime test suite**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl runtime -q`
Expected: All tests pass — existing signal tests should not break since they signal active cases

- [ ] **Step 7: Commit**

```bash
git add runtime/src/main/java/io/casehub/engine/runtime/engine/handler/SignalReceivedEventHandler.java
git add runtime/src/test/java/io/casehub/engine/SignalTerminalRejectionTest.java
git commit -m "feat(#1419): throw SignalRejectedException for terminal case signals

Refs #1419"
```

### Task 2: SignalRejectedExceptionMapper → 409 Conflict

**Files:**
- Create: `rest/src/main/java/io/casehub/engine/rest/exception/SignalRejectedExceptionMapper.java`
- Test: `rest/src/test/java/io/casehub/engine/rest/exception/SignalRejectedExceptionMapperTest.java`

**Interfaces:**
- Consumes: `SignalRejectedException` (from Task 1), `ProblemDetail` record
- Produces: HTTP 409 Conflict response with ProblemDetail body

- [ ] **Step 1: Write failing test**

Create `rest/src/test/java/io/casehub/engine/rest/exception/SignalRejectedExceptionMapperTest.java`:

```java
package io.casehub.engine.rest.exception;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.model.SignalRejectedException;
import io.casehub.engine.rest.dto.ProblemDetail;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

class SignalRejectedExceptionMapperTest {

  private final SignalRejectedExceptionMapper mapper = new SignalRejectedExceptionMapper();

  @Test
  void mapsToConflict409() {
    Response response =
        mapper.toResponse(new SignalRejectedException("Case is in terminal state: COMPLETED"));

    assertThat(response.getStatus()).isEqualTo(409);

    ProblemDetail detail = (ProblemDetail) response.getEntity();
    assertThat(detail.title()).isEqualTo("Signal rejected");
    assertThat(detail.status()).isEqualTo(409);
    assertThat(detail.detail()).contains("COMPLETED");
  }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `mvn install -DskipTests -q && TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl rest -Dtest=SignalRejectedExceptionMapperTest -q`
Expected: FAIL — class not found

- [ ] **Step 3: Create the exception mapper**

Create `rest/src/main/java/io/casehub/engine/rest/exception/SignalRejectedExceptionMapper.java`:

```java
package io.casehub.engine.rest.exception;

import io.casehub.api.model.SignalRejectedException;
import io.casehub.engine.rest.dto.ProblemDetail;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.ExceptionMapper;
import jakarta.ws.rs.ext.Provider;

@Provider
public class SignalRejectedExceptionMapper implements ExceptionMapper<SignalRejectedException> {

  @Override
  public Response toResponse(SignalRejectedException exception) {
    return Response.status(409)
        .entity(new ProblemDetail("Signal rejected", 409, exception.getMessage()))
        .build();
  }
}
```

- [ ] **Step 4: Run test to verify it passes**

Run: `TESTCONTAINERS_RYUK_DISABLED=true mvn test -pl rest -Dtest=SignalRejectedExceptionMapperTest -q`
Expected: PASS

- [ ] **Step 5: Commit**

```bash
git add rest/src/main/java/io/casehub/engine/rest/exception/SignalRejectedExceptionMapper.java
git add rest/src/test/java/io/casehub/engine/rest/exception/SignalRejectedExceptionMapperTest.java
git commit -m "feat(#1419): add SignalRejectedExceptionMapper → 409 Conflict

Refs #1419"
```

## References

- [2026-12-01-signal-rejection-design.md] — design spec this plan implements
- `runtime/.../handler/SignalReceivedEventHandler.java:129-171` — handler throw site
- `rest/.../exception/IllegalStateExceptionMapper.java` — mapper pattern to follow
- `runtime/src/test/.../SignalGoalCompletionTest.java` — integration test pattern
- `rest/src/test/.../CatchAllExceptionMapperTest.java` — mapper unit test pattern
- `api/.../model/SignalRejectedException.java` — existing exception class
- GitHub #1419 — focal issue
- GitHub #1387 — parent investigation
