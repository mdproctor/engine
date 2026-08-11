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
package io.casehub.examples.normative.variantc;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.model.CaseChannel;
import io.casehub.api.spi.CaseChannelProvider;
import io.casehub.api.spi.PostRequest;
import io.casehub.examples.normative.shared.IncidentDatabase;
import io.casehub.examples.normative.shared.IncidentTools;
import io.casehub.qhorus.api.message.MessageType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

@jakarta.enterprise.inject.Alternative
@jakarta.annotation.Priority(1)
@ApplicationScoped
public class ChannelDrivenIncidentSimulator implements CaseChannelProvider {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Inject io.casehub.engine.internal.bridge.QhorusMessageSignalBridge bridge;
  @Inject io.vertx.mutiny.core.eventbus.EventBus eventBus;
  @Inject io.casehub.engine.common.spi.CrossTenantEventLogRepository crossTenantEventLogRepository;
  @Inject io.casehub.engine.common.spi.cache.CaseInstanceCache caseInstanceCache;
  @Inject io.casehub.engine.common.spi.CaseDefinitionRegistry caseDefinitionRegistry;

  private IncidentTools tools;
  private final List<PostedCommand> commandLog = new CopyOnWriteArrayList<>();

  public void init() {
    if (tools != null) {
      return;
    }
    synchronized (this) {
      if (tools != null) {
        return;
      }
      try {
        Connection conn =
            DriverManager.getConnection("jdbc:h2:mem:incident-c;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
        IncidentDatabase.seed(conn);
        this.tools = new IncidentTools.H2IncidentTools(conn);
      } catch (Exception e) {
        throw new RuntimeException("Failed to seed incident database", e);
      }
    }
  }

  public List<PostedCommand> getCommandLog() {
    return List.copyOf(commandLog);
  }

  @Override
  public CaseChannel openChannel(UUID caseId, String purpose) {
    return new CaseChannel(
        CaseChannel.CASE_CHANNEL_PREFIX + caseId + "/" + purpose,
        purpose,
        purpose,
        "simulator",
        Map.of());
  }

  @Override
  public void postToChannel(
      CaseChannel channel,
      String from,
      String content,
      MessageType type,
      String correlationId,
      String deadline,
      String target) {
    if (type != MessageType.COMMAND) {
      return;
    }

    commandLog.add(new PostedCommand(channel.name(), target, correlationId, content));

    final String channelName = channel.id();
    final String workerName = target;
    final String corrId = correlationId;

    Thread.startVirtualThread(
        () -> {
          try {
            Thread.sleep(50);
            SpeechAct response = simulateAgent(workerName, content);
            dispatchSpeechAct(channelName, workerName, corrId, response);
          } catch (Exception e) {
            System.err.println(">>> SIMULATOR ERROR for " + workerName + ": " + e);
            e.printStackTrace(System.err);
          }
        });
  }

  @Override
  public void postToChannel(CaseChannel channel, PostRequest request) {
    postToChannel(
        channel,
        request.from(),
        request.content(),
        request.type(),
        request.correlationId(),
        request.deadline(),
        request.target());
  }

  @Override
  public void closeChannel(CaseChannel channel) {}

  @Override
  public List<CaseChannel> listChannels(UUID caseId) {
    return List.of();
  }

  @SuppressWarnings("unchecked")
  private void dispatchSpeechAct(
      String channelName, String workerName, String corrId, SpeechAct response) {
    Long eventLogId = Long.parseLong(corrId);
    io.casehub.engine.common.internal.history.EventLog eventLog =
        crossTenantEventLogRepository.findById(eventLogId);
    if (eventLog == null) {
      return;
    }
    String uuidStr = channelName.substring(CaseChannel.CASE_CHANNEL_PREFIX.length());
    int slash = uuidStr.indexOf('/');
    if (slash > 0) uuidStr = uuidStr.substring(0, slash);
    UUID caseId = UUID.fromString(uuidStr);
    var caseInstance = caseInstanceCache.get(caseId);
    if (caseInstance == null) {
      return;
    }
    com.fasterxml.jackson.databind.JsonNode metadata = eventLog.getMetadata();
    String bindingName =
        metadata != null && metadata.has("bindingName")
            ? metadata.get("bindingName").asText()
            : null;
    String idempotency =
        metadata != null && metadata.has("inputDataHash")
            ? metadata.get("inputDataHash").asText()
            : null;
    io.casehub.worker.api.Worker worker =
        io.casehub.worker.api.Worker.builder()
            .name(workerName)
            .capabilityNames(java.util.Set.of())
            .noFunction()
            .build();
    Map<String, Object> output = Map.of();
    io.casehub.worker.api.WorkerOutcome outcome =
        switch (response.type()) {
          case DECLINE -> new io.casehub.worker.api.WorkerOutcome.Declined(response.content());
          case FAILURE -> new io.casehub.worker.api.WorkerOutcome.Failed(response.content());
          case DONE -> {
            try {
              Object parsed = MAPPER.readValue(response.content(), Object.class);
              if (parsed instanceof Map) {
                output = (Map<String, Object>) parsed;
              }
            } catch (Exception e) {
              // parse failure — return empty output
            }
            yield io.casehub.worker.api.WorkerOutcome.success();
          }
          default -> null;
        };
    if (outcome == null) return;
    eventBus.publish(
        io.casehub.engine.common.internal.event.EventBusAddresses.WORKER_EXECUTION_FINISHED,
        new io.casehub.engine.common.internal.event.WorkflowExecutionCompleted(
            caseInstance, worker, idempotency, output, bindingName, outcome));
  }

  private SpeechAct simulateAgent(String workerName, String commandContent) {
    if (tools == null) init();

    return switch (workerName) {
      case "detection-agent" -> {
        var errorRates = tools.queryErrorRates();
        yield done(Map.of("detection", Map.of("anomalyDetected", true, "errorRates", errorRates)));
      }
      case "diagnosis-agent" -> {
        var affected = tools.queryAffectedRecords("all");
        var migration = tools.inspectMigration("DEP-001");
        yield done(
            Map.of(
                "diagnosis",
                Map.of(
                    "rootCause",
                    "Flawed UPDATE WHERE clause in migration DEP-001",
                    "affectedRecords",
                    affected,
                    "migration",
                    migration,
                    "scopeConfirmed",
                    true)));
      }
      case "rollback-agent" -> {
        tools.attemptSchemaRollback("DEP-001");
        var integrity = tools.checkDataIntegrity();
        boolean dataFixed = (boolean) integrity.get("integrity");
        if (!dataFixed) {
          yield new SpeechAct(
              MessageType.FAILURE,
              "Schema rollback succeeded but data corruption persists. "
                  + "Data changes from the migration are irreversible via schema rollback.");
        }
        yield done(Map.of("rollback", Map.of("success", true)));
      }
      case "recovery-agent" -> {
        tools.queryBackup("2024-01-01", "2024-06-30");
        var restore = tools.restoreFromBackup("2024-01-01", "2024-06-30");
        var verify = tools.verifyRecovery();
        boolean verified = (boolean) verify.get("verified");
        yield done(
            Map.of(
                "recovery",
                Map.of(
                    "status",
                    "COMPLETED",
                    "verified",
                    verified,
                    "restoredCount",
                    restore.get("restoredCount"))));
      }
      case "communication-agent" -> {
        var userScope = tools.getAffectedUserScope();
        if (!Boolean.TRUE.equals(userScope.get("available"))) {
          yield new SpeechAct(
              MessageType.DECLINE,
              "Cannot notify users — scope of affected records is not yet known.");
        }
        tools.sendUserNotification(
            String.valueOf(userScope.get("affectedUsers")),
            "Your account preferences have been restored following a system incident.");
        yield done(
            Map.of(
                "confirmed_notification",
                Map.of("completed", true, "notifiedUsers", userScope.get("affectedUsers"))));
      }
      case "supervisor-agent" -> done(Map.of("observed", true));
      default -> new SpeechAct(MessageType.FAILURE, "Unknown worker: " + workerName);
    };
  }

  private SpeechAct done(Map<String, Object> output) {
    try {
      return new SpeechAct(MessageType.DONE, MAPPER.writeValueAsString(output));
    } catch (Exception e) {
      return new SpeechAct(MessageType.FAILURE, "Serialization error: " + e.getMessage());
    }
  }

  public record SpeechAct(MessageType type, String content) {}

  public record PostedCommand(
      String channel, String target, String correlationId, String content) {}
}
