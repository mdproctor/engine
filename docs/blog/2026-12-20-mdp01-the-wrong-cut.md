---
layout: post
title: "The Wrong Cut"
date: 2026-12-20
entry_type: note
subtype: diary
projects: [casehubio/engine]
tags: [architecture, coordination-api, noosproto, module-extraction]
series: noosproto
---

# The Wrong Cut

The original plan was straightforward: extract plan types from engine-api into
a new planning-api module so agency could depend on something thinner. Issue
#1432 had a five-step approach — create module, move 45 types, add transitive
dependency, verify build. Minimal blast radius.

I started by mapping what agency actually uses from the plan package. The answer
was revealing: agency's orchestration subsystems — routing, swarm, deliberation,
communication, all 18 of 21 packages — have zero plan imports. Plan types are
confined to `orchestration.decomposition/` and the HTN pattern builder. That's
it. Twenty files out of hundreds.

The deeper question: does NoosProto even need planning? It's LLM-driven. The
LLM reasons about what to do next — it doesn't build a `DagPlan` or populate
`TaskNode` graphs. Those are mechanical planning primitives for the engine's
case execution model. Extracting them wouldn't help NoosProto because NoosProto
doesn't use them.

## What Agency Actually Depends On

A census of engine-api's 587 types turned up something more interesting. Agency
uses 76 non-plan types from engine-api — coordination model types (roles,
topology, decision scopes), stigmergy and evolution model types (agent state,
circuit breakers, health scores), and SPIs for routing, judgment, observation,
and improvement. These are spread across the engine-api module alongside 335
types that agency never touches (case management, REST views, converters,
persistence).

The plan types were a red herring. The real coupling surface is the
coordination vocabulary — the primitives for how multiple actors work together
in a system that observes, adapts, and improves.

## The Right Cut: `casehub-coordination-api`

The natural module boundary isn't between "planning" and "everything else." It's
between coordination primitives that both engine and agency need, and
case-management types that only engine uses.

![Module dependency layers before and after extraction](images/coordination-api-layers.svg)

`casehub-coordination-api` holds the shared vocabulary:

- **Foundation types** — `ExecutorRef` (actor identity), `TaskDescriptor`,
  `TaskStatus`, `TaskSnapshot`
- **Coordination model** — roles, topology descriptors, decision scopes,
  communication modes, delegation
- **Stigmergy model** — agent work state, circuit breakers, swarm progress,
  health scores, evolution config
- **Improvement model** — improvement budgets, hypotheses, readiness
- **Governance SPIs** — routing, judgment, observation, coordination (in
  progress)

Engine-api depends on coordination-api and re-exports everything transitively.
Existing consumers see zero change. Agency-core will eventually depend on
coordination-api directly, cutting out 335 engine-specific types it never needed.

## Naming

"Orchestration" was the first candidate, but it implies centralized control.
Agency also does choreography (event-driven swarm, distributed agents) and
deliberation (peer-to-peer protocols). "Coordination" is the umbrella term that
covers all three — and the codebase already uses it throughout:
`CoordinationTopology`, `SwarmCoordinationListener`,
`CrossSwarmConvergenceEvaluator`. The module name matches the vocabulary the
types already use to describe themselves.

The existing `api.model.coordination` package moves into coordination-api
naturally — it's about coordination, living in the coordination module. No
naming collision; the package found its home.

## The `ExecutorRef` Moment

A detail that confirmed the partition was right: `ExecutorRef`'s own javadoc
already said "shared executor identity across all coordination models." The
types were describing themselves as coordination primitives before the module
existed. The extraction didn't impose a concept — it recognised one the codebase
had been expressing all along.

## What's In, What's Blocked

97 types moved so far, full reactor builds clean. The model layer is done. The
remaining SPI packages (routing, judgment, observation, improvement) each have
a handful of types that reference engine-specific types like `CaseDefinition`
or eidos types. Those stay in engine-api for now — split packages until the
references can be refactored or the dependencies accepted.

For NoosProto, the path is now clear: agency-core's coordination infrastructure
(18 of 21 subsystems) can depend on coordination-api with zero engine coupling.
The decomposition/HTN subsystem stays engine-dependent as an optional module.
The MCP server depends only on agency-core and coordination-api — no engine JAR
on the classpath.

## Where It Landed

The model layer moved cleanly — 97 types with no blockers. The SPI layer looked
messier. The initial estimate had blockers in every package: CaseDefinition,
eidos types, signal types, view DTOs. Maybe half the SPI types could move.

The estimate was wrong. Once prerequisite model types moved — signal,
enforcement, evaluation, event — their SPI types followed. What looked like a web
of dependencies was actually a chain: move the model, the SPI unlocks.

![Final extraction boundary](images/coordination-api-boundary.svg)

Seven of eleven SPI sub-packages moved entirely: coordination, stigmergy, event,
enforcement, evaluation, observation, improvement. Routing moved 54 of its 65
types. The remaining packages — judgment, mesh, recovery, and a handful of
routing types — all share the same blocker: `CaseDefinition`.

That's the boundary criterion the work surfaced. A type belongs in
coordination-api if it can be described without reference to `CaseDefinition` —
the engine's central concept, the thing that makes a case management engine
different from a generic coordination framework. Everything that touches
CaseDefinition is engine-specific. Everything that doesn't is coordination
infrastructure that agency, connectors, and any other consumer can use
independently.

226 types. Zero circular dependencies. The reactor builds clean. The existing api
module re-exports coordination-api transitively, so every current consumer sees
no change — the extraction is invisible from the outside.

## The Jandex Lesson

One gotcha for anyone doing similar extractions in a Quarkus reactor: the Spring
auto-configuration generator uses Jandex indexes to discover SPI interfaces and
match them to their implementations. When an interface moves to a new module that
lacks a Jandex index, the generator can't find it. It falls back to generating
`new InterfaceName()` — instantiating the interface directly. The build fails
with "is abstract; cannot be instantiated."

The error message points at the generated code, not at the missing index. Without
knowing how the generator discovers types, you'd chase the wrong file. The fix is
four lines in the new module's pom: the `jandex-maven-plugin` execution that
creates the index.
