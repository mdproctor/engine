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
package io.casehub.persistence.jpa;

import io.casehub.api.model.coordination.TaskStatus;
import io.casehub.engine.common.internal.model.PlanItemRecord;
import io.casehub.engine.common.internal.model.PlanItemSaveRequest;
import io.casehub.engine.common.spi.CrossTenantPlanModelStore;
import io.casehub.engine.common.spi.PlanModelStore;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.transaction.Transactional;
import java.util.List;
import java.util.UUID;

@Alternative
@Priority(2)
@ApplicationScoped
public class JpaPlanModelStore implements PlanModelStore, CrossTenantPlanModelStore {

  private final EntityManager em;
  private final TenantContextManager tcm;

  @Inject
  JpaPlanModelStore(EntityManager em, TenantContextManager tcm) {
    this.em = em;
    this.tcm = tcm;
  }

  @Override
  @Transactional
  public void save(PlanItemSaveRequest request, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    PlanItemEntity e = new PlanItemEntity();
    e.tenancyId = tenancyId;
    e.caseId = request.caseId();
    e.planItemId = request.planItemId();
    e.bindingName = request.bindingName();
    e.status = request.status();
    e.createdAt = request.createdAt();
    e.completedAt = null;
    e.targetType = request.targetType();
    e.outputMappingExpression = request.outputMappingExpression();
    e.description = request.description();
    e.executorName = request.executorName();
    e.executorDescription = request.executorDescription();
    e.lifecycleScope = request.lifecycleScope();
    e.activationContext =
        request.activationContext() != null ? request.activationContext().toString() : null;
    e.capabilityName = request.capabilityName();
    e.planItemType = request.planItemType();
    e.parentCompoundId = request.parentCompoundId();
    e.completionSemantics = request.completionSemantics();
    e.dispatchMode = request.dispatchMode();
    e.planningStrategy = request.planningStrategy();
    e.repeatable = request.repeatable();
    e.compensation = request.compensation();
    e.compensatesItemId = request.compensatesItemId();
    e.priority = request.priority();
    em.merge(e);
  }

  @Override
  @Transactional
  public void updateStatus(String planItemId, TaskStatus status, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.flush();
    if (status.isTerminal()) {
      em.createQuery(
              "UPDATE PlanItemEntity SET status = :status, completedAt = :completedAt WHERE planItemId = :planItemId")
          .setParameter("status", status)
          .setParameter("completedAt", java.time.Instant.now())
          .setParameter("planItemId", planItemId)
          .executeUpdate();
    } else {
      em.createQuery("UPDATE PlanItemEntity SET status = :status WHERE planItemId = :planItemId")
          .setParameter("status", status)
          .setParameter("planItemId", planItemId)
          .executeUpdate();
    }
  }

  @Override
  @Transactional
  public int incrementDispatchAttempts(String planItemId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.flush();
    em.createQuery(
            "UPDATE PlanItemEntity SET dispatchAttempts = dispatchAttempts + 1 WHERE planItemId = :planItemId")
        .setParameter("planItemId", planItemId)
        .executeUpdate();
    return em.createQuery(
            "SELECT e.dispatchAttempts FROM PlanItemEntity e WHERE e.planItemId = :planItemId",
            Integer.class)
        .setParameter("planItemId", planItemId)
        .getSingleResult();
  }

  @Override
  @Transactional
  public void saveCompoundDefinition(
      io.casehub.engine.common.internal.model.CompoundDefinitionSaveRequest request,
      String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.merge(CompoundDefinitionEntity.fromRequest(request));
  }

  @Override
  @Transactional
  public void updateCompoundState(
      String compoundId, UUID caseId, TaskStatus status, int generation, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.flush();
    em.createQuery(
            "UPDATE CompoundDefinitionEntity SET status = :status, generation = :generation WHERE compoundId = :compoundId AND caseId = :caseId")
        .setParameter("status", status)
        .setParameter("generation", generation)
        .setParameter("compoundId", compoundId)
        .setParameter("caseId", caseId)
        .executeUpdate();
  }

  @Override
  @Transactional
  public java.util.List<io.casehub.engine.common.internal.model.CompoundDefinitionRecord>
      findCompoundsByCaseId(UUID caseId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    return em
        .createQuery(
            "SELECT e FROM CompoundDefinitionEntity e WHERE e.caseId = :caseId AND e.tenancyId = :tenancyId",
            CompoundDefinitionEntity.class)
        .setParameter("caseId", caseId)
        .setParameter("tenancyId", tenancyId)
        .getResultList()
        .stream()
        .map(CompoundDefinitionEntity::toRecord)
        .toList();
  }

