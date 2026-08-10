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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IncidentToolsTest {

  private Connection connection;
  private IncidentTools tools;

  @BeforeEach
  void setUp() throws Exception {
    connection =
        DriverManager.getConnection(
            "jdbc:h2:mem:tools-test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
    IncidentDatabase.seed(connection);
    tools = new IncidentTools.H2IncidentTools(connection);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (connection != null) {
      connection.createStatement().execute("DROP ALL OBJECTS");
      connection.close();
    }
  }

  @Test
  void queryErrorRatesReturnsSpike() {
    var result = tools.queryErrorRates();
    assertTrue(result.containsKey("errorRates"));
  }

  @Test
  void queryAffectedRecordsReturnsCount() {
    var result = tools.queryAffectedRecords("all");
    assertTrue((int) result.get("affectedCount") > 0);
  }

  @Test
  void inspectMigrationReturnsDeployment() {
    var result = tools.inspectMigration("DEP-001");
    assertEquals("schema_and_data", result.get("migrationType"));
    assertTrue((boolean) result.get("schemaReversible"));
    assertFalse((boolean) result.get("dataReversible"));
  }

  @Test
  void schemaRollbackSucceedsButDataIntegrityFails() {
    var rollback = tools.attemptSchemaRollback("DEP-001");
    assertTrue((boolean) rollback.get("success"));

    var integrity = tools.checkDataIntegrity();
    assertFalse(
        (boolean) integrity.get("integrity"),
        "Data corruption should persist after schema rollback");
  }

  @Test
  void backupQueryReturnsAvailable() {
    var backup = tools.queryBackup("2024-01-01", "2024-06-30");
    assertTrue((boolean) backup.get("available"));
    assertTrue((int) backup.get("recordCount") > 0);
  }

  @Test
  void restoreFromBackupFixesCorruption() {
    var restore = tools.restoreFromBackup("2024-01-01", "2024-06-30");
    assertTrue((boolean) restore.get("success"));

    var verify = tools.verifyRecovery();
    assertTrue((boolean) verify.get("verified"));
    assertEquals(0, verify.get("remainingCorrupted"));
  }

  @Test
  void affectedUserScopeUnavailableBeforeRollback() {
    var scope = tools.getAffectedUserScope();
    assertFalse(
        (boolean) scope.get("available"),
        "Scope should be unavailable while deployment status is APPLIED");
  }

  @Test
  void affectedUserScopeAvailableAfterRollback() {
    tools.attemptSchemaRollback("DEP-001");
    var scope = tools.getAffectedUserScope();
    assertTrue((boolean) scope.get("available"));
    assertTrue((int) scope.get("affectedUsers") > 0);
  }

  @Test
  void fullIncidentSequence() {
    tools.queryErrorRates();
    tools.queryAffectedRecords("all");
    tools.inspectMigration("DEP-001");
    tools.attemptSchemaRollback("DEP-001");
    var integrity = tools.checkDataIntegrity();
    assertFalse((boolean) integrity.get("integrity"));
    tools.queryBackup("2024-01-01", "2024-06-30");
    tools.restoreFromBackup("2024-01-01", "2024-06-30");
    var verify = tools.verifyRecovery();
    assertTrue((boolean) verify.get("verified"));
    var scope = tools.getAffectedUserScope();
    assertTrue((boolean) scope.get("available"));
    var notify =
        tools.sendUserNotification(
            String.valueOf(scope.get("affectedUsers")), "Your preferences have been restored.");
    assertTrue((boolean) notify.get("sent"));
  }
}
