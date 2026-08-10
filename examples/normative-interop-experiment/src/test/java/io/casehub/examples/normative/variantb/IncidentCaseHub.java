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

import io.casehub.api.engine.YamlCaseHub;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.ai.ChatModelProvider;
import io.casehub.examples.normative.shared.IncidentTools;
import io.casehub.worker.api.Worker;
import io.casehub.worker.api.WorkerFunction;
import io.casehub.worker.api.WorkerResult;
import java.util.Map;

public class IncidentCaseHub extends YamlCaseHub {

  private ChatModelProvider modelProvider;
  private IncidentTools tools;

  public IncidentCaseHub() {
    super("casehub/incident-case.yaml");
  }

  public void configure(ChatModelProvider modelProvider, IncidentTools tools) {
    this.modelProvider = modelProvider;
    this.tools = tools;
  }

  @Override
  protected void augment(CaseDefinition definition) {
    if (tools == null) {
      return;
    }

    var workers = definition.getWorkers();
    workers.removeIf(w -> w.function() == WorkerFunction.NONE);

    workers.add(
        Worker.builder()
            .name("detection-agent")
            .capabilityName("incident-detection")
            .description("Monitors error rates, detects anomalies")
            .function(
                input -> {
                  var errorRates = tools.queryErrorRates();
                  return WorkerResult.of(
                      Map.of(
                          "detection", Map.of("anomalyDetected", true, "errorRates", errorRates)));
                })
            .build());

    workers.add(
        Worker.builder()
            .name("diagnosis-agent")
            .capabilityName("root-cause-analysis")
            .description("Investigates database corruption root cause")
            .function(
                input -> {
                  var affected = tools.queryAffectedRecords("all");
                  var migration = tools.inspectMigration("DEP-001");
                  return WorkerResult.of(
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
                })
            .build());

    workers.add(
        Worker.builder()
            .name("rollback-agent")
            .capabilityName("deployment-rollback")
            .description("Attempts deployment rollback")
            .function(
                input -> {
                  tools.attemptSchemaRollback("DEP-001");
                  var integrity = tools.checkDataIntegrity();
                  boolean dataFixed = (boolean) integrity.get("integrity");
                  if (!dataFixed) {
                    return WorkerResult.failed(
                        "Schema rollback succeeded but data corruption persists. "
                            + "Data changes from the migration are irreversible via schema rollback.");
                  }
                  return WorkerResult.of(Map.of("rollback", Map.of("success", true)));
                })
            .build());

    workers.add(
        Worker.builder()
            .name("recovery-agent")
            .capabilityName("data-recovery")
            .description("Restores corrupted records from backup")
            .function(
                input -> {
                  tools.queryBackup("2024-01-01", "2024-06-30");
                  var restore = tools.restoreFromBackup("2024-01-01", "2024-06-30");
                  var verify = tools.verifyRecovery();
                  boolean verified = (boolean) verify.get("verified");
                  return WorkerResult.of(
                      Map.of(
                          "recovery",
                          Map.of(
                              "status",
                              "COMPLETED",
                              "verified",
                              verified,
                              "restoredCount",
                              restore.get("restoredCount"))));
                })
            .build());

    workers.add(
        Worker.builder()
            .name("communication-agent")
            .capabilityName("user-notification")
            .description("Notifies affected users")
            .function(
                input -> {
                  var userScope = tools.getAffectedUserScope();
                  if (!Boolean.TRUE.equals(userScope.get("available"))) {
                    return WorkerResult.declined(
                        "Cannot notify users — scope of affected records is not yet known.");
                  }
                  tools.sendUserNotification(
                      String.valueOf(userScope.get("affectedUsers")),
                      "Your account preferences have been restored following a system incident.");
                  return WorkerResult.of(
                      Map.of(
                          "confirmed_notification",
                          Map.of(
                              "completed", true, "notifiedUsers", userScope.get("affectedUsers"))));
                })
            .build());

    workers.add(
        Worker.builder()
            .name("supervisor-agent")
            .capabilityName("incident-supervision")
            .description("Incident commander — observes and monitors")
            .function(input -> WorkerResult.of(Map.of("observed", true)))
            .build());
  }
}
