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
package io.casehub.api.spi.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.util.List;
import java.util.Map;
import java.util.Set;

import io.casehub.api.engine.routing.ExperiencePlanStep;
import org.junit.jupiter.api.Test;

class ExperienceAnalyserTest {

  @Test
  void emptyExperiences_returnsEmptyMap() {
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  @Test
  void noMatchingCapability_returnsEmptyMap() {
    var exp = experience(0.8, step("agent-a", "style-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  @Test
  void noMatchingWorker_returnsEmptyMap() {
    var exp = experience(0.8, step("agent-b", "security-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  @Test
  void singleSuccessStep_returnsFullScore() {
    var exp = experience(0.9, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", 1.0);
  }

  @Test
  void singleFailureStep_returnsZeroScore() {
    var exp = experience(0.9, step("agent-a", "security-review", RoutingOutcome.FAILURE));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", -1.0);
  }

  @Test
  void multipleExperiences_weightedAverage() {
    var exp1 = experience(0.9, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    var exp2 = experience(0.3, step("agent-a", "security-review", RoutingOutcome.FAILURE));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp1, exp2),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result.get("agent-a")).isCloseTo(0.5, within(0.001));
  }

  @Test
  void outcomeNotInWeightsMap_treatedAsZeroWeight() {
    var exp = experience(0.8, step("agent-a", "security-review", RoutingOutcome.CANCELLED));
    var customWeights = Map.of(RoutingOutcome.SUCCESS, 1.0, RoutingOutcome.FAILURE, 0.0);
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp), Set.of("agent-a"), "security-review", customWeights);
    assertThat(result).containsEntry("agent-a", 0.0);
  }

  @Test
  void zeroSimilarity_experienceSkipped() {
    var exp = experience(0.0, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  @Test
  void negativeSimilarity_experienceSkipped() {
    var exp = experience(-0.5, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  @Test
  void multipleWorkers_independentScores() {
    var exp =
        experience(
            0.8,
            step("agent-a", "security-review", RoutingOutcome.SUCCESS),
            step("agent-b", "security-review", RoutingOutcome.FAILURE));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a", "agent-b"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", 1.0);
    assertThat(result).containsEntry("agent-b", -1.0);
  }

  @Test
  void customOutcomeWeights_appliedCorrectly() {
    var customWeights =
        Map.of(
            RoutingOutcome.SUCCESS, 0.5,
            RoutingOutcome.FAILURE, 0.0,
            RoutingOutcome.GATE_REJECTED, 0.0,
            RoutingOutcome.GATE_EXPIRED, 0.0);
    var exp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp), Set.of("agent-a"), "security-review", customWeights);
    assertThat(result).containsEntry("agent-a", 0.5);
  }

  @Test
  void gateExpired_partialWeight() {
    var exp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.GATE_EXPIRED));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", -0.25);
  }

  @Test
  void gateRejected_weakWeight() {
    var exp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.GATE_REJECTED));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", -0.5);
  }

  @Test
  void declined_negativeWeight() {
    var exp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result.get("agent-a")).isCloseTo(-0.5, within(0.001));
  }

  @Test
  void cancelled_zeroWeight() {
    var exp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.CANCELLED));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", 0.0);
  }

  @Test
  void obsolete_zeroWeight() {
    var exp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.OBSOLETE));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", 0.0);
  }

  @Test
  void nullWorkerName_stepSkipped() {
    var nullWorkerStep =
        new ExperiencePlanStep(
            "binding", "security-review", null, RoutingOutcome.SUCCESS, 0, Map.of());
    var exp = experience(0.8, nullWorkerStep);
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  private static RetrievedExperience experience(double similarity, ExperiencePlanStep... steps) {
    return new RetrievedExperience(
        "problem", "solution", "COMPLETED", 1.0, similarity, Map.of(), List.of(steps), Map.of());
  }

  @Test
  void addedSteps_excludedFromStatistics() {
    var addedStep =
        new ExperiencePlanStep(
            "binding-agent-a",
            "security-review",
            "agent-a",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "ADDED",
            "adapter recommendation");
    var retainedStep =
        new ExperiencePlanStep(
            "binding-agent-b",
            "security-review",
            "agent-b",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "RETAINED",
            null);
    var exp =
        new RetrievedExperience(
            "problem",
            "solution",
            "COMPLETED",
            1.0,
            0.8,
            Map.of(),
            List.of(addedStep, retainedStep),
            Map.of());
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a", "agent-b"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).doesNotContainKey("agent-a");
    assertThat(result).containsEntry("agent-b", 1.0);
  }

  @Test
  void nonAddedAdaptationSteps_includedInStatistics() {
    var boostedStep =
        new ExperiencePlanStep(
            "binding-agent-a",
            "security-review",
            "agent-a",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "BOOSTED",
            "high relevance");
    var exp =
        new RetrievedExperience(
            "problem", "solution", "COMPLETED", 1.0, 0.8, Map.of(), List.of(boostedStep), Map.of());
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", 1.0);
  }

  @Test
  void nullAdaptationAction_includedInStatistics() {
    var unadaptedStep = step("agent-a", "security-review", RoutingOutcome.SUCCESS);
    var exp = experience(0.8, unadaptedStep);
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("agent-a", 1.0);
  }

  @Test
  void substitutedSteps_excludedFromStatistics() {
    var substitutedStep =
        new ExperiencePlanStep(
            "binding-agent-a",
            "security-review",
            "agent-a",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "SUBSTITUTED",
            "replaced original-worker due to availability");
    var retainedStep =
        new ExperiencePlanStep(
            "binding-agent-b",
            "security-review",
            "agent-b",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "RETAINED",
            null);
    var exp =
        new RetrievedExperience(
            "problem",
            "solution",
            "COMPLETED",
            1.0,
            0.8,
            Map.of(),
            List.of(substitutedStep, retainedStep),
            Map.of());
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a", "agent-b"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).doesNotContainKey("agent-a");
    assertThat(result).containsEntry("agent-b", 1.0);
  }

  @Test
  void substitutedAndAdded_bothExcluded() {
    var substitutedStep =
        new ExperiencePlanStep(
            "binding-agent-a",
            "security-review",
            "agent-a",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "SUBSTITUTED",
            "replaced original-worker");
    var addedStep =
        new ExperiencePlanStep(
            "binding-agent-b",
            "security-review",
            "agent-b",
            RoutingOutcome.SUCCESS,
            0,
            Map.of(),
            "ADDED",
            "adapter recommendation");
    var boostedStep =
        new ExperiencePlanStep(
            "binding-agent-c",
            "security-review",
            "agent-c",
            RoutingOutcome.FAILURE,
            0,
            Map.of(),
            "BOOSTED",
            "high relevance");
    var exp =
        new RetrievedExperience(
            "problem",
            "solution",
            "COMPLETED",
            1.0,
            0.8,
            Map.of(),
            List.of(substitutedStep, addedStep, boostedStep),
            Map.of());
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("agent-a", "agent-b", "agent-c"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).doesNotContainKey("agent-a");
    assertThat(result).doesNotContainKey("agent-b");
    assertThat(result).containsEntry("agent-c", -1.0);
  }

  @Test
  void predicateOverload_matchesByBindingName() {
    var step =
        new ExperiencePlanStep(
            "review-binding", null, "reviewer-a", RoutingOutcome.SUCCESS, 0, Map.of());
    var exp =
        new RetrievedExperience(
            "problem", "solution", "COMPLETED", 1.0, 0.8, Map.of(), List.of(step), Map.of());
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("reviewer-a"),
            s -> "review-binding".equals(s.bindingName()),
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).containsEntry("reviewer-a", 1.0);
  }

  @Test
  void predicateOverload_nullCapabilityName_noMatchOnCapabilityString() {
    var step =
        new ExperiencePlanStep(
            "review-binding", null, "reviewer-a", RoutingOutcome.SUCCESS, 0, Map.of());
    var exp =
        new RetrievedExperience(
            "problem", "solution", "COMPLETED", 1.0, 0.8, Map.of(), List.of(step), Map.of());
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(exp),
            Set.of("reviewer-a"),
            "review-binding",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result).isEmpty();
  }

  @Test
  void declinedOutcomeContributesToEvidenceMass() {
    var successExp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    var declinedExp = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(successExp, declinedExp),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result.get("agent-a")).isCloseTo(0.25, within(0.001));
  }

  @Test
  void frequentDeclinesProduceLowScore() {
    var declined1 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined2 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined3 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined4 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined5 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined6 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined7 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined8 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var declined9 = experience(1.0, step("agent-a", "security-review", RoutingOutcome.DECLINED));
    var success = experience(1.0, step("agent-a", "security-review", RoutingOutcome.SUCCESS));
    Map<String, Double> result =
        ExperienceAnalyser.workerSuccessRates(
            List.of(
                declined1, declined2, declined3, declined4, declined5, declined6, declined7,
                declined8, declined9, success),
            Set.of("agent-a"),
            "security-review",
            ExperienceAnalyser.DEFAULT_OUTCOME_WEIGHTS);
    assertThat(result.get("agent-a")).isCloseTo(-0.35, within(0.001));
  }

  private static ExperiencePlanStep step(String worker, String capability, RoutingOutcome outcome) {
    return new ExperiencePlanStep("binding-" + worker, capability, worker, outcome, 0, Map.of());
  }

  @Test
  void actionFailureRates_computesRawRatios() {
    var exp1 =
        experience(
            1.0,
            step("agent-a", "cap-a", RoutingOutcome.SUCCESS),
            step("agent-b", "cap-a", RoutingOutcome.SUCCESS),
            step("agent-c", "cap-a", RoutingOutcome.FAILURE));
    var exp2 =
        experience(
            1.0,
            step("agent-d", "cap-b", RoutingOutcome.FAILURE),
            step("agent-e", "cap-b", RoutingOutcome.FAILURE));

    Map<String, Double> rates =
        ExperienceAnalyser.actionFailureRates(List.of(exp1, exp2), Set.of("cap-a", "cap-b"), 2);

    assertThat(rates.get("cap-a")).isCloseTo(0.333, within(0.01));
    assertThat(rates.get("cap-b")).isCloseTo(1.0, within(0.01));
  }

  @Test
  void actionFailureRates_belowMinSamples_excluded() {
    var exp = experience(1.0, step("agent-a", "cap-a", RoutingOutcome.FAILURE));

    Map<String, Double> rates =
        ExperienceAnalyser.actionFailureRates(List.of(exp), Set.of("cap-a"), 5);

    assertThat(rates).doesNotContainKey("cap-a");
  }

  @Test
  void actionFailureRates_addedStepsExcluded() {
    var addedStep =
        new ExperiencePlanStep(
            "binding-a",
            "cap-a",
            "agent-a",
            RoutingOutcome.FAILURE,
            0,
            Map.of(),
            "ADDED",
            "adapter");
    var normalStep = step("agent-b", "cap-a", RoutingOutcome.SUCCESS);
    var exp = experience(1.0, addedStep, normalStep);

    Map<String, Double> rates =
        ExperienceAnalyser.actionFailureRates(List.of(exp), Set.of("cap-a"), 1);

    assertThat(rates.get("cap-a")).isCloseTo(0.0, within(0.01));
  }

  @Test
  void actionFailureRates_emptyExperiences_returnsEmpty() {
    Map<String, Double> rates =
        ExperienceAnalyser.actionFailureRates(List.of(), Set.of("cap-a"), 1);
    assertThat(rates).isEmpty();
  }

  @Test
  void outcomeConsistency_majority_outcome() {
    var experiences =
        List.of(
            experienceWithOutcome("SUCCESS"),
            experienceWithOutcome("SUCCESS"),
            experienceWithOutcome("FAILURE"));
    assertThat(ExperienceAnalyser.outcomeConsistency(experiences))
        .isCloseTo(2.0 / 3.0, within(0.001));
  }

  @Test
  void outcomeConsistency_all_same() {
    var experiences = List.of(experienceWithOutcome("SUCCESS"), experienceWithOutcome("SUCCESS"));
    assertThat(ExperienceAnalyser.outcomeConsistency(experiences)).isCloseTo(1.0, within(0.001));
  }

  @Test
  void outcomeConsistency_all_null_outcomes() {
    var experiences = List.of(experienceWithOutcome(null), experienceWithOutcome(null));
    assertThat(ExperienceAnalyser.outcomeConsistency(experiences)).isCloseTo(0.0, within(0.001));
  }

  @Test
  void outcomeConsistency_empty_list() {
    assertThat(ExperienceAnalyser.outcomeConsistency(List.of())).isCloseTo(0.0, within(0.001));
  }

  private static RetrievedExperience experienceWithOutcome(String outcome) {
    return new RetrievedExperience(
        "problem", "solution", outcome, 1.0, 0.8, Map.of(), List.of(), Map.of());
  }
}