  @Override
  @Transactional
  public void deleteCompoundsByCaseId(UUID caseId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.createQuery(
            "DELETE FROM CompoundDefinitionEntity WHERE caseId = :caseId AND tenancyId = :tenancyId")
        .setParameter("caseId", caseId)
        .setParameter("tenancyId", tenancyId)
        .executeUpdate();
  }

  @Override
  @Transactional
  public void savePlanModelState(
      io.casehub.engine.common.internal.model.PlanModelStateSaveRequest request, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.merge(PlanModelStateEntity.fromRequest(request));
  }

  @Override
  @Transactional
  public java.util.Optional<io.casehub.engine.common.internal.model.PlanModelStateRecord>
      findPlanModelState(UUID caseId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    var results =
        em.createQuery(
                "SELECT e FROM PlanModelStateEntity e WHERE e.caseId = :caseId AND e.tenancyId = :tenancyId",
                PlanModelStateEntity.class)
            .setParameter("caseId", caseId)
            .setParameter("tenancyId", tenancyId)
            .getResultList();
    return results.isEmpty()
        ? java.util.Optional.empty()
        : java.util.Optional.of(results.get(0).toRecord());
  }

  @Override
  @Transactional
  public void deletePlanModelState(UUID caseId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    em.createQuery(
            "DELETE FROM PlanModelStateEntity WHERE caseId = :caseId AND tenancyId = :tenancyId")
        .setParameter("caseId", caseId)
        .setParameter("tenancyId", tenancyId)
        .executeUpdate();
  }

  @Override
  @Transactional
  public List<PlanItemRecord> findByCaseId(UUID caseId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    return em
        .createQuery(
            "SELECT e FROM PlanItemEntity e WHERE e.caseId = :caseId AND e.tenancyId = :tenancyId",
            PlanItemEntity.class)
        .setParameter("caseId", caseId)
        .setParameter("tenancyId", tenancyId)
        .getResultList()
        .stream()
        .map(this::toRecord)
        .toList();
  }

  @Override
  @Transactional
  public List<PlanItemRecord> findDelegated(UUID caseId, String tenancyId) {
    tcm.setTenantContext(tenancyId);
    return em
        .createQuery(
            "SELECT e FROM PlanItemEntity e WHERE e.caseId = :caseId AND e.status = :status AND e.tenancyId = :tenancyId",
            PlanItemEntity.class)
        .setParameter("caseId", caseId)
        .setParameter("status", TaskStatus.DELEGATED)
        .setParameter("tenancyId", tenancyId)
        .getResultList()
        .stream()
        .map(this::toRecord)
        .toList();
  }

  @Override
  @Transactional
  public List<PlanItemRecord> findDelegatedCrossTenant(UUID caseId) {
    tcm.setCrossTenantContext();
    return em
        .createQuery(
            "SELECT e FROM PlanItemEntity e WHERE e.caseId = :caseId AND e.status = :status",
            PlanItemEntity.class)
        .setParameter("caseId", caseId)
        .setParameter("status", TaskStatus.DELEGATED)
        .getResultList()
        .stream()
        .map(this::toRecord)
        .toList();
  }

  @Override
  @Transactional
  public List<PlanItemRecord> findAllDelegated() {
    tcm.setCrossTenantContext();
    return em
        .createQuery(
            "SELECT e FROM PlanItemEntity e WHERE e.status = :status", PlanItemEntity.class)
        .setParameter("status", TaskStatus.DELEGATED)
        .getResultList()
        .stream()
        .map(this::toRecord)
        .toList();
  }

  private PlanItemRecord toRecord(PlanItemEntity e) {
    return new PlanItemRecord(
        e.caseId,
        e.planItemId,
        e.bindingName,
        e.status,
        e.createdAt,
        e.completedAt,
        e.targetType,
        e.outputMappingExpression,
        e.tenancyId,
        e.description,
        e.executorName,
        e.executorDescription,
        e.planItemType,
        e.planningStrategy,
        e.completionSemantics,
        e.dispatchMode,
        e.repeatable,
        e.parentCompoundId,
        e.lifecycleScope,
        parseJsonNode(e.activationContext),
        e.variantId,
        e.capabilityName,
        e.compensation,
        e.compensatesItemId,
        e.priority);
  }

  private static com.fasterxml.jackson.databind.JsonNode parseJsonNode(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
    } catch (Exception e) {
      return null;
    }
  }
}
