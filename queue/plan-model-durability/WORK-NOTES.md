# Work Notes — #1395 Plan Model Durability

## Status: Done

All 7 implementation tasks complete. Code review findings fixed. Diary written.

## What was done

1. **SPI rename**: PlanItemStore → PlanModelStore (91 files, 86 references)
2. **PlanItemEntity**: 10 new columns (PERS-F9 fix + compensation/priority)
3. **New entities**: CompoundDefinitionEntity, PlanModelStateEntity with JPA + in-memory implementations
4. **PlanItem.restore()**: Widened to all statuses. PlanItemRestorer SURF-F7 fix — both HUMAN_TASK and JUDGMENT branches corrected
5. **BlackboardRegistry hydration**: Rewrite to hydrate-then-putIfAbsent pattern (PLAN-11 fix). CompletionIndex derived from executorName + EventLog SUBCASE_STARTED events. All 3 callers migrated. CDI/Spring wiring updated.
6. **Write points**: Compound mutations, focus/budget/requires persist eagerly. markConfigured unified with plan model state persistence.
7. **Integration tests**: 9 EngineRestartHarness tests covering field round-trip, completionIndex, compound persistence, state persistence, configured flag, hydration idempotency, judgment/human task targets.

## Code review fixes (commit 2f3dc2094)

- C1: priority restoration (was hardcoded 0)
- C2: PENDING items now added to agenda during hydration
- C3: Compound definitions registered from CompoundDefinitionRecords
- C4: Focus/budget/requiresThresholdTriggered restored from state record
- C5: Unified state persistence — no race between configured and focus/budget
- M1: CANCELLED/OBSOLETE excluded from latestByBinding

## Follow-up issues filed

- **platform#1171** — Spring generator drift mapping for PlanModelStore (XS/Low)
- **engine#1454** — Non-adapted compound cold-start hydration (S/Med, queued after #1397)

## Known state

- Spring generator drift detection fails on runtime-spring module (platform#1171 — the implementations work, the mapping table needs updating in the platform repo)
- Pre-existing: 22 compilation errors in agency/agentic-yaml (unrelated)
- Pre-existing: 21 test failures in planning module (unrelated)

## Next in queue

- #1398 — Durable scheduler and DataStore repo (M/Med)
- #1397 — Eviction and queue labels (M/Med)
- #1454 — Non-adapted compound cold-start hydration (S/Med)
