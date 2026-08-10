/*
 * Copyright 2026-Present The Case Hub Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.casehub.examples.normative.shared;

import java.util.ArrayList;
import java.util.List;

public record ComparisonResult(
    ExperimentMetrics variantA, ExperimentMetrics variantB, List<String> findings) {

  public static ComparisonResult compare(ExperimentMetrics a, ExperimentMetrics b) {
    List<String> findings = new ArrayList<>();

    findings.add(
        String.format(
            "Trace size: A=%d entries, B=%d entries",
            a.totalTraceEntries(), b.totalTraceEntries()));
    findings.add(
        String.format(
            "Event type diversity: A=%d types, B=%d types",
            a.distinctEventTypes(), b.distinctEventTypes()));
    findings.add(
        String.format(
            "Typed outcomes: A=%d/%d, B=%d/%d",
            a.typedOutcomes(),
            a.outcomeDistribution().values().stream().mapToInt(Integer::intValue).sum(),
            b.typedOutcomes(),
            b.outcomeDistribution().values().stream().mapToInt(Integer::intValue).sum()));

    if (a.ambiguousOutcomes() > 0 || b.ambiguousOutcomes() > 0) {
      findings.add(
          String.format(
              "Ambiguous outcomes: A=%d, B=%d", a.ambiguousOutcomes(), b.ambiguousOutcomes()));
    }

    findings.add(
        String.format(
            "Failure cascade: A=%s (%d steps), B=%s (%d steps)",
            a.failureCascadeAutomatic() ? "automatic" : "manual",
            a.failureCascadeSteps(),
            b.failureCascadeAutomatic() ? "automatic" : "manual",
            b.failureCascadeSteps()));

    findings.add(
        String.format(
            "Hardcoded agent references: A=%d, B=%d",
            a.hardcodedAgentReferences(), b.hardcodedAgentReferences()));

    findings.add(
        String.format(
            "Routing: A=%s, B=%s",
            a.capabilityBasedRouting() ? "capability-based" : "name-based",
            b.capabilityBasedRouting() ? "capability-based" : "name-based"));

    findings.add(
        String.format(
            "Completion: A=%s, B=%s",
            a.goalBasedCompletion() ? "goal-based" : "ad-hoc",
            b.goalBasedCompletion() ? "goal-based" : "ad-hoc"));

    return new ComparisonResult(a, b, findings);
  }

  public String toReport() {
    var sb = new StringBuilder();
    sb.append("═══════════════════════════════════════════════════════════\n");
    sb.append("  Normative Interop Experiment — Comparison Results\n");
    sb.append("═══════════════════════════════════════════════════════════\n\n");

    sb.append("Outcome distribution:\n");
    sb.append("  Variant A: ").append(variantA.outcomeDistribution()).append("\n");
    sb.append("  Variant B: ").append(variantB.outcomeDistribution()).append("\n\n");

    sb.append("Findings:\n");
    for (String finding : findings) {
      sb.append("  • ").append(finding).append("\n");
    }

    sb.append("\n═══════════════════════════════════════════════════════════\n");
    return sb.toString();
  }
}
