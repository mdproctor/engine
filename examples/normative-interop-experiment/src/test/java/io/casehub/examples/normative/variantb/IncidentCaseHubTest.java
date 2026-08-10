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
package io.casehub.examples.normative.variantb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import io.casehub.api.context.CaseContext;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.converter.CaseDefinitionYamlMapper;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.platform.api.expression.ExpressionEvaluator;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IncidentCaseHubTest {

  private CaseDefinition definition;

  @BeforeEach
  void setUp() throws Exception {
    ObjectMapper yamlMapper = new ObjectMapper(new YAMLFactory());
    ExpressionEngineRegistry registry = new JqOnlyRegistry();
    try (InputStream is =
        Thread.currentThread()
            .getContextClassLoader()
            .getResourceAsStream("casehub/incident-case.yaml")) {
      assertNotNull(is, "incident-case.yaml not found on classpath");
      io.casehub.api.spi.WorkerFunctionProviderRegistry providerRegistry =
          node -> io.casehub.worker.api.WorkerFunction.NONE;
      definition = CaseDefinitionYamlMapper.load(is, yamlMapper, registry, providerRegistry);
    }
  }

  static class JqOnlyRegistry implements ExpressionEngineRegistry {
    @Override
    public boolean evaluate(ExpressionEvaluator e, CaseContext c) {
      return false;
    }

    @Override
    public boolean evaluate(ExpressionEvaluator e, JsonNode n) {
      return false;
    }

    @Override
    public void validate(ExpressionEvaluator e) {}

    @Override
    public ExpressionEvaluator create(String expr, String lang) {
      return new JQExpressionEvaluator(expr);
    }

    @Override
    public void assertLanguageSupported(String lang) {}

    @Override
    public List<JsonNode> transform(ExpressionEvaluator e, JsonNode i) {
      return List.of(i);
    }

    @Override
    public Optional<String> extractString(ExpressionEvaluator e, CaseContext c) {
      return Optional.empty();
    }
  }

  @Test
  void definitionLoadsFromYaml() {
    assertNotNull(definition);
    assertEquals("p0-incident", definition.getName());
    assertEquals("io.casehub.examples.normative", definition.getNamespace());
  }

  @Test
  void definitionHasSixCapabilities() {
    assertEquals(6, definition.getCapabilities().size());
  }

  @Test
  void definitionHasWorkers() {
    assertTrue(definition.getWorkers().size() >= 6, "Should have at least 6 workers");
  }

  @Test
  void definitionHasSevenBindings() {
    assertEquals(7, definition.getBindings().size());
  }

  @Test
  void definitionHasThreeGoals() {
    assertEquals(3, definition.getGoals().size());
  }

  @Test
  void definitionHasGoalBasedCompletion() {
    assertNotNull(definition.getCompletion());
  }

  @Test
  void rollbackBindingHasOutcomePolicy() {
    var rollback =
        definition.getBindings().stream()
            .filter(b -> b.getName().equals("rollback"))
            .findFirst()
            .orElseThrow();
    assertNotNull(rollback.getOutcomePolicy());
  }

  @Test
  void recoveryBindingHasEntryCondition() {
    var recovery =
        definition.getBindings().stream()
            .filter(b -> b.getName().equals("recovery"))
            .findFirst()
            .orElseThrow();
    assertNotNull(recovery.getOn());
  }

  @Test
  void supervisorBindingIsCaseScoped() {
    var supervisor =
        definition.getBindings().stream()
            .filter(b -> b.getName().equals("supervisor"))
            .findFirst()
            .orElseThrow();
    assertEquals(io.casehub.api.model.LifecycleScope.CASE, supervisor.lifecycleScope());
    assertEquals(io.casehub.api.model.Participation.COMPANION, supervisor.participation());
    assertEquals(io.casehub.api.model.ExecutionMode.PERSISTENT, supervisor.executionMode());
  }

  @Test
  void bindingsHaveCorrectCapabilityTargets() {
    var detection =
        definition.getBindings().stream()
            .filter(b -> b.getName().equals("detection"))
            .findFirst()
            .orElseThrow();
    assertTrue(detection.getOn() != null, "Detection should have a context change trigger");
  }
}
