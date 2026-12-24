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
package io.casehub.api.model;

import io.casehub.api.context.PropagationContext;
import io.casehub.api.model.coordination.RetrievedMemory;
import io.casehub.api.spi.routing.RetrievedExperience;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record WorkerContext(
    String taskDescription,
    UUID caseId,
    List<CaseChannel> channels,
    List<WorkerSummary> priorWorkers,
    PropagationContext propagationContext,
    Map<String, Object> properties,
    List<RetrievedExperience> experiences,
    List<RetrievedMemory> memories,
    List<FailureDiagnosis> failureDiagnoses) {

  public WorkerContext {
    channels = channels == null ? List.of() : List.copyOf(channels);
    priorWorkers = priorWorkers == null ? List.of() : List.copyOf(priorWorkers);
    properties =
        properties == null
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    experiences = experiences == null ? List.of() : List.copyOf(experiences);
    memories = memories == null ? List.of() : List.copyOf(memories);
    failureDiagnoses = failureDiagnoses == null ? List.of() : List.copyOf(failureDiagnoses);
  }

  public WorkerContext(
      String taskDescription,
      UUID caseId,
      List<CaseChannel> channels,
      List<WorkerSummary> priorWorkers,
      PropagationContext propagationContext,
      Map<String, Object> properties,
      List<RetrievedExperience> experiences,
      List<RetrievedMemory> memories) {
    this(
        taskDescription,
        caseId,
        channels,
        priorWorkers,
        propagationContext,
        properties,
        experiences,
        memories,
        List.of());
  }

  public WorkerContext(
      String taskDescription,
      UUID caseId,
      List<CaseChannel> channels,
      List<WorkerSummary> priorWorkers,
      PropagationContext propagationContext,
      Map<String, Object> properties,
      List<RetrievedExperience> experiences) {
    this(
        taskDescription,
        caseId,
        channels,
        priorWorkers,
        propagationContext,
        properties,
        experiences,
        List.of(),
        List.of());
  }

  public WorkerContext(
      String taskDescription,
      UUID caseId,
      List<CaseChannel> channels,
      List<WorkerSummary> priorWorkers,
      PropagationContext propagationContext,
      Map<String, Object> properties) {
    this(
        taskDescription,
        caseId,
        channels,
        priorWorkers,
        propagationContext,
        properties,
        List.of(),
        List.of(),
        List.of());
  }
}
