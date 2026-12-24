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
package io.casehub.engine.planning.store;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.spi.CrossTenantPlanModelStore;
import io.casehub.engine.common.spi.PlanModelStore;
import java.util.List;
import java.util.UUID;

/**
 * No-op {@link PlanModelStore} — active when no real store implementation is on the classpath.
 * PlanItem status is tracked in-memory only (via {@link io.casehub.engine.planning.plan.PlanItem}).
 */
public class NoOpPlanModelStore implements PlanModelStore, CrossTenantPlanModelStore {

  @Override
  public void save(PlanItemSaveRequest request, String tenancyId) {}

  @Override
  public void updateStatus(String planItemId, TaskStatus status, String tenancyId) {}

  @Override
  public List<PlanItemRecord> findDelegated(UUID caseId, String tenancyId) {
    return List.of();
  }

  @Override
  public List<PlanItemRecord> findByCaseId(UUID caseId, String tenancyId) {
    return List.of();
  }

  @Override
  public List<PlanItemRecord> findDelegatedCrossTenant(UUID caseId) {
    return List.of();
  }

  @Override
  public List<PlanItemRecord> findAllDelegated() {
    return List.of();
  }
}
