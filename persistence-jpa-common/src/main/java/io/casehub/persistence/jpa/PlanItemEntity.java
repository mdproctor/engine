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
import io.casehub.engine.common.internal.model.TargetType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;

@Entity
@DynamicUpdate
@Table(
    name = "plan_item",
    indexes = {
      @Index(name = "idx_plan_item_plan_item_id", columnList = "plan_item_id"),
      @Index(name = "idx_plan_item_case_id", columnList = "case_id"),
      @Index(name = "idx_plan_item_tenancy_id", columnList = "tenancy_id")
    })
public class PlanItemEntity {

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  public Long id;

  @Column(name = "plan_item_id", nullable = false, unique = true, length = 36)
  public String planItemId;

  @Column(name = "case_id", nullable = false)
  public UUID caseId;

  @Column(name = "binding_name", nullable = false, length = 255)
  public String bindingName;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false, length = 50)
  public TaskStatus status;

  @Column(name = "created_at", nullable = false)
  public Instant createdAt;

  @Column(name = "completed_at")
  public Instant completedAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "target_type", length = 20)
  public TargetType targetType;

  @Column(name = "output_mapping_expression", length = 1000)
  public String outputMappingExpression;

  @Column(name = "tenancy_id", nullable = false, length = 64)
  public String tenancyId;

  @Column(name = "description", length = 1000)
  public String description;

  @Column(name = "executor_name", length = 255)
  public String executorName;

  @Column(name = "executor_description", length = 1000)
  public String executorDescription;

  @Column(name = "lifecycle_scope", length = 20)
  public String lifecycleScope;

  @Column(name = "activation_context", columnDefinition = "text")
  public String activationContext;

  @Column(name = "capability_name", length = 255)
  public String capabilityName;

  @Column(name = "dispatch_attempts", nullable = false)
  public int dispatchAttempts;

  @Enumerated(EnumType.STRING)
  @Column(name = "plan_item_type", nullable = false, length = 20)
  public io.casehub.engine.common.internal.model.PlanItemType planItemType =
      io.casehub.engine.common.internal.model.PlanItemType.PRIMITIVE;

  @Column(name = "parent_compound_id", length = 255)
  public String parentCompoundId;

  @Column(name = "completion_semantics", length = 50)
  public String completionSemantics;

  @Column(name = "dispatch_mode", length = 20)
  public String dispatchMode;

  @Column(name = "planning_strategy", length = 255)
  public String planningStrategy;

  @Column(name = "repeatable", nullable = false)
  public boolean repeatable;

  @Column(name = "variant_id", length = 255)
  public String variantId;

  @Column(name = "compensation", nullable = false)
  public boolean compensation;

  @Column(name = "compensates_item_id", length = 36)
  public String compensatesItemId;

  @Column(name = "priority", nullable = false)
  public int priority;
}
