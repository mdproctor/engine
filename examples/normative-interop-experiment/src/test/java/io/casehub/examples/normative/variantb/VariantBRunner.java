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

import io.casehub.api.model.ai.ChatModelProvider;
import io.casehub.examples.normative.shared.IncidentTools;
import io.casehub.examples.normative.shared.TimingSimulator;

public class VariantBRunner {

  private final IncidentTools tools;
  private final TimingSimulator timing;
  private final ChatModelProvider modelProvider;

  public VariantBRunner(
      IncidentTools tools, TimingSimulator timing, ChatModelProvider modelProvider) {
    this.tools = tools;
    this.timing = timing;
    this.modelProvider = modelProvider;
  }

  public VariantBResult execute() {
    var caseHub = new IncidentCaseHub();
    caseHub.configure(modelProvider, tools);

    var definition = caseHub.getDefinition();

    // Full integration requires @QuarkusTest with CaseHubRuntime.
    // This runner prepares the definition and tools; the actual
    // case execution happens in NormativeInteropDemoTest which
    // runs as a @QuarkusTest with the full engine stack.

    return new VariantBResult(definition, timing);
  }

  public record VariantBResult(
      io.casehub.api.model.CaseDefinition definition, TimingSimulator timing) {}
}
