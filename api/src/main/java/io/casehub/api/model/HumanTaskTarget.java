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
package io.casehub.api.model;

import io.casehub.api.engine.routing.JqCandidateSetStrategy;
import io.casehub.api.model.evaluator.JQExpressionEvaluator;
import io.casehub.api.spi.routing.CandidateSetSpec;
import io.casehub.api.spi.routing.CandidateSetStrategy;
import io.casehub.api.spi.routing.StaticSetStrategy;
import io.casehub.platform.api.expression.ExpressionEvaluator;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Binding target that routes to a human task in casehub-work.
 *
 * <p>Two entry points:
 *
 * <ul>
 *   <li>{@link #template(String)} — references a reusable {@code WorkItemTemplate} by ID
 *   <li>{@link #inline()} — self-contained one-off task definition
 * </ul>
 *
 * <p>Both modes support {@code inputMapping} (context → task payload) and {@code outputMapping}
 * (task resolution → context update). Mapping strings are treated as JQ expressions.
 *
 * @deprecated Use {@link JudgmentTarget} instead.
 */
@Deprecated(forRemoval = true)
public final class HumanTaskTarget implements BindingTarget {

  private final String templateRef;
  private final String title;
  private final ExpressionEvaluator titleExpression;
  private final CandidateSetSpec candidateGroups;
  private final CandidateSetSpec candidateUsers;
  private final Duration expiresIn;
  private final ExpressionEvaluator expiresInExpression;
  private final Integer claimDeadlineHours;
  private final ExpressionEvaluator expiresAtExpression;
  private final String priority;
  private final ExpressionEvaluator inputMapping;
  private final ExpressionEvaluator outputMapping;
  private final String scope;
  private final ExpressionEvaluator scopeExpression;
  private final Set<String> outcomes;
  private final Class<?> payloadType;
  private final Class<?> resolutionType;

  private HumanTaskTarget(Builder builder) {
    this.templateRef = builder.templateRef;
    this.title = builder.title;
    this.titleExpression = builder.titleExpression;
    this.candidateGroups = builder.candidateGroups;
    this.candidateUsers = builder.candidateUsers;
    this.expiresIn = builder.expiresIn;
    this.expiresInExpression = builder.expiresInExpression;
    this.claimDeadlineHours = builder.claimDeadlineHours;
    this.expiresAtExpression = builder.expiresAtExpression;
    this.priority = builder.priority;
    this.inputMapping = builder.inputMapping;
    this.outputMapping = builder.outputMapping;
    this.scope = builder.scope;
    this.scopeExpression = builder.scopeExpression;
    this.outcomes = builder.outcomes;
    this.payloadType = builder.payloadType;
    this.resolutionType = builder.resolutionType;
  }

  /**
   * Entry point for template mode — references a {@code WorkItemTemplate} in casehub-work by ref
   * (UUID or name, resolved by {@code HumanTaskScheduleHandler}).
   */
  public static Builder template(String templateRef) {
    Objects.requireNonNull(templateRef, "templateRef must not be null");
    if (templateRef.isBlank()) throw new IllegalArgumentException("templateRef must not be blank");
    return new Builder(templateRef);
  }

  /** Entry point for inline mode — task is fully self-contained, no template lookup required. */
  public static Builder inline() {
    return new Builder(null);
  }

  public boolean isTemplateMode() {
    return templateRef != null;
  }

  public String templateRef() {
    return templateRef;
  }

  public String title() {
    return title;
  }

  public ExpressionEvaluator titleExpression() {
    return titleExpression;
  }

  public CandidateSetSpec candidateGroups() {
    return candidateGroups;
  }

  public CandidateSetSpec candidateUsers() {
    return candidateUsers;
  }

  public Duration expiresIn() {
    return expiresIn;
  }

  public ExpressionEvaluator expiresInExpression() {
    return expiresInExpression;
  }

  /** Business hours allowed to claim this WorkItem before escalation. Null means unset. */
  public Integer claimDeadlineHours() {
    return claimDeadlineHours;
  }

  /**
   * JQ expression evaluated against case context WORKING layer to produce an absolute deadline
   * Instant.
   */
  public ExpressionEvaluator expiresAtExpression() {
    return expiresAtExpression;
  }

  public String priority() {
    return priority;
  }

  public ExpressionEvaluator inputMapping() {
    return inputMapping;
  }

  public ExpressionEvaluator outputMapping() {
    return outputMapping;
  }

  /**
   * Hierarchical scope path for SLA preference resolution (e.g. {@code
   * "casehubio/devtown/pr-review"}). Null means unscoped; the work expiry service falls back to
   * root scope.
   */
  public String scope() {
    return scope;
  }

  public ExpressionEvaluator scopeExpression() {
    return scopeExpression;
  }

  public Set<String> outcomes() {
    return outcomes;
  }

  public Class<?> payloadType() {
    return payloadType;
  }

  public Class<?> resolutionType() {
    return resolutionType;
  }

  public static final class Builder {

    private final String templateRef;
    private String title;
    private ExpressionEvaluator titleExpression;
    private CandidateSetSpec candidateGroups;
    private CandidateSetSpec candidateUsers;
    private Duration expiresIn;
    private ExpressionEvaluator expiresInExpression;
    private Integer claimDeadlineHours;
    private ExpressionEvaluator expiresAtExpression;
    private String priority;
    private ExpressionEvaluator inputMapping;
    private ExpressionEvaluator outputMapping;
    private String scope;
    private ExpressionEvaluator scopeExpression;
    private Set<String> outcomes;
    private Class<?> payloadType;
    private Class<?> resolutionType;

    private Builder(String templateRef) {
      this.templateRef = templateRef;
    }

    public Builder title(String title) {
      this.title = title;
      return this;
    }

    public Builder titleExpression(String jqExpression) {
      this.titleExpression = new JQExpressionEvaluator(jqExpression);
      return this;
    }

    public Builder titleExpression(ExpressionEvaluator evaluator) {
      this.titleExpression = evaluator;
      return this;
    }

    public Builder candidateGroups(Set<String> candidateGroups) {
      this.candidateGroups = new CandidateSetSpec.Inline(StaticSetStrategy.of(candidateGroups));
      return this;
    }

    public Builder candidateGroups(CandidateSetStrategy strategy) {
      this.candidateGroups = new CandidateSetSpec.Inline(strategy);
      return this;
    }

    public Builder candidateGroups(CandidateSetSpec spec) {
      this.candidateGroups = spec;
      return this;
    }

    public Builder candidateGroups(String strategyId) {
      this.candidateGroups = new CandidateSetSpec.Named(strategyId, Map.of());
      return this;
    }

    public Builder candidateGroups(String strategyId, Map<String, Object> config) {
      this.candidateGroups = new CandidateSetSpec.Named(strategyId, config);
      return this;
    }

    /**
     * Convenience method for backward compatibility — wraps the JQ expression string in a {@link
     * CandidateSetSpec.Inline} with a {@link JQExpressionEvaluator}. Use the {@link
     * #candidateGroups(CandidateSetStrategy)} overload for non-JQ expressions.
     */
    public Builder candidateGroupsExpression(String jqExpression) {
      this.candidateGroups =
          new CandidateSetSpec.Inline(
              new JqCandidateSetStrategy(jqExpression));
      return this;
    }

    public Builder candidateUsers(Set<String> candidateUsers) {
      this.candidateUsers = new CandidateSetSpec.Inline(StaticSetStrategy.of(candidateUsers));
      return this;
    }

    public Builder candidateUsers(CandidateSetStrategy strategy) {
      this.candidateUsers = new CandidateSetSpec.Inline(strategy);
      return this;
    }

    public Builder candidateUsers(CandidateSetSpec spec) {
      this.candidateUsers = spec;
      return this;
    }

    public Builder candidateUsers(String strategyId) {
      this.candidateUsers = new CandidateSetSpec.Named(strategyId, Map.of());
      return this;
    }

    public Builder candidateUsers(String strategyId, Map<String, Object> config) {
      this.candidateUsers = new CandidateSetSpec.Named(strategyId, config);
      return this;
    }

    /**
     * Convenience method for backward compatibility — wraps the JQ expression string in a {@link
     * CandidateSetSpec.Inline} with a {@link JQExpressionEvaluator}. Use the {@link
     * #candidateUsers(CandidateSetStrategy)} overload for non-JQ expressions.
     */
    public Builder candidateUsersExpression(String jqExpression) {
      this.candidateUsers =
          new CandidateSetSpec.Inline(
              new JqCandidateSetStrategy(jqExpression));
      return this;
    }

    public Builder expiresIn(Duration expiresIn) {
      this.expiresIn = expiresIn;
      return this;
    }

    public Builder expiresInExpression(String jqExpression) {
      this.expiresInExpression = new JQExpressionEvaluator(jqExpression);
      return this;
    }

    public Builder expiresInExpression(ExpressionEvaluator evaluator) {
      this.expiresInExpression = evaluator;
      return this;
    }

    public Builder claimDeadlineHours(Integer hours) {
      this.claimDeadlineHours = hours;
      return this;
    }

    /** Absolute deadline from case context — string overload creates JQExpressionEvaluator. */
    public Builder expiresAtExpression(String expression) {
      this.expiresAtExpression = new JQExpressionEvaluator(expression);
      return this;
    }

    public Builder expiresAtExpression(ExpressionEvaluator evaluator) {
      this.expiresAtExpression = evaluator;
      return this;
    }

    public Builder priority(String priority) {
      this.priority = priority;
      return this;
    }

    public Builder inputMapping(String jqExpression) {
      this.inputMapping = new JQExpressionEvaluator(jqExpression);
      return this;
    }

    public Builder inputMapping(ExpressionEvaluator evaluator) {
      this.inputMapping = evaluator;
      return this;
    }

    public Builder outputMapping(String jqExpression) {
      this.outputMapping = new JQExpressionEvaluator(jqExpression);
      return this;
    }

    public Builder outputMapping(ExpressionEvaluator evaluator) {
      this.outputMapping = evaluator;
      return this;
    }

    public Builder scope(String scope) {
      this.scope = scope;
      return this;
    }

    public Builder scopeExpression(String jqExpression) {
      this.scopeExpression = new JQExpressionEvaluator(jqExpression);
      return this;
    }

    public Builder scopeExpression(ExpressionEvaluator evaluator) {
      this.scopeExpression = evaluator;
      return this;
    }

    public Builder outcomes(Set<String> outcomes) {
      this.outcomes = outcomes;
      return this;
    }

    public Builder payloadType(Class<?> payloadType) {
      this.payloadType = payloadType;
      return this;
    }

    public Builder resolutionType(Class<?> resolutionType) {
      this.resolutionType = resolutionType;
      return this;
    }

    public HumanTaskTarget build() {
      if (templateRef == null && (title == null || title.isBlank()) && titleExpression == null) {
        throw new IllegalStateException(
            "Inline HumanTaskTarget requires a non-blank title or a titleExpression");
      }
      if (expiresIn != null && expiresInExpression != null) {
        throw new IllegalStateException(
            "cannot specify both expiresIn and expiresInExpression"
                + " — use static duration or dynamic expression, not both");
      }
      return new HumanTaskTarget(this);
    }
  }
}
