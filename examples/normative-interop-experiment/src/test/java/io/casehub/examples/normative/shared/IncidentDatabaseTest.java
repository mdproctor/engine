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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IncidentDatabaseTest {

  private Connection connection;

  @BeforeEach
  void setUp() throws Exception {
    connection =
        DriverManager.getConnection("jdbc:h2:mem:test;DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "");
    IncidentDatabase.seed(connection);
  }

  @AfterEach
  void tearDown() throws Exception {
    if (connection != null) {
      connection.createStatement().execute("DROP ALL OBJECTS");
      connection.close();
    }
  }

  @Test
  void seedCreatesCorruptedRecords() throws Exception {
    ResultSet rs =
        connection
            .createStatement()
            .executeQuery("SELECT COUNT(*) FROM user_preferences WHERE corrupted = true");
    rs.next();
    assertTrue(rs.getInt(1) > 0, "Should have corrupted records");
  }

  @Test
  void seedCreatesCleanBackup() throws Exception {
    ResultSet rs = connection.createStatement().executeQuery("SELECT COUNT(*) FROM daily_backup");
    rs.next();
    assertTrue(rs.getInt(1) > 0, "Should have backup records");
  }

  @Test
  void corruptedAndBackupCountsMatch() throws Exception {
    ResultSet corrupted =
        connection
            .createStatement()
            .executeQuery("SELECT COUNT(*) FROM user_preferences WHERE corrupted = true");
    corrupted.next();
    ResultSet backup =
        connection.createStatement().executeQuery("SELECT COUNT(*) FROM daily_backup");
    backup.next();
    assertEquals(
        corrupted.getInt(1), backup.getInt(1), "Every corrupted record should have a backup");
  }

  @Test
  void seedCreatesDeploymentEntry() throws Exception {
    ResultSet rs =
        connection
            .createStatement()
            .executeQuery("SELECT migration_type FROM deployments WHERE id = 'DEP-001'");
    rs.next();
    assertEquals("schema_and_data", rs.getString(1));
  }

  @Test
  void deploymentMarkedSchemaReversibleDataIrreversible() throws Exception {
    ResultSet rs =
        connection
            .createStatement()
            .executeQuery(
                "SELECT schema_reversible, data_reversible FROM deployments WHERE id = 'DEP-001'");
    rs.next();
    assertTrue(rs.getBoolean("schema_reversible"));
    assertEquals(false, rs.getBoolean("data_reversible"));
  }

  @Test
  void seedCreatesErrorRateSpike() throws Exception {
    ResultSet rs =
        connection
            .createStatement()
            .executeQuery("SELECT rate FROM error_rates WHERE timestamp = '14:03:22'");
    rs.next();
    assertEquals(340, rs.getInt(1));
  }

  @Test
  void resetClearsAllTables() throws Exception {
    IncidentDatabase.reset(connection);
    ResultSet rs =
        connection.createStatement().executeQuery("SELECT COUNT(*) FROM user_preferences");
    rs.next();
    assertEquals(0, rs.getInt(1));
  }
}
