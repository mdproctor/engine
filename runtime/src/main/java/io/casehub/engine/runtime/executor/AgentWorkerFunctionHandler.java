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
package io.casehub.engine.runtime.executor;

import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.casehub.api.engine.ExpressionEngineRegistry;
import io.casehub.api.model.AgentWorkerFunction;
import io.casehub.api.model.WorkerContext;
import io.casehub.api.model.ai.DeferredAgentConfig;
import io.casehub.api.model.ai.WorkerAgentInvoker;
import io.casehub.api.spi.WorkerExecutionGuard;
import io.casehub.eidos.api.AgentDescriptor;
import io.casehub.eidos.api.AgentPromptContext;
import io.casehub.eidos.api.AgentQuery;
import io.casehub.eidos.api.AgentRegistry;
import io.casehub.eidos.api.AgentSelection;
import io.casehub.eidos.api.AgentSelector;
import io.casehub.eidos.api.SelectionContext;
import io.casehub.eidos.api.SystemPromptRenderer;
import io.casehub.engine.common.internal.executor.ExecutionMetadata;
import io.casehub.engine.common.internal.executor.HandlerResult;
import io.casehub.engine.common.internal.executor.WorkerFunctionHandler;
import io.casehub.worker.api.Capability;
import io.casehub.worker.api.Worker;
import io.casehub.worker.api.WorkerFunction;
import io.casehub.worker.api.WorkerResult;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.virtual.threads.VirtualThreads;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

/**
 * Handler for {@link AgentWorkerFunction}. Executes agent invocations on a virtual thread with
 * timeout, capturing protocol metadata (tokens, cost, duration) from the invocation result.
 *
 * <p>Supports three modes: eager (pre-built invoker), deferred slot-based resolution, and deferred
 * capability-based resolution via {@link AgentRegistry} and {@code AgentSelector} at execution
 * time.
 *
 * <p>Does NOT delegate to the worker executor — {@link AgentWorkerFunction} has no {@link
 * WorkerFunction.Sync} fn() to lift.
 *
 * <p>Complementary to other handlers — this is {@code @ApplicationScoped} (not
 * {@code @DefaultBean}).
 *
 * <p>Refs casehubio/engine#726, casehubio/engine#1333, casehubio/engine#1339.
 */
@ApplicationScoped
public class AgentWorkerFunctionHandler implements WorkerFunctionHandler {

  private final ExecutorService virtualThreads;
  private final AgentRegistry agentRegistry;
  private final SystemPromptRenderer systemPromptRenderer;
  private final ChatModel chatModel;
  private final AgentSelector agentSelector;
  private final ExpressionEngineRegistry expressionEngineRegistry;
  private final WorkerExecutionGuard workerExecutionGuard;
  private final MeterRegistry meterRegistry;

  @Inject
  public AgentWorkerFunctionHandler(
      @VirtualThreads ExecutorService virtualThreads,
      AgentRegistry agentRegistry,
      SystemPromptRenderer systemPromptRenderer,
      ChatModel chatModel,
      AgentSelector agentSelector,
      ExpressionEngineRegistry expressionEngineRegistry,
      WorkerExecutionGuard workerExecutionGuard,
      MeterRegistry meterRegistry) {
    this.virtualThreads = virtualThreads;
    this.agentRegistry = agentRegistry;
    this.systemPromptRenderer = systemPromptRenderer;
    this.chatModel = chatModel;
    this.agentSelector = agentSelector;
    this.expressionEngineRegistry = expressionEngineRegistry;
    this.workerExecutionGuard = workerExecutionGuard;
    this.meterRegistry = meterRegistry;
  }

  public AgentWorkerFunctionHandler(ExecutorService virtualThreads) {
    this(virtualThreads, null, null, null, null, null, null, null);
  }

  @Override
  public boolean supports(WorkerFunction<?, ?> function) {
    return function instanceof AgentWorkerFunction;
  }

  @SuppressWarnings("unchecked")
  @Override
  public HandlerResult execute(
      Worker worker,
      Capability capability,
      Object inputData,
      WorkerContext context,
      ExecutionMetadata metadata) {

    UUID caseId = context != null ? context.caseId() : null;
    if (workerExecutionGuard != null
        && caseId != null
        && workerExecutionGuard.isBlocked(worker.name(), caseId)) {
      return new HandlerResult(
          WorkerResult.failed("Agent blocked by execution guard: " + worker.name()));
    }

    Timer.Sample sample = meterRegistry != null ? Timer.start(meterRegistry) : null;
    String mode = "eager";
    try {
      AgentWorkerFunction agent = (AgentWorkerFunction) worker.function();

      if (agent.isDeferred()) {
        return switch (agent.deferredConfig()) {
          case DeferredAgentConfig.SlotConfig sc -> {
            mode = "slot";
            yield executeBySlot(sc, worker, inputData, metadata);
          }
          case DeferredAgentConfig.CapabilityConfig cc -> {
            mode = "capability";
            yield executeByCapability(cc, worker, inputData, metadata);
          }
        };
      }
      return executeWithInvoker(agent.invoker(), worker, inputData);
    } finally {
      if (sample != null) {
        sample.stop(
            Timer.builder("casehub.agent.execution")
                .tag("worker", worker.name())
                .tag("mode", mode)
                .register(meterRegistry));
      }
    }
  }

