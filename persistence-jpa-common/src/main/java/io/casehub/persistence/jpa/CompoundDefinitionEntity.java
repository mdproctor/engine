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
import io.casehub.engine.common.internal.model.CompoundDefinitionRecord;
import io.casehub.engine.common.internal.model.CompoundDefinitionSaveRequest;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import java.util.UUID;

@Entity
@Table(
    name = "compound_definition",
    indexes = @Index(name = "idx_compound_def_case", columnList = "case_id"))
public class CompoundDefinitionEntity {

  @Id
  @Column(name = "compound_id", length = 255)
  public String compoundId;

  @Column(name = "case_id", nullable = false)
  public UUID caseId;

  @Column(name = "name", length = 255)
  public String name;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false, length = 50)
  public TaskStatus status;

  @Column(name = "generation", nullable = false)
  public int generation;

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

  @Column(name = "scoped_bindings", columnDefinition = "text")
  public String scopedBindings;

  @Column(name = "children", columnDefinition = "text")
  public String children;

  @Column(name = "tenancy_id", nullable = false, length = 64)
  public String tenancyId;

  public CompoundDefinitionRecord toRecord() {
    return new CompoundDefinitionRecord(
        compoundId,
        caseId,
        name,
        status,
        generation,
        parentCompoundId,
        completionSemantics,
        dispatchMode,
        planningStrategy,
        repeatable,
        scopedBindings,
        children,
        tenancyId);
  }

  public static CompoundDefinitionEntity fromRequest(CompoundDefinitionSaveRequest r) {
    var e = new CompoundDefinitionEntity();
    e.compoundId = r.compoundId();
    e.caseId = r.caseId();
    e.name = r.name();
    e.status = r.status();
    e.generation = r.generation();
    e.parentCompoundId = r.parentCompoundId();
    e.completionSemantics = r.completionSemantics();
    e.dispatchMode = r.dispatchMode();
    e.planningStrategy = r.planningStrategy();
    e.repeatable = r.repeatable();
    e.scopedBindings = r.scopedBindings();
    e.children = r.children();
    e.tenancyId = r.tenancyId();
    return e;
  }
}
