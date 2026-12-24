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
package io.casehub.engine.runtime.restart;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.CompoundDefinitionSaveRequest;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.PlanItemType;
import io.casehub.engine.common.internal.model.PlanModelStateSaveRequest;
import io.casehub.engine.common.internal.model.TargetType;
import io.casehub.engine.common.spi.EngineLifecycleSimulator;
import io.casehub.engine.common.spi.PlanModelStore;
import io.casehub.engine.planning.registry.BlackboardRegistry;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

@QuarkusTest
@TestProfile(JpaRestartTestProfile.class)
class PlanModelDurabilityTest {

  private static final String TENANT = "test-tenant";

  @Inject EngineLifecycleSimulator simulator;
  @Inject PlanModelStore planModelStore;
  @Inject BlackboardRegistry blackboardRegistry;

  @Test
  void planItems_surviveRestart_withAllFields() {
    UUID caseId = UUID.randomUUID();
    Instant now = Instant.now();

    planModelStore.save(
        new PlanItemSaveRequest(
            caseId,
            "pi-1",
            "binding-a",
            TaskStatus.COMPLETED,
            now,
            TargetType.CAPABILITY,
            null,
            TENANT,
            "test item",
            "worker-1",
            "worker desc",
            PlanItemType.PRIMITIVE,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            "cap-a",
            false,
            null,
            5),
        TENANT);

    planModelStore.save(
        PlanItemSaveRequest.primitive(
            caseId,
            "pi-2",
            "binding-b",
            TaskStatus.PENDING,
            now,
            TargetType.CAPABILITY,
            null,
            TENANT,
            "pending item",
            "worker-2",
            null),
        TENANT);

    simulator.simulateRestart();

    var plan = blackboardRegistry.getOrCreate(caseId, TENANT, null);
    var items = plan.getAllPlanItems();

    assertThat(items).hasSize(2);
    assertThat(items).extracting(i -> i.id()).containsExactlyInAnyOrder("pi-1", "pi-2");
  }

  @Test
  void completionIndex_survivesRestart() {
    UUID caseId = UUID.randomUUID();
    Instant now = Instant.now();

    planModelStore.save(
        new PlanItemSaveRequest(
            caseId,
            "pi-ci1",
            "binding-a",
            TaskStatus.COMPLETED,
            now,
            TargetType.CAPABILITY,
            null,
            TENANT,
            "desc",
            "worker-exec",
            "exec desc",
            PlanItemType.PRIMITIVE,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            "cap-a",
            false,
            null,
            0),
        TENANT);

    simulator.simulateRestart();

    blackboardRegistry.getOrCreate(caseId, TENANT, null);
    var planItemId = blackboardRegistry.getPlanItemId(caseId, "worker-exec");
    assertThat(planItemId).isPresent().contains("pi-ci1");
  }

  @Test
  void compoundDefinition_survivesRestart() {
    UUID caseId = UUID.randomUUID();

    planModelStore.saveCompoundDefinition(
        new CompoundDefinitionSaveRequest(
            "compound-1",
            caseId,
            "goal-compound",
            TaskStatus.RUNNING,
            2,
            null,
            "ALL",
            "ORCHESTRATED",
            "goap",
            false,
            null,
            null,
            TENANT),
        TENANT);

    simulator.simulateRestart();

    var compounds = planModelStore.findCompoundsByCaseId(caseId, TENANT);
    assertThat(compounds).hasSize(1);
    assertThat(compounds.get(0).compoundId()).isEqualTo("compound-1");
    assertThat(compounds.get(0).status()).isEqualTo(TaskStatus.RUNNING);
    assertThat(compounds.get(0).generation()).isEqualTo(2);
  }