  private HandlerResult executeBySlot(
      DeferredAgentConfig.SlotConfig slotConfig,
      Worker worker,
      Object inputData,
      ExecutionMetadata metadata) {

    String tenancyId = metadata.tenancyId();
    java.util.List<io.casehub.eidos.api.AgentMatch> matches =
        agentRegistry.find(io.casehub.eidos.api.AgentQuery.bySlot(slotConfig.slot(), tenancyId));
    if (matches.isEmpty()) {
      return new HandlerResult(
          WorkerResult.failed("Agent not found for slot: " + slotConfig.slot()));
    }

    AgentDescriptor descriptor = matches.get(0).descriptor();
    SystemPromptRenderer.RenderedPrompt rendered =
        systemPromptRenderer.render(
            descriptor, AgentPromptContext.forFormat(SystemPromptRenderer.RenderFormat.MARKDOWN));

    String model = slotConfig.model();
    String userMessageTemplate = slotConfig.userMessageTemplate();
    UnaryOperator<com.fasterxml.jackson.databind.JsonNode> inputTransformer =
        slotConfig.inputProjection() != null
            ? new io.casehub.api.model.ai.JqTransformer(slotConfig.inputProjection())::apply
            : UnaryOperator.identity();
    UnaryOperator<com.fasterxml.jackson.databind.JsonNode> outputTransformer =
        slotConfig.outputProjection() != null
            ? new io.casehub.api.model.ai.JqTransformer(slotConfig.outputProjection())::apply
            : UnaryOperator.identity();

    WorkerAgentInvoker invoker =
        new WorkerAgentInvoker(
            chatModel,
            rendered.content(),
            userMessageTemplate,
            inputTransformer,
            outputTransformer,
            null,
            model,
            null);

    return executeWithInvoker(invoker, worker, inputData);
  }

  private HandlerResult executeByCapability(
      DeferredAgentConfig.CapabilityConfig config,
      Worker worker,
      Object inputData,
      ExecutionMetadata metadata) {

    String tenancyId = metadata.tenancyId();
    var matches =
        agentRegistry.find(
            AgentQuery.byCapabilityAndDomain(config.capability(), config.domain(), tenancyId));

    var selection =
        agentSelector.select(
            matches, SelectionContext.of(tenancyId, config.capability(), config.domain()));

    return switch (selection) {
      case AgentSelection.NoneQualified nq -> new HandlerResult(WorkerResult.failed(nq.reason()));
      case AgentSelection.Escalated esc ->
          new HandlerResult(WorkerResult.failed("Escalated: " + esc.reason()));
      case AgentSelection.Selected sel -> {
        AgentDescriptor descriptor = sel.agent();
        SystemPromptRenderer.RenderedPrompt rendered =
            systemPromptRenderer.render(
                descriptor,
                AgentPromptContext.forFormat(SystemPromptRenderer.RenderFormat.MARKDOWN));

        UnaryOperator<com.fasterxml.jackson.databind.JsonNode> inputTransformer =
            config.inputEvaluator() != null && expressionEngineRegistry != null
                ? node -> expressionEngineRegistry.transform(config.inputEvaluator(), node).get(0)
                : UnaryOperator.identity();
        UnaryOperator<com.fasterxml.jackson.databind.JsonNode> outputTransformer =
            config.outputEvaluator() != null && expressionEngineRegistry != null
                ? node -> expressionEngineRegistry.transform(config.outputEvaluator(), node).get(0)
                : UnaryOperator.identity();

        String effectiveModel = config.model() != null ? config.model() : descriptor.modelFamily();

        WorkerAgentInvoker invoker =
            new WorkerAgentInvoker(
                chatModel,
                rendered.content(),
                null,
                inputTransformer,
                outputTransformer,
                null,
                effectiveModel,
                null);

        yield executeWithInvoker(invoker, worker, inputData);
      }
    };
  }

  @SuppressWarnings("unchecked")
  private HandlerResult executeWithInvoker(
      WorkerAgentInvoker invoker, Worker worker, Object inputData) {
    int timeoutMs = worker.executionPolicy().timeoutMs();

    AtomicReference<ChatResponse> chatResponseRef = new AtomicReference<>();

    try {
      Future<WorkerResult<?>> future =
          virtualThreads.submit(
              () -> {
                var response = invoker.executeDetailed((Map<String, Object>) inputData);
                chatResponseRef.set(response.chatResponse());
                return response.result();
              });
      WorkerResult<?> result = future.get(timeoutMs, TimeUnit.MILLISECONDS);

      ChatResponse cr = chatResponseRef.get();
      if (cr != null && cr.tokenUsage() != null) {
        var tu = cr.tokenUsage();
        return new HandlerResult(
            result,
            Map.of(
                "inputTokens",
                tu.inputTokenCount() != null ? tu.inputTokenCount() : 0,
                "outputTokens",
                tu.outputTokenCount() != null ? tu.outputTokenCount() : 0,
                "thinkingTokens",
                0,
                "cacheReadTokens",
                0,
                "cacheWriteTokens",
                0,
                "totalCostUsd",
                0.0,
                "durationMs",
                0L,
                "backendKey",
                "",
                "instanceId",
                ""));
      }
      return new HandlerResult(result);
    } catch (TimeoutException e) {
      return new HandlerResult(WorkerResult.expired("Agent timed out after " + timeoutMs + "ms"));
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      java.util.logging.Logger.getLogger(AgentWorkerFunctionHandler.class.getName())
          .log(
              java.util.logging.Level.SEVERE,
              "Agent invocation failed for worker " + worker.name(),
              cause);
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new RuntimeException(cause);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("Agent execution interrupted", e);
    }
  }
}
