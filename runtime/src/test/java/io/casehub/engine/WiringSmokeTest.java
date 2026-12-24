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
package io.casehub.engine;

import static org.assertj.core.api.Assertions.assertThat;

import io.casehub.api.context.CaseContextStoreFactory;
import io.casehub.api.engine.routing.CandidateMatchingStrategy;
import io.casehub.api.engine.routing.HumanTaskRoutingStrategy;
import io.casehub.api.engine.routing.ImplementationRoutingStrategy;
import io.casehub.api.spi.DataChannelFactory;
import io.casehub.api.spi.ExchangeProjectionStrategy;
import io.casehub.api.spi.judgment.JudgmentEscalator;
import io.casehub.api.spi.judgment.JudgmentVerifier;
import io.casehub.api.spi.recovery.ErrorClassifier;
import io.casehub.api.spi.routing.AgentRoutingStrategy;
import io.casehub.engine.common.spi.scheduler.WorkerExecutionRoutingStrategy;
import io.casehub.engine.runtime.bootstrap.CaseHubClassRegistrar;
import io.casehub.engine.runtime.bootstrap.CaseYamlRegistrar;
import io.casehub.platform.api.routing.StrategyResolver;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Wiring smoke test — verifies that CDI boots cleanly with all built-in strategies and bootstrap
 * registrars wired. Catches silent wiring gaps where a bean is built but never discoverable at
 * runtime. Callable registration is tested in the flow module. Refs casehubio/engine#1375.
 */
@QuarkusTest
class WiringSmokeTest {

  @Inject StrategyResolver strategyResolver;
  @Inject CaseHubClassRegistrar classRegistrar;
  @Inject CaseYamlRegistrar yamlRegistrar;

  @Test
  void strategy_resolver_has_candidate_matching_strategies() {
    List<CandidateMatchingStrategy> strategies =
        strategyResolver.available(CandidateMatchingStrategy.class);
    assertThat(strategies)
        .as("CandidateMatchingStrategy implementations must be discovered")
        .isNotEmpty();
    assertThat(strategies.stream().map(CandidateMatchingStrategy::id).toList()).contains("exact");
  }

  @Test
  void strategy_resolver_has_implementation_routing_strategies() {
    List<ImplementationRoutingStrategy> strategies =
        strategyResolver.available(ImplementationRoutingStrategy.class);
    assertThat(strategies)
        .as("ImplementationRoutingStrategy implementations must be discovered")
        .isNotEmpty();
  }

  @Test
  void strategy_resolver_has_human_task_routing_strategies() {
    List<HumanTaskRoutingStrategy> strategies =
        strategyResolver.available(HumanTaskRoutingStrategy.class);
    assertThat(strategies)
        .as("HumanTaskRoutingStrategy implementations must be discovered")
        .isNotEmpty();
  }

  @Test
  void strategy_resolver_has_agent_routing_strategies() {
    List<AgentRoutingStrategy> strategies = strategyResolver.available(AgentRoutingStrategy.class);
    assertThat(strategies)
        .as("AgentRoutingStrategy implementations must be discovered")
        .isNotEmpty();
  }

  @Test
  void strategy_resolver_has_worker_execution_routing_strategies() {
    List<WorkerExecutionRoutingStrategy> strategies =
        strategyResolver.available(WorkerExecutionRoutingStrategy.class);
    assertThat(strategies)
        .as("WorkerExecutionRoutingStrategy implementations must be discovered")
        .isNotEmpty();
  }

  @Test
  void strategy_resolver_has_context_store_factories() {
    List<CaseContextStoreFactory> strategies =
        strategyResolver.available(CaseContextStoreFactory.class);
    assertThat(strategies)
        .as("CaseContextStoreFactory implementations must be discovered")
        .isNotEmpty();
  }

  @Test
  void strategy_resolver_has_exchange_projection_strategies() {
    List<ExchangeProjectionStrategy> strategies =
        strategyResolver.available(ExchangeProjectionStrategy.class);
    assertThat(strategies)
        .as("ExchangeProjectionStrategy implementations must be discovered")
        .isNotEmpty();
  }

  @Test
  void strategy_resolver_has_error_classifiers() {
    List<ErrorClassifier> strategies = strategyResolver.available(ErrorClassifier.class);
    assertThat(strategies).as("ErrorClassifier implementations must be discovered").isNotEmpty();
  }

  @Test
  void strategy_resolver_has_judgment_verifiers() {
    List<JudgmentVerifier> strategies = strategyResolver.available(JudgmentVerifier.class);
    assertThat(strategies).as("JudgmentVerifier implementations must be discovered").isNotEmpty();
  }

  @Test
  void strategy_resolver_has_judgment_escalators() {
    List<JudgmentEscalator> strategies = strategyResolver.available(JudgmentEscalator.class);
    assertThat(strategies).as("JudgmentEscalator implementations must be discovered").isNotEmpty();
  }

  @Test
  void strategy_resolver_has_data_channel_factories() {
    List<DataChannelFactory> strategies = strategyResolver.available(DataChannelFactory.class);
    assertThat(strategies).as("DataChannelFactory implementations must be discovered").isNotEmpty();
  }

  @Test
  void strategy_resolver_resolves_default_for_each_type() {
    assertThat(strategyResolver.defaultStrategy(CandidateMatchingStrategy.class)).isNotNull();
    assertThat(strategyResolver.defaultStrategy(ImplementationRoutingStrategy.class)).isNotNull();
    assertThat(strategyResolver.defaultStrategy(HumanTaskRoutingStrategy.class)).isNotNull();
    assertThat(strategyResolver.defaultStrategy(CaseContextStoreFactory.class)).isNotNull();
    assertThat(strategyResolver.defaultStrategy(ErrorClassifier.class)).isNotNull();
    assertThat(strategyResolver.defaultStrategy(JudgmentVerifier.class)).isNotNull();
    assertThat(strategyResolver.defaultStrategy(JudgmentEscalator.class)).isNotNull();
  }

  @Test
  void bootstrap_registrars_are_wired() {
    assertThat(classRegistrar).as("CaseHubClassRegistrar must be a CDI bean").isNotNull();
    assertThat(yamlRegistrar).as("CaseYamlRegistrar must be a CDI bean").isNotNull();
  }
}
