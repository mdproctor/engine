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
package io.casehub.examples.normative.shared;

import java.util.Map;

public record ExperimentMetrics(
    int totalTraceEntries,
    int distinctEventTypes,
    Map<String, Integer> outcomeDistribution,
    int typedOutcomes,
    int ambiguousOutcomes,
    boolean failureCascadeAutomatic,
    int failureCascadeSteps,
    int hardcodedAgentReferences,
    boolean capabilityBasedRouting,
    boolean goalBasedCompletion) {

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private int totalTraceEntries;
    private int distinctEventTypes;
    private Map<String, Integer> outcomeDistribution = Map.of();
    private int typedOutcomes;
    private int ambiguousOutcomes;
    private boolean failureCascadeAutomatic;
    private int failureCascadeSteps;
    private int hardcodedAgentReferences;
    private boolean capabilityBasedRouting;
    private boolean goalBasedCompletion;

    public Builder totalTraceEntries(int v) {
      totalTraceEntries = v;
      return this;
    }

    public Builder distinctEventTypes(int v) {
      distinctEventTypes = v;
      return this;
    }

    public Builder outcomeDistribution(Map<String, Integer> v) {
      outcomeDistribution = v;
      return this;
    }

    public Builder typedOutcomes(int v) {
      typedOutcomes = v;
      return this;
    }

    public Builder ambiguousOutcomes(int v) {
      ambiguousOutcomes = v;
      return this;
    }

    public Builder failureCascadeAutomatic(boolean v) {
      failureCascadeAutomatic = v;
      return this;
    }

    public Builder failureCascadeSteps(int v) {
      failureCascadeSteps = v;
      return this;
    }

    public Builder hardcodedAgentReferences(int v) {
      hardcodedAgentReferences = v;
      return this;
    }

    public Builder capabilityBasedRouting(boolean v) {
      capabilityBasedRouting = v;
      return this;
    }

    public Builder goalBasedCompletion(boolean v) {
      goalBasedCompletion = v;
      return this;
    }

    public ExperimentMetrics build() {
      return new ExperimentMetrics(
          totalTraceEntries,
          distinctEventTypes,
          outcomeDistribution,
          typedOutcomes,
          ambiguousOutcomes,
          failureCascadeAutomatic,
          failureCascadeSteps,
          hardcodedAgentReferences,
          capabilityBasedRouting,
          goalBasedCompletion);
    }
  }
}
