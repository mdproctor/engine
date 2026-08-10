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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FreeFormIncidentOrchestratorTest {

  private FreeFormIncidentOrchestrator orchestrator;
  private TranscriptRecorder recorder;

  @BeforeEach
  void setUp() {
    orchestrator = new FreeFormIncidentOrchestrator();
    recorder = new TranscriptRecorder();
  }

  @Test
  void failureActivatesRecovery() {
    orchestrator.routeAgentResponse(
        recorder,
        "rollback",
        new AgentResponse(AgentResponse.REPORT_FAILURE, "data irrecoverable", null, null));
    var last = lastEntry();
    assertEquals("activate_recovery", last.routingDecision());
  }

  @Test
  void declineRecordedAsTerminal() {
    orchestrator.routeAgentResponse(
        recorder,
        "communication",
        new AgentResponse(AgentResponse.REPORT_DECLINE, "scope unknown", null, null));
    var last = lastEntry();
    assertEquals("record_decline_terminal", last.routingDecision());
  }

  @Test
  void completionOfRecoveryUnblocksCommunication() {
    orchestrator.routeAgentResponse(
        recorder,
        "communication",
        new AgentResponse(AgentResponse.REPORT_DECLINE, "scope unknown", null, null));
    orchestrator.routeAgentResponse(
        recorder,
        "recovery",
        new AgentResponse(
            AgentResponse.REPORT_COMPLETION,
            "records restored",
            null,
            Map.of("restoredCount", 1000)));
    var last = lastEntry();
    assertEquals("reissue_communication", last.routingDecision());
  }

  @Test
  void completionOfDiagnosisRecorded() {
    orchestrator.routeAgentResponse(
        recorder,
        "diagnosis",
        new AgentResponse(AgentResponse.REPORT_COMPLETION, "root cause identified", null, null));
    var last = lastEntry();
    assertEquals("record_completion", last.routingDecision());
  }

  @Test
  void acknowledgementRecorded() {
    orchestrator.routeAgentResponse(
        recorder, "detection", new AgentResponse(AgentResponse.ACKNOWLEDGE, null, null, null));
    var last = lastEntry();
    assertEquals("record_ack", last.routingDecision());
  }

  @Test
  void statusUpdateRecorded() {
    orchestrator.routeAgentResponse(
        recorder,
        "rollback",
        new AgentResponse(AgentResponse.REPORT_STATUS, null, "attempting schema rollback", null));
    var last = lastEntry();
    assertEquals("record_status", last.routingDecision());
  }

  @Test
  void secondCompletionOfCommunicationCompletesIncident() {
    orchestrator.routeAgentResponse(
        recorder,
        "recovery",
        new AgentResponse(AgentResponse.REPORT_COMPLETION, "records restored", null, null));
    orchestrator.routeAgentResponse(
        recorder,
        "communication",
        new AgentResponse(AgentResponse.REPORT_COMPLETION, "users notified", null, null));
    var last = lastEntry();
    assertEquals("incident_complete", last.routingDecision());
  }

  @Test
  void transcriptCapturesAllEntries() {
    orchestrator.routeAgentResponse(
        recorder, "detection", new AgentResponse(AgentResponse.ACKNOWLEDGE, null, null, null));
    orchestrator.routeAgentResponse(
        recorder,
        "rollback",
        new AgentResponse(AgentResponse.REPORT_FAILURE, "failed", null, null));
    assertEquals(2, recorder.getTranscript().size());
  }

  @Test
  void transcriptSerializesToJson() {
    orchestrator.routeAgentResponse(
        recorder,
        "rollback",
        new AgentResponse(AgentResponse.REPORT_FAILURE, "data irrecoverable", null, null));
    String json = recorder.toJson();
    assertTrue(json.contains("\"agent\" : \"rollback\""));
    assertTrue(json.contains("\"action\" : \"report_failure\""));
  }

  private TranscriptRecorder.TranscriptEntry lastEntry() {
    List<TranscriptRecorder.TranscriptEntry> entries = recorder.getTranscript();
    return entries.get(entries.size() - 1);
  }
}
