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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Optional;

import io.casehub.api.model.coordination.TaskStatus;
import org.junit.jupiter.api.Test;

class ForwardReplanRevisionTest {

  @Test
  void idIsForwardReplan() {
    assertEquals("forward-replan", new ForwardReplanRevision(Optional.empty()).id());
  }

  @Test
  void includesConstraintTextInRevisionPrompt() {
    var capturedPrompt = new java.util.concurrent.atomic.AtomicReference<String>();

    io.casehub.platform.agent.AgentProvider provider =
        new io.casehub.platform.agent.AgentProvider() {
          @Override
          public io.smallrye.mutiny.Multi<io.casehub.platform.agent.AgentEvent> invoke(
              io.casehub.platform.agent.AgentSessionConfig config) {
            capturedPrompt.set(config.userPrompt());
            String responseJson =
                "{\"steps\": [{\"id\": \"s1\", \"description\": \"step\", \"capabilityName\": \"analysis\"}]}";
            return io.smallrye.mutiny.Multi.createFrom()
                .items(
                    new io.casehub.platform.agent.AgentEvent.TextDelta(responseJson),
                    new io.casehub.platform.agent.AgentEvent.InvocationComplete(
                        0, 0, 0, 0, 0, null, 0L, 0L, null, 0, false, null, null));
          }

          @Override
          public io.casehub.platform.agent.AgentSession openSession(
              io.casehub.platform.agent.AgentSessionInit init) {
            throw new UnsupportedOperationException();
          }
        };

    var revision = new ForwardReplanRevision(Optional.of(provider));

    var constraints =
        new io.casehub.engine.plan.PlanningConstraints(
            java.time.Duration.ofMinutes(30),
            3,
            java.util.Map.of("speed", 0.8),
            java.util.Map.of("tokens", 5000));
    var definition =
        io.casehub.api.model.CaseDefinition.builder()
            .namespace("io.test")
            .name("test")
            .version("1.0")
            .build();
    definition.setPlanningConstraints(constraints);

    var adaptCtx =
        new AdaptationContext(
                java.util.UUID.randomUUID(),
                "tenant-1",
                "compound-1",
                "analyse",
                java.util.List.of(),
                java.util.List.of(),
                java.util.List.of(),
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(),
                definition,
                TaskStatus.COMPLETED,
                "binding-1",
                0);
    var cause = new AdaptationCause.StepCompleted("step-1", "analysis", java.util.Map.of());
    var context =
        new RevisionContext(
            adaptCtx,
            cause,
            java.util.List.of(new io.casehub.worker.api.Capability("analysis", "", "", null)),
            java.util.List.of());

    revision.revise(context);

    org.assertj.core.api.Assertions.assertThat(capturedPrompt.get())
        .contains("30 minutes")
        .contains("3")
        .contains("5000")
        .contains("speed");
  }

  @Test
  void includesCritiqueInPromptOnStepFailed() {
    var capturedPrompt = new java.util.concurrent.atomic.AtomicReference<String>();

    io.casehub.platform.agent.AgentProvider provider =
        new io.casehub.platform.agent.AgentProvider() {
          @Override
          public io.smallrye.mutiny.Multi<io.casehub.platform.agent.AgentEvent> invoke(
              io.casehub.platform.agent.AgentSessionConfig config) {
            capturedPrompt.set(config.userPrompt());
            String responseJson =
                "{\"steps\": [{\"id\": \"s1\", \"description\": \"retry\", \"capabilityName\": \"analysis\"}]}";
            return io.smallrye.mutiny.Multi.createFrom()
                .items(
                    new io.casehub.platform.agent.AgentEvent.TextDelta(responseJson),
                    new io.casehub.platform.agent.AgentEvent.InvocationComplete(
                        0, 0, 0, 0, 0, null, 0L, 0L, null, 0, false, null, null));
          }

          @Override
          public io.casehub.platform.agent.AgentSession openSession(
              io.casehub.platform.agent.AgentSessionInit init) {
            throw new UnsupportedOperationException();
          }
        };

    var revision = new ForwardReplanRevision(Optional.of(provider));

    var contextNode = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    var diagnostics = contextNode.putObject("_diagnostics");
    var bindingDiag = diagnostics.putObject("binding-1");
    bindingDiag.put(
        "critique", "Entity resolution failed because input lacked account identifier format");

    var definition =
        io.casehub.api.model.CaseDefinition.builder()
            .namespace("io.test")
            .name("test")
            .version("1.0")
            .build();

    var adaptCtx =
        new AdaptationContext(
                java.util.UUID.randomUUID(),
                "tenant-1",
                "compound-1",
                "analyse",
                java.util.List.of(),
                java.util.List.of(),
                java.util.List.of(),
                contextNode,
                definition,
                TaskStatus.FAULTED,
                "binding-1",
                0);

    var cause = new AdaptationCause.StepFailed("binding-1", "FAULTED");

    var context =
        new RevisionContext(
            adaptCtx,
            cause,
            java.util.List.of(new io.casehub.worker.api.Capability("analysis", "", "", null)),
            java.util.List.of());

    revision.revise(context);

    org.assertj.core.api.Assertions.assertThat(capturedPrompt.get())
        .contains("Failure analysis for step 'binding-1':")
        .contains("Entity resolution failed because input lacked account identifier format");
  }

  @Test
  void noCritiqueBlockWhenStepCompleted() {
    var capturedPrompt = new java.util.concurrent.atomic.AtomicReference<String>();

    io.casehub.platform.agent.AgentProvider provider =
        new io.casehub.platform.agent.AgentProvider() {
          @Override
          public io.smallrye.mutiny.Multi<io.casehub.platform.agent.AgentEvent> invoke(
              io.casehub.platform.agent.AgentSessionConfig config) {
            capturedPrompt.set(config.userPrompt());
            String responseJson =
                "{\"steps\": [{\"id\": \"s1\", \"description\": \"next\", \"capabilityName\": \"analysis\"}]}";
            return io.smallrye.mutiny.Multi.createFrom()
                .items(
                    new io.casehub.platform.agent.AgentEvent.TextDelta(responseJson),
                    new io.casehub.platform.agent.AgentEvent.InvocationComplete(
                        0, 0, 0, 0, 0, null, 0L, 0L, null, 0, false, null, null));
          }

          @Override
          public io.casehub.platform.agent.AgentSession openSession(
              io.casehub.platform.agent.AgentSessionInit init) {
            throw new UnsupportedOperationException();
          }
        };

    var revision = new ForwardReplanRevision(Optional.of(provider));

    var definition =
        io.casehub.api.model.CaseDefinition.builder()
            .namespace("io.test")
            .name("test")
            .version("1.0")
            .build();

    var adaptCtx =
        new AdaptationContext(
                java.util.UUID.randomUUID(),
                "tenant-1",
                "compound-1",
                "analyse",
                java.util.List.of(),
                java.util.List.of(),
                java.util.List.of(),
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(),
                definition,
                TaskStatus.COMPLETED,
                "binding-1",
                0);

    var cause = new AdaptationCause.StepCompleted("step-1", "analysis", java.util.Map.of());

    var context =
        new RevisionContext(
            adaptCtx,
            cause,
            java.util.List.of(new io.casehub.worker.api.Capability("analysis", "", "", null)),
            java.util.List.of());

    revision.revise(context);

    org.assertj.core.api.Assertions.assertThat(capturedPrompt.get())
        .doesNotContain("Failure analysis");
  }
}
