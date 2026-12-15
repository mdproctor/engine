## D1: Restoration scope

**Choice:** Full fidelity — persist and restore all in-memory state so post-hydration is indistinguishable from pre-restart
**Alternatives:**
- Minimum viable — fix hydration race, 7 missing fields, compound parent/child, completionIndex only. Faster but leaves gaps (definitionStates, requires, focus, budget lost on restart)
- Minimum + derivable rebuild — persist only non-derivable state, rebuild the rest. Same fidelity but relies on derivation logic being correct for every field
**Rationale:** Plan model is the execution backbone — partial restoration means partial correctness. Compounds with lost generation counters re-adapt, lost requires thresholds re-fire, lost focus misleads strategies.
**Trade-offs:** More entities and write points than minimum viable. Worth it for correctness guarantees.
**Sources:** PLAN-11 (audit), DefaultCasePlanModel field inventory (15 structures), BlackboardRegistry.CaseEntry fields
**Exploration:** quick
**Status:** captured

## D2: Persistence strategy

**Choice:** Relational JPA entities — each concept gets a table with proper columns
**Alternatives:**
- Event replay — rebuild from GOAL_DECOMPOSED/PLAN_ADAPTED/PLAN_DEEPENED events. Conceptually clean but slower hydration, ordering-sensitive, events weren't designed for recovery
- JSON snapshot — one blob per case. Fast upsert but opaque to queries and schema evolution needs migration logic
**Rationale:** Queryable, evolvable, consistent with existing PlanItemEntity pattern. Event replay would require redesigning event payloads to carry full state; JSON snapshots fight JPA's strengths.
**Trade-offs:** More entities (CompoundDefinitionEntity, CasePlanModelStateEntity) and more write points vs event replay's single-event-stream approach. Acceptable — plan model writes are low-frequency relative to reads.
**Sources:** PlanItemEntity pattern, PERS-F9 (fields already in PlanItemSaveRequest but not persisted)
**Exploration:** quick
**Status:** captured

## D3: Hydration ownership

**Choice:** BlackboardRegistry.getOrCreate() owns hydration — computeIfAbsent lambda loads and rebuilds
**Alternatives:**
- CaseInstanceLoader orchestrates — centralises all rehydration but introduces coupling and leaves direct BlackboardRegistry callers vulnerable to the empty-entry bug
**Rationale:** Self-contained — any caller that touches the plan model gets a hydrated result. Eliminates the PLAN-11 race where getOrCreate installs an empty entry before get() can hydrate. Follows the same pattern CaseInstanceLoader uses for cases.
**Trade-offs:** BlackboardRegistry becomes heavier (depends on PlanItemStore, CaseDefinitionRegistry). Previously it was a pure in-memory cache.
**Sources:** PLAN-11 (hydration race), CaseInstanceLoader pattern (#1393)
**Exploration:** quick
**Status:** captured

## D4: Entity model — compound vs plan item separation

**Choice:** Separate CompoundDefinitionEntity for compound structure; PlanItemEntity extended with missing fields
**Alternatives:**
- PlanItem rows with type discriminator — fewer entities but overloads PlanItem with two concerns (instance lifecycle + compound structure)
- Both entities linked — compound also has PlanItems for lifecycle tracking. Full separation but more joins
**Rationale:** Compounds are definitions (structural, scoped, with completion semantics). PlanItems are instances (dispatched, completed, faulted). Different lifecycles, different query patterns. A compound can exist with zero PlanItems (pre-dispatch) or many (after decomposition).
**Trade-offs:** Two entity types to manage in persistence. Worth it for the clean conceptual separation.
**Sources:** PlanItemDefinition sealed interface (Primitive vs Compound), DefaultCasePlanModel.definitions map
**Exploration:** quick
**Status:** captured

## D5: PlanItem.restore() scope

**Choice:** Widen restore() to accept all statuses
**Alternatives:**
- Separate reconstruction paths (restorePending, restoreCompleted, restoreFaulted) — more explicit but more surface area
**Rationale:** One restore path with status-specific post-processing (PENDING → agenda, COMPLETED → completionIndex derivation). Consistent with how the in-memory model already handles items — status is just a field, not a type.
**Trade-offs:** restore() loses its current safety check (only RUNNING/DELEGATED). Acceptable — the check was there because only DELEGATED items were restored, not because other statuses are invalid to restore.
**Sources:** PlanItem.restore() current implementation, PlanItemRestorer
**Exploration:** quick
**Status:** captured

## D6: CompletionIndex persistence

**Choice:** Derive completionIndex from persisted PlanItems at hydration time — no new table
**Alternatives:**
- Dedicated CompletionIndexEntity table — explicit but duplicates information derivable from PlanItems + bindings
- workerName column on PlanItemEntity — avoids new table but adds a column for derived data
**Rationale:** Each PlanItem already has a bindingName which maps to a worker via the CaseDefinition. The index can be rebuilt at hydration without additional persistence. One less table to maintain, and the index is always consistent with the actual items.
**Trade-offs:** Hydration needs access to the CaseDefinition to map bindings → workers. This is acceptable since we're already re-deriving requiresMetadata from the definition (D7).
**Depends on:** D3 (hydration in getOrCreate needs CaseDefinition access)
**Sources:** BlackboardRegistry.CaseEntry.completionIndex, CaseDefinition binding → worker mapping
**Exploration:** quick
**Status:** captured

## D7: Configuration vs runtime state persistence

**Choice:** Re-derive configuration (requiresMetadata, scopedBindings) from CaseDefinition; only persist runtime state (requiresThresholdTriggered, focus, budget, adaptationGenerations)
**Alternatives:**
- Persist everything independently — more robust if definitions change between restarts, but duplicates definition data
**Rationale:** Configuration comes from the CaseDefinition which is immutable for a running case. Duplicating it in persistence adds write points and risks divergence. Runtime state (what has fired, what generation we're on) can't be derived.
**Trade-offs:** If a CaseDefinition is updated between restarts (hot-reload), the re-derived config might differ. This is acceptable — hot-reload of running case definitions is not a supported scenario.
**Depends on:** D3 (hydration needs CaseDefinition access)
**Sources:** BindingRequires (from CaseDefinition), DefaultCasePlanModel.requiresMetadata
**Exploration:** quick
**Status:** captured

## D8: SPI boundary for compound persistence

**Choice:** Extend PlanItemStore with compound methods (saveCompoundDefinition, findCompoundsByCaseId, etc.)
**Alternatives:**
- New CompoundDefinitionStore SPI — cleaner separation but two SPIs, two JPA implementations, two in-memory implementations, more wiring
- CasePlanModelStore SPI — broader abstraction wrapping both, but larger refactor of existing callers
**Rationale:** Single SPI for all plan persistence keeps injection simple. The methods are conceptually related — both serve plan model durability. The in-memory and JPA implementations already handle plan items; adding compound methods is a natural extension.
**Trade-offs:** PlanItemStore grows from 5 methods to ~11. The name becomes slightly misleading (it stores compounds too). Acceptable — rename to PlanModelStore is a future option.
**Sources:** PlanItemStore SPI (common-core), JpaPlanItemStore, InMemoryPlanItemStore
**Exploration:** quick
**Status:** captured
