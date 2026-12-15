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

**Choice:** BlackboardRegistry owns hydration using the actual CaseInstanceLoader pattern: hydrate externally, then insert atomically via `putIfAbsent`
**Alternatives:**
- Hydrate inside `computeIfAbsent` lambda — creates unnecessary DB round-trip on new case creation; `computeIfAbsent` can't call `indexForCompletion()` because the entry doesn't exist in the map yet
- CaseInstanceLoader orchestrates — centralises all rehydration but introduces coupling and leaves direct BlackboardRegistry callers vulnerable to the empty-entry bug
**Rationale:** CaseInstanceLoader (#1393) checks cache, loads from repository, hydrates *outside* the cache, then inserts the fully-rehydrated object via `computeIfAbsent`. Same pattern here: `getOrCreate` checks the map, on miss builds a fully-hydrated CaseEntry (loading PlanItems, compounds, state from the store), then atomically inserts via `putIfAbsent` — discarding the hydrated object if another thread won the race. New cases hit no DB (store returns empty); restarted cases get full hydration. The `get()` lazy-hydration path is removed — `getOrCreate` is the single entry point.
**Trade-offs:** BlackboardRegistry becomes heavier (depends on PlanModelStore, CaseDefinitionRegistry). Previously it was a pure in-memory cache. `getOrCreate` signature changes to accept CaseDefinition (needed for D6/D7 derivation).
**Sources:** PLAN-11 (hydration race), CaseInstanceLoader.load() actual pattern (#1393), decision review R1-01/R1-02
**Exploration:** quick
**Status:** revised

## D4: Entity model — compound vs plan item separation

**Choice:** Separate CompoundDefinitionEntity for compound structure and runtime state; PlanItemEntity extended with missing fields
**Alternatives:**
- PlanItem rows with type discriminator — fewer entities but overloads PlanItem with two concerns (instance lifecycle + compound structure)
- Both entities linked — compound also has PlanItems for lifecycle tracking. Full separation but more joins
**Rationale:** Compounds are definitions (structural, scoped, with completion semantics). PlanItems are instances (dispatched, completed, faulted). Different lifecycles, different query patterns. A compound can exist with zero PlanItems (pre-dispatch) or many (after decomposition).
**CompoundDefinitionEntity columns:** compoundId (PK), caseId, name, status (execution state — PENDING/RUNNING/COMPLETED/FAULTED), generation (adaptation generation counter, R1-08), parentCompoundId (nullable, for nested compounds), completionSemantics (string), dispatchMode (enum), planningStrategy (string), repeatable (boolean), scopedBindings (JSON — only for adapted compounds), tenancyId. EntryCondition and exitCondition expressions are NOT persisted — they come from the CaseDefinition for original compounds and are set programmatically by adaptation code which re-applies them on replay (R1-05).
**Trade-offs:** Two entity types to manage in persistence. Worth it for the clean conceptual separation.
**Sources:** PlanItemDefinition sealed interface (Primitive vs Compound), DefaultCasePlanModel.definitions map, decision review R1-05/R1-08
**Exploration:** quick
**Status:** revised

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

**Choice:** Re-derive configuration from CaseDefinition for non-adapted compounds; use persisted CompoundDefinitionEntity state for adapted compounds. Only persist runtime state that can't be derived.
**Alternatives:**
- Persist everything independently — more robust if definitions change between restarts, but duplicates definition data
- Always re-derive from CaseDefinition — breaks for adapted compounds whose structure differs from the original definition
**Rationale:** Non-adapted compounds have their structure, requiresMetadata, and scopedBindings defined in the CaseDefinition (immutable for a running case). Adapted compounds (`replaceCompound`, `promoteToCompound`) override this structure — their children, completion semantics, and scoped bindings are owned by the adaptation, not the CaseDefinition. At hydration: if a CompoundDefinitionEntity exists for a compound ID, its persisted structure takes precedence. If no entity exists (non-adapted compound from the original definition), re-derive from CaseDefinition.
**Trade-offs:** Hydration must distinguish adapted from non-adapted compounds. The CompoundDefinitionEntity's presence is the discriminator — original compounds from the CaseDefinition have no entity rows, adapted compounds do. This is clean but means the hydration code has two paths.
**Depends on:** D3 (hydration needs CaseDefinition access), D4 (CompoundDefinitionEntity persists adapted structure)
**Sources:** BindingRequires (from CaseDefinition), DefaultCasePlanModel.requiresMetadata, DefaultCasePlanModel.replaceCompound/promoteToCompound, decision review R1-06
**Exploration:** quick
**Status:** revised

## D8: SPI boundary for compound persistence

**Choice:** Rename PlanItemStore to PlanModelStore and extend with compound and state methods
**Alternatives:**
- New CompoundDefinitionStore SPI — cleaner separation but two SPIs, two JPA implementations, two in-memory implementations, more wiring
- Keep PlanItemStore name and defer rename — deferred technical debt on a shared SPI boundary (R1-12)
**Rationale:** Single SPI for all plan persistence keeps injection simple. The methods are conceptually related — both serve plan model durability. Renaming now (from PlanItemStore to PlanModelStore) prevents permanent confusion in a SPI shared across all runtime implementations. The rename is mechanical — 3 implementations and injection sites.
**Trade-offs:** Rename touches all existing callers of PlanItemStore. Acceptable — this is a pre-release project with no backward compatibility constraints.
**Sources:** PlanItemStore SPI (common-core), JpaPlanItemStore, InMemoryPlanItemStore, decision review R1-12
**Exploration:** quick
**Status:** revised
