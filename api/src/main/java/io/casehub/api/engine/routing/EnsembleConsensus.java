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
package io.casehub.api.engine.routing;

import io.casehub.api.spi.routing.ConsensusScope;

import java.util.List;
import java.util.Objects;

public record EnsembleConsensus(
    ConsensusScope scope,
    List<StepConsensusEntry> stepAnalysis,
    double ensembleConfidence,
    int inputCount,
    List<String> sourceCaseIds) {

  public EnsembleConsensus {
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(stepAnalysis);
    stepAnalysis = List.copyOf(stepAnalysis);
    Objects.requireNonNull(sourceCaseIds);
    sourceCaseIds = List.copyOf(sourceCaseIds);
    if (ensembleConfidence < 0.0 || ensembleConfidence > 1.0) {
      throw new IllegalArgumentException("ensembleConfidence must be in [0, 1]");
    }
    if (inputCount < 0) {
      throw new IllegalArgumentException("inputCount must be >= 0");
    }
  }
}
