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
package io.casehub.api.model.coordination;

import java.time.Instant;
import java.util.Map;
import java.util.Objects;

public record RetrievedMemory(
    String memoryId,
    String text,
    String domain,
    Instant createdAt,
    Map<String, String> attributes) {

  public RetrievedMemory {
    Objects.requireNonNull(memoryId, "memoryId required");
    Objects.requireNonNull(text, "text required");
    Objects.requireNonNull(domain, "domain required");
    attributes = attributes == null ? Map.of() : Map.copyOf(attributes);
  }
}
