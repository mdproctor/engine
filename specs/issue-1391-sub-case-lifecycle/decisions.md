## D1: Fault scope for failed ungrouped child

**Choice:** Fault the PlanItem — compound/stage evaluation handles escalation
**Alternatives:**
- Fault parent case directly — simpler but bypasses compound evaluation and inconsistent with how other PlanItem failures propagate
- Configurable per-binding failurePolicy — more flexible but larger scope, YAGNI for now
**Rationale:** Consistent with how all other PlanItem failures work. The compound evaluation layer already handles FAULTED items (via evaluateCompletion/evaluateUnreachability). Faulting the case directly would skip that layer and treat sub-case failures differently from worker failures.
**Trade-offs:** A faulted PlanItem in a compound with FIRST_WINS semantics won't fault the case — the compound waits for other items. This is correct behavior but could surprise someone expecting immediate case failure.
**Sources:** SubCaseCompletionService.java:221-261 (ungrouped path), cancelPlanItemOnRejected (grouped rejection pattern), PLAN-05 finding
**Exploration:** quick
**Status:** captured
