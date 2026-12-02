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
package io.casehub.desiredstate.engine;

import io.casehub.desiredstate.api.DesiredStateGraph;
import jakarta.enterprise.context.ApplicationScoped;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class DesiredStateExecutionRegistry {

  private final ConcurrentHashMap<String, DesiredStateExecutionContext> contexts =
      new ConcurrentHashMap<>();

  public void register(String executionId, DesiredStateGraph graph, String tenancyId) {
    contexts.put(executionId, new DesiredStateExecutionContext(graph, tenancyId));
  }

  public DesiredStateExecutionContext get(String executionId) {
    DesiredStateExecutionContext ctx = contexts.get(executionId);
    if (ctx == null) {
      throw new IllegalStateException("No execution context registered for: " + executionId);
    }
    return ctx;
  }

  public void remove(String executionId) {
    contexts.remove(executionId);
  }

  private final ConcurrentHashMap<String, UUID> activeCases = new ConcurrentHashMap<>();

  public Optional<UUID> getActiveCaseId(String tenancyId) {
    return Optional.ofNullable(activeCases.get(tenancyId));
  }

  public void setActiveCaseId(String tenancyId, UUID caseId) {
    activeCases.put(tenancyId, caseId);
  }

  public void clearActiveCaseId(String tenancyId) {
    activeCases.remove(tenancyId);
  }
}
