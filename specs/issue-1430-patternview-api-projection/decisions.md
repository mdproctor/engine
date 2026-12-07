# Decisions — #1430 PatternView API Projection

## D1: Pattern category scope

**Choice:** Full front-end taxonomy (all 7 categories)
**Alternatives:**
- PatternDefinition only (orchestration + deliberation) — tighter scope but front-end needs the full taxonomy
- PatternDefinition + category enum — middle ground but still misses perception/social/optimisation structure
**Rationale:** Front-end PatternCategory discriminated union expects all 7 categories. Building the full taxonomy now means the API contract is stable even before all categories have data sources wired in.
**Trade-offs:** Categories without data sources (perception, social, optimisation) will return empty until agent-level data is wired in.
**Sources:** mosaic-core/src/types/patterns/index.ts (PatternCategory union), PatternDefinition.java (sealed interface)
**Exploration:** quick
**Status:** captured

## D2: Endpoint location

**Choice:** CaseDefinitionService
**Alternatives:**
- New PatternResource — more modular but adds SPI overhead for a projection that's conceptually part of definition metadata
- Extend CaseDefinitionView — adds weight to every definition query
**Rationale:** Keeps definition-related projections together. CoordinationPipelineProjection already lives here. Add getPatternViews method to CaseDefinitionService and EngineCaseDefinitionApi.
**Trade-offs:** CaseDefinitionService grows; if patterns become a primary surface, may warrant extraction later.
**Sources:** CaseDefinitionService.java:290 (getPipelineProjection), EngineCaseDefinitionApi.java
**Exploration:** quick
**Status:** captured

## D3: Data access path

**Choice:** Store PatternDefinition on PatternWorkerFunction
**Alternatives:**
- Re-deserialize from raw JSON — avoids cross-repo change but adds re-parsing and needs raw JSON exposure
- Project from compiled model — no cross-repo changes but loses spec-level detail the front-end needs
**Rationale:** PatternWorkerFunctionProvider already has the raw JSON. Deserializing PatternDefinition and storing it on the record is a small change that gives the projection clean, type-safe access to all spec fields.
**Trade-offs:** Cross-repo change in agency/engine-adapter-core. Couples PatternWorkerFunction to spec types (already coupled via PatternType).
**Sources:** PatternWorkerFunctionProvider.java:46 (raw JSON parsing), PatternWorkerFunction.java:27 (record definition)
**Exploration:** quick
**Depends on:** D1 (scope determines what data needs to flow through)
**Status:** captured

## D4: Unreachable categories handling

**Choice:** Project what's reachable, placeholder for the rest
**Alternatives:**
- Wire agent-level data — touches agency module integration, significant scope increase
- Narrow to reachable only — API contract would need breaking changes later
**Rationale:** Building the view taxonomy for all 7 categories means the API shape is stable. Orchestration, deliberation, governance, and communication are populated from PatternDefinition. Perception, social, and optimisation return empty lists until agent-level data is connected.
**Trade-offs:** Some categories return empty data. Front-end needs to handle this gracefully.
**Sources:** WorldDefinition.java (perception), CognitionDefinition.java (social), PromptOptimisationDefinition.java (optimisation)
**Exploration:** quick
**Depends on:** D1 (full taxonomy scope), D3 (data access determines what's reachable)
**Status:** captured
