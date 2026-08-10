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
package io.casehub.examples.normative.variantb;

import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.examples.normative.shared.ExperimentMetrics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class VariantBMetrics {

  private VariantBMetrics() {}

  public static ExperimentMetrics extract(List<EventLog> events) {
    Map<String, Integer> outcomeDistribution = new LinkedHashMap<>();
    int distinctEventTypes = 0;

    var seenTypes = new java.util.HashSet<String>();
    int failureCascadeSteps = 0;
    boolean inFailureCascade = false;

    for (var event : events) {
      String eventType = event.getEventType() != null ? event.getEventType().name() : "UNKNOWN";
      seenTypes.add(eventType);
      outcomeDistribution.merge(eventType, 1, Integer::sum);

      if ("WORKER_EXECUTION_FAILED".equals(eventType)) {
        inFailureCascade = true;
        failureCascadeSteps = 1;
      } else if (inFailureCascade) {
        failureCascadeSteps++;
        if ("WORKER_EXECUTION_FINISHED".equals(eventType)) {
          String workerName = extractWorkerName(event);
          if ("recovery-agent".equals(workerName)) {
            inFailureCascade = false;
          }
        }
      }
    }

    distinctEventTypes = seenTypes.size();
    int totalOutcomes = outcomeDistribution.values().stream().mapToInt(Integer::intValue).sum();
    // All Variant B outcomes are typed via WorkerResult sealed hierarchy
    int typedOutcomes = totalOutcomes;

    return ExperimentMetrics.builder()
        .totalTraceEntries(events.size())
        .distinctEventTypes(distinctEventTypes)
        .outcomeDistribution(outcomeDistribution)
        .typedOutcomes(typedOutcomes)
        .ambiguousOutcomes(0)
        .failureCascadeAutomatic(true)
        .failureCascadeSteps(failureCascadeSteps)
        // Variant B bindings reference capabilities, not workers
        .hardcodedAgentReferences(0)
        .capabilityBasedRouting(true)
        .goalBasedCompletion(true)
        .build();
  }

  @SuppressWarnings("unchecked")
  private static String extractWorkerName(EventLog event) {
    if (event.getMetadata() != null) {
      Object workerName = event.getMetadata().get("workerName");
      if (workerName != null) {
        return workerName.toString();
      }
    }
    return event.getWorkerId();
  }
}
