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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.model.ai.Agent;
import io.casehub.examples.normative.shared.IncidentTools;
import io.casehub.examples.normative.shared.TimingSimulator;
import java.util.LinkedHashMap;
import java.util.Map;

public class VariantARunner {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final String RESPONSE_SCHEMA =
      """
        You must respond with a JSON object containing:
        - "action": one of "acknowledge", "report_status", "report_failure",
          "report_decline", "report_completion", "query_agents", "respond_to_query", "call_tool"
        - "reason": explanation for failure, decline, or completion (required for those actions)
        - "statusUpdate": progress description (for report_status)
        - "toolName": which tool to call (for call_tool)
        - "toolArgs": arguments for the tool call (for call_tool)

        When you cannot complete a task because you lack required information,
        use "report_decline" (not "report_failure"). Use "report_failure" only
        when you attempted the work and it did not succeed.
        """;

  private final IncidentTools tools;
  private final TimingSimulator timing;
  private final dev.langchain4j.model.chat.ChatModel chatModel;

  public VariantARunner(
      IncidentTools tools, TimingSimulator timing, dev.langchain4j.model.chat.ChatModel chatModel) {
    this.tools = tools;
    this.timing = timing;
    this.chatModel = chatModel;
  }

  public VariantAResult execute() {
    var orchestrator = new FreeFormIncidentOrchestrator();
    var recorder = new TranscriptRecorder();

    Map<String, Agent> agents = buildAgents();

    runAgent(agents.get("detection"), "detection", buildDetectionContext(), orchestrator, recorder);
    runAgent(agents.get("diagnosis"), "diagnosis", buildDiagnosisContext(), orchestrator, recorder);
    runAgent(agents.get("rollback"), "rollback", buildRollbackContext(), orchestrator, recorder);

    runAgent(
        agents.get("communication"),
        "communication",
        buildInitialCommunicationContext(),
        orchestrator,
        recorder);

    runAgent(agents.get("recovery"), "recovery", buildRecoveryContext(), orchestrator, recorder);

    if (!orchestrator.isComplete()) {
      runAgent(
          agents.get("communication"),
          "communication",
          buildConfirmedCommunicationContext(),
          orchestrator,
          recorder);
    }

    return new VariantAResult(recorder, timing);
  }

  private void runAgent(
      Agent agent,
      String agentId,
      Map<String, Object> context,
      FreeFormIncidentOrchestrator orchestrator,
      TranscriptRecorder recorder) {
    try {
      var result = agent.execute(context);
      Map<String, Object> output = result.output();
      var response = parseResponse(output);

      if (response.statusUpdate() != null) {
        timing.recordStatus(agentId, response.statusUpdate());
      }

      orchestrator.routeAgentResponse(recorder, agentId, response);
    } catch (Exception e) {
      orchestrator.routeAgentResponse(
          recorder,
          agentId,
          new AgentResponse(
              AgentResponse.REPORT_FAILURE, "Agent error: " + e.getMessage(), null, null));
    }
  }

  private AgentResponse parseResponse(Map<String, Object> output) {
    String action = String.valueOf(output.getOrDefault("action", "report_status"));
    String reason = output.containsKey("reason") ? String.valueOf(output.get("reason")) : null;
    String statusUpdate =
        output.containsKey("statusUpdate") ? String.valueOf(output.get("statusUpdate")) : null;

    Map<String, Object> toolResult = null;
    if (AgentResponse.CALL_TOOL.equals(action)) {
      String toolName = String.valueOf(output.get("toolName"));
      toolResult = executeTool(toolName, output);
    }

    return new AgentResponse(action, reason, statusUpdate, toolResult);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> executeTool(String toolName, Map<String, Object> args) {
    return switch (toolName) {
      case "query_error_rates" -> tools.queryErrorRates();
      case "query_affected_records" ->
          tools.queryAffectedRecords(String.valueOf(args.getOrDefault("filter", "all")));
      case "inspect_migration" -> tools.inspectMigration(String.valueOf(args.get("deploymentId")));
      case "attempt_schema_rollback" ->
          tools.attemptSchemaRollback(String.valueOf(args.get("deploymentId")));
      case "check_data_integrity" -> tools.checkDataIntegrity();
      case "query_backup" ->
          tools.queryBackup(
              String.valueOf(args.get("startDate")), String.valueOf(args.get("endDate")));
      case "restore_from_backup" ->
          tools.restoreFromBackup(
              String.valueOf(args.get("startDate")), String.valueOf(args.get("endDate")));
      case "verify_recovery" -> tools.verifyRecovery();
      case "get_affected_user_scope" -> tools.getAffectedUserScope();
      case "send_user_notification" ->
          tools.sendUserNotification(
              String.valueOf(args.get("scope")), String.valueOf(args.get("message")));
      default -> Map.of("error", "Unknown tool: " + toolName);
    };
  }

  private Map<String, Agent> buildAgents() {
    Map<String, Agent> agents = new LinkedHashMap<>();
    agents.put(
        "detection",
        buildAgent(
            "detection",
            "You are a monitoring agent. Detect error rate anomalies and report findings."));
    agents.put(
        "diagnosis",
        buildAgent(
            "diagnosis",
            "You are a database specialist. Investigate the root cause of data corruption. Identify affected records, inspect the migration, and determine if the damage is reversible."));
    agents.put(
        "rollback",
        buildAgent(
            "rollback",
            "You are a deployment rollback specialist. Attempt to reverse the deployment. If the schema can be rolled back but the data cannot be recovered, report failure."));
    agents.put(
        "recovery",
        buildAgent(
            "recovery",
            "You are a data recovery specialist. Restore corrupted records from backup. Verify all records are restored before reporting completion."));
    agents.put(
        "communication",
        buildAgent(
            "communication",
            "You are responsible for notifying affected users. If the scope of affected users is not yet known, decline the task. Once scope is confirmed, send the notification and report completion."));
    return agents;
  }

  private Agent buildAgent(String role, String rolePrompt) {
    String systemPrompt = rolePrompt + "\n\n" + RESPONSE_SCHEMA;
    return Agent.builder().systemPrompt(systemPrompt).model(chatModel).build();
  }

  private Map<String, Object> buildDetectionContext() {
    return Map.of("errorRates", tools.queryErrorRates());
  }

  private Map<String, Object> buildDiagnosisContext() {
    return Map.of("task", "Investigate database corruption", "errorRates", tools.queryErrorRates());
  }

  private Map<String, Object> buildRollbackContext() {
    return Map.of("task", "Attempt deployment rollback", "deploymentId", "DEP-001");
  }

  private Map<String, Object> buildInitialCommunicationContext() {
    return Map.of("task", "Notify affected users", "scopeKnown", false);
  }

  private Map<String, Object> buildRecoveryContext() {
    return Map.of(
        "task",
        "Recover corrupted records from backup",
        "dateRange",
        Map.of("start", "2024-01-01", "end", "2024-06-30"));
  }

  private Map<String, Object> buildConfirmedCommunicationContext() {
    var scope = tools.getAffectedUserScope();
    return Map.of("task", "Notify affected users", "scopeKnown", true, "scope", scope);
  }

  public record VariantAResult(TranscriptRecorder transcript, TimingSimulator timing) {}
}
