## D1: Reconstruct reachedGoalNames from EventLog

**Choice:** Scan GOAL_REACHED events during rehydrate() and repopulate the in-memory set
**Alternatives:**
- Persist as JSON array column — avoids EventLog query but adds schema migration
- Defer to separate issue — #1392 added the dedup set as an optimization
**Rationale:** Data already exists in EventLog; no schema change needed; query cost bounded by number of goals per case (typically small); only runs on cache miss
**Trade-offs:** One additional EventLog query per rehydrated case
**Sources:** Explore agent analysis (reachedGoalNames gap), #1392 implementation
**Exploration:** quick
**Status:** captured

## D2: Dual-path context recovery in loader

**Choice:** Preserve dual-path approach — check for durable context store factory first, fall back to snapshot recovery
**Alternatives:**
- Snapshot-only recovery — simpler loader, fewer dependencies, but removes durable store support
**Rationale:** Durable stores exist for cases with very large contexts; removing support is a semantic change outside this issue's scope. Previously decided in #1386 design discussions.
**Trade-offs:** Loader needs CaseDefinitionRegistry and StrategyResolver as dependencies
**Sources:** #1386 spec §3.5, prior design discussion
**Exploration:** quick
**Status:** captured
