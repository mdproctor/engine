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
package io.casehub.engine.annotations.runtime;

import io.casehub.api.model.Binding;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.ContextChangeTrigger;
import io.casehub.api.model.ExecutionMode;
import io.casehub.api.model.Goal;
import io.casehub.api.model.GoalBasedCompletion;
import io.casehub.api.model.GoalKind;
import io.casehub.api.model.LifecycleScope;
import io.casehub.api.model.Milestone;
import io.casehub.api.model.Participation;
import io.casehub.api.model.ScheduleTrigger;
import io.casehub.api.model.ScopeActivatedTrigger;
import io.casehub.api.model.StandardGoalKind;
import io.casehub.api.model.SubCase;
import io.casehub.api.model.SubCaseMapping;
import io.casehub.desiredstate.goal.resolver.goap.GoapAction;
import io.casehub.worker.api.Capability;
import io.casehub.worker.api.Worker;
import io.quarkus.runtime.annotations.Recorder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

@Recorder
public class CaseDefinitionRecorder {

  private static final Logger LOG = Logger.getLogger(CaseDefinitionRecorder.class);

  public java.util.function.Supplier<CaseDefinition> createCaseDefinitionSupplier(
      CaseDescriptor descriptor) {
    return () -> createCaseDefinitionInternal(descriptor);
  }

