# Work Notes: #1431 — Add remaining PatternProjectionTest coverage

## 2026-12-08 — Session 1 (complete)

**Status:** Done. All three test cases implemented and passing.

### What was done

Added 3 test methods to `PatternProjectionTest.java` (rest-core):

1. **`project_htnPattern_recursiveTaskNodeMapping`** — HTN pattern with a compound TaskNodeSpec containing 2 primitives. Verifies recursive `mapTaskNode` mapping including name, type, and subtask count.

2. **`project_allAgentSubtypes_mappedCorrectly`** — All 5 `AgentRefSpec` subtypes (Worker, Human, External, Channel, Composed). Verifies `Channel.channelId` and `Composed.pattern` (recursive via nested Sequence pattern).

3. **`project_governanceDetail_carriesAllComponents`** — Full GovernanceSpec with all 4 sub-specs. Verifies every field on OversightView, TrustRoutingView, AttestationView, and CbrRoutingView.

### Review

Code review passed clean. Three minor Notes acknowledged (assertion depth on primitive subtasks null, description field, nested agent list) — all low-risk given production code is correct by exhaustive pattern match or direct pass-through.

### Branch

`issue-1431-pattern-projection-test` — 1 commit, ready to land.
