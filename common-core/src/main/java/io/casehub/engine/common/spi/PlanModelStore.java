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
package io.casehub.engine.common.spi;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.CompoundDefinitionRecord;
import io.casehub.engine.common.internal.model.CompoundDefinitionSaveRequest;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.internal.model.PlanModelStateRecord;
import io.casehub.engine.common.internal.model.PlanModelStateSaveRequest;
import java.util.List;
import java.util.UUID;

/**
 * Blocking SPI for durable PlanItem status persistence.
 *
 * <p>tenancyId is explicit on all methods. Cross-tenant access is on the separate {@link
 * CrossTenantPlanModelStore} interface.
 */
public interface PlanModelStore {

  void save(PlanItemSaveRequest request, String tenancyId);

  void updateStatus(String planItemId, TaskStatus status, String tenancyId);

  List<PlanItemRecord> findByCaseId(UUID caseId, String tenancyId);

  List<PlanItemRecord> findDelegated(UUID caseId, String tenancyId);

  default int incrementDispatchAttempts(String planItemId, String tenancyId) {
    return 0;
  }

  default void saveCompoundDefinition(CompoundDefinitionSaveRequest request, String tenancyId) {}

  default void updateCompoundState(
      String compoundId, UUID caseId, TaskStatus status, int generation, String tenancyId) {}

  default List<CompoundDefinitionRecord> findCompoundsByCaseId(UUID caseId, String tenancyId) {
    return List.of();
  }

  default void deleteCompoundsByCaseId(UUID caseId, String tenancyId) {}

  default void savePlanModelState(PlanModelStateSaveRequest request, String tenancyId) {}

  default java.util.Optional<PlanModelStateRecord> findPlanModelState(
      UUID caseId, String tenancyId) {
    return java.util.Optional.empty();
  }

  default void deletePlanModelState(UUID caseId, String tenancyId) {}
}
