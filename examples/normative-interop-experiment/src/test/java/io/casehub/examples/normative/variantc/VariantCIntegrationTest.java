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

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.casehub.api.model.CaseStatus;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.spi.cache.CaseInstanceCache;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Variant C: Qhorus-governed incident case. Workers are external — no in-process functions. The
 * {@link ChannelDrivenIncidentSimulator} intercepts COMMANDs posted on case channels and responds
 * with typed speech acts (DONE, DECLINE, FAILURE). The {@code QhorusMessageSignalBridge} translates
 * these into engine events.
 *
 * <p>Compare with Variant B where workers are in-process lambdas returning {@code WorkerResult}
 * directly. Same scenario, same tools, same H2 database — different integration model.
 */
@QuarkusTest
@TestProfile(VariantCIntegrationTest.VariantCProfile.class)
class VariantCIntegrationTest {

  @Inject TestIncidentCaseHubC caseHub;
  @Inject CaseInstanceCache caseInstanceCache;
  @Inject ChannelDrivenIncidentSimulator simulator;

  @Test
  void incidentCase_channelDriven_fullLifecycle() {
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

    // Same assertions as Variant B — same scenario, same outcomes
    assertNotNull(context.get("detection"), "detection output should be in context");
    assertNotNull(context.get("diagnosis"), "diagnosis output should be in context");
    assertNotNull(context.get("recovery"), "recovery output should be in context");
    assertNotNull(
        context.get("confirmed_notification"), "confirmed notification should be in context");

    @SuppressWarnings("unchecked")
    Map<String, Object> recovery = (Map<String, Object>) context.get("recovery");
    assertEquals(true, recovery.get("verified"), "recovery should be verified");

    @SuppressWarnings("unchecked")
    Map<String, Object> notification = (Map<String, Object>) context.get("confirmed_notification");
    assertEquals(true, notification.get("completed"), "notification should be completed");

    // Verify speech acts flowed through channels
    var commands = simulator.getCommandLog();
    assertTrue(
        commands.size() >= 5,
        "at least 5 COMMANDs should have been posted — got: " + commands.size());
  }

  @ApplicationScoped
  public static class TestIncidentCaseHubC extends IncidentCaseHubC {}

  public static class VariantCProfile implements QuarkusTestProfile {
    @Override
    public String getConfigProfile() {
      return "variantc";
    }
  }
}
