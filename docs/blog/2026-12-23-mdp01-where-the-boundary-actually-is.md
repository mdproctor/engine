---
layout: post
title: "Where the Boundary Actually Is"
date: 2026-12-23
entry_type: note
subtype: diary
projects: [casehubio/engine, casehubio/agency]
tags: [architecture, coordination-api, noosproto, split-packages, module-boundary]
series: noosproto
---

# Where the Boundary Actually Is

*Continues from [Task Decomposition IS Coordination](2026-12-22-mdp01-task-decomposition-is-coordination.md).*

The coordination-api extraction moved 235 types and gave agency a clean
dependency. The question that remained: is the boundary in the right place?
Two sessions of tracing actual call chains gave a definitive answer — along
with a problem I hadn't anticipated.

## The Audit Nobody Needed

I ran the audit the issue asked for — checking whether any other repo beyond
agency could switch from engine-api to coordination-api. Six repos depend on
engine-api: workers, claudony, iot, soc, desiredstate, quarkmind. The answer
for every one of them was no. Workers imports 49 engine types — `CaseInstance`,
`WorkerBackend`, scheduler internals. Claudony, iot, soc: same pattern. Deep
engine runtime, not coordination primitives.

Agency was the only consumer that could make the switch, and it already had.

That was useful to confirm, but the real value came from the next question.

## CaseRef Was the Wrong Hypothesis

The issue proposed extracting a lightweight `CaseRef` (id, name, type, state)
from `CaseDefinition` to unblock the remaining SPI packages — routing, judgment,
mesh, recovery. Thirty-five types stuck in engine-api, all supposedly blocked
by CaseDefinition.

I traced every one of them. Read the files. Found the implementations. Followed
the call chains into runtime-core. The finding: none of the 35 SPI types call
a single method on CaseDefinition. They carry it as an opaque parameter — a
bag passed through the SPI boundary that only gets opened by the implementations
on the other side.

The implementations that do open it access 8 methods out of CaseDefinition's
hundred-odd surface: `getBindings()`, `agentDescriptorFor()`,
`getHumanTaskContextConstraints()`, `getMaxEscalations()`, and four others. All
configuration fields. Not identity. A CaseRef with id and name would satisfy
exactly zero of them.

## The Problem I Hadn't Seen

The extraction created four split Java packages — the same package name living
in two Maven modules:

| Package | coordination-api | engine-api |
|---------|-----------------|------------|
| `api.spi.routing` | 52 | 13 |
| `api.model` | 7 | 85 |
| `api.view` | 4 | 68 |
| `engine.plan` | 9 | 1 |

![Split package anatomy](images/split-package-anatomy.svg)

JPMS can't handle this — two modules exporting the same package is a hard
error. OSGi and classloader isolation break the same way. I'd moved types
between modules without moving them between packages, and the result was
structurally unsound.

## First Principles: What Belongs Where?

The fix isn't mechanical — it's a responsibility question. The test for every
type: does it make sense in a multi-agent coordination system that has no case
engine?

Agent routing, stigmergy, observation, task decomposition — yes. Those are
coordination concepts. Case definitions, bindings, human task routing,
judgment, case-based reasoning from execution history — no. Those only exist
within case management.

The first-pass design moved the minority side of each split to eliminate it.
But when I applied the same test in reverse — are any types currently in
coordination-api actually engine-specific? — the traces found ten.

`HumanTaskCandidates` looked generic in isolation (it's a record of groups and
users). But the full call chain runs entirely through engine runtime: case event
handler creates it from binding data, engine-specific routing strategies consume
it, nothing outside the engine touches it. Same for `WorkloadDataProvider`,
same for the `ImplementationRouting*` family. That last group was revealing —
`ImplementationSelection.Selected` returns a `List<String> bindingNames`.
Bindings are CaseDefinition components. The concept of "which implementation
handles this capability" doesn't exist without the engine's binding model.

## The Design

~70 type moves across six batches. The engine.plan types rename to
`engine.planning.*` (planning-core already uses that namespace). Seven
coordination foundations — `ExecutorRef`, `TaskStatus`, and their siblings —
move into `api.model.coordination`. Eight agent-routing types move into
coordination-api where they belong. Fifteen engine-specific types (the five
still in engine-api's routing plus the ten misplaced in coordination-api)
consolidate into a new `api.engine.routing` package.

The result is zero split packages, and a boundary that can answer the question
"why is this type here?" for every one of its 235+ types.

What surprised me most: the boundary was already 95% right. The extraction's
instincts about what is and isn't a coordination primitive were sound. The
structural defect was package naming, not module placement. And the ten
misplaced types were edge cases where the data structure looked generic but
the call chain was entirely engine-internal. You can't see that from the type
signature — you have to trace it.
