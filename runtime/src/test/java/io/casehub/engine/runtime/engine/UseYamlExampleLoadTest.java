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
package io.casehub.engine.runtime.engine;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.Use;
import io.casehub.api.model.converter.CaseDefinitionYamlMapper;
import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

class UseYamlExampleLoadTest {

  @Test
  void load_useSecretsExample_parsesUseBlock() throws IOException {
    try (InputStream is = classpathResource("casehub/use-secrets-example.yaml")) {
      CaseDefinition def = CaseDefinitionYamlMapper.load(is);

      assertThat(def.getName()).isEqualTo("sentiment-analysis-secrets");
      assertThat(def.getNamespace()).isEqualTo("test");

      Use use = def.getUse();
      assertThat(use).isNotNull();
      assertThat(use.getSecrets()).containsExactlyInAnyOrder("openai", "anthropic");
      assertThat(use.getConfigMaps()).containsExactlyInAnyOrder("app-config", "model-params");
    }
  }

  @Test
  void load_useSecretsExample_hasWorkers() throws IOException {
    try (InputStream is = classpathResource("casehub/use-secrets-example.yaml")) {
      CaseDefinition def = CaseDefinitionYamlMapper.load(is);

      assertThat(def.getWorkers()).hasSize(2);
      assertThat(def.getWorkers().get(0).name()).isEqualTo("sentiment-analyzer");
      assertThat(def.getWorkers().get(1).name()).isEqualTo("fallback-analyzer");
    }
  }

  @Test
  void load_useConfigMapsExample_parsesUseBlock() throws IOException {
    try (InputStream is = classpathResource("casehub/use-configmaps-example.yaml")) {
      CaseDefinition def = CaseDefinitionYamlMapper.load(is);

      assertThat(def.getName()).isEqualTo("feature-flag-workflow");
      assertThat(def.getNamespace()).isEqualTo("test");

      Use use = def.getUse();
      assertThat(use).isNotNull();
      assertThat(use.getSecrets()).containsExactly("database");
      assertThat(use.getConfigMaps())
          .containsExactlyInAnyOrder("feature-flags", "app-config", "model-routing");
    }
  }

  @Test
  void load_useConfigMapsExample_hasBindingsWithConfigReferences() throws IOException {
    try (InputStream is = classpathResource("casehub/use-configmaps-example.yaml")) {
      CaseDefinition def = CaseDefinitionYamlMapper.load(is);

      assertThat(def.getBindings()).hasSize(2);
      assertThat(def.getBindings().get(0).getName()).isEqualTo("process-if-enabled");
      assertThat(def.getBindings().get(1).getName()).isEqualTo("store-if-analytics-enabled");
    }
  }

  @Test
  void load_useSecretsExample_hasGoalsAndMilestones() throws IOException {
    try (InputStream is = classpathResource("casehub/use-secrets-example.yaml")) {
      CaseDefinition def = CaseDefinitionYamlMapper.load(is);

      assertThat(def.getGoals()).hasSize(1);
      assertThat(def.getGoals().get(0).getName()).isEqualTo("analysisComplete");
      assertThat(def.getMilestones()).hasSize(1);
      assertThat(def.getMilestones().get(0).getName()).isEqualTo("sentimentAnalyzed");
    }
  }

  private static InputStream classpathResource(String path) {
    InputStream is = Thread.currentThread().getContextClassLoader().getResourceAsStream(path);
    assertThat(is).as("Classpath resource '%s' must exist", path).isNotNull();
    return is;
  }
}
