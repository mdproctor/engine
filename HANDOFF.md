# HANDOFF — casehub-engine

## Last Session

Delivered Batch 3 (serialiser widening) and half of Batch 4 (handler migrations) for #1386/#1379. Batch 3: extracted TerminalCleanupCoordinator (22 cleanup operations, individual try-catch) from CaseStatusChangedHandler, then widened CaseEvaluationSerializer to implement CaseMutationSubmitter with pre-validation, error taxonomy, and faultCase(). Batch 4: migrated CaseContextChangedEventHandler to CaseMutation.Evaluation (settlement tracking internalized) and added attemptId generation to WorkerScheduleEventHandler. Review caught a faultCase oldStatus bug — fixed.

## Immediate Next Step

Start Task 11 — WorkflowExecutionCompletedHandler migration. This is L/High: the most complex handler (200-line handle method). Restructure into core path (context output, event log, resumption) as Consumer<CaseInstance>, and observer sections (personality, experience, compliance, goal recording) in individual try-catch. Submit CaseMutation.Completion with attemptId. Read spec §4 handler migration catalogue carefully before starting.

## References

- Spec: `docs/specs/issue-1386-core-serialisation-architecture/2026-11-30-core-serialisation-architecture-design.md`
- Plan: `$WORKSPACE/plans/2026-11-30-core-serialisation-architecture.md`
- Decisions: `$WORKSPACE/specs/issue-1379-case-must-never-hang/decisions.md`
- Work notes: `.notes/queue/phase-1-test-harness/WORK-NOTES.md`
- Diary: `docs/blog/2026-11-30-mdp01-the-serialiser-that-cases-deserve.md`

## Known Issues

- `SignalDedupExtendedTest` CDI failure (pre-existing TenantContextManager ambiguity from H2PersistenceProducers) blocks full @QuarkusTest suite
- `MAX_TRANSIENT_RETRIES` and `eventLogRepository` on serialiser declared but unused — deferred to Batch 4+
