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
package io.casehub.engine.planning.snapshot;

import java.time.Instant;
import java.util.List;

public record ExecutionStateView(
    String executionId,
    String state,
    ExecutionModelView model,
    String result,
    List<AgentRefView> activeAgents,
    List<AgentResultView> completedAgents,
    Integer iteration,
    Instant startedAt,
    Instant completedAt) {

  public record ExecutionModelView(
      String pattern,
      String routingStrategy,
      String decompositionStrategy,
      String activationStrategy,
      String aggregationStrategy,
      String terminationStrategy,
      FailurePolicyView failurePolicy) {}

  public record FailurePolicyView(
      String routingFailureAction,
      String aggregationFailureAction,
      AgentRetryPolicyView agentRetryPolicy) {}

  public record AgentRetryPolicyView(
      int maxRetries, String backoffStrategy, Integer initialDelayMs) {}

  public record AgentRefView(String id, String type, String name) {}

  public record AgentResultView(
      AgentRefView agentRef, String status, String detail, String error, Long duration) {}
}