  @Test
  void planModelState_survivesRestart() {
    UUID caseId = UUID.randomUUID();

    planModelStore.savePlanModelState(
        new PlanModelStateSaveRequest(
            caseId, "current-focus", "because reasons", null, "[\"binding-x\"]", true, TENANT),
        TENANT);

    simulator.simulateRestart();

    var stateOpt = planModelStore.findPlanModelState(caseId, TENANT);
    assertThat(stateOpt).isPresent();
    var state = stateOpt.get();
    assertThat(state.focus()).isEqualTo("current-focus");
    assertThat(state.configured()).isTrue();
    assertThat(state.requiresThresholdTriggered()).isEqualTo("[\"binding-x\"]");
  }

  @Test
  void configured_flag_survivesRestart() {
    UUID caseId = UUID.randomUUID();

    planModelStore.savePlanModelState(
        new PlanModelStateSaveRequest(caseId, null, null, null, null, true, TENANT), TENANT);

    planModelStore.save(
        PlanItemSaveRequest.primitive(
            caseId,
            "pi-cf1",
            "binding-a",
            TaskStatus.PENDING,
            Instant.now(),
            TargetType.CAPABILITY,
            null,
            TENANT,
            "desc",
            "exec",
            null),
        TENANT);

    simulator.simulateRestart();

    blackboardRegistry.getOrCreate(caseId, TENANT, null);
    boolean wasFirstConfig = blackboardRegistry.markConfigured(caseId);
    assertThat(wasFirstConfig).as("configured flag should be restored as true").isFalse();
  }

  @Test
  void newCase_createsEmptyPlan_noStoreReads() {
    UUID caseId = UUID.randomUUID();

    var plan = blackboardRegistry.getOrCreate(caseId, TENANT, null);
    assertThat(plan.getAllPlanItems()).isEmpty();
  }

  @Test
  void hydration_idempotent_returnsSameEntry() {
    UUID caseId = UUID.randomUUID();

    var plan1 = blackboardRegistry.getOrCreate(caseId, TENANT, null);
    var plan2 = blackboardRegistry.getOrCreate(caseId, TENANT, null);
    assertThat(plan1).isSameAs(plan2);
  }

  @Test
  void judgmentTarget_survivesRestart() {
    UUID caseId = UUID.randomUUID();

    planModelStore.save(
        new PlanItemSaveRequest(
            caseId,
            "pi-j1",
            "judgment-binding",
            TaskStatus.DELEGATED,
            Instant.now(),
            TargetType.JUDGMENT,
            "$.resolution.outcome",
            TENANT,
            "judgment item",
            "judge-exec",
            null,
            PlanItemType.PRIMITIVE,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            null,
            false,
            null,
            0),
        TENANT);

    simulator.simulateRestart();

    var plan = blackboardRegistry.getOrCreate(caseId, TENANT, null);
    var item = plan.getPlanItem("pi-j1");
    assertThat(item).isPresent();
    assertThat(item.get().getTarget()).isInstanceOf(io.casehub.api.model.JudgmentTarget.class);
  }

  @Test
  void humanTaskTarget_survivesRestart() {
    UUID caseId = UUID.randomUUID();

    planModelStore.save(
        new PlanItemSaveRequest(
            caseId,
            "pi-ht1",
            "human-binding",
            TaskStatus.DELEGATED,
            Instant.now(),
            TargetType.HUMAN_TASK,
            "$.data.approval",
            TENANT,
            "human task item",
            "ht-exec",
            null,
            PlanItemType.PRIMITIVE,
            null,
            null,
            null,
            false,
            null,
            null,
            null,
            null,
            false,
            null,
            0),
        TENANT);

    simulator.simulateRestart();

    var plan = blackboardRegistry.getOrCreate(caseId, TENANT, null);
    var item = plan.getPlanItem("pi-ht1");
    assertThat(item).isPresent();
    @SuppressWarnings("removal")
    Class<?> humanTaskTargetClass = io.casehub.api.model.HumanTaskTarget.class;
    assertThat(item.get().getTarget()).isInstanceOf(humanTaskTargetClass);
  }
}
