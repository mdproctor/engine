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
package io.casehub.engine.common.quarkus;

import io.casehub.api.context.ContextBridge;
import io.casehub.api.spi.DataRefResolver;
import io.casehub.engine.common.internal.channel.CustomJqProjection;
import io.casehub.engine.common.internal.channel.DataChannelRegistry;
import io.casehub.engine.common.internal.channel.DualWriteProjection;
import io.casehub.engine.common.internal.channel.ExchangeOnlyProjection;
import io.casehub.engine.common.internal.channel.ExchangeSerializer;
import io.casehub.engine.common.internal.channel.FullProjection;
import io.casehub.engine.common.internal.channel.InMemoryDataChannelFactory;
import io.casehub.engine.common.internal.config.ConfigManager;
import io.casehub.engine.common.internal.config.NoOpConfigManager;
import io.casehub.engine.common.internal.config.NoOpSecretManager;
import io.casehub.engine.common.internal.config.SecretManager;
import io.casehub.engine.common.internal.context.BridgeResolver;
import io.casehub.engine.common.internal.context.DataRefRegistry;
import io.casehub.engine.common.internal.convergence.ActivityTracker;
import io.casehub.engine.common.internal.executor.WorkerExecutionConfig;
import io.casehub.engine.common.internal.jq.JQEvaluator;
import io.casehub.engine.common.internal.judgment.JudgmentNodeExecutor;
import io.casehub.engine.common.internal.monitoring.ExpectedEffectResolver;
import io.casehub.engine.common.internal.observation.ContextHistoryBuffer;
import io.casehub.engine.common.internal.observation.ObservationRegistry;
import io.casehub.engine.common.internal.observation.RuleRegistry;
import io.casehub.engine.common.internal.signal.SignalRegistry;
import io.casehub.engine.common.internal.store.InMemoryExecutionSnapshotStore;
import io.casehub.engine.common.internal.store.InMemoryPlanVersionStore;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.internal.worker.scope.ScopedWorkerRegistry;
import io.casehub.engine.common.spi.JudgmentScheduler;
import io.casehub.engine.common.spi.event.PheromoneStateChangedEvent;
import io.casehub.engine.common.spi.recovery.CompoundLockRegistry;
import io.casehub.engine.planning.execution.NoOpCasePlanModelSnapshotProvider;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import java.util.Optional;
import org.eclipse.microprofile.config.inject.ConfigProperty;

@ApplicationScoped
public class CommonBeans {

  // --- No-arg @ApplicationScoped POJOs ---

  @Produces
  @ApplicationScoped
  CompoundLockRegistry compoundLockRegistry() {
    return new CompoundLockRegistry();
  }

  @Produces
  @ApplicationScoped
  DataChannelRegistry dataChannelRegistry() {
    return new DataChannelRegistry();
  }

  @Produces
  @ApplicationScoped
  ScopedWorkerRegistry scopedWorkerRegistry() {
    return new ScopedWorkerRegistry();
  }

  @Produces
  @ApplicationScoped
  FullProjection fullProjection() {
    return new FullProjection();
  }

  @Produces
  @ApplicationScoped
  ExchangeOnlyProjection exchangeOnlyProjection() {
    return new ExchangeOnlyProjection();
  }

  @Produces
  @ApplicationScoped
  ExpectedEffectResolver expectedEffectResolver() {
    return new ExpectedEffectResolver();
  }

  // --- @DefaultBean no-op / in-memory implementations ---

  @Produces
  @DefaultBean
  NoOpSecretManager noOpSecretManager() {
    return new NoOpSecretManager();
  }

  @Produces
  @DefaultBean
  NoOpConfigManager noOpConfigManager() {
    return new NoOpConfigManager();
  }

  @Produces
  @DefaultBean
  DualWriteProjection dualWriteProjection() {
    return new DualWriteProjection();
  }

  @Produces
  @DefaultBean
  NoOpCasePlanModelSnapshotProvider noOpCasePlanModelSnapshotProvider() {
    return new NoOpCasePlanModelSnapshotProvider();
  }

  @Produces
  @DefaultBean
  @ApplicationScoped
  InMemoryPlanVersionStore inMemoryPlanVersionStore() {
    return new InMemoryPlanVersionStore();
  }

  @Produces
  @DefaultBean
  InMemoryExecutionSnapshotStore inMemoryExecutionSnapshotStore() {
    return new InMemoryExecutionSnapshotStore();
  }

  @Produces
  @DefaultBean
  InMemoryDataChannelFactory inMemoryDataChannelFactory(
      @ConfigProperty(name = "casehub.engine.channel.send-timeout-ms", defaultValue = "0")
          long sendTimeoutMs) {
    return new InMemoryDataChannelFactory(sendTimeoutMs);
  }

  // --- Config-driven POJOs ---

  @Produces
  @ApplicationScoped
  WorkerExecutionConfig workerExecutionConfig(
      @ConfigProperty(name = "casehub.engine.worker.default-timeout-ms", defaultValue = "60000")
          int defaultTimeoutMs) {
    return new WorkerExecutionConfig(defaultTimeoutMs);
  }

  // --- Simple constructor-injected POJOs ---

  @Produces
  @ApplicationScoped
  JQEvaluator jqEvaluator(SecretManager secretManager, ConfigManager configManager) {
    return new JQEvaluator(secretManager, configManager);
  }

  @Produces
  @ApplicationScoped
  CustomJqProjection customJqProjection(JQEvaluator jqEvaluator) {
    return new CustomJqProjection(jqEvaluator);
  }

  @Produces
  @ApplicationScoped
  ExchangeSerializer exchangeSerializer(BridgeResolver bridgeResolver) {
    return new ExchangeSerializer(bridgeResolver, EngineMappers.defaultMapper());
  }

  // --- Instance<T> → List<T> / Optional<T> bridging ---

  @Produces
  @ApplicationScoped
  DataRefRegistry dataRefRegistry(Instance<DataRefResolver> resolvers) {
    return new DataRefRegistry(resolvers.stream().toList());
  }

  @Produces
  @ApplicationScoped
  BridgeResolver bridgeResolver(
      Instance<ContextBridge<?>> bridges, DataRefRegistry dataRefRegistry) {
    return new BridgeResolver(bridges.stream().toList(), dataRefRegistry);
  }

  @Produces
  @ApplicationScoped
  JudgmentNodeExecutor judgmentNodeExecutor(Instance<JudgmentScheduler> scheduler) {
    return new JudgmentNodeExecutor(
        scheduler.isResolvable() ? Optional.of(scheduler.get()) : Optional.empty());
  }

  @Produces
  @ApplicationScoped
  RuleRegistry ruleRegistry() {
    return new RuleRegistry();
  }

  @Produces
  @ApplicationScoped
  ContextHistoryBuffer contextHistoryBuffer() {
    return new ContextHistoryBuffer();
  }

  @Produces
  @ApplicationScoped
  ObservationRegistry observationRegistry() {
    return new ObservationRegistry();
  }

  @Produces
  @ApplicationScoped
  ActivityTracker activityTracker() {
    return new ActivityTracker();
  }

  @Produces
  @ApplicationScoped
  SignalRegistry signalRegistry(
      Instance<ActivityTracker> activityTrackerInstance,
      Event<PheromoneStateChangedEvent> pheromoneEvent) {
    return new SignalRegistry(
        activityTrackerInstance.isResolvable()
            ? Optional.of(activityTrackerInstance.get())
            : Optional.empty(),
        pheromoneEvent::fireAsync);
  }
}
