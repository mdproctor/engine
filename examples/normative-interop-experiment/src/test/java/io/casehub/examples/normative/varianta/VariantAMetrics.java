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
package io.casehub.examples.normative.varianta;

import io.casehub.examples.normative.shared.ExperimentMetrics;
import java.util.LinkedHashMap;
import java.util.Map;

public final class VariantAMetrics {

  private VariantAMetrics() {}

  public static ExperimentMetrics extract(TranscriptRecorder recorder) {
    var transcript = recorder.getTranscript();

    Map<String, Integer> outcomeDistribution = new LinkedHashMap<>();
    int ambiguous = 0;
    int failureCascadeSteps = 0;
    boolean inFailureCascade = false;

    for (var entry : transcript) {
      outcomeDistribution.merge(entry.action(), 1, Integer::sum);

      if ("report_failure".equals(entry.action()) && "rollback".equals(entry.agent())) {
        inFailureCascade = true;
        failureCascadeSteps = 1;
      } else if (inFailureCascade) {
        failureCascadeSteps++;
        if ("report_completion".equals(entry.action()) && "recovery".equals(entry.agent())) {
          inFailureCascade = false;
        }
      }
    }

    int totalOutcomes = outcomeDistribution.values().stream().mapToInt(Integer::intValue).sum();
    // All Variant A outcomes are string-based — none are type-safe
    int typedOutcomes = 0;

    return ExperimentMetrics.builder()
        .totalTraceEntries(transcript.size())
        .distinctEventTypes(outcomeDistribution.size())
        .outcomeDistribution(outcomeDistribution)
        .typedOutcomes(typedOutcomes)
        .ambiguousOutcomes(ambiguous)
        .failureCascadeAutomatic(false)
        .failureCascadeSteps(failureCascadeSteps)
        // FreeFormIncidentOrchestrator.handleFailure references "rollback" by name;
        // handleCompletion references "recovery" and "communication" by name
        .hardcodedAgentReferences(3)
        .capabilityBasedRouting(false)
        .goalBasedCompletion(false)
        .build();
  }

  public static TranscriptRecorder runDeterministicScenario() {
    var orchestrator = new FreeFormIncidentOrchestrator();
    var recorder = new TranscriptRecorder();

    // Detection: acknowledges the alert
    orchestrator.routeAgentResponse(
        recorder,
        "detection",
        new AgentResponse(AgentResponse.REPORT_COMPLETION, "anomaly detected", null, null));

    // Diagnosis: identifies root cause
    orchestrator.routeAgentResponse(
        recorder,
        "diagnosis",
        new AgentResponse(
            AgentResponse.REPORT_COMPLETION, "root cause: flawed UPDATE WHERE clause", null, null));

    // Rollback: fails — data corruption is irreversible
    orchestrator.routeAgentResponse(
        recorder,
        "rollback",
        new AgentResponse(
            AgentResponse.REPORT_FAILURE,
            "Schema rollback succeeded but data corruption persists",
            null,
            null));

    // Communication (initial): declines — scope unknown
    orchestrator.routeAgentResponse(
        recorder,
        "communication",
        new AgentResponse(
            AgentResponse.REPORT_DECLINE,
            "Cannot notify users — scope of affected records is not yet known",
            null,
            null));

    // Recovery: restores from backup
    orchestrator.routeAgentResponse(
        recorder,
        "recovery",
        new AgentResponse(
            AgentResponse.REPORT_COMPLETION,
            "1000 records restored and verified",
            null,
            Map.of("restoredCount", 1000, "verified", true)));

    // Communication (confirmed): notifies users
    orchestrator.routeAgentResponse(
        recorder,
        "communication",
        new AgentResponse(
            AgentResponse.REPORT_COMPLETION, "users notified", null, Map.of("notifiedUsers", 47)));

    return recorder;
  }
}
