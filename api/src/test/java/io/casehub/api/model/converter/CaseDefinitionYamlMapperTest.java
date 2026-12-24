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
package io.casehub.api.model.converter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.CaseContext;
import io.casehub.api.context.JacksonPojoBridge;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.engine.routing.JqCandidateSetStrategy;
import io.casehub.api.model.AgentWorkerFunction;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.ContextChangeTrigger;
import io.casehub.api.model.Goal;
import io.casehub.api.model.GoalBasedCompletion;
import io.casehub.api.model.HumanRoutingConfig;
import io.casehub.api.model.JudgmentTarget;
import io.casehub.api.model.Milestone;
import io.casehub.api.model.SlaStartFrom;
import io.casehub.api.model.StandardGoalKind;
import io.casehub.api.model.SubCaseMapping;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.spi.routing.CandidateSetSpec;
import io.casehub.api.spi.routing.StaticSetStrategy;
import io.casehub.platform.api.acl.AclAction;
import io.casehub.platform.api.expression.ExpressionEvaluator;
import io.casehub.platform.api.governance.BackoffStrategy;
import io.casehub.platform.api.governance.ExecutionPolicy;
import io.casehub.worker.api.Capability;
import io.casehub.worker.api.Worker;
import io.casehub.yaml.jackson.YamlMappers;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CaseDefinitionYamlMapperTest {

  @Test
  void load_minimalYaml_loadsSuccessfully() throws IOException {
    String yaml =
        """
        namespace: test
        name: Minimal Case
        version: 1.0.0
        spec:
          capabilities: []
          workers: []
          bindings: []
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getNamespace()).isEqualTo("test");
    assertThat(def.getName()).isEqualTo("Minimal Case");
    assertThat(def.getVersion()).isEqualTo("1.0.0");
    assertThat(def.getCapabilities()).isEmpty();
    assertThat(def.getWorkers()).isEmpty();
    assertThat(def.getBindings()).isEmpty();
  }

  @Test
  void load_fullYaml_convertsAllElements() throws IOException {
    String yaml =
        """
        namespace: test
        name: Full Case
        version: 1.0.0
        title: Complete Test Case
        dsl: 1.0.0
        spec:
          capabilities:
            - name: validate
              inputProjection: ".request"
              outputProjection: ".valid"
              description: Validates input
          workers:
            - name: validator-worker
              capabilities:
                - validate
              description: Worker that validates
          bindings:
            - name: validation-binding
              capability: validate
              on:
                contextChange:
                  filter: ".status == \\"pending\\""
          milestones:
            - name: validation-complete
              condition: ".valid == true"
              description: Validation milestone
          goals:
            - name: process-complete
              condition: ".processed == true"
              description: Processing goal
          completion:
            success:
              allOf:
                - process-complete
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getNamespace()).isEqualTo("test");
    assertThat(def.getName()).isEqualTo("Full Case");
    assertThat(def.getVersion()).isEqualTo("1.0.0");
    assertThat(def.getTitle()).isEqualTo("Complete Test Case");
    assertThat(def.getDsl()).isEqualTo("1.0.0");

    // Capabilities
    assertThat(def.getCapabilities()).hasSize(1);
    Capability cap = def.getCapabilities().get(0);
    assertThat(cap.name()).isEqualTo("validate");
    assertThat(cap.inputProjection()).isEqualTo(".request");
    assertThat(cap.outputProjection()).isEqualTo(".valid");
    assertThat(cap.description()).isEqualTo("Validates input");

    // Workers
    assertThat(def.getWorkers()).hasSize(1);
    Worker worker = def.getWorkers().get(0);
    assertThat(worker.name()).isEqualTo("validator-worker");
    assertThat(worker.capabilities()).containsExactly("validate");
    assertThat(worker.description()).isEqualTo("Worker that validates");

    // Bindings
    assertThat(def.getBindings()).hasSize(1);
    Binding binding = def.getBindings().get(0);
    assertThat(binding.getName()).isEqualTo("validation-binding");
    assertThat(binding.target()).isInstanceOf(io.casehub.api.model.CapabilityTarget.class);
    assertThat(((io.casehub.api.model.CapabilityTarget) binding.target()).capability())
        .isEqualTo(cap);
    assertThat(binding.getOn()).isInstanceOf(ContextChangeTrigger.class);
    ContextChangeTrigger trigger = (ContextChangeTrigger) binding.getOn();
    assertThat(trigger.getFilter()).isInstanceOf(JQExpressionEvaluator.class);
    JQExpressionEvaluator filter = (JQExpressionEvaluator) trigger.getFilter();
    assertThat(filter.expression()).isEqualTo(".status == \"pending\"");

    // Milestones
    assertThat(def.getMilestones()).hasSize(1);
    Milestone milestone = def.getMilestones().get(0);
    assertThat(milestone.getName()).isEqualTo("validation-complete");
    assertThat(milestone.getCompletionCriteria()).isInstanceOf(JQExpressionEvaluator.class);
    JQExpressionEvaluator milestoneCondition =
        (JQExpressionEvaluator) milestone.getCompletionCriteria();
    assertThat(milestoneCondition.expression()).isEqualTo(".valid == true");
    assertThat(milestone.getDescription()).isEqualTo("Validation milestone");

    // Goals
    assertThat(def.getGoals()).hasSize(1);
    Goal goal = def.getGoals().get(0);
    assertThat(goal.getName()).isEqualTo("process-complete");
    assertThat(goal.getCondition()).isInstanceOf(JQExpressionEvaluator.class);
    JQExpressionEvaluator goalCondition = (JQExpressionEvaluator) goal.getCondition();
    assertThat(goalCondition.expression()).isEqualTo(".processed == true");
    assertThat(goal.getKind()).isEqualTo("success");
    assertThat(goal.getDescription()).isEqualTo("Processing goal");

    // Completion
    assertThat(def.getCompletion()).isNotNull();
  }

  @Test
  void capability_oldYamlFieldNames_inputSchemaOutputSchema_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Legacy Fields Case
                version: 1.0.0
                spec:
                  capabilities:
                    - name: inspect
                      inputSchema: "{ request: .request }"
                      outputSchema: "{ inspection: . }"
                  workers:
                    - name: inspect-agent
                      capabilities:
                        - inspect
                  bindings:
                    - name: inspect-binding
                      capability: inspect
                      on:
                        contextChange:
                          filter: ".request != null"
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    Capability cap = def.getCapabilities().get(0);
    assertThat(cap.inputProjection()).isEqualTo("{ request: .request }");
    assertThat(cap.outputProjection()).isEqualTo("{ inspection: . }");
  }

  @Test
  void capability_mixedOldAndNewFieldNames_bothParsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Mixed Fields Case
                version: 1.0.0
                spec:
                  capabilities:
                    - name: legacy-cap
                      inputSchema: "{ req: .request }"
                      outputSchema: "{ result: . }"
                    - name: current-cap
                      inputProjection: "{ data: .data }"
                      outputProjection: "{ processed: . }"
                  workers:
                    - name: legacy-worker
                      capabilities:
                        - legacy-cap
                    - name: current-worker
                      capabilities:
                        - current-cap
                  bindings:
                    - name: legacy-binding
                      capability: legacy-cap
                      on:
                        contextChange:
                          filter: ".request != null"
                    - name: current-binding
                      capability: current-cap
                      on:
                        contextChange:
                          filter: ".data != null"
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getCapabilities()).hasSize(2);

    Capability legacy = def.getCapabilities().get(0);
    assertThat(legacy.name()).isEqualTo("legacy-cap");
    assertThat(legacy.inputProjection()).isEqualTo("{ req: .request }");
    assertThat(legacy.outputProjection()).isEqualTo("{ result: . }");

    Capability current = def.getCapabilities().get(1);
    assertThat(current.name()).isEqualTo("current-cap");
    assertThat(current.inputProjection()).isEqualTo("{ data: .data }");
    assertThat(current.outputProjection()).isEqualTo("{ processed: . }");
  }

  @Test
  void load_subCaseBinding_convertsSuccessfully() throws IOException {
    String yaml =
        """
        namespace: test
        name: SubCase Test
        version: 1.0.0
        spec:
          bindings:
            - name: approval-binding
              subCase:
                namespace: approvals
                name: manager-approval
                version: 1.0.0
                waitForCompletion: true
              on:
                contextChange:
                  filter: ".amount > 1000"
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getBindings()).hasSize(1);
    Binding binding = def.getBindings().get(0);
    assertThat(binding.getName()).isEqualTo("approval-binding");
    assertThat(binding.target()).isInstanceOf(io.casehub.api.model.SubCaseTarget.class);
    io.casehub.api.model.SubCase subCase =
        ((io.casehub.api.model.SubCaseTarget) binding.target()).subCase();
    assertThat(subCase.namespace()).isEqualTo("approvals");
    assertThat(subCase.name()).isEqualTo("manager-approval");
    assertThat(subCase.version()).isEqualTo("1.0.0");
    assertThat(subCase.waitForCompletion()).isTrue();
  }

  @Test
  void load_subCaseBinding_mofnFields_convertsSuccessfully() throws IOException {
    String yaml =
        """
        namespace: test
        name: MofN SubCase Test
        version: 1.0.0
        spec:
          bindings:
            - name: bisect-binding
              subCase:
                namespace: devtown
                name: bisect-half
                version: 1.0.0
                groupId: bisect-group
                totalInGroup: 2
                requiredCount: 2
                onThresholdReached: KEEP
                outputMapping: "{ result: .result }"
              on:
                contextChange:
                  filter: ".ready"
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getBindings()).hasSize(1);
    Binding binding = def.getBindings().get(0);
    io.casehub.api.model.SubCase subCase =
        ((io.casehub.api.model.SubCaseTarget) binding.target()).subCase();
    assertThat(subCase.groupId()).isEqualTo("bisect-group");
    assertThat(subCase.totalInGroup()).isEqualTo(2);
    assertThat(subCase.requiredCount()).isEqualTo(2);
    assertThat(subCase.onThresholdReached())
        .isEqualTo(io.casehub.api.model.OnThresholdReached.KEEP);
    assertThat(subCase.outputMapping()).isEqualTo(SubCaseMapping.of("{ result: .result }"));
  }

  @Test
  void load_subCaseBinding_mofnDefaults_convertsSuccessfully() throws IOException {
    String yaml =
        """
        namespace: test
        name: MofN Defaults Test
        version: 1.0.0
        spec:
          bindings:
            - name: simple-binding
              subCase:
                namespace: test
                name: child
                version: 1.0.0
              on:
                contextChange:
                  filter: ".go"
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    io.casehub.api.model.SubCase subCase =
        ((io.casehub.api.model.SubCaseTarget) def.getBindings().get(0).target()).subCase();
    assertThat(subCase.groupId()).isNull();
    assertThat(subCase.totalInGroup()).isZero();
    assertThat(subCase.requiredCount()).isZero();
    assertThat(subCase.onThresholdReached())
        .isEqualTo(io.casehub.api.model.OnThresholdReached.KEEP);
  }

  @Test
  void load_subCaseBinding_cancelPolicy_convertsSuccessfully() throws IOException {
    String yaml =
        """
        namespace: test
        name: Cancel Policy Test
        version: 1.0.0
        spec:
          bindings:
            - name: race-binding
              subCase:
                namespace: test
                name: racer
                version: 1.0.0
                groupId: race
                totalInGroup: 3
                requiredCount: 1
                onThresholdReached: CANCEL
              on:
                contextChange:
                  filter: ".start"
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    io.casehub.api.model.SubCase subCase =
        ((io.casehub.api.model.SubCaseTarget) def.getBindings().get(0).target()).subCase();
    assertThat(subCase.groupId()).isEqualTo("race");
    assertThat(subCase.totalInGroup()).isEqualTo(3);
    assertThat(subCase.requiredCount()).isEqualTo(1);
    assertThat(subCase.onThresholdReached())
        .isEqualTo(io.casehub.api.model.OnThresholdReached.CANCEL);
  }

  @Test
  void load_nullInputStream_throwsException() {
    assertThatThrownBy(() -> CaseDefinitionYamlMapper.load(null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("InputStream cannot be null");
  }

  @Test
  void load_invalidYaml_throwsIOException() {
    String invalidYaml = "{ this is not valid yaml: [}";
    InputStream is = new ByteArrayInputStream(invalidYaml.getBytes(StandardCharsets.UTF_8));

    assertThatThrownBy(() -> CaseDefinitionYamlMapper.load(is)).isInstanceOf(IOException.class);
  }

  @Test
  void load_workerWithAgent_convertsAgentToApiModel() throws IOException {
    String yaml =
        """
        namespace: test
        name: Agent Test
        version: 1.0.0
        spec:
          capabilities:
            - name: analyze
              inputProjection: "{ text: .text }"
              outputProjection: "{ result: .result }"
          workers:
            - name: analyzer-worker
              capabilities:
                - analyze
              agent:
                slot: "test-analyst"
                inputProjection: "{ text: .text }"
                outputProjection: "{ result: .result }"
        """;

    io.casehub.api.spi.WorkerFunctionProvider agentProvider =
        new io.casehub.api.spi.WorkerFunctionProvider() {
          @Override
          public boolean handles(com.fasterxml.jackson.databind.JsonNode rawWorkerNode) {
            return rawWorkerNode.has("agent") && rawWorkerNode.get("agent").has("slot");
          }

          @Override
          public io.casehub.worker.api.WorkerFunction<?, ?> create(
              com.fasterxml.jackson.databind.JsonNode rawWorkerNode) {
            var agentNode = rawWorkerNode.get("agent");
            return AgentWorkerFunction.ofSlot(
                new io.casehub.api.model.ai.DeferredAgentConfig.SlotConfig(
                    agentNode.get("slot").asText(),
                    agentNode.has("model") ? agentNode.get("model").asText() : null,
                    null,
                    agentNode.has("inputProjection")
                        ? agentNode.get("inputProjection").asText()
                        : null,
                    agentNode.has("outputProjection")
                        ? agentNode.get("outputProjection").asText()
                        : null));
          }
        };
    io.casehub.api.spi.WorkerFunctionProviderRegistry providerRegistry =
        rawWorkerNode -> {
          if (agentProvider.handles(rawWorkerNode)) {
            return agentProvider.create(rawWorkerNode);
          }
          return null;
        };
    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            is, io.casehub.yaml.jackson.YamlMappers.create(), null, providerRegistry, null);

    assertThat(def.getCapabilities()).hasSize(1);
    Capability cap = def.getCapabilities().get(0);
    assertThat(cap.name()).isEqualTo("analyze");
    assertThat(cap.inputProjection()).isEqualTo("{ text: .text }");
    assertThat(cap.outputProjection()).isEqualTo("{ result: .result }");

    assertThat(def.getWorkers()).hasSize(1);
    Worker worker = def.getWorkers().get(0);
    assertThat(worker.name()).isEqualTo("analyzer-worker");
    assertThat(worker.function()).isNotNull();

    assertThat(worker.function()).isInstanceOf(AgentWorkerFunction.class);
    AgentWorkerFunction agentFn = (AgentWorkerFunction) worker.function();
    assertThat(agentFn.isDeferred()).isTrue();
    assertThat(
            ((io.casehub.api.model.ai.DeferredAgentConfig.SlotConfig) agentFn.deferredConfig())
                .slot())
        .isEqualTo("test-analyst");
  }

  @Test
  void humanTaskBinding_inline_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: Human Task Case
        version: 1.0.0
        spec:
          bindings:
            - name: approval
              on: { contextChange: {} }
              humanTask:
                title: "PR approval required"
                outputMapping: "{ approval: { status: .decision } }"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getBindings()).hasSize(1);
    Binding binding = def.getBindings().get(0);
    assertThat(binding.getName()).isEqualTo("approval");
    assertThat(binding.target()).isInstanceOf(JudgmentTarget.class);

    JudgmentTarget ht = (JudgmentTarget) binding.target();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).templateRef() != null).isFalse();
    assertThat(ht.title()).isEqualTo("PR approval required");
    assertThat(ht.outputMapping()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.outputMapping()).expression())
        .isEqualTo("{ approval: { status: .decision } }");
    assertThat(ht.inputMapping()).isNull();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateGroups()).isNull();
    assertThat(ht.expiresIn()).isNull();
  }

  @Test
  void humanTaskBinding_template_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: Template Task Case
        version: 1.0.0
        spec:
          bindings:
            - name: review
              on: { contextChange: {} }
              humanTask:
                templateRef: "senior-review"
                outputMapping: "{ review: .outcome }"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).templateRef() != null).isTrue();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).templateRef()).isEqualTo("senior-review");
    assertThat(ht.title()).isNull();
    assertThat(ht.outputMapping()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.outputMapping()).expression())
        .isEqualTo("{ review: .outcome }");
  }

  @Test
  void humanTaskBinding_withAllOptionalFields_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: Full Human Task Case
        version: 1.0.0
        spec:
          bindings:
            - name: full-approval
              on: { contextChange: {} }
              humanTask:
                title: "Full approval task"
                inputMapping: "{ pr: .pr }"
                outputMapping: "{ approval: .decision }"
                candidateGroups:
                  - architects
                  - seniors
                candidateUsers:
                  - alice
                expiresIn: "PT24H"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
        .isInstanceOf(CandidateSetSpec.Inline.class);
    assertThat(
            ((CandidateSetSpec.Inline) ((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
                .strategy())
        .isInstanceOf(StaticSetStrategy.class);
    assertThat(
            ((StaticSetStrategy)
                    ((CandidateSetSpec.Inline)
                            ((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
                        .strategy())
                .values())
        .containsExactlyInAnyOrder("architects", "seniors");
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateUsers())
        .isInstanceOf(CandidateSetSpec.Inline.class);
    assertThat(
            ((StaticSetStrategy)
                    ((CandidateSetSpec.Inline)
                            ((HumanRoutingConfig) ht.routingConfig()).candidateUsers())
                        .strategy())
                .values())
        .containsExactlyInAnyOrder("alice");
    assertThat(ht.expiresIn()).isEqualTo(Duration.parse("PT24H"));
    assertThat(ht.inputMapping()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.inputMapping()).expression()).isEqualTo("{ pr: .pr }");
    assertThat(((JQExpressionEvaluator) ht.outputMapping()).expression())
        .isEqualTo("{ approval: .decision }");
  }

  @Test
  void humanTaskBinding_emptyCandidateLists_treatedAsNotSet() throws IOException {
    String yaml =
        """
        namespace: test
        name: Empty Lists Case
        version: 1.0.0
        spec:
          bindings:
            - name: approval
              on: { contextChange: {} }
              humanTask:
                title: "Approval"
                candidateGroups: []
                candidateUsers: []
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateGroups()).isNull();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateUsers()).isNull();
  }

  @Test
  void humanTaskBinding_withBothTitleAndTemplateRef_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Conflict Case
        version: 1.0.0
        spec:
          bindings:
            - name: conflict-binding
              on: { contextChange: {} }
              humanTask:
                title: "Inline title"
                templateRef: "some-template"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("conflict-binding")
        .hasMessageContaining("cannot specify both");
  }

  @Test
  void humanTaskBinding_withInvalidExpiresInFormat_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Bad Expires Case
        version: 1.0.0
        spec:
          bindings:
            - name: expires-binding
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                expiresIn: "1h"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("expires-binding")
        .hasMessageContaining("1h");
  }

  @Test
  void humanTaskBinding_withNonPositiveExpiresIn_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Zero Expires Case
        version: 1.0.0
        spec:
          bindings:
            - name: zero-binding
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                expiresIn: "PT0S"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("zero-binding")
        .hasMessageContaining("must be positive");
  }

  @Test
  void humanTaskBinding_withScope_scopePropagatedToTarget() throws IOException {
    String yaml =
        """
        namespace: test
        name: Scoped HumanTask Case
        version: 1.0.0
        spec:
          bindings:
            - name: irb-review
              on: { contextChange: {} }
              humanTask:
                title: "IRB Ethics Review"
                scope: "casehubio/clinical/adverse-event"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Binding binding = def.getBindings().get(0);
    JudgmentTarget target = (JudgmentTarget) binding.target();
    assertThat(target.scope()).isEqualTo("casehubio/clinical/adverse-event");
  }

  @Test
  void humanTaskBinding_withoutScope_scopeIsNull() throws IOException {
    String yaml =
        """
        namespace: test
        name: Unscoped HumanTask Case
        version: 1.0.0
        spec:
          bindings:
            - name: irb-review
              on: { contextChange: {} }
              humanTask:
                title: "IRB Ethics Review"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Binding binding = def.getBindings().get(0);
    JudgmentTarget target = (JudgmentTarget) binding.target();
    assertThat(target.scope()).isNull();
  }

  @Test
  void humanTaskBinding_withNegativeExpiresIn_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Negative Expires Case
        version: 1.0.0
        spec:
          bindings:
            - name: negative-binding
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                expiresIn: "PT-1H"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("negative-binding")
        .hasMessageContaining("must be positive");
  }

  @Test
  void humanTask_candidateGroups_jqExpression_roundTrips() throws IOException {
    String yaml =
        """
        namespace: test
        name: Dynamic Groups Case
        version: 1.0.0
        spec:
          bindings:
            - name: irb-review
              on: { contextChange: {} }
              humanTask:
                title: "IRB Review"
                candidateGroups: ".irb.candidateGroups"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
        .isInstanceOf(CandidateSetSpec.Inline.class);
    assertThat(
            ((CandidateSetSpec.Inline) ((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
                .strategy())
        .isInstanceOf(JqCandidateSetStrategy.class);
    assertThat(
            ((JqCandidateSetStrategy)
                    ((CandidateSetSpec.Inline)
                            ((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
                        .strategy())
                .expression())
        .isEqualTo(".irb.candidateGroups");
  }

  @Test
  void humanTask_candidateUsers_jqExpression_roundTrips() throws IOException {
    String yaml =
        """
        namespace: test
        name: Dynamic Users Case
        version: 1.0.0
        spec:
          bindings:
            - name: approval
              on: { contextChange: {} }
              humanTask:
                title: "Approval"
                candidateUsers: ".approver.id | [.]"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateUsers())
        .isInstanceOf(CandidateSetSpec.Inline.class);
    assertThat(
            ((CandidateSetSpec.Inline) ((HumanRoutingConfig) ht.routingConfig()).candidateUsers())
                .strategy())
        .isInstanceOf(JqCandidateSetStrategy.class);
    assertThat(
            ((JqCandidateSetStrategy)
                    ((CandidateSetSpec.Inline)
                            ((HumanRoutingConfig) ht.routingConfig()).candidateUsers())
                        .strategy())
                .expression())
        .isEqualTo(".approver.id | [.]");
  }

  @Test
  void humanTask_candidateGroups_staticList_stillWorks() throws IOException {
    String yaml =
        """
        namespace: test
        name: Static Groups Case
        version: 1.0.0
        spec:
          bindings:
            - name: review
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                candidateGroups:
                  - architects
                  - seniors
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
        .isInstanceOf(CandidateSetSpec.Inline.class);
    assertThat(
            ((CandidateSetSpec.Inline) ((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
                .strategy())
        .isInstanceOf(StaticSetStrategy.class);
    assertThat(
            ((StaticSetStrategy)
                    ((CandidateSetSpec.Inline)
                            ((HumanRoutingConfig) ht.routingConfig()).candidateGroups())
                        .strategy())
                .values())
        .containsExactlyInAnyOrder("architects", "seniors");
  }

  @Test
  void humanTask_candidateGroups_nonStringElement_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: badGroupsCase
        version: 1.0.0
        spec:
          bindings:
            - name: review-binding
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                candidateGroups:
                  - valid-group
                  - 123
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("candidateGroups");
  }

  @Test
  void humanTask_titleExpression_parsedAsJQEvaluator() throws IOException {
    String yaml =
        """
                namespace: test
                name: Dynamic Title Case
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        titleExpression: '"IRB Review — " + .protocol.id'
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.title()).isNull();
    assertThat(ht.titleExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.titleExpression()).expression())
        .isEqualTo("\"IRB Review — \" + .protocol.id");
  }

  @Test
  void humanTask_scopeExpression_parsedAsJQEvaluator() throws IOException {
    String yaml =
        """
                namespace: test
                name: Dynamic Scope Case
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        scopeExpression: ".trial.site.code"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.scope()).isNull();
    assertThat(ht.scopeExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.scopeExpression()).expression())
        .isEqualTo(".trial.site.code");
  }

  @Test
  void humanTask_expiresInExpression_parsedAsJQEvaluator() throws IOException {
    String yaml =
        """
                namespace: test
                name: Dynamic ExpiresIn Case
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ".trial.regulatoryDeadlineDuration"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresIn()).isNull();
    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresInExpression()).expression())
        .isEqualTo(".trial.regulatoryDeadlineDuration");
  }

  @Test
  void humanTask_expiresInExpression_templateMode_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Template ExpiresIn Expression
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        templateRef: "sla-review-template"
                        expiresInExpression: ".sla.reviewWindow"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(((HumanRoutingConfig) ht.routingConfig()).templateRef() != null).isTrue();
    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresInExpression()).expression())
        .isEqualTo(".sla.reviewWindow");
  }

  @Test
  void humanTask_expiresInExpression_blankString_treatedAsNotSet() throws IOException {
    String yaml =
        """
                namespace: test
                name: Blank ExpiresIn Expression
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ""
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isNull();
  }

  @Test
  void humanTask_expiresInExpression_whitespaceOnly_treatedAsNotSet() throws IOException {
    String yaml =
        """
                namespace: test
                name: Whitespace ExpiresIn Expression
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: "   "
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isNull();
  }

  @Test
  void humanTask_withBothExpiresInAndExpiresInExpression_throwsIllegalArgument() {
    String yaml =
        """
                namespace: test
                name: Mutual Exclusion
                version: 1.0.0
                spec:
                  bindings:
                    - name: conflict-binding
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresIn: "PT24H"
                        expiresInExpression: ".sla.window"
                """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("conflict-binding")
        .hasMessageContaining("cannot specify both");
  }

  @Test
  void humanTask_withInvalidExpiresInExpression_throwsIllegalArgumentAtLoadTime() {
    String yaml =
        """
                namespace: test
                name: Bad ExpiresIn Expression
                version: 1.0.0
                spec:
                  bindings:
                    - name: bad-binding
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ".foo bar("
                """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("bad-binding")
        .hasMessageContaining("expiresInExpression");
  }

  @Test
  void humanTask_allThreeExpiresFields_throwsOnExpiresInMutualExclusion() {
    String yaml =
        """
                namespace: test
                name: Triple Expires
                version: 1.0.0
                spec:
                  bindings:
                    - name: triple-binding
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresIn: "PT24H"
                        expiresInExpression: ".sla.window"
                        expiresAtExpression: ".regulatory.deadline"
                """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("triple-binding")
        .hasMessageContaining("cannot specify both");
  }

  @Test
  void humanTask_expiresInExpression_pipeOperator_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Pipe Expression
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ".sla | .reviewWindow"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresInExpression()).expression())
        .isEqualTo(".sla | .reviewWindow");
  }

  @Test
  void humanTask_expiresInExpression_yamlExplicitNull_treatedAsNotSet() throws IOException {
    String yaml =
        """
                namespace: test
                name: Explicit Null
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ~
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isNull();
  }

  @Test
  void humanTask_expiresInExpression_withExpiresAtExpression_bothAllowed() throws IOException {
    String yaml =
        """
                namespace: test
                name: Both Expressions
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ".sla.reviewWindow"
                        expiresAtExpression: ".regulatory.absoluteDeadline"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresInExpression()).expression())
        .isEqualTo(".sla.reviewWindow");
    assertThat(ht.expiresAtExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresAtExpression()).expression())
        .isEqualTo(".regulatory.absoluteDeadline");
  }

  @Test
  void humanTask_expiresInExpression_complexJqExpression_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Complex JQ
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: 'if .priority == "HIGH" then "PT4H" else "PT24H" end'
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
  }

  @Test
  void humanTask_expiresInExpression_withAllOtherFields_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Full Fields
                version: 1.0.0
                spec:
                  bindings:
                    - name: full-review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Full review task"
                        inputMapping: "{ pr: .pr }"
                        outputMapping: "{ approval: .decision }"
                        candidateGroups:
                          - architects
                          - seniors
                        candidateUsers:
                          - alice
                        expiresInExpression: ".sla.reviewWindow"
                        expiresAtExpression: ".regulatory.absoluteDeadline"
                        scope: "casehubio/devtown/pr-review"
                        outcomes:
                          - APPROVED
                          - REJECTED
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresInExpression()).expression())
        .isEqualTo(".sla.reviewWindow");
    assertThat(ht.expiresAtExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(ht.inputMapping()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(ht.outputMapping()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateGroups()).isNotNull();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).candidateUsers()).isNotNull();
    assertThat(ht.scope()).isEqualTo("casehubio/devtown/pr-review");
    assertThat(ht.outcomes()).containsExactlyInAnyOrder("APPROVED", "REJECTED");
  }

  @Test
  void humanTask_expiresInExpression_dotExpression_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: Simple Dot
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ".expiryDuration"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) ht.expiresInExpression()).expression())
        .isEqualTo(".expiryDuration");
  }

  @Test
  void humanTask_noExpiresInOrExpression_bothNull() throws IOException {
    String yaml =
        """
                namespace: test
                name: No Expires
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresIn()).isNull();
    assertThat(ht.expiresInExpression()).isNull();
  }

  @Test
  void humanTask_withExpiresInOnly_expiresInExpressionNull() throws IOException {
    String yaml =
        """
                namespace: test
                name: Static Only
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresIn: "PT24H"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresIn()).isEqualTo(Duration.parse("PT24H"));
    assertThat(ht.expiresInExpression()).isNull();
  }

  @Test
  void humanTask_expiresInExpression_fullRoundTrip() throws IOException {
    String yaml =
        """
                namespace: test
                name: RoundTrip
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresInExpression: ".sla.reviewWindow"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresInExpression()).isInstanceOf(JQExpressionEvaluator.class);
    JQExpressionEvaluator evaluator = (JQExpressionEvaluator) ht.expiresInExpression();
    assertThat(evaluator.expression()).isEqualTo(".sla.reviewWindow");
    assertThat(evaluator.type()).isEqualTo("jq");
    assertThat(ht.expiresIn()).isNull();
  }

  @Test
  void humanTask_staticExpiresIn_fullRoundTrip_unchanged() throws IOException {
    String yaml =
        """
                namespace: test
                name: Static RoundTrip
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        title: "Review"
                        expiresIn: "PT72H"
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();

    assertThat(ht.expiresIn()).isEqualTo(Duration.parse("PT72H"));
    assertThat(ht.expiresInExpression()).isNull();
  }

  @Test
  void humanTask_invalidTitleExpression_throwsIllegalArgument() {
    String yaml =
        """
                namespace: test
                name: Bad Expression
                version: 1.0.0
                spec:
                  bindings:
                    - name: review
                      on: { contextChange: {} }
                      humanTask:
                        titleExpression: ".["
                """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("titleExpression");
  }

  @Test
  void load_failureGoalAndCompletionFailure_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: Failure Goal Test
        version: 1.0.0
        spec:
          goals:
            - name: pr-approved
              kind: success
              condition: '.approval.status == "approved"'
            - name: pr-sla-breached
              kind: failure
              condition: '.humanApproval.status == "sla-breach"'
          completion:
            success:
              allOf:
                - pr-approved
            failure:
              anyOf:
                - pr-sla-breached
        """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getGoals()).hasSize(2);

    Goal successGoal = def.getGoals().get(0);
    assertThat(successGoal.getName()).isEqualTo("pr-approved");
    assertThat(successGoal.getKind()).isEqualTo("success");

    Goal failureGoal = def.getGoals().get(1);
    assertThat(failureGoal.getName()).isEqualTo("pr-sla-breached");
    assertThat(failureGoal.getKind()).isEqualTo("failure");

    assertThat(def.getCompletion()).isInstanceOf(GoalBasedCompletion.class);
    GoalBasedCompletion<?> completion = (GoalBasedCompletion<?>) def.getCompletion();
    assertThat(completion.getGoals()).hasSize(2);
    assertThat(completion.getGoals().get(StandardGoalKind.FAILURE)).isNotNull();
    assertThat(completion.getGoals().get(StandardGoalKind.SUCCESS)).isNotNull();
  }

  @Test
  void milestone_withSlaFields_allFieldsParsed() throws IOException {
    String yaml =
        """
        namespace: test
        name: SLA Test
        version: 1.0.0
        spec:
          milestones:
            - name: approval
              condition: '.approved == true'
              entryCriteria: '.submitted == true'
              slaDuration: PT2H
              slaStartFrom: CASE_CREATED
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getMilestones()).hasSize(1);
    Milestone m = def.getMilestones().get(0);
    assertThat(m.getName()).isEqualTo("approval");
    assertThat(m.getCompletionCriteria()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) m.getCompletionCriteria()).expression())
        .isEqualTo(".approved == true");
    assertThat(m.getEntryCriteria()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) m.getEntryCriteria()).expression())
        .isEqualTo(".submitted == true");
    assertThat(m.getSlaDuration()).isEqualTo(Duration.ofHours(2));
    assertThat(m.getSlaStartFrom()).isEqualTo(SlaStartFrom.CASE_CREATED);
  }

  @Test
  void milestone_withoutSlaFields_usesDefaults() throws IOException {
    String yaml =
        """
        namespace: test
        name: Defaults Test
        version: 1.0.0
        spec:
          milestones:
            - name: simple
              condition: '.done == true'
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Milestone m = def.getMilestones().get(0);
    assertThat(m.getName()).isEqualTo("simple");
    assertThat(m.getSlaDuration()).isNull();
    assertThat(m.getSlaStartFrom()).isEqualTo(SlaStartFrom.MILESTONE_ACTIVATED);
    assertThat(m.getEntryCriteria()).isNotNull();
    assertThat(m.getEntryCriteria()).isNotInstanceOf(JQExpressionEvaluator.class);
  }

  @Test
  void milestone_withEntryCriteriaOnly_slaFieldsDefault() throws IOException {
    String yaml =
        """
        namespace: test
        name: Entry Test
        version: 1.0.0
        spec:
          milestones:
            - name: gated
              condition: '.reviewed == true'
              entryCriteria: '.assignee != null'
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Milestone m = def.getMilestones().get(0);
    assertThat(m.getEntryCriteria()).isInstanceOf(JQExpressionEvaluator.class);
    assertThat(((JQExpressionEvaluator) m.getEntryCriteria()).expression())
        .isEqualTo(".assignee != null");
    assertThat(m.getSlaDuration()).isNull();
    assertThat(m.getSlaStartFrom()).isEqualTo(SlaStartFrom.MILESTONE_ACTIVATED);
  }

  @Test
  void milestone_withInvalidSlaDurationFormat_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Bad Duration
        version: 1.0.0
        spec:
          milestones:
            - name: bad-sla
              condition: '.done == true'
              slaDuration: "1h"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("bad-sla")
        .hasMessageContaining("1h");
  }

  @Test
  void milestone_withZeroSlaDuration_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Zero Duration
        version: 1.0.0
        spec:
          milestones:
            - name: zero-sla
              condition: '.done == true'
              slaDuration: "PT0S"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("zero-sla")
        .hasMessageContaining("must be positive");
  }

  @Test
  void milestone_withNegativeSlaDuration_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Neg Duration
        version: 1.0.0
        spec:
          milestones:
            - name: neg-sla
              condition: '.done == true'
              slaDuration: "PT-1H"
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("neg-sla")
        .hasMessageContaining("must be positive");
  }

  @Test
  void milestone_withUnimplementedSlaStartFrom_throwsUnsupportedOperation() {
    String yaml =
        """
        namespace: test
        name: Unimplemented StartFrom
        version: 1.0.0
        spec:
          milestones:
            - name: future-sla
              condition: '.done == true'
              slaDuration: PT1H
              slaStartFrom: PREVIOUS_MILESTONE_COMPLETED
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("PREVIOUS_MILESTONE_COMPLETED");
  }

  @Test
  void milestone_withEventOccurredSlaStartFrom_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Event StartFrom
        version: 1.0.0
        spec:
          milestones:
            - name: event-sla
              condition: '.done == true'
              slaDuration: PT1H
              slaStartFrom: EVENT_OCCURRED
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("EVENT_OCCURRED");
  }

  @Test
  void humanTaskBinding_withInvalidExpiresAtExpression_throwsIllegalArgumentAtLoadTime() {
    String yaml =
        """
        namespace: test
        name: Bad ExpiresAt Case
        version: 1.0.0
        spec:
          bindings:
            - name: ind-report-binding
              on: { contextChange: {} }
              humanTask:
                title: "IND Report"
                expiresAtExpression: ".foo bar("
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ind-report-binding")
        .hasMessageContaining("expiresAtExpression");
  }

  // ── ExpressionEvaluatorFactory / expressionLang tests ──────────────────────

  @Test
  void load_withRegistry_allFiveCallSitesUseRegistry() throws IOException {
    // YAML with all five expression sites populated:
    // 1. binding.when, 2. trigger.filter, 3. milestone.condition,
    // 4. milestone.entryCriteria, 5. goal.condition
    final String yaml =
        """
        namespace: test
        name: Registry Test
        version: 1.0.0
        spec:
          capabilities:
            - name: cap-a
          goals:
            - name: done
              kind: success
              condition: ".result != null"
          milestones:
            - name: m1
              condition: ".score > 10"
              entryCriteria: ".active == true"
          bindings:
            - name: b1
              on:
                contextChange:
                  filter: ".status == null"
              when: ".score < 100"
              capability: cap-a
        """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.exprs).hasSize(5);
    assertThat(registry.exprs)
        .contains(
            ".result != null", ".score > 10", ".active == true", ".status == null", ".score < 100");
  }

  @Test
  void load_withRegistry_expressionLangDefaultsToJq() throws IOException {
    final String yaml =
        """
        namespace: test
        name: Lang Default
        version: 1.0.0
        spec:
          capabilities:
            - name: cap-a
          bindings:
            - name: b1
              on:
                contextChange:
                  filter: ".x == 1"
              capability: cap-a
        """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.langs).containsOnly("jq");
  }

  @Test
  void load_withExpressionLangField_passesCustomLangToRegistry() throws IOException {
    final String yaml =
        """
        namespace: test
        name: Custom Lang
        version: 1.0.0
        expressionLang: drools
        spec:
          capabilities:
            - name: cap-a
          bindings:
            - name: b1
              on:
                contextChange:
                  filter: "SomePattern()"
              capability: cap-a
        """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.langs).containsOnly("drools");
  }

  @Test
  void load_withUnknownExpressionLang_failsFast() throws IOException {
    final String yaml =
        """
        namespace: test
        name: Unknown Lang
        version: 1.0.0
        expressionLang: unknown-lang
        spec:
          capabilities:
            - name: cap-a
          bindings:
            - name: b1
              on:
                contextChange:
                  filter: ".x"
              capability: cap-a
        """;

    // Registry that rejects unknown langs (simulating a real registry with no matching engine)
    final ExpressionEngineRegistry strictRegistry =
        new ExpressionEngineRegistry() {
          @Override
          public ExpressionEvaluator create(final String expression, final String lang) {
            throw new IllegalArgumentException("No engine for: " + lang);
          }

          @Override
          public void assertLanguageSupported(final String lang) {
            throw new IllegalArgumentException("No engine for: " + lang);
          }

          @Override
          public boolean evaluate(final ExpressionEvaluator e, final CaseContext c) {
            throw new UnsupportedOperationException();
          }

          @Override
          public boolean evaluate(final ExpressionEvaluator e, final JsonNode n) {
            throw new UnsupportedOperationException();
          }

          @Override
          public void validate(final ExpressionEvaluator e) {
            throw new UnsupportedOperationException();
          }

          @Override
          public java.util.List<JsonNode> transform(final ExpressionEvaluator e, final JsonNode n) {
            throw new UnsupportedOperationException();
          }

          @Override
          public java.util.Optional<String> extractString(
              final ExpressionEvaluator e, final CaseContext c) {
            throw new UnsupportedOperationException();
          }
        };

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
                    YamlMappers.create(),
                    strictRegistry,
                    r -> null,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknown-lang");
  }

  // ── contextType tests ──────────────────────────────────────────────────────

  public static class TestContextPojo {
    public String name;
    public int value;
  }

  @Test
  void contextType_setsBridgeToJacksonPojo() throws IOException {
    final String yaml =
        """
                            namespace: test
                            name: Typed Case
                            version: 1.0.0
                            contextType: io.casehub.api.model.converter.CaseDefinitionYamlMapperTest$TestContextPojo
                            spec:
                              capabilities:
                                - name: cap-a
                              bindings:
                                - name: b1
                                  on:
                                    contextChange:
                                      filter: "name != null"
                                  capability: cap-a
                            """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
            mapper,
            registry,
            r -> null,
            null);

    assertThat(def.getDefaultWorkerBridge()).isInstanceOf(JacksonPojoBridge.class);
    assertThat(def.getDefaultWorkerBridge().contextType()).isEqualTo(TestContextPojo.class);
  }

  @Test
  void contextType_unknownClass_throwsAtParseTime() {
    final String yaml =
        """
                            namespace: test
                            name: Bad Type
                            version: 1.0.0
                            contextType: com.nonexistent.NoSuchClass
                            spec:
                              bindings: []
                            """;

    final ObjectMapper mapper = YamlMappers.create();

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
                    mapper,
                    new RecordingRegistry(),
                    r -> null,
                    null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("not found");
  }

  @Test
  void contextType_absent_noBridgeSet() throws IOException {
    final String yaml =
        """
                            namespace: test
                            name: No Type
                            version: 1.0.0
                            spec:
                              capabilities:
                                - name: cap-a
                              bindings:
                                - name: b1
                                  on:
                                    contextChange:
                                      filter: ".x == 1"
                                  capability: cap-a
                            """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
            mapper,
            registry,
            r -> null,
            null);

    assertThat(def.getDefaultWorkerBridge()).isNull();
  }

  @Test
  void contextType_present_infersExpressionLangMvel() throws IOException {
    final String yaml =
        """
                            namespace: test
                            name: Typed Infer
                            version: 1.0.0
                            contextType: io.casehub.api.model.converter.CaseDefinitionYamlMapperTest$TestContextPojo
                            spec:
                              capabilities:
                                - name: cap-a
                              bindings:
                                - name: b1
                                  on:
                                    contextChange:
                                      filter: "name != null"
                                  capability: cap-a
                            """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.langs).containsOnly("mvel");
  }

  @Test
  void contextType_withExplicitJq_usesJq() throws IOException {
    final String yaml =
        """
                            namespace: test
                            name: Typed Explicit JQ
                            version: 1.0.0
                            contextType: io.casehub.api.model.converter.CaseDefinitionYamlMapperTest$TestContextPojo
                            expressionLang: jq
                            spec:
                              capabilities:
                                - name: cap-a
                              bindings:
                                - name: b1
                                  on:
                                    contextChange:
                                      filter: ".name != null"
                                  capability: cap-a
                            """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.langs).containsOnly("jq");
  }

  @Test
  void contextType_withExplicitMvel_usesMvel() throws IOException {
    final String yaml =
        """
                            namespace: test
                            name: Typed Explicit MVEL
                            version: 1.0.0
                            contextType: io.casehub.api.model.converter.CaseDefinitionYamlMapperTest$TestContextPojo
                            expressionLang: mvel
                            spec:
                              capabilities:
                                - name: cap-a
                              bindings:
                                - name: b1
                                  on:
                                    contextChange:
                                      filter: "name != null"
                                  capability: cap-a
                            """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.langs).containsOnly("mvel");
  }

  @Test
  void expressionLang_explicitNull_fallsBackToJq() throws IOException {
    final String yaml =
        """
                            namespace: test
                            name: Null Lang
                            version: 1.0.0
                            expressionLang: null
                            spec:
                              capabilities:
                                - name: cap-a
                              bindings:
                                - name: b1
                                  on:
                                    contextChange:
                                      filter: ".x == 1"
                                  capability: cap-a
                            """;

    final RecordingRegistry registry = new RecordingRegistry();
    final ObjectMapper mapper = YamlMappers.create();

    CaseDefinitionYamlMapper.load(
        new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)),
        mapper,
        registry,
        r -> null,
        null);

    assertThat(registry.langs).containsOnly("jq");
  }

  @Test
  void parseSemanticData() throws IOException {
    String yaml =
        """
        namespace: test
        name: fraud
        version: 1.0.0
        semanticData:
          threshold: 0.8
          domain: "fraud-check"
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getSemanticData()).isNotNull();
    assertThat(((Number) def.getSemanticData().get("threshold")).doubleValue())
        .isCloseTo(0.8, org.assertj.core.data.Offset.offset(0.001));
    assertThat(def.getSemanticData().get("domain")).isEqualTo("fraud-check");
  }

  // ── semanticData / episodic.memory / layers / listenLayer tests ────────────

  @Test
  void parseEpisodicMemoryConfig() throws IOException {
    String yaml =
        """
        namespace: test
        name: fraud2
        version: 1.0.0
        episodic:
          memory:
            domain: "fraud-check"
            entityId: ".semantic.customerId"
            recent: 5
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getEpisodicMemoryConfig()).isNotNull();
    assertThat(def.getEpisodicMemoryConfig().domain()).isEqualTo("fraud-check");
    assertThat(def.getEpisodicMemoryConfig().entityId()).isEqualTo(".semantic.customerId");
    assertThat(def.getEpisodicMemoryConfig().recent()).isEqualTo(5);
  }

  @Test
  void parseEpisodicMemoryConfig_defaultRecent() throws IOException {
    String yaml =
        """
        namespace: test
        name: fraud3
        version: 1.0.0
        episodic:
          memory:
            domain: "fraud-check"
            entityId: ".semantic.customerId"
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getEpisodicMemoryConfig()).isNotNull();
    assertThat(def.getEpisodicMemoryConfig().recent()).isEqualTo(10);
  }

  @Test
  void parseLayers() throws IOException {
    String yaml =
        """
        namespace: test
        name: multi-layer
        version: 1.0.0
        layers:
          - name: "raw"
          - name: "extracted"
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getLayerNames()).containsExactly("raw", "extracted");
  }

  @Test
  void parseListenLayer() throws IOException {
    String yaml =
        """
        namespace: test
        name: listen-layer-test
        version: 1.0.0
        spec:
          capabilities:
            - name: analyze
          bindings:
            - name: analysis-binding
              capability: analyze
              on:
                contextChange:
                  filter: ".raw != null"
                  listenLayer: "raw"
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getBindings()).hasSize(1);
    assertThat(def.getBindings().get(0).getOn()).isInstanceOf(ContextChangeTrigger.class);
    ContextChangeTrigger trigger = (ContextChangeTrigger) def.getBindings().get(0).getOn();
    assertThat(trigger.getListenLayer()).isEqualTo("raw");
  }

  @Test
  void parseListenLayer_absent_isNull() throws IOException {
    String yaml =
        """
        namespace: test
        name: no-listen-layer
        version: 1.0.0
        spec:
          capabilities:
            - name: analyze
          bindings:
            - name: b1
              capability: analyze
              on:
                contextChange:
                  filter: ".x == 1"
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    ContextChangeTrigger trigger = (ContextChangeTrigger) def.getBindings().get(0).getOn();
    assertThat(trigger.getListenLayer()).isNull();
  }

  @Test
  void executionPolicy_withBackoffStrategy_allFieldsMapped() throws IOException {
    String yaml =
        """
        namespace: test
        name: Retry Case
        version: 1.0.0
        spec:
          capabilities:
            - name: process
          workers:
            - name: processor
              capabilities:
                - process
              executionPolicy:
                timeoutMs: 30000
                retries:
                  maxAttempts: 5
                  delayMs: 2000
                  backoffStrategy: EXPONENTIAL_WITH_JITTER
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Worker worker = def.getWorkers().get(0);
    ExecutionPolicy policy = worker.executionPolicy();
    assertThat(policy.timeoutMs()).isEqualTo(30000);
    assertThat(policy.retries().maxAttempts()).isEqualTo(5);
    assertThat(policy.retries().delayMs()).isEqualTo(2000);
    assertThat(policy.retries().backoffStrategy())
        .isEqualTo(BackoffStrategy.EXPONENTIAL_WITH_JITTER);
  }

  @Test
  void executionPolicy_defaultBackoffStrategy_isFIXED() throws IOException {
    String yaml =
        """
        namespace: test
        name: Default Backoff Case
        version: 1.0.0
        spec:
          capabilities:
            - name: process
          workers:
            - name: processor
              capabilities:
                - process
              executionPolicy:
                timeoutMs: 10000
                retries:
                  maxAttempts: 3
                  delayMs: 1000
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Worker worker = def.getWorkers().get(0);
    assertThat(worker.executionPolicy().retries().backoffStrategy())
        .isEqualTo(BackoffStrategy.FIXED);
  }

  @Test
  void executionPolicy_notSpecified_usesDefaults() throws IOException {
    String yaml =
        """
        namespace: test
        name: No Policy Case
        version: 1.0.0
        spec:
          capabilities:
            - name: process
          workers:
            - name: processor
              capabilities:
                - process
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    Worker worker = def.getWorkers().get(0);
    ExecutionPolicy policy = worker.executionPolicy();
    assertThat(policy.timeoutMs()).isNull();
    assertThat(policy.retries().maxAttempts()).isEqualTo(3);
    assertThat(policy.retries().backoffStrategy()).isEqualTo(BackoffStrategy.FIXED);
  }

  @Test
  void types_setViaBuilder_returnedAsUnmodifiableSet() {
    CaseDefinition def =
        CaseDefinition.builder()
            .namespace("t")
            .name("t")
            .version("1.0.0")
            .type(io.casehub.platform.api.path.Path.of("situation-response", "replan"))
            .type(io.casehub.platform.api.path.Path.of("compliance", "auditable"))
            .build();

    assertThat(def.getTypes())
        .containsExactlyInAnyOrder(
            io.casehub.platform.api.path.Path.of("situation-response", "replan"),
            io.casehub.platform.api.path.Path.of("compliance", "auditable"));
    assertThatThrownBy(() -> def.getTypes().add(io.casehub.platform.api.path.Path.of("x")))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void labels_setViaBuilder_returnedAsUnmodifiableSet() {
    CaseDefinition def =
        CaseDefinition.builder()
            .namespace("t")
            .name("t")
            .version("1.0.0")
            .label(io.casehub.platform.api.path.Path.of("priority", "high"))
            .label(io.casehub.platform.api.path.Path.of("team", "infrastructure"))
            .build();

    assertThat(def.getLabels())
        .containsExactlyInAnyOrder(
            io.casehub.platform.api.path.Path.of("priority", "high"),
            io.casehub.platform.api.path.Path.of("team", "infrastructure"));
    assertThatThrownBy(() -> def.getLabels().add(io.casehub.platform.api.path.Path.of("x")))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void types_andLabels_emptyByDefault() {
    CaseDefinition def = CaseDefinition.builder().namespace("t").name("t").version("1.0.0").build();

    assertThat(def.getTypes()).isEmpty();
    assertThat(def.getLabels()).isEmpty();
  }

  @Test
  void types_setViaSetter_storesUnmodifiableCopy() {
    CaseDefinition def = new CaseDefinition("t", "t", "1.0.0");
    Set<io.casehub.platform.api.path.Path> mutable = new LinkedHashSet<>();
    mutable.add(io.casehub.platform.api.path.Path.of("a"));
    def.setTypes(mutable);
    mutable.add(io.casehub.platform.api.path.Path.of("b"));

    assertThat(def.getTypes()).containsExactly(io.casehub.platform.api.path.Path.of("a"));
  }

  @Test
  void types_setNull_treatedAsEmpty() {
    CaseDefinition def = new CaseDefinition("t", "t", "1.0.0");
    def.setTypes(null);

    assertThat(def.getTypes()).isEmpty();
  }

  @Test
  void parseTypes() throws IOException {
    String yaml =
        """
        dsl: "1.0.0"
        namespace: test
        name: typed-case
        version: "1.0.0"
        types:
          - situation-response/replan
          - compliance/auditable
        spec:
          capabilities: []
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getTypes())
        .containsExactlyInAnyOrder(
            io.casehub.platform.api.path.Path.parse("situation-response/replan"),
            io.casehub.platform.api.path.Path.parse("compliance/auditable"));
  }

  @Test
  void parseLabels() throws IOException {
    String yaml =
        """
        dsl: "1.0.0"
        namespace: test
        name: labeled-case
        version: "1.0.0"
        labels:
          - priority/high
          - team/infrastructure
        spec:
          capabilities: []
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getLabels())
        .containsExactlyInAnyOrder(
            io.casehub.platform.api.path.Path.parse("priority/high"),
            io.casehub.platform.api.path.Path.parse("team/infrastructure"));
  }

  @Test
  void parseTypes_invalidPath_failsFast() {
    String yaml =
        """
        dsl: "1.0.0"
        namespace: test
        name: bad-type
        version: "1.0.0"
        types:
          - ""
        spec:
          capabilities: []
        """;
    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void parseTypes_absent_emptySet() throws IOException {
    String yaml =
        """
        dsl: "1.0.0"
        namespace: test
        name: no-types
        version: "1.0.0"
        spec:
          capabilities: []
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getTypes()).isEmpty();
    assertThat(def.getLabels()).isEmpty();
  }

  @Test
  void completion_customKind_withExplicitStatus_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: Custom Goals
        version: 1.0.0
        spec:
          goals:
            - name: fraud-detected
              condition: '.fraudScore > 0.8'
              kind: failure
            - name: review-needed
              condition: '.needsReview == true'
              kind: escalated
            - name: done
              condition: '.decision != null'
              kind: success
          completion:
            failure:
              anyOf: [fraud-detected]
            escalated:
              status: FAULTED
              anyOf: [review-needed]
            success:
              allOf: [done]
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getCompletion()).isInstanceOf(GoalBasedCompletion.class);
    GoalBasedCompletion<?> gbc = (GoalBasedCompletion<?>) def.getCompletion();
    var keys = new ArrayList<>(gbc.getGoals().keySet());
    assertThat(keys).hasSize(3);
    assertThat(keys.get(0).value()).isEqualTo("failure");
    assertThat(keys.get(0).terminalStatus()).isEqualTo(CaseStatus.FAULTED);
    assertThat(keys.get(1).value()).isEqualTo("escalated");
    assertThat(keys.get(1).terminalStatus()).isEqualTo(CaseStatus.FAULTED);
    assertThat(keys.get(2).value()).isEqualTo("success");
    assertThat(keys.get(2).terminalStatus()).isEqualTo(CaseStatus.COMPLETED);
  }

  @Test
  void completion_standardKindWithExplicitStatus_throws() {
    String yaml =
        """
        namespace: test
        name: Bad Override
        version: 1.0.0
        spec:
          goals:
            - name: done
              condition: '.done == true'
              kind: success
          completion:
            success:
              status: FAULTED
              allOf: [done]
        """;
    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void completion_doneWhenWithGoalEntries_throwsMutualExclusion() {
    String yaml =
        """
        namespace: test
        name: Mixed
        version: 1.0.0
        spec:
          goals:
            - name: done
              condition: '.done == true'
              kind: success
          completion:
            doneWhen: '.allDone == true'
            success:
              allOf: [done]
        """;
    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void completion_customKindWithoutStatus_throws() {
    String yaml =
        """
        namespace: test
        name: Missing Status
        version: 1.0.0
        spec:
          goals:
            - name: review-needed
              condition: '.needsReview == true'
              kind: escalated
          completion:
            escalated:
              anyOf: [review-needed]
        """;
    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void completion_existingSuccessFailureFormat_stillWorks() throws IOException {
    String yaml =
        """
        namespace: test
        name: Legacy
        version: 1.0.0
        spec:
          goals:
            - name: pr-approved
              condition: '.approved == true'
              kind: success
            - name: pr-sla-breached
              condition: '.slaBreached == true'
              kind: failure
          completion:
            failure:
              anyOf: [pr-sla-breached]
            success:
              allOf: [pr-approved]
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getCompletion()).isInstanceOf(GoalBasedCompletion.class);
    GoalBasedCompletion<?> gbc = (GoalBasedCompletion<?>) def.getCompletion();
    assertThat(gbc.getGoals()).hasSize(2);
  }

  @Test
  void goal_kindAsString_parsedFromYaml() throws IOException {
    String yaml =
        """
        namespace: test
        name: String Kind
        version: 1.0.0
        spec:
          goals:
            - name: done
              condition: '.done == true'
              kind: escalated
        """;
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));
    assertThat(def.getGoals().get(0).getKind()).isEqualTo("escalated");
  }

  @Test
  void load_signalsArray_parsesSignalTypes() throws Exception {
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            getClass().getClassLoader().getResourceAsStream("yaml/signal-definition.yaml"));
    assertThat(def.getSignals()).hasSize(2);
    assertThat(def.getSignals().get(0).name()).isEqualTo("payment-received");
    assertThat(def.getSignals().get(0).payloadType()).isEqualTo(java.util.Map.class);
    assertThat(def.getSignals().get(1).name()).isEqualTo("kyc-result");
    assertThat(def.getSignals().get(1).payloadType()).isEqualTo(String.class);
  }

  @Test
  void load_noSignals_emptyList() throws Exception {
    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            getClass().getClassLoader().getResourceAsStream("casehub/minimal.yaml"));
    assertThat(def.getSignals()).isEmpty();
  }

  @Test
  void load_contextStoreFactory_setsFactory() throws IOException {
    String yaml =
        """
                namespace: test
                name: Factory Case
                version: 1.0.0
                context:
                  storeFactory: auditing
                spec:
                  capabilities: []
                  workers: []
                  bindings: []
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getContextStoreFactory()).isEqualTo("auditing");
  }

  @Test
  void load_noContextBlock_storeFactoryNull() throws IOException {
    String yaml =
        """
                namespace: test
                name: No Context Case
                version: 1.0.0
                spec:
                  capabilities: []
                  workers: []
                  bindings: []
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getContextStoreFactory()).isNull();
  }

  @Test
  void humanTask_payloadAndResolutionType_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: Typed HumanTask
        version: 1.0.0
        spec:
          bindings:
            - name: review
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                payloadType: java.util.Map
                resolutionType: java.lang.String
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).payloadType())
        .isEqualTo(java.util.Map.class);
    assertThat(ht.resolutionType()).isEqualTo(String.class);
  }

  @Test
  void humanTask_nullTypesWhenNotSpecified() throws IOException {
    String yaml =
        """
        namespace: test
        name: Untyped HumanTask
        version: 1.0.0
        spec:
          bindings:
            - name: review
              on: { contextChange: {} }
              humanTask:
                title: "Review"
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    JudgmentTarget ht = (JudgmentTarget) def.getBindings().get(0).target();
    assertThat(((HumanRoutingConfig) ht.routingConfig()).payloadType()).isNull();
    assertThat(ht.resolutionType()).isNull();
  }

  @Test
  void humanTask_invalidPayloadType_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Bad Type
        version: 1.0.0
        spec:
          bindings:
            - name: review
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                payloadType: com.nonexistent.FooBar
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("payloadType class not found");
  }

  @Test
  void humanTask_invalidResolutionType_throwsIllegalArgument() {
    String yaml =
        """
        namespace: test
        name: Bad Resolution
        version: 1.0.0
        spec:
          bindings:
            - name: review
              on: { contextChange: {} }
              humanTask:
                title: "Review"
                resolutionType: com.nonexistent.BazQux
        """;

    assertThatThrownBy(
            () ->
                CaseDefinitionYamlMapper.load(
                    new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("resolutionType class not found");
  }

  @Test
  void load_permissionIntent_parsesKebabCaseActions() throws IOException {
    String yaml =
        """
                namespace: test
                name: PermissionIntent Case
                version: 1.0.0
                spec:
                  capabilities:
                    - name: risk-check
                      inputProjection: "."
                      outputProjection: "."
                  workers:
                    - name: risk-worker
                      capabilities:
                        - risk-check
                  bindings:
                    - name: assess-risk
                      capability: risk-check
                      on:
                        contextChange:
                          filter: ".ready"
                      permissionIntent:
                        - read-context
                        - signal-case
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getBindings()).hasSize(1);
    Binding binding = def.getBindings().get(0);
    assertThat(binding.getPermissionIntent())
        .isNotNull()
        .containsExactly(
            io.casehub.api.acl.EngineWorkerActions.READ_CONTEXT,
            io.casehub.api.acl.EngineWorkerActions.SIGNAL_CASE);
  }

  /** Stub registry that records all create() calls for assertion. */
  private static final class RecordingRegistry implements ExpressionEngineRegistry {
    final List<String> langs = new ArrayList<>();
    final List<String> exprs = new ArrayList<>();

    @Override
    public ExpressionEvaluator create(final String expression, final String expressionLang) {
      exprs.add(expression);
      langs.add(expressionLang);
      return new JQExpressionEvaluator(expression); // return a real evaluator so parsing continues
    }

    @Override
    public void assertLanguageSupported(final String expressionLang) {
      // no-op — accept any lang in tests
    }

    @Override
    public boolean evaluate(final ExpressionEvaluator evaluator, final CaseContext context) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean evaluate(final ExpressionEvaluator evaluator, final JsonNode asNode) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void validate(final ExpressionEvaluator evaluator) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.util.List<JsonNode> transform(
        final ExpressionEvaluator evaluator, final JsonNode input) {
      throw new UnsupportedOperationException();
    }

    @Override
    public java.util.Optional<String> extractString(
        final ExpressionEvaluator evaluator, final CaseContext context) {
      throw new UnsupportedOperationException();
    }
  }

  @Test
  void load_projectionFields_parsedCorrectly() throws IOException {
    String yaml =
        """
        namespace: test
        name: New Fields Test
        version: 1.0.0
        spec:
          capabilities:
            - name: cap1
              inputProjection: "{ in: .data }"
              outputProjection: "{ out: .result }"
          workers:
            - name: w1
              capabilities:
                - cap1
        """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getCapabilities()).hasSize(1);
    Capability cap = def.getCapabilities().get(0);
    assertThat(cap.inputProjection()).isEqualTo("{ in: .data }");
    assertThat(cap.outputProjection()).isEqualTo("{ out: .result }");
  }

  @Test
  void load_decompositionStrategy_parsedCorrectly() throws IOException {
    String yaml =
        """
                namespace: test
                name: HTN Case
                version: 1.0.0
                spec:
                  capabilities: []
                  workers: []
                  bindings: []
                  decompositionStrategy: llm
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getDecompositionStrategy()).isEqualTo("llm");
  }

  @Test
  void load_noDecompositionStrategy_isNull() throws IOException {
    String yaml =
        """
                namespace: test
                name: Simple Case
                version: 1.0.0
                spec:
                  capabilities: []
                  workers: []
                  bindings: []
                """;

    InputStream is = new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    assertThat(def.getDecompositionStrategy()).isNull();
  }

  @Test
  void load_authorizationBlock_parsedToAclActionMap() throws IOException {
    String yaml =
        """
                namespace: acl-test
                name: auth-case
                version: 1.0.0
                spec:
                  authorization:
                    read:  [case-manager, auditor]
                    write: [case-manager]
                    admin: [supervisor]
                    claim: [case-worker]
                  capabilities: []
                  workers: []
                  bindings: []
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getAuthorization()).isNotNull().hasSize(4);
    assertThat(def.getAuthorization().get(AclAction.READ))
        .containsExactly("case-manager", "auditor");
    assertThat(def.getAuthorization().get(AclAction.WRITE)).containsExactly("case-manager");
    assertThat(def.getAuthorization().get(AclAction.ADMIN)).containsExactly("supervisor");
    assertThat(def.getAuthorization().get(AclAction.CLAIM)).containsExactly("case-worker");
  }

  @Test
  void load_absentAuthorization_leavesFieldNull() throws IOException {
    String yaml =
        """
                namespace: acl-test
                name: no-auth-case
                version: 1.0.0
                spec:
                  capabilities: []
                  workers: []
                  bindings: []
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getAuthorization()).isNull();
  }

  @Test
  void load_partialAuthorization_parsesOnlyDeclaredActions() throws IOException {
    String yaml =
        """
                namespace: acl-test
                name: partial-auth-case
                version: 1.0.0
                spec:
                  authorization:
                    read: [viewer]
                  capabilities: []
                  workers: []
                  bindings: []
                """;

    CaseDefinition def =
        CaseDefinitionYamlMapper.load(
            new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8)));

    assertThat(def.getAuthorization()).isNotNull().hasSize(1);
    assertThat(def.getAuthorization().get(AclAction.READ)).containsExactly("viewer");
    assertThat(def.getAuthorization().get(AclAction.WRITE)).isNull();
  }

  @Test
  void parsesPlanningConstraintsFromYaml() throws Exception {
    var yaml =
        """
                   name: test
                   namespace: io.casehub.test
                   version: "1.0"
                   spec:
                     planningConstraints:
                       timeBudget: PT30M
                       resourceLimit: 3
                     capabilities:
                       - name: analysis
                   """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getPlanningConstraints()).isNotNull();
    assertThat(def.getPlanningConstraints().timeBudget())
        .isEqualTo(java.time.Duration.ofMinutes(30));
    assertThat(def.getPlanningConstraints().resourceLimit()).isEqualTo(3);
  }

  @Test
  void planningConstraintsDefaultsToNullWhenAbsent() throws Exception {
    var yaml =
        """
                   name: test
                   namespace: io.casehub.test
                   version: "1.0"
                   spec:
                     capabilities:
                       - name: analysis
                   """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getPlanningConstraints()).isNull();
  }

  @Test
  void parsesPlanningConstraintsWithWeights() throws Exception {
    var yaml =
        """
                   name: test
                   namespace: io.casehub.test
                   version: "1.0"
                   spec:
                     planningConstraints:
                       timeBudget: PT1H
                       resourceLimit: 5
                       weights:
                         speed: 0.8
                         quality: 0.2
                     capabilities:
                       - name: analysis
                   """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getPlanningConstraints().weights())
        .containsEntry("speed", 0.8)
        .containsEntry("quality", 0.2);
  }

  @Test
  void parsesCostBudgetsFromPlanningConstraints() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  planningConstraints:
                    timeBudget: PT30M
                    resourceLimit: 3
                    costBudgets:
                      tokens: 5000
                      apiCalls: 10
                  capabilities:
                    - name: analysis
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getPlanningConstraints().costBudgets())
        .containsEntry("tokens", 5000)
        .containsEntry("apiCalls", 10);
  }

  @Test
  void costBudgetsEmptyWhenNotSpecified() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  planningConstraints:
                    timeBudget: PT30M
                  capabilities:
                    - name: analysis
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getPlanningConstraints().costBudgets()).isEmpty();
  }

  @org.junit.jupiter.api.Test
  void parsesGoapActionsFromSpec() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  goapActions:
                    - name: verify
                      preconditions:
                        dataLoaded: true
                      effects:
                        verified: true
                      cost: 2.5
                    - name: load
                      effects:
                        dataLoaded: true
                      cost: 1.0
                      benefit: 0.5
                      softPreconditions:
                        cacheWarmed: true
                  capabilities:
                    - name: analysis
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getGoapActions()).hasSize(2);
    var verify = def.getGoapActions().get(0);
    assertThat(verify.name()).isEqualTo("verify");
    assertThat(verify.preconditions()).containsEntry("dataLoaded", true);
    assertThat(verify.effects()).containsEntry("verified", true);
    assertThat(verify.cost()).isEqualTo(2.5);

    var load = def.getGoapActions().get(1);
    assertThat(load.name()).isEqualTo("load");
    assertThat(load.benefit()).isEqualTo(0.5);
    assertThat(load.softPreconditions()).containsEntry("cacheWarmed", true);
  }

  @org.junit.jupiter.api.Test
  void parsesWorkerServiceAccountIdsFromSpec() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  workerServiceAccountIds:
                    analyser: sa-analyser-prod
                    reviewer: sa-reviewer-prod
                  capabilities:
                    - name: analysis
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getWorkerServiceAccountIds())
        .containsEntry("analyser", "sa-analyser-prod")
        .containsEntry("reviewer", "sa-reviewer-prod");
  }

  @org.junit.jupiter.api.Test
  void parsesHumanTaskWorkloadConstraintFromSpec() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  humanTaskWorkloadConstraint:
                    maxActiveTaskCount: 5
                    loadBalanceWeight: 0.7
                  capabilities:
                    - name: analysis
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getHumanTaskWorkloadConstraint()).isNotNull();
    assertThat(def.getHumanTaskWorkloadConstraint().maxActiveTaskCount()).isEqualTo(5);
    assertThat(def.getHumanTaskWorkloadConstraint().loadBalanceWeight()).isEqualTo(0.7);
  }

  @org.junit.jupiter.api.Test
  void parsesHumanTaskContextConstraintsFromSpec() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  humanTaskContextConstraints:
                    - when: ".priority == \\"high\\""
                      effect:
                        preferGroups: [ senior-reviewers ]
                      weight: 0.8
                    - when: ".region == \\"eu\\""
                      effect:
                        excludeGroups: [ us-only-team ]
                  capabilities:
                    - name: analysis
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getHumanTaskContextConstraints()).hasSize(2);
    var first = def.getHumanTaskContextConstraints().get(0);
    assertThat(first.weight()).isEqualTo(0.8);
    assertThat(first.effect())
        .isInstanceOf(io.casehub.api.model.routing.ContextConstraint.Prefer.class);
    var prefer = (io.casehub.api.model.routing.ContextConstraint.Prefer) first.effect();
    assertThat(prefer.groups()).contains("senior-reviewers");

    var second = def.getHumanTaskContextConstraints().get(1);
    assertThat(second.effect())
        .isInstanceOf(io.casehub.api.model.routing.ContextConstraint.Exclude.class);
  }

  @org.junit.jupiter.api.Test
  void parsesGoapFieldsFromPerWorkerShorthand() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  capabilities:
                    - name: verify
                    - name: load
                  workers:
                    - name: verifier
                      capabilities: [ verify ]
                      cost: 2.5
                      effect:
                        verified: true
                      softDependency:
                        - dataLoaded
                    - name: loader
                      capabilities: [ load ]
                      cost: 1.0
                      effect:
                        dataLoaded: true
                  bindings:
                    - name: verify-trigger
                      capability: verify
                      on:
                        contextChange: {}
                    - name: load-trigger
                      capability: load
                      on:
                        contextChange: {}
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getGoapActions()).hasSize(2);

    var verifyAction =
        def.getGoapActions().stream()
            .filter(a -> a.name().equals("verify"))
            .findFirst()
            .orElseThrow();
    assertThat(verifyAction.cost()).isEqualTo(2.5);
    assertThat(verifyAction.effects()).containsEntry("verified", true);
    assertThat(verifyAction.softPreconditions()).containsEntry("dataLoaded", true);

    var loadAction =
        def.getGoapActions().stream()
            .filter(a -> a.name().equals("load"))
            .findFirst()
            .orElseThrow();
    assertThat(loadAction.cost()).isEqualTo(1.0);
    assertThat(loadAction.effects()).containsEntry("dataLoaded", true);
  }

  @org.junit.jupiter.api.Test
  void perWorkerGoapMergesWithExplicitGoapActions() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  goapActions:
                    - name: explicit-action
                      effects:
                        explicitDone: true
                      cost: 3.0
                  capabilities:
                    - name: verify
                  workers:
                    - name: verifier
                      capabilities: [ verify ]
                      cost: 1.5
                      effect:
                        verified: true
                  bindings:
                    - name: verify-trigger
                      capability: verify
                      on:
                        contextChange: {}
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getGoapActions()).hasSize(2);
    assertThat(def.getGoapActions().stream().map(a -> a.name()).toList())
        .containsExactlyInAnyOrder("explicit-action", "verify");
  }

  @org.junit.jupiter.api.Test
  void perWorkerEffectOnly_createsGoapActionWithDefaultCost() throws Exception {
    var yaml =
        """
                name: test
                namespace: io.casehub.test
                version: "1.0"
                spec:
                  capabilities:
                    - name: scan
                  workers:
                    - name: scanner
                      capabilities: [ scan ]
                      effect:
                        scanned: true
                  bindings:
                    - name: scan-trigger
                      capability: scan
                      on:
                        contextChange: {}
                """;
    var def = CaseDefinitionYamlMapper.load(new java.io.ByteArrayInputStream(yaml.getBytes()));

    assertThat(def.getGoapActions()).hasSize(1);
    var action = def.getGoapActions().get(0);
    assertThat(action.name()).isEqualTo("scan");
    assertThat(action.cost()).isEqualTo(1.0);
    assertThat(action.effects()).containsEntry("scanned", true);
  }

  @Test
  void parsesDefinitionRefOnWorkers() throws Exception {
    InputStream is =
        getClass().getClassLoader().getResourceAsStream("yaml/definition-ref-test.yaml");
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);
    var workers = def.getWorkers();
    assertThat(workers).hasSize(3);

    var external =
        workers.stream().filter(w -> "external-worker".equals(w.name())).findFirst().orElseThrow();
    assertThat(external.definitionRef()).isEqualTo("workflows/research.yaml");

    var inline =
        workers.stream().filter(w -> "inline-worker".equals(w.name())).findFirst().orElseThrow();
    assertThat(inline.definitionRef()).isEqualTo("#analysis-flow");

    var plain =
        workers.stream().filter(w -> "plain-worker".equals(w.name())).findFirst().orElseThrow();
    assertThat(plain.definitionRef()).isNull();
  }

  @Test
  void parsesDefinitionsBlock() throws Exception {
    InputStream is =
        getClass().getClassLoader().getResourceAsStream("yaml/definition-ref-test.yaml");
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);
    assertThat(def.getDefinitions()).isNotNull();
    assertThat(def.getDefinitions()).containsKey("analysis-flow");
    com.fasterxml.jackson.databind.JsonNode flow = def.getDefinitions().get("analysis-flow");
    assertThat(flow.has("do")).isTrue();
  }

  @Test
  void definitionsBlockAbsentReturnsEmptyMap() throws Exception {
    String yaml =
        """
                      namespace: test
                      name: NoDefinitions
                      version: 1.0.0
                      spec:
                        capabilities: []
                        workers: []
                        bindings: []
                      """;
    InputStream is =
        new java.io.ByteArrayInputStream(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);
    assertThat(def.getDefinitions()).isNotNull();
    assertThat(def.getDefinitions()).isEmpty();
  }

  @Test
  void fullDrillDownChainParsesCorrectly() throws Exception {
    InputStream is =
        getClass().getClassLoader().getResourceAsStream("yaml/drill-down-chain-test.yaml");
    CaseDefinition def = CaseDefinitionYamlMapper.load(is);

    var triage =
        def.getWorkers().stream()
            .filter(w -> "triage-bot".equals(w.name()))
            .findFirst()
            .orElseThrow();
    assertThat(triage.definitionRef()).isEqualTo("cases/triage.yaml");

    var investigation =
        def.getWorkers().stream()
            .filter(w -> "investigation-flow".equals(w.name()))
            .findFirst()
            .orElseThrow();
    assertThat(investigation.definitionRef()).isEqualTo("#investigation");

    assertThat(def.getDefinitions()).isNotEmpty();
    com.fasterxml.jackson.databind.JsonNode investigationDef =
        def.getDefinitions().get("investigation");
    assertThat(investigationDef).isNotNull();
    assertThat(investigationDef.has("do")).isTrue();

    com.fasterxml.jackson.databind.JsonNode doBlock = investigationDef.get("do");
    assertThat(doBlock.isArray()).isTrue();
    assertThat(doBlock.size()).isEqualTo(2);

    com.fasterxml.jackson.databind.JsonNode collectStep = doBlock.get(0).get("collect-evidence");
    assertThat(collectStep.get("with").get("definitionRef").asText())
        .isEqualTo("cases/evidence.yaml");

    com.fasterxml.jackson.databind.JsonNode analyseStep = doBlock.get(1).get("analyse");
    assertThat(analyseStep.get("with").get("definitionRef").asText())
        .isEqualTo("workflows/forensics.yaml");
  }
}
