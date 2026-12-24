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
package io.casehub.engine.planning.snapshot;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.casehub.api.model.RecoveryLevel;
import java.util.List;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes({
  @JsonSubTypes.Type(
      value = PlanVersionTrigger.InitialDecomposition.class,
      name = "initial-decomposition"),
  @JsonSubTypes.Type(
      value = PlanVersionTrigger.CompoundAdaptation.class,
      name = "compound-adaptation"),
  @JsonSubTypes.Type(value = PlanVersionTrigger.CaseReplan.class, name = "case-replan")
})
public sealed interface PlanVersionTrigger {
  record InitialDecomposition(String goalName, String strategyId) implements PlanVersionTrigger {}

  record CompoundAdaptation(
      String compoundId, String bindingName, RecoveryLevel level, String rationale)
      implements PlanVersionTrigger {}

  record CaseReplan(RecoveryLevel level, String rationale, List<String> affectedCompoundIds)
      implements PlanVersionTrigger {}
}
