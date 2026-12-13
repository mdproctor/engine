## D1: Goal deduplication strategy

**Choice:** In-memory Set on CaseInstance
**Alternatives:**
- Query EventLog each cycle — durable but adds DB I/O to every evaluation cycle
**Rationale:** Consistent with how the rest of the evaluation loop works (all in-memory state). A single re-fire after restart is harmless since evaluateCompletion is idempotent.
**Trade-offs:** Goals re-fire once after restart before settling
**Sources:** GoalReachedEventHandler.java:109-154 (evaluateCompletion idempotency), CaseContextChangedEventHandler.java:505-525 (goals method)
**Exploration:** quick
**Status:** captured

## D2: Diff strategy for bulk/context signals

**Choice:** Before/after snapshot diff on WORKING layer
**Alternatives:**
- Per-key applyAndDiff — more granular but requires changing the CaseContext API for setAll
- Track dirty flags on WritableLayer — requires new infrastructure
**Rationale:** Reuses existing snapshot/diff infrastructure. Captures the WORKING layer JsonNode before writes, compares after. Consistent pattern across all three sites (bulk signal, context signal, local rules).
**Trade-offs:** Slightly more memory (one extra JsonNode snapshot per write batch) — negligible for typical context sizes
**Sources:** SignalReceivedEventHandler.java:207-219 (typed signal diff pattern), CaseContextImpl.java:604-612 (snapshot deep copy)
**Exploration:** quick
**Status:** captured

## D3: changedKeys computation location

**Choice:** Compute once at top of evaluateAndDispatch, pass as parameter
**Alternatives:**
- Compute in observations, cache on CaseInstance — couples observation lifecycle to rule evaluation
**Rationale:** Both observations() and localRules() need the same changedKeys. Computing in observations() then recording history makes localRules()'s computation return empty (bug). One computation, two consumers.
**Trade-offs:** Method signatures gain a parameter — minor
**Sources:** CaseContextChangedEventHandler.java:1298-1335 (observations changedKeys), CaseContextChangedEventHandler.java:1400-1418 (localRules changedKeys)
**Exploration:** quick
**Status:** captured

## D4: Rule writes target

**Choice:** Write to caseInstance.getCaseContext() (live context), publish with fresh snapshot
**Alternatives:**
- Write to both snapshot and live — redundant and error-prone
**Rationale:** Consistent with ContextSignalEventHandler.handle (line 53) and publishByTarget.contextWrite (line 542) which both write to the live context. Writing to the snapshot copy means writes are lost on persistence/recovery.
**Trade-offs:** None — this is a correctness fix aligning with existing patterns
**Sources:** ContextSignalEventHandler.java:53 (live context write pattern), CaseContextChangedEventHandler.java:1480-1491 (current broken pattern)
**Exploration:** quick
**Status:** captured

## D5: Per-binding error handling

**Choice:** Try/catch per binding iteration, log and continue
**Alternatives:**
- Fail-fast (current behavior) — one bad expression kills all subsequent bindings
- Collect errors and report at end — adds complexity without benefit over log-and-continue
**Rationale:** Consistent with existing per-agent try/catch in observations (line 1371-1393) and localRules (line 1465-1477). One failing expression shouldn't prevent other bindings from evaluating.
**Trade-offs:** A binding with a persistent expression error will log on every cycle — mitigated by rate-limited logging
**Sources:** CaseContextChangedEventHandler.java:371-387 (binding loop), CaseContextChangedEventHandler.java:1371-1393 (observation try/catch pattern)
**Exploration:** quick
**Status:** captured
