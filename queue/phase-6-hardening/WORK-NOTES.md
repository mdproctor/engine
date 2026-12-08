# Phase 6 Hardening — Work Notes

## 2026-12-08 Session

### Completed (4 items, all done on branches, awaiting landing)

| Issue | Branch | Status |
|-------|--------|--------|
| #1429 | `issue-1429-agent-capability-ctor` | Already fixed on main — closed as resolved |
| #1410 | `issue-1410-llm-signal-sqlite-fixes` | 3 areas fixed, review fixes applied (sweep outside compute, empty IN guard) |
| #1405 | `issue-1405-rest-endpoint-correctness` | Root path, pagination, error mapping, goals endpoint fixed |
| #1412 | `issue-1412-cdi-event-adapter-audit` | Classification document written, core optimisation was already in place |

### Review findings addressed

- **Fixed:** `sweepDecayed` moved outside `ConcurrentHashMap.compute()` lambda (thread safety)
- **Fixed:** Empty `IN` collection guard (`1 = 0`), `typedValue(null)` null guard
- **Filed:** #1434 — pagination `hasMore` unreliable after ACL filtering
- **Filed:** #1435 — replace string-matching `IllegalStateExceptionMapper` with typed exceptions
- **Noted:** offset-to-page rounding (inherent in page-based backend), silent `capabilityName` drop (defensive, logged)

### Queue state

Queue drained. Next items are the two newly filed issues (#1434, #1435) plus whatever remains from the parent epic #1383.

### Next session

Run `work end` to land the 4 done items, squash branches, close issues, and publish the diary entry.
