# Work Notes — #1434 Pagination hasMore inaccurate after ACL filtering

## Completed

- Over-fetch fix in `CaseService.listCases()`: fetches `size * 2 + 1` rows instead of `size + 1`, uses DB exhaustion to determine `hasMore` conservatively
- Three tests added to `CaseServiceAclTest`: correct after ACL filtering, false when DB exhausted, conservatively true when uncertain
- IntelliJ reformat of `DefaultEngineCaseDefinitionApi` (whitespace only)

## Branch

`issue-1434-pagination-hasmore-acl` — 1 commit, ready to land.

## Design decision

Over-fetch with conservative `hasMore` chosen over pre-resolve accessible IDs (SPI changes) or document-as-best-effort (doesn't fix the bug). The error direction matters: false `hasMore=false` is data-loss UX; false `hasMore=true` just produces an extra empty page.
