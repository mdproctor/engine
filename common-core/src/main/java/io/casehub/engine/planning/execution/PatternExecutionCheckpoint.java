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
package io.casehub.engine.planning.execution;

import io.casehub.engine.planning.snapshot.DagPlanSnapshot;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public record PatternExecutionCheckpoint(
    UUID caseId,
    String patternId,
    int completedIterations,
    List<AgentResultRecord> results,
    Set<String> excludedAgents,
    DagPlanSnapshot currentPlan,
    int replanCount,
    Map<String, Object> driverState) {

  public PatternExecutionCheckpoint {
    results = List.copyOf(results);
    excludedAgents = Set.copyOf(excludedAgents);
    driverState = Map.copyOf(driverState);
  }
}
