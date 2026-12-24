---
layout: post
title: "Task Decomposition IS Coordination"
date: 2026-12-22
entry_type: note
subtype: diary
projects: [casehubio/engine, casehubio/agency]
tags: [architecture, coordination-api, noosproto, module-extraction, dependency-management]
series: noosproto
---

# Task Decomposition IS Coordination

*Continues from [The Wrong Cut](2026-12-20-mdp01-the-wrong-cut.md).*

The previous sessions extracted 226 coordination types into `coordination-api`
and left plan types in engine-api. The reasoning: NoosProto is LLM-driven, it
doesn't use mechanical planning, so the plan types aren't needed. I accepted
that at the time. It was wrong.

## The Wrong Question

"Does NoosProto need plan types at runtime?" is the wrong question. Agency-core
*imports* them. `DecompositionStrategy`, `DagPlan`, `TaskNode` — they're in the
method signatures of agency's orchestration decomposition package. Compile-time
dependencies don't care about your runtime path.

Claude ran a search across agency-core's production sources. Every single
`import io.casehub.engine.*` — all 72 of them — was from `engine.plan.*`. Nine
distinct types. Zero imports from any other engine package. The coordination
types agency uses were already in coordination-api from the earlier extraction.
The plan types were the *only* thing keeping agency chained to engine-api.

## What Are Plan Types, Really?

`DecompositionStrategy` — how to break work into sub-tasks. `DagPlan` — a
directed graph of task dependencies. `TaskNode` — a unit of work in that graph.
`JoinType` — how parallel task completions merge.

These aren't engine concepts. They're coordination primitives. Task
decomposition is how you coordinate work across actors — the same thing
coordination-api already houses. The fact that they lived in a package called
`engine.plan` was historical, not architectural.

Their dependency graph confirmed it. `TaskDescriptor`, `NamedStrategy`,
`jspecify` — everything the plan types reference was already a dependency of
coordination-api. No new JARs needed.

## Dead Code on a Record

One type had a complication: `DagNode` referenced `JudgmentTarget`, an
engine-specific type with heavy dependencies (JQ expressions, binding targets,
routing config). Moving DagNode meant dealing with that field.

Claude ran find-references on `DagNode.judgment()`. Six results — all in engine
itself. Zero in agency. Then on the DagNode constructor that accepts the
judgment parameter. Two results — both in test code. No production code anywhere
in the codebase creates a DagNode with judgment set. The snapshot class's
`node.judgment() != null` check was always false.

The field was designed but never wired in. I dropped it rather than adding an
abstraction to preserve dead code.

![Agency dependency before and after](images/plan-types-dependency-shift.svg)

## The Switch

Nine types moved. `DagNode` became a five-field record. Agency-core's POM
changed one line: `casehub-engine-api` became `casehub-coordination-api`. The
transitive dependency chain — quarkus-arc, jackson-jq, qhorus, neocortex-corpus,
desiredstate, engine-schema — fell off agency's classpath entirely.

Both repos build clean. The boundary criterion from the first extraction still
holds: a type belongs in coordination-api if it can be described without
reference to `CaseDefinition`. The plan types pass that test. They always did —
the previous session just asked the wrong question.e
