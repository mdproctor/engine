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

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.casehub.examples.normative.shared.ComparisonResult;
import io.casehub.examples.normative.shared.ExperimentMetrics;
import io.casehub.examples.normative.shared.IncidentDatabase;
import io.casehub.examples.normative.shared.IncidentTools;
import io.casehub.examples.normative.varianta.VariantAMetrics;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * Drives the Variant B incident case through the full CaseHub engine lifecycle.
 *
 * <p>Verifies that the normative layer (YAML bindings, typed outcomes, goal-based completion)
 * correctly orchestrates the five-agent incident scenario: detection → diagnosis → rollback (fails)
 * → recovery → confirmed notification → case COMPLETED.
 *
 * <p>Single test method to avoid cross-test interference from shared engine state (Quartz
 * idempotency keys, CaseInstanceCache, ScopedWorkerRegistry).
 */
@QuarkusTest
class NormativeInteropIntegrationTest {

  private static final Logger LOG =
      Logger.getLogger(NormativeInteropIntegrationTest.class.getName());

  @Inject TestIncidentCaseHub caseHub;
  @Inject CaseInstanceCache caseInstanceCache;
  @Inject EventLogRepository eventLogRepository;

  @Test
  void incidentCase_fullLifecycle() {
    UUID caseId = caseHub.startCase(Map.of("incident_started", true));
    assertNotNull(caseId);

    await()
        .atMost(30, TimeUnit.SECONDS)
        .pollInterval(500, TimeUnit.MILLISECONDS)
        .untilAsserted(
            () -> {
              CaseInstance instance = caseInstanceCache.get(caseId);
              assertNotNull(instance, "case instance should be in cache");
              assertEquals(
                  CaseStatus.COMPLETED,
                  instance.getState(),
                  "case should reach COMPLETED — was: " + instance.getState());
            });

    CaseInstance completed = caseInstanceCache.get(caseId);
    var context = completed.getCaseContext();

    // Detection and diagnosis completed
    assertNotNull(context.get("detection"), "detection output should be in context");
    assertNotNull(context.get("diagnosis"), "diagnosis output should be in context");

    // Rollback failed — recorded in _diagnostics
    @SuppressWarnings("unchecked")
    Map<String, Object> diagnostics = (Map<String, Object>) context.get("_diagnostics");
    assertNotNull(diagnostics, "_diagnostics should record rollback failure");
    assertTrue(diagnostics.containsKey("rollback"), "_diagnostics should have rollback entry");

    // Recovery succeeded and verified
    assertNotNull(context.get("recovery"), "recovery output should be in context");
    @SuppressWarnings("unchecked")
    Map<String, Object> recovery = (Map<String, Object>) context.get("recovery");
    assertEquals(true, recovery.get("verified"), "recovery should be verified");

    // Confirmed notification sent
    assertNotNull(
        context.get("confirmed_notification"), "confirmed notification should be in context");
    @SuppressWarnings("unchecked")
    Map<String, Object> notification = (Map<String, Object>) context.get("confirmed_notification");
    assertEquals(true, notification.get("completed"), "notification should be completed");

    // Auditable event log
    var events =
        eventLogRepository.findByCaseAndTypes(
            caseId, Arrays.asList(CaseHubEventType.values()), completed.tenancyId);
    assertTrue(events.size() > 5, "should have multiple event log entries — got: " + events.size());

    // ── Comparison: Variant A (deterministic) vs Variant B (engine) ──
    var variantARecorder = VariantAMetrics.runDeterministicScenario();
    ExperimentMetrics metricsA = VariantAMetrics.extract(variantARecorder);
    ExperimentMetrics metricsB = VariantBMetrics.extract(events);

    ComparisonResult comparison = ComparisonResult.compare(metricsA, metricsB);
    LOG.info("\n" + comparison.toReport());

    // Variant B should have richer event types than A's string-based actions
    assertTrue(
        metricsB.distinctEventTypes() >= metricsA.distinctEventTypes(),
        "Variant B should have at least as many event types as A");

    // Variant B outcomes are fully typed; Variant A has zero typed outcomes
    assertTrue(metricsB.typedOutcomes() > 0, "Variant B should have typed outcomes");
    assertEquals(0, metricsA.typedOutcomes(), "Variant A should have zero typed outcomes");

    // Variant B failure cascade is automatic (binding preconditions); A is manual
    assertTrue(metricsB.failureCascadeAutomatic(), "Variant B failure cascade should be automatic");
    assertTrue(!metricsA.failureCascadeAutomatic(), "Variant A failure cascade should be manual");

    // Variant B has zero hardcoded agent references; A has at least 3
    assertEquals(
        0, metricsB.hardcodedAgentReferences(), "Variant B should have no hardcoded agent refs");
    assertTrue(
        metricsA.hardcodedAgentReferences() > 0, "Variant A should have hardcoded agent refs");

    // Variant B uses capability-based routing and goal-based completion
    assertTrue(metricsB.capabilityBasedRouting(), "Variant B should use capability-based routing");
    assertTrue(metricsB.goalBasedCompletion(), "Variant B should use goal-based completion");
  }

  @ApplicationScoped
  public static class TestIncidentCaseHub extends IncidentCaseHub {

    @PostConstruct
    void init() {
      try {
        Connection conn =
            DriverManager.getConnection("jdbc:h2:mem:incident;DB_CLOSE_DELAY=-1;MODE=PostgreSQL");
        IncidentDatabase.seed(conn);
        configure(null, new IncidentTools.H2IncidentTools(conn));
      } catch (Exception e) {
        throw new RuntimeException("Failed to seed incident database", e);
      }
    }
  }
}
