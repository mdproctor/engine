# Work Notes — Sub-case lifecycle (#1391)

## 2026-12-13 — Session 1

### Completed

All three fixes from PLAN-05 and PLAN-14 implemented and tested:

1. **Fault propagation (PLAN-05):** `handleUngroupedCompletion` branches on `childStatus`. FAULTED/CANCELLED children skip output mapping, fault/cancel the parent PlanItem via `failPlanItem`. Generalised `cancelPlanItemOnRejected` → `failPlanItem(UUID, String, UUID, TaskStatus)`.

2. **SUBCASE_STARTED ordering (PLAN-14):** `onSubCaseSchedule` pre-generates `childCaseId`, writes SUBCASE_STARTED log before calling `startCase`. New `CaseHubRuntime.startCase` overload accepts pre-allocated UUID. Fire-and-forget completion moved after `startCase` succeeds. `resumeParentOnStartFailure` resumes parent if `startCase` fails.

3. **Cache-miss fallback (PLAN-14):** `loadParent` helper falls back to `CaseInstanceRepository.findByUuid` when cache misses.

### State

- Branch: `issue-1391-sub-case-lifecycle` — 7 commits, all tests green
- Issue #1391 marked done in queue
- Diary entry written
- Code review: clean — two nits (one fixed, one noted)
- Ready to land

### Next in queue

- #1392 Signal and goal loop semantics (M/Med) — not started
- #1449 Verify PLAN-09 binding resolution and PLAN-10 dispatch budget timing — queued
