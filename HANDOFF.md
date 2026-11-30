# HANDOFF — casehub-engine

## Last Session

Completed all 15 tasks across 5 batches for #1386 (Core serialisation architecture). This session delivered Tasks 11–15: WorkflowExecutionCompletedHandler migration (core/observer split), CaseStartedEventHandler and CaseTimeoutEnforcer migrations, cancel() on all three scheduler backends, CaseRecoveryParticipant for startup recovery, and snapshot-per-mutation durability. The implementation plan for #1386 is fully complete.

## Immediate Next Step

Branch has 20+ commits — needs squash review (`/git-squash`) before landing via `work end`. After landing #1386, the remaining Phase 2 epic items (#1387–#1392) are independent and can be tackled in separate branches.

## References

- Spec: `docs/specs/issue-1386-core-serialisation-architecture/2026-11-30-core-serialisation-architecture-design.md`
- Plan: `$WORKSPACE/plans/2026-11-30-core-serialisation-architecture.md`
- Work notes: `.notes/queue/phase-1-test-harness/WORK-NOTES.md`
- Diary: `docs/blog/2026-11-30-mdp01-the-serialiser-that-cases-deserve.md`

## Known Issues

- `SignalDedupExtendedTest` CDI failure (pre-existing TenantContextManager ambiguity from H2PersistenceProducers) blocks full @QuarkusTest suite
- `MAX_TRANSIENT_RETRIES` and `eventLogRepository` on serialiser declared but unused — transient retry deferred
