# Work Notes — #1435 Replace string-matching IllegalStateExceptionMapper with typed exceptions

## Completed

- Created `StateTransitionException extends IllegalStateException` in `api` module
- Updated `IllegalStateExceptionMapper`: `instanceof StateTransitionException` → 409, all other ISEs → 500. Removed dead `isClientError` method
- Updated `EngineExceptionHandler` (Spring): handles `StateTransitionException` → 409 specifically instead of all ISEs
- Converted throw sites: `CaseHubReactor` (cancel/suspend/resume — 3 sites), `CaseQueueService` (claim/release — 2 sites)
- Added `IllegalStateExceptionMapperTest` with 3 tests
- Also closed stale issue #1433 (Thread.sleep replacement — already landed on main)

## Branch

`issue-1435-typed-exception-mapper` — 1 commit, ready to land.

## Notes

The string-matched messages ("Invalid state transition", "Case is not in a valid state") were dead code — no throw sites used those exact strings. The mapper's `isClientError` never matched, so all ISEs were returning 500. The typed exception fixes this properly.
