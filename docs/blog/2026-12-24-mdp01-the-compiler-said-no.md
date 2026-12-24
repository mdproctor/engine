---
layout: post
title: "The Compiler Said No"
date: 2026-12-24
entry_type: note
subtype: diary
projects: [casehubio/engine, casehubio/agency]
tags: [architecture, coordination-api, noosproto, split-packages, refactoring]
series: noosproto
---

# The Compiler Said No

*Continues from [Where the Boundary Actually Is](2026-12-23-mdp01-where-the-boundary-actually-is.md).*

The design was done. Six batches of type moves, ~70 types, four split
packages to eliminate. The kind of work where you open IntelliJ, move
files, build between each batch, and go home. Five of the six batches
went exactly like that. The sixth taught me something.

## The Clean Batches

Batch 1 renamed every engine-side plan type from `engine.plan.*` to
`engine.planning.*`. Fifty-four types across api and common-core,
including their tests. The coordination-api's nine plan types
(DagPlan, TaskNode, DecompositionStrategy and their siblings) stayed
put. Split gone.

Batch 3 was the highest-impact single move. `ExecutorRef` — the shared
actor identity interface — went from `api.model` to
`api.model.coordination`. One type, 55 files updated. Every module
that injects or creates an executor reference got a new import line.
Agency needed its imports updated too, since it consumes
coordination-api as a compiled dependency — IntelliJ's refactoring
doesn't cross Maven module boundaries into downstream projects.

Batches 2, 4 and 5 were straightforward. Four views into
`api.view.improvement`. Eight agent-routing types into
coordination-api. Five engine-specific routing types into the new
`api.engine.routing` package. Build green after each.

## The Cascade

Batch 6 was supposed to fix ten misplaced types — engine-specific
types sitting in coordination-api that the end-to-end traces had
identified. `HumanTaskCandidates`, `WorkloadDataProvider`, the
`ImplementationRouting*` family, and six CBR types. All moved to
`api.engine.routing` in engine-api.

The build broke. Not engine — coordination-api itself.

`AgentRoutingContext` holds a `List<RetrievedExperience>`.
`RetrievedExperience` holds a `List<ExperiencePlanStep>`.
`CbrRetrievalResult` wraps `EnsembleConsensus`.
`ExperienceAnalyser` works with all of them. Four coordination-api
types referencing types I'd just moved into engine-api — a module
coordination-api cannot depend on.

![The cascade that blocked the move](images/cascade-dependency-block.svg)

The design had traced these types *downstream* through their
implementations and found engine-specific call chains. Correct — the
implementations live in engine runtime. But it hadn't traced
*upstream* through coordination-api's own consumers.
`AgentRoutingContext` is the core routing interface. It carries
experience data because routing decisions use it. That dependency
trumps the implementation analysis.

Six types went back: `RetrievedExperience`, `ExperienceAnalyser`,
`CbrRetrievalResult`, `ExperiencePlanStep`, `StepConsensusEntry`,
`EnsembleConsensus`. They're coordination infrastructure that happens
to carry engine-originated data. The `bindingName` field in
`ExperiencePlanStep` is real engine vocabulary — but
`AgentRoutingContext`'s structural dependency on it is more real.

Four stayed in engine-api: `HumanTaskCandidates`,
`WorkloadDataProvider`, `WorkloadSnapshot`, and the
`ImplementationRouting*` family. Their entire call chain — creation,
consumption, everything — lives in engine runtime. No
coordination-api type touches them.

`CandidateMatchingStrategy` also moved to engine-api — a correction
to the original design, which had placed it in coordination-api.
Its `match()` method takes `CandidateMatchingContext`, which carries
`CaseDefinition`. An interface whose parameter type lives in a
downstream module doesn't compile. The design trusted the type name;
the compiler checked the signature.

## The Final State

![Package ownership after split elimination](images/package-ownership-final.svg)

Zero split packages. Every package owned by exactly one module. The
boundary can answer "why is this type here?" for each of its types,
and the answer is structural, not aspirational.

The design was 90% right. The 10% it missed is the difference between
tracing implementations and tracing consumers. An implementation trace
tells you where a type's behaviour lives. A consumer trace tells you
where a type's *identity* lives — which module's types structurally
depend on it. When those disagree, the consumer wins. The compiler
doesn't care about your call-chain analysis.
