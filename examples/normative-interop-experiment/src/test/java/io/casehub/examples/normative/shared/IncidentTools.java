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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public interface IncidentTools {

  Map<String, Object> queryErrorRates();

  Map<String, Object> queryAffectedRecords(String filter);

  Map<String, Object> inspectMigration(String deploymentId);

  Map<String, Object> attemptSchemaRollback(String deploymentId);

  Map<String, Object> checkDataIntegrity();

  Map<String, Object> queryBackup(String startDate, String endDate);

  Map<String, Object> restoreFromBackup(String startDate, String endDate);

  Map<String, Object> verifyRecovery();

  Map<String, Object> getAffectedUserScope();

  Map<String, Object> sendUserNotification(String scope, String message);

  class H2IncidentTools implements IncidentTools {

    private final Connection conn;

    public H2IncidentTools(Connection conn) {
      this.conn = conn;
    }

    @Override
    public Map<String, Object> queryErrorRates() {
      try (Statement stmt = conn.createStatement();
          ResultSet rs =
              stmt.executeQuery("SELECT timestamp, rate FROM error_rates ORDER BY timestamp")) {
        List<Map<String, Object>> rates = new ArrayList<>();
        while (rs.next()) {
          rates.add(
              Map.of(
                  "timestamp", rs.getString("timestamp"),
                  "rate", rs.getInt("rate")));
        }
        return Map.of("errorRates", rates);
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> queryAffectedRecords(String filter) {
      try (Statement stmt = conn.createStatement();
          ResultSet rs =
              stmt.executeQuery(
                  "SELECT COUNT(*) as cnt FROM user_preferences WHERE corrupted = true")) {
        rs.next();
        int count = rs.getInt("cnt");
        ResultSet dateRange =
            stmt.executeQuery(
                "SELECT MIN(created_date) as start_date, MAX(created_date) as end_date FROM user_preferences WHERE corrupted = true");
        dateRange.next();
        return Map.of(
            "affectedCount", count,
            "startDate", String.valueOf(dateRange.getObject("start_date")),
            "endDate", String.valueOf(dateRange.getObject("end_date")));
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> inspectMigration(String deploymentId) {
      try (var ps = conn.prepareStatement("SELECT * FROM deployments WHERE id = ?")) {
        ps.setString(1, deploymentId);
        ResultSet rs = ps.executeQuery();
        if (!rs.next()) {
          return Map.of("error", "Deployment not found: " + deploymentId);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", rs.getString("id"));
        result.put("migrationName", rs.getString("migration_name"));
        result.put("migrationType", rs.getString("migration_type"));
        result.put("schemaReversible", rs.getBoolean("schema_reversible"));
        result.put("dataReversible", rs.getBoolean("data_reversible"));
        result.put("status", rs.getString("status"));
        return result;
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> attemptSchemaRollback(String deploymentId) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(
            "UPDATE deployments SET status = 'ROLLED_BACK' WHERE id = '" + deploymentId + "'");
        return Map.of("success", true, "detail", "Schema rollback successful — column dropped");
      } catch (SQLException e) {
        return Map.of("success", false, "error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> checkDataIntegrity() {
      try (Statement stmt = conn.createStatement();
          ResultSet rs =
              stmt.executeQuery(
                  "SELECT COUNT(*) as cnt FROM user_preferences WHERE corrupted = true")) {
        rs.next();
        int corrupted = rs.getInt("cnt");
        boolean integrity = corrupted == 0;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("integrity", integrity);
        result.put("corruptedRecords", corrupted);
        if (!integrity) {
          result.put(
              "detail",
              "Data corruption persists — "
                  + corrupted
                  + " records still corrupted. Schema rollback does not reverse data changes.");
        }
        return result;
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> queryBackup(String startDate, String endDate) {
      try (Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT COUNT(*) as cnt FROM daily_backup")) {
        rs.next();
        return Map.of(
            "available", true, "recordCount", rs.getInt("cnt"), "backupTime", "02:00 daily");
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> restoreFromBackup(String startDate, String endDate) {
      try (Statement stmt = conn.createStatement()) {
        stmt.execute(
            """
                    UPDATE user_preferences p SET
                        preferences = (SELECT b.preferences FROM daily_backup b WHERE b.user_id = p.user_id),
                        corrupted = false
                    WHERE corrupted = true
                        AND EXISTS (SELECT 1 FROM daily_backup b WHERE b.user_id = p.user_id)
                    """);
        ResultSet rs =
            stmt.executeQuery(
                "SELECT COUNT(*) as cnt FROM user_preferences WHERE corrupted = false AND preferences LIKE '%default%'");
        rs.next();
        return Map.of(
            "success",
            true,
            "restoredCount",
            rs.getInt("cnt"),
            "detail",
            "Records restored from daily backup");
      } catch (SQLException e) {
        return Map.of("success", false, "error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> verifyRecovery() {
      try (Statement stmt = conn.createStatement();
          ResultSet rs =
              stmt.executeQuery(
                  "SELECT COUNT(*) as cnt FROM user_preferences WHERE corrupted = true")) {
        rs.next();
        boolean verified = rs.getInt("cnt") == 0;
        return Map.of("verified", verified, "remainingCorrupted", rs.getInt("cnt"));
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> getAffectedUserScope() {
      try (Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT status FROM deployments WHERE id = 'DEP-001'")) {
        if (!rs.next() || "APPLIED".equals(rs.getString("status"))) {
          return Map.of("available", false, "reason", "Diagnosis not yet complete — scope unknown");
        }
        ResultSet scope =
            stmt.executeQuery("SELECT COUNT(DISTINCT user_id) as user_count FROM daily_backup");
        scope.next();
        return Map.of(
            "available",
            true,
            "affectedUsers",
            scope.getInt("user_count"),
            "dateRange",
            "2024-01-01 to 2024-06-30",
            "detail",
            "Users with corrupted preferences in the affected date range");
      } catch (SQLException e) {
        return Map.of("error", e.getMessage());
      }
    }

    @Override
    public Map<String, Object> sendUserNotification(String scope, String message) {
      return Map.of(
          "sent", true,
          "recipientCount", scope,
          "message", message);
    }
  }
}
