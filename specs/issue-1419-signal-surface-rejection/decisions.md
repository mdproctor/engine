## D1: Rejection mechanism — exception vs return value

**Choice:** Throw `SignalRejectedException` from the handler
**Alternatives:**
- Return `SignalResult` from `signal()` — requires changing the public API return type from void, breaking all implementors
**Rationale:** Already the established pattern for typed signals in `CaseHubRuntimeImpl.signal(UUID, SignalType<T>, T)`. Keeps `CaseHubRuntime.signal()` void, no interface change needed.
**Trade-offs:** Callers must catch the exception if they want to handle rejection gracefully rather than letting it propagate
**Sources:** `CaseHubRuntimeImpl.java:184-186` (typed signal precedent), `SignalReceivedEventHandler.java:139-141` (current silent drop)
**Exploration:** quick
**Status:** captured

## D2: Scope of rejection — terminal only vs all non-active states

**Choice:** Throw only for terminal states (COMPLETED, FAULTED, CANCELLED, COMPENSATED)
**Alternatives:**
- Throw for all non-active states including SUSPENDED, COMPENSATING, COMPENSATION_FAULTED — conflates permanent rejection with temporary unavailability
**Rationale:** Terminal cases will never accept signals again — hard rejection is appropriate. SUSPENDED cases may resume, so silent drop (or a future retry mechanism) is more appropriate.
**Trade-offs:** SUSPENDED signal drops remain silent — callers still can't distinguish "applied" from "dropped for suspended case"
**Sources:** `CaseStatus.java:52-53` (terminal set), issue #1419 (scoped to terminal)
**Exploration:** quick
**Status:** captured