  CaseDefinition createCaseDefinitionInternal(CaseDescriptor descriptor) {
    var builder =
        CaseDefinition.builder()
            .namespace(descriptor.namespace())
            .name(descriptor.name())
            .version(descriptor.version());

    if (descriptor.title() != null && !descriptor.title().isEmpty()) {
      builder.title(descriptor.title());
    }
    if (descriptor.summary() != null && !descriptor.summary().isEmpty()) {
      builder.summary(descriptor.summary());
    }
    if (descriptor.planningStrategy() != null) {
      builder.planningStrategy(descriptor.planningStrategy());
    }

    Map<String, Capability> capabilityMap = new HashMap<>();
    List<Worker> workers = new ArrayList<>();

    for (WorkerDescriptor wd : descriptor.workers()) {
      capabilityMap.computeIfAbsent(
          wd.capabilityName(),
          name -> Capability.builder().name(name).inputSchema(".").outputSchema(".").build());

      var workerBuilder = Worker.builder().name(wd.name()).capabilityName(wd.capabilityName());
      if (wd.systemPrompt() != null) {
        try {
          var chatModelInstance =
              io.quarkus.arc.Arc.container().instance(dev.langchain4j.model.chat.ChatModel.class);
          if (chatModelInstance.isAvailable()) {
            var invoker =
                new io.casehub.api.model.ai.WorkerAgentInvoker(
                    chatModelInstance.get(),
                    wd.systemPrompt(),
                    null,
                    java.util.function.UnaryOperator.identity(),
                    java.util.function.UnaryOperator.identity(),
                    null,
                    null,
                    null);
            workerBuilder.function(new io.casehub.api.model.AgentWorkerFunction(invoker));
          } else {
            workerBuilder.noFunction();
          }
        } catch (Exception e) {
          LOG.warn(
              "AgentProvider unavailable for @SystemPrompt worker '"
                  + wd.name()
                  + "': "
                  + e.getMessage());
          workerBuilder.noFunction();
        }
      } else if (wd.params() != null
          && !wd.params().isEmpty()
          && descriptor.implClassName() != null) {
        workerBuilder.function(
            AnnotationWorkerFunction.create(
                descriptor.implClassName(),
                wd.methodName(),
                wd.params(),
                wd.returnTypeName(),
                wd.effectKey()));
      } else {
        workerBuilder.noFunction();
      }
      if (wd.description() != null && !wd.description().isEmpty()) {
        workerBuilder.description(wd.description());
      }
      workers.add(workerBuilder.build());
    }

    Map<String, WorkerDescriptor> workerByName = new HashMap<>();
    for (WorkerDescriptor wd : descriptor.workers()) {
      workerByName.put(wd.name(), wd);
    }

    List<Binding> bindings = new ArrayList<>();
    for (BindingDescriptor bd : descriptor.bindings()) {
      Capability cap = capabilityMap.get(bd.capabilityName());
      if (cap == null) continue;

      var bindingBuilder = Binding.builder().name(bd.name()).capability(cap);

      if (bd.triggerType() != null) {
        switch (bd.triggerType()) {
          case "contextChange" -> bindingBuilder.on(new ContextChangeTrigger(bd.triggerValue()));
          case "cron" -> bindingBuilder.on(ScheduleTrigger.cron(bd.triggerValue()));
          case "scopeActivated" -> bindingBuilder.on(new ScopeActivatedTrigger());
          default -> bindingBuilder.on(new ContextChangeTrigger("true"));
        }
      } else {
        bindingBuilder.on(new ContextChangeTrigger("true"));
      }

      if (bd.when() != null && !bd.when().isEmpty()) {
        bindingBuilder.when(bd.when());
      }

      if (bd.conflictStrategy() != null) {
        bindingBuilder.conflictResolverStrategy(bd.conflictStrategy());
      }
      if (bd.producedKeys() != null && !bd.producedKeys().isEmpty()) {
        bindingBuilder.producedKeys(new HashSet<>(bd.producedKeys()));
      }
      if (bd.requires() != null) {
        bindingBuilder.requires(bd.requires());
      }

      WorkerDescriptor wd = workerByName.get(bd.methodName());
      if (wd != null) {
        if (wd.scope() != null && !"BINDING".equals(wd.scope())) {
          bindingBuilder.lifecycleScope(LifecycleScope.valueOf(wd.scope()));
        }
        if (wd.participation() != null && !"PARTICIPANT".equals(wd.participation())) {
          bindingBuilder.participation(Participation.valueOf(wd.participation()));
        }
        if (wd.executionMode() != null && !"TRANSIENT".equals(wd.executionMode())) {
          bindingBuilder.executionMode(ExecutionMode.valueOf(wd.executionMode()));
        }
      }

      bindings.add(bindingBuilder.build());
    }

    if (descriptor.standaloneCapabilities() != null) {
      for (String capName : descriptor.standaloneCapabilities()) {
        capabilityMap.computeIfAbsent(
            capName, n -> Capability.builder().name(n).inputSchema(".").outputSchema(".").build());
      }
    }

    builder.capabilities(new ArrayList<>(capabilityMap.values()));
    builder.workers(workers);
    builder.bindings(bindings);

    List<Goal> goals = new ArrayList<>();
    for (GoalDescriptor gd : descriptor.goals()) {
      var goalBuilder = Goal.builder().name(gd.name()).description(gd.description());

      if (gd.condition() != null && !gd.condition().isEmpty()) {
        goalBuilder.condition(gd.condition());
      }

      String kind = gd.kind() != null ? gd.kind().toLowerCase() : "success";
      switch (kind) {
        case "success" -> goalBuilder.kind(StandardGoalKind.SUCCESS);
        case "failure" -> goalBuilder.kind(StandardGoalKind.FAILURE);
        default -> goalBuilder.kind(GoalKind.of(kind, CaseStatus.COMPLETED));
      }

      goals.add(goalBuilder.build());
    }
    builder.goals(goals);

    List<Milestone> milestones = new ArrayList<>();
    for (MilestoneDescriptor md : descriptor.milestones()) {
      var milestoneBuilder = Milestone.builder().name(md.name());
      if (md.completionCriteria() != null && !md.completionCriteria().isEmpty()) {
        milestoneBuilder.completionCriteria(md.completionCriteria());
      }
      if (md.entryCriteria() != null && !md.entryCriteria().isEmpty()) {
        milestoneBuilder.entryCriteria(md.entryCriteria());
      }
      milestones.add(milestoneBuilder.build());
    }
    builder.milestones(milestones);

    if (descriptor.goapActions() != null && !descriptor.goapActions().isEmpty()) {
      Object costInstance = null;
      Class<?> implClass = null;
      for (GoapActionDescriptor gad : descriptor.goapActions()) {
        if (gad.costMethodName() != null) {
          try {
            implClass =
                Thread.currentThread()
                    .getContextClassLoader()
                    .loadClass(descriptor.implClassName());
            costInstance = implClass.getDeclaredConstructor().newInstance();
          } catch (Exception e) {
            LOG.warn("Failed to create impl instance for @Cost: " + e.getMessage());
          }
          break;
        }
      }

      List<GoapAction> goapActions = new ArrayList<>();
      for (GoapActionDescriptor gad : descriptor.goapActions()) {
        io.casehub.desiredstate.goal.resolver.goap.CostFunction costFn = null;
        if (gad.costMethodName() != null && costInstance != null) {
          try {
            java.lang.reflect.Method costMethod =
                implClass.getMethod(
                    gad.costMethodName(),
                    io.casehub.desiredstate.goal.resolver.goap.GoapWorldState.class);
            final Object instance = costInstance;
            costFn =
                state -> {
                  try {
                    return (double) costMethod.invoke(instance, state);
                  } catch (Exception e) {
                    LOG.warn(
                        "@Cost method '"
                            + gad.costMethodName()
                            + "' failed, using static cost: "
                            + e.getMessage());
                    return gad.cost();
                  }
                };
          } catch (NoSuchMethodException e) {
            LOG.warn(
                "@Cost method '"
                    + gad.costMethodName()
                    + "' not found on impl class: "
                    + e.getMessage());
          }
        }
        goapActions.add(
            new GoapAction(
                gad.name(),
                gad.preconditions(),
                gad.effects(),
                gad.cost(),
                gad.benefit(),
                gad.softPreconditions(),
                costFn));
      }
      builder.goapActions(goapActions);
    }

    if (descriptor.goalToEffectKeys() != null) {
      for (var entry : descriptor.goalToEffectKeys().entrySet()) {
        builder.goalToEffectKey(entry.getKey(), new HashSet<>(entry.getValue()));
      }
    }

    if (descriptor.completions() != null
        && !descriptor.completions().isEmpty()
        && descriptor.implClassName() != null) {
      try {
        Class<?> implClass =
            Thread.currentThread().getContextClassLoader().loadClass(descriptor.implClassName());
        Object instance = implClass.getDeclaredConstructor().newInstance();

        var completionBuilder = GoalBasedCompletion.<GoalKind>builder();
        for (CompletionDescriptor cd : descriptor.completions()) {
          java.lang.reflect.Method method = implClass.getMethod(cd.methodName());
          io.casehub.api.model.GoalExpression expression =
              (io.casehub.api.model.GoalExpression) method.invoke(instance);

          GoalKind kind =
              switch (cd.kind().toLowerCase()) {
                case "success" -> StandardGoalKind.SUCCESS;
                case "failure" -> StandardGoalKind.FAILURE;
                default -> GoalKind.of(cd.kind().toLowerCase(), CaseStatus.COMPLETED);
              };
          completionBuilder.goal(kind, expression);
        }
        builder.completion(completionBuilder.build());
      } catch (Exception e) {
        LOG.warn("Failed to wire @Completion: " + e.getMessage());
      }
    }

    if (descriptor.customizers() != null) {
      for (CustomizerDescriptor cd : descriptor.customizers()) {
        if (cd.targetBinding() == null) {
          try {
            ClassLoader cl = Thread.currentThread().getContextClassLoader();
            Class<?> iface = cl.loadClass(cd.interfaceName());
            Class<?>[] paramClasses =
                cd.parameterTypes().stream()
                    .map(
                        t -> {
                          try {
                            return cl.loadClass(t);
                          } catch (ClassNotFoundException e) {
                            throw new RuntimeException(e);
                          }
                        })
                    .toArray(Class<?>[]::new);
            java.lang.reflect.Method customizer = iface.getMethod(cd.methodName(), paramClasses);
            Object[] args = new Object[paramClasses.length];
            for (int i = 0; i < paramClasses.length; i++) {
              if (CaseDefinition.Builder.class.isAssignableFrom(paramClasses[i])) {
                args[i] = builder;
              } else {
                args[i] = io.quarkus.arc.Arc.container().select(paramClasses[i]).get();
              }
            }
            customizer.invoke(null, args);
          } catch (Exception e) {
            LOG.warnf(e, "Failed to apply @Customize method '%s'", cd.methodName());
          }
        }
      }
    }

    if (descriptor.compounds() != null) {
      List<io.casehub.api.model.CompoundDeclaration> compoundDecls = new ArrayList<>();
      for (CompoundDescriptor cd : descriptor.compounds()) {
        Map<String, Participation> scopedBindings = new LinkedHashMap<>();
        for (String workerName : cd.workers()) {
          Participation p = Participation.valueOf(cd.participation());
          scopedBindings.put(workerName, p);
        }
        compoundDecls.add(
            io.casehub.api.model.CompoundDeclaration.builder(cd.name())
                .completionSemantics(cd.completionSemantics())
                .dispatchMode(cd.dispatchMode())
                .scopedBindings(scopedBindings)
                .repeatable(cd.repeatable())
                .planningStrategy(cd.planningStrategy())
                .build());
      }
      builder.compounds(compoundDecls);
    }

    if (descriptor.subCases() != null) {
      for (SubCaseDescriptor sd : descriptor.subCases()) {
        SubCase.Builder scBuilder =
            SubCase.builder()
                .namespace(sd.namespace())
                .name(sd.name())
                .inputMapping(SubCaseMapping.of(sd.inputMapping()))
                .outputMapping(SubCaseMapping.of(sd.outputMapping()))
                .maxRecursionDepth(sd.maxRecursionDepth());
        if (sd.version() != null) scBuilder.version(sd.version());
        SubCase subCase = scBuilder.build();

        var bindingBuilder = Binding.builder().name(sd.methodName()).subCase(subCase);
        switch (sd.triggerType()) {
          case "contextChange" -> bindingBuilder.on(new ContextChangeTrigger(sd.triggerValue()));
          case "cron" -> bindingBuilder.on(ScheduleTrigger.cron(sd.triggerValue()));
          case "scopeActivated" -> bindingBuilder.on(new ScopeActivatedTrigger());
          default -> bindingBuilder.on(new ContextChangeTrigger("true"));
        }
        if (sd.when() != null) bindingBuilder.when(sd.when());
        builder.binding(bindingBuilder.build());
      }
    }

    if (descriptor.judgments() != null) {
      for (JudgmentDescriptor jd : descriptor.judgments()) {
        io.casehub.api.model.JudgmentTarget.Builder jtb =
            io.casehub.api.model.JudgmentTarget.builder();
        if (jd.title() != null) jtb.title(jd.title());
        if (!jd.outcomes().isEmpty()) jtb.outcomes(new HashSet<>(jd.outcomes()));

        var bindingBuilder = Binding.builder().name(jd.methodName()).judgment(jtb.build());
        switch (jd.triggerType()) {
          case "contextChange" -> bindingBuilder.on(new ContextChangeTrigger(jd.triggerValue()));
          case "cron" -> bindingBuilder.on(ScheduleTrigger.cron(jd.triggerValue()));
          case "scopeActivated" -> bindingBuilder.on(new ScopeActivatedTrigger());
          default -> bindingBuilder.on(new ContextChangeTrigger("true"));
        }
        if (jd.when() != null) bindingBuilder.when(jd.when());
        builder.binding(bindingBuilder.build());
      }
    }

    if (descriptor.cbr() != null) {
      CbrDescriptor cbr = descriptor.cbr();
      io.casehub.api.model.cbr.CbrConfig.Builder cbrBuilder =
          io.casehub.api.model.cbr.CbrConfig.builder();
      cbr.features().forEach(cbrBuilder::feature);
      cbr.weights().forEach(cbrBuilder::weight);
      cbrBuilder
          .topK(cbr.topK())
          .minSimilarity(cbr.minSimilarity())
          .vectorWeight(cbr.vectorWeight())
          .crossType(cbr.crossType());
      if (!cbr.domain().isEmpty()) cbrBuilder.domain(cbr.domain());
      if (!cbr.caseType().isEmpty()) cbrBuilder.caseType(cbr.caseType());
      if (!cbr.cbrType().isEmpty()) cbrBuilder.cbrType(cbr.cbrType());
      if (!cbr.problemDescription().isEmpty())
        cbrBuilder.problemDescription(cbr.problemDescription());
      if (!cbr.timing().isEmpty())
        cbrBuilder.timing(
            io.casehub.api.model.cbr.CbrConfig.CbrRetrievalTiming.valueOf(
                cbr.timing().toUpperCase().replace("-", "_")));
      if (cbr.temporalDecayHalfLifeDays() > 0)
        cbrBuilder.temporalDecayHalfLifeDays(cbr.temporalDecayHalfLifeDays());
      if (cbr.minCostSamples() > 0) cbrBuilder.minCostSamples(cbr.minCostSamples());
      builder.cbrConfig(cbrBuilder.build());
    }

    return builder.build();
  }
}
