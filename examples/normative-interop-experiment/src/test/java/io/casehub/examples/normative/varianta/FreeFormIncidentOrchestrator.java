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

import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public class FreeFormIncidentOrchestrator {

  private final Set<String> completedAgents = new HashSet<>();
  private final Set<String> declinedAgents = new HashSet<>();
  private final Set<String> failedAgents = new HashSet<>();
  private boolean recoveryCompleted = false;

  public void routeAgentResponse(
      TranscriptRecorder recorder, String agentId, AgentResponse response) {
    String routingDecision = determineRouting(agentId, response);

    recorder.record(
        new TranscriptRecorder.TranscriptEntry(
            Instant.now(), agentId, response.action(), buildDetail(response), routingDecision));
  }

  private String determineRouting(String agentId, AgentResponse response) {
    return switch (response.action()) {
      case AgentResponse.ACKNOWLEDGE -> "record_ack";
      case AgentResponse.REPORT_STATUS -> "record_status";
      case AgentResponse.REPORT_FAILURE -> handleFailure(agentId);
      case AgentResponse.REPORT_DECLINE -> handleDecline(agentId);
      case AgentResponse.REPORT_COMPLETION -> handleCompletion(agentId);
      case AgentResponse.QUERY_AGENTS -> "broadcast_query";
      case AgentResponse.RESPOND_TO_QUERY -> "relay_response";
      default -> "unknown_action";
    };
  }

  private String handleFailure(String agentId) {
    failedAgents.add(agentId);
    if ("rollback".equals(agentId)) {
      return "activate_recovery";
    }
    return "record_failure";
  }

  private String handleDecline(String agentId) {
    declinedAgents.add(agentId);
    return "record_decline_terminal";
  }

  private String handleCompletion(String agentId) {
    completedAgents.add(agentId);
    if ("recovery".equals(agentId)) {
      recoveryCompleted = true;
      if (declinedAgents.contains("communication")) {
        return "reissue_communication";
      }
      return "record_completion";
    }
    if ("communication".equals(agentId) && recoveryCompleted) {
      return "incident_complete";
    }
    return "record_completion";
  }

  private Map<String, Object> buildDetail(AgentResponse response) {
    var builder = new java.util.LinkedHashMap<String, Object>();
    if (response.reason() != null) {
      builder.put("reason", response.reason());
    }
    if (response.statusUpdate() != null) {
      builder.put("statusUpdate", response.statusUpdate());
    }
    if (response.toolResult() != null) {
      builder.put("toolResult", response.toolResult());
    }
    return Map.copyOf(builder);
  }

  public boolean isComplete() {
    return completedAgents.contains("communication") && recoveryCompleted;
  }
}
