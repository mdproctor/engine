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
package io.casehub.engine.planning.adaptation;

import io.casehub.api.model.coordination.RetrievedMemory;
import io.casehub.api.spi.routing.RetrievedExperience;
import io.casehub.worker.api.Capability;
import java.util.List;
import java.util.Objects;

public record RevisionContext(
    AdaptationContext adaptationContext,
    AdaptationCause cause,
    List<Capability> capabilities,
    List<RetrievedMemory> memories,
    List<RetrievedExperience> experiences) {

  public RevisionContext {
    Objects.requireNonNull(adaptationContext, "adaptationContext");
    Objects.requireNonNull(cause, "cause");
    capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    memories = memories == null ? List.of() : List.copyOf(memories);
    experiences = experiences == null ? List.of() : List.copyOf(experiences);
  }

  public RevisionContext(
      AdaptationContext adaptationContext,
      AdaptationCause cause,
      List<Capability> capabilities,
      List<RetrievedMemory> memories) {
    this(adaptationContext, cause, capabilities, memories, List.of());
  }
}
