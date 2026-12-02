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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.casehub.desiredstate.api.DesiredStateGraph;
import io.casehub.desiredstate.runtime.DefaultDesiredStateGraphFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DesiredStateExecutionRegistryTest {

  private DesiredStateExecutionRegistry registry;
  private DesiredStateGraph graph;

  @BeforeEach
  void setUp() {
    registry = new DesiredStateExecutionRegistry();
    graph = new DefaultDesiredStateGraphFactory().empty();
  }

  @Test
  void registerAndGet() {
    registry.register("exec-1", graph, "tenant-a");

    DesiredStateExecutionContext ctx = registry.get("exec-1");
    assertThat(ctx.graph()).isSameAs(graph);
    assertThat(ctx.tenancyId()).isEqualTo("tenant-a");
  }

  @Test
  void getMissingKeyThrows() {
    assertThatThrownBy(() -> registry.get("nonexistent"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("nonexistent");
  }

  @Test
  void removeDeletesEntry() {
    registry.register("exec-2", graph, "tenant-b");
    registry.remove("exec-2");

    assertThatThrownBy(() -> registry.get("exec-2")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void removeMissingKeyIsSilent() {
    registry.remove("nonexistent");
  }
}
