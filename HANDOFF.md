# HANDOFF — casehub-engine

## Last Session

Designed and began implementing the core serialisation architecture (#1386, parent #1379). Nine architectural decisions captured, validated by standard decision review and standard spec review (6 review rounds total). Implementation plan written (15 tasks, 5 batches). Batches 1-2 completed: foundation types (CaseMutation, MutationResult, CaseMutationSubmitter, CaseInstanceCache.remove, WorkerExecutionManager.cancel, WorkflowExecutionCompleted.attemptId breaking change) and loader infrastructure (CaseInstanceMapper, PropagationContext column, CaseInstanceLoader).

## Immediate Next Step

Start Batch 3 — the serialiser widening. This is L/High: extract `TerminalCleanupCoordinator` from `CaseStatusChangedHandler`, then widen `CaseEvaluationSerializer` with full `CaseMutation` support, pre-validation, error taxonomy, and `faultCase()`. Read the spec §3.3 carefully before starting — the review added significant detail around `faultCase()`, `terminalCleanup()`, and `CaseStatusChangedHandler` migration.

## References

- Spec: `docs/specs/issue-1386-core-serialisation-architecture/2026-11-30-core-serialisation-architecture-design.md`
- Plan: `$WORKSPACE/plans/2026-11-30-core-serialisation-architecture.md`
- Decisions: `$WORKSPACE/specs/issue-1379-case-must-never-hang/decisions.md`
- Audit: `.notes/reviews/2026-11-28-engine-audit/PLAN.md`
- Diary: `docs/blog/2026-11-30-mdp01-the-serialiser-that-cases-deserve.md`
