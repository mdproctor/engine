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
package io.casehub.engine.runtime.engine.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.context.MutableCaseContext;
import io.casehub.api.model.Binding;
import io.casehub.api.model.CapabilityTarget;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.OutcomeAction;
import io.casehub.api.model.OutcomePolicy;
import io.casehub.api.model.WorkResult;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.api.spi.ActionRiskClassifier;
import io.casehub.api.spi.RiskDecision;
import io.casehub.api.spi.WorkerStatusListener;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.api.spi.routing.AgentRoutingContext;
import io.casehub.api.spi.routing.CandidateSetContext;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.event.CaseMutation;
import io.casehub.engine.common.internal.event.CaseStatusChanged;
import io.casehub.engine.common.internal.event.OutcomeDisposition;
import io.casehub.engine.common.internal.event.WorkerOutcomeResolvedEvent;
import io.casehub.engine.common.internal.event.WorkflowExecutionCompleted;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.PendingActionGate;
import io.casehub.engine.common.internal.utils.EngineMappers;
import io.casehub.engine.common.spi.ActionGateScheduleRequest;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.CaseMutationSubmitter;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.engine.common.spi.event.WorkerDecisionEvent;
import io.casehub.engine.planning.monitoring.ViolationRecord;
import io.casehub.engine.runtime.acl.WorkerGrantOrchestrator;
import io.casehub.engine.runtime.context.EpisodicLayerUpdater;
import io.casehub.engine.runtime.engine.QuiescenceTracker;
import io.casehub.engine.runtime.engine.SignalSettlementTracker;
import io.casehub.engine.runtime.memory.AgentExperienceRecorder;
import io.casehub.engine.runtime.routing.AgentGoalCompletionMarker;
import io.casehub.engine.runtime.routing.BehavioralComplianceRecorder;
import io.casehub.engine.runtime.routing.GoalOutcomeRecorder;
import io.casehub.engine.runtime.routing.GoalRevisionEvaluator;
import io.casehub.engine.runtime.routing.PersonalitySignalRecorder;
import io.casehub.engine.runtime.routing.SelectionContextStore;
import io.casehub.engine.runtime.work.CaseResumptionService;
import io.casehub.ledger.api.spi.LedgerTraceIdProvider;
import io.casehub.worker.api.PlannedAction;
import io.casehub.worker.api.Worker;
import io.casehub.worker.api.WorkerOutcome;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import org.jboss.logging.Logger;

public class WorkflowExecutionCompletedHandler {

  private static final ObjectMapper OBJECT_MAPPER = EngineMappers.defaultMapper();
  private static final com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>> MAP_TYPE =
      new com.fasterxml.jackson.core.type.TypeReference<>() {};

  private static final Logger LOG = Logger.getLogger(WorkflowExecutionCompletedHandler.class);

  private final EventDispatcher eventDispatcher;
  private final Consumer<CaseLifecycleEvent> lifecycleEventConsumer;
  private final Consumer<WorkerDecisionEvent> workerDecisionEventConsumer;
  private final EventLogRepository eventLogRepository;
  private final CaseDefinitionRegistry caseDefinitionRegistry;
  private final CaseResumptionService caseResumptionService;
  private final WorkerStatusListener workerStatusListener;
  private final LedgerTraceIdProvider traceIdProvider;
  private final ActionRiskClassifier actionRiskClassifier;
  private final CaseInstanceRepository caseInstanceRepository;
  private final SignalSettlementTracker settlementTracker;
  private final QuiescenceTracker quiescenceTracker;
  private final PersonalitySignalRecorder personalitySignalRecorder;
  private final GoalOutcomeRecorder goalOutcomeRecorder;
  private final BehavioralComplianceRecorder behavioralComplianceRecorder;
  private final AgentGoalCompletionMarker agentGoalCompletionMarker;
  private final AgentExperienceRecorder agentExperienceRecorder;
  private final GoalRevisionEvaluator goalRevisionEvaluator;
  private final WorkerGrantOrchestrator workerGrantOrchestrator;
  private final ContextOutputApplier contextOutputApplier;
  private final io.casehub.platform.api.routing.StrategyResolver strategyResolver;
  private final io.casehub.engine.common.spi.recovery.RecoveryCoordinator recoveryCoordinator;
  private final io.casehub.api.spi.FailureClassifier failureClassifier;
  private final ExpectationValidator expectationValidator;
  private final io.casehub.engine.runtime.worker.FailureCritiqueService failureCritiqueService;
  private final SelectionContextStore selectionContextStore;
  private final Optional<io.casehub.api.spi.routing.RoutingOutcomeRecorder> outcomeRecorder;
  private final Optional<io.casehub.engine.common.spi.ActionGateScheduler> actionGateScheduler;
  private final List<io.casehub.api.spi.StepOutcomeObserver> stepOutcomeObservers;
  private final CaseMutationSubmitter caseMutationSubmitter;

  public WorkflowExecutionCompletedHandler(
      EventDispatcher eventDispatcher,
      Consumer<CaseLifecycleEvent> lifecycleEventConsumer,
      Consumer<WorkerDecisionEvent> workerDecisionEventConsumer,
      EventLogRepository eventLogRepository,
      CaseDefinitionRegistry caseDefinitionRegistry,
      CaseResumptionService caseResumptionService,
      WorkerStatusListener workerStatusListener,
      LedgerTraceIdProvider traceIdProvider,
      ActionRiskClassifier actionRiskClassifier,
      CaseInstanceRepository caseInstanceRepository,
      SignalSettlementTracker settlementTracker,
      QuiescenceTracker quiescenceTracker,
      PersonalitySignalRecorder personalitySignalRecorder,
      GoalOutcomeRecorder goalOutcomeRecorder,
      BehavioralComplianceRecorder behavioralComplianceRecorder,
      AgentGoalCompletionMarker agentGoalCompletionMarker,
      AgentExperienceRecorder agentExperienceRecorder,
      GoalRevisionEvaluator goalRevisionEvaluator,
      WorkerGrantOrchestrator workerGrantOrchestrator,
      ContextOutputApplier contextOutputApplier,
      io.casehub.platform.api.routing.StrategyResolver strategyResolver,
      io.casehub.engine.common.spi.recovery.RecoveryCoordinator recoveryCoordinator,
      io.casehub.api.spi.FailureClassifier failureClassifier,
      ExpectationValidator expectationValidator,
      io.casehub.engine.runtime.worker.FailureCritiqueService failureCritiqueService,
      SelectionContextStore selectionContextStore,
      Optional<io.casehub.api.spi.routing.RoutingOutcomeRecorder> outcomeRecorder,
      Optional<io.casehub.engine.common.spi.ActionGateScheduler> actionGateScheduler,
      List<io.casehub.api.spi.StepOutcomeObserver> stepOutcomeObservers,
      CaseMutationSubmitter caseMutationSubmitter) {
    this.eventDispatcher = eventDispatcher;
    this.lifecycleEventConsumer = lifecycleEventConsumer;
    this.workerDecisionEventConsumer = workerDecisionEventConsumer;
    this.eventLogRepository = eventLogRepository;
    this.caseDefinitionRegistry = caseDefinitionRegistry;
    this.caseResumptionService = caseResumptionService;
    this.workerStatusListener = workerStatusListener;
    this.traceIdProvider = traceIdProvider;
    this.actionRiskClassifier = actionRiskClassifier;
    this.caseInstanceRepository = caseInstanceRepository;
    this.settlementTracker = settlementTracker;
    this.quiescenceTracker = quiescenceTracker;
    this.personalitySignalRecorder = personalitySignalRecorder;
    this.goalOutcomeRecorder = goalOutcomeRecorder;
    this.behavioralComplianceRecorder = behavioralComplianceRecorder;
    this.agentGoalCompletionMarker = agentGoalCompletionMarker;
    this.agentExperienceRecorder = agentExperienceRecorder;
    this.goalRevisionEvaluator = goalRevisionEvaluator;
    this.workerGrantOrchestrator = workerGrantOrchestrator;
    this.contextOutputApplier = contextOutputApplier;
    this.strategyResolver = strategyResolver;
    this.recoveryCoordinator = recoveryCoordinator;
    this.failureClassifier = failureClassifier;
    this.expectationValidator = expectationValidator;
    this.failureCritiqueService = failureCritiqueService;
    this.selectionContextStore = selectionContextStore;
    this.outcomeRecorder = outcomeRecorder;
    this.actionGateScheduler = actionGateScheduler;
    this.stepOutcomeObservers = stepOutcomeObservers;
    this.caseMutationSubmitter = caseMutationSubmitter;
  }

  private static Long extractDurationMs(WorkflowExecutionCompleted event) {
    if (event.protocolMetadata() == null) {
      return null;
    }
    Object duration = event.protocolMetadata().get("executionDurationMs");
    if (duration instanceof Number n) {
      return n.longValue();
    }
    return null;
  }

  public void handle(WorkflowExecutionCompleted event) {
    final CaseInstance eventCaseInstance = event.caseInstance();
    final Worker worker = event.worker();

    if (event.workerCredentialToken() != null) {
      try {
        workerGrantOrchestrator.revokeForWorker(
            event.workerCredentialToken(), worker.name(), eventCaseInstance.getUuid(), true);
      } catch (Exception ex) {
        LOG.warnf(
            ex,
            "Worker credential revocation failed for case=%s worker=%s",
            eventCaseInstance.getUuid(),
            worker.name());
      }
    }

    if (event.reasoning() != null) {
      try {
        String capTag = extractCapabilityTag(eventCaseInstance, worker, event.bindingName());
        agentExperienceRecorder.storeReasoning(
            eventCaseInstance,
            worker.name(),
            capTag,
            event.outcome(),
            event.reasoning(),
            event.bindingName());
      } catch (Exception ex) {
        LOG.warnf(
            ex,
            "Reasoning storage failed for case=%s worker=%s",
            eventCaseInstance.getUuid(),
            worker.name());
      }
    }

    if (!(event.outcome() instanceof WorkerOutcome.Success)
        && !(event.outcome() instanceof WorkerOutcome.Completed)) {
      if (event.signalId() != null) {
        settlementTracker.recordCompletion(event.signalId());
      }
      quiescenceTracker.onWorkerCompleted(eventCaseInstance.getUuid());
      handleSemanticFailure(event, traceIdProvider.currentTraceId().orElse(null));
      return;
    }

    final PlannedAction topLevelAction =
        event.outcome() instanceof WorkerOutcome.Success s ? s.plannedAction() : null;
    if (topLevelAction != null) {
      if (event.signalId() != null) {
        settlementTracker.recordCompletion(event.signalId());
      }
      quiescenceTracker.onWorkerCompleted(eventCaseInstance.getUuid());
      handleWithPlannedAction(event, topLevelAction, traceIdProvider.currentTraceId().orElse(null));
      return;
    }

    caseMutationSubmitter.submit(
        new CaseMutation.Completion(
            eventCaseInstance.getUuid(),
            eventCaseInstance.tenancyId,
            event.attemptId(),
            event.bindingName(),
            caseInstance -> handleSuccessCore(event, caseInstance)));
  }

  private void handleSuccessCore(WorkflowExecutionCompleted event, CaseInstance caseInstance) {
    final String traceId = traceIdProvider.currentTraceId().orElse(null);
    final Worker worker = event.worker();
    final Map<String, Object> rawOutput = event.output() == null ? Map.of() : event.output();
    final String bindingName = event.bindingName();
    final Instant now = Instant.now();

    final Map<String, Object> effectiveOutput;
    if (worker.function() instanceof io.casehub.worker.api.ExchangeAwareFunction<?, ?>) {
      effectiveOutput = applyExchangeProjection(caseInstance, rawOutput, bindingName);
    } else {
      effectiveOutput = rawOutput;
    }

    Map<String, Object> workingLayerBefore =
        OBJECT_MAPPER.convertValue(
            caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode(), MAP_TYPE);
    JsonNode contextBefore = caseInstance.getCaseContext().snapshot().asJsonNode();
    JsonNode diff = contextOutputApplier.apply(caseInstance, effectiveOutput, bindingName);
    if (caseInstance.getCaseContext() instanceof MutableCaseContext mctx) {
      EpisodicLayerUpdater.recordWorkerCompletion(mctx, worker.name(), "COMPLETED");
    }

    // --- Observers: each in individual try-catch ---
    try {
      recordSuccessOutcome(caseInstance, worker.name(), bindingName, now);
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: recordSuccessOutcome for case=%s", caseInstance.getUuid());
    }

    try {
      agentGoalCompletionMarker.markGoalsCompleted(caseInstance, worker.name());
    } catch (Exception ex) {
      LOG.warnf(
          ex, "Observer failed: agentGoalCompletionMarker for case=%s", caseInstance.getUuid());
    }

    try {
      goalOutcomeRecorder.record(
          caseInstance,
          worker.name(),
          extractCapabilityTag(caseInstance, worker, bindingName),
          event.outcome());
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: goalOutcomeRecorder for case=%s", caseInstance.getUuid());
    }

    try {
      goalRevisionEvaluator.record(
          caseInstance,
          worker.name(),
          extractCapabilityTag(caseInstance, worker, bindingName),
          event.outcome());
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: goalRevisionEvaluator for case=%s", caseInstance.getUuid());
    }

    try {
      fireOutcomeRecorder(
          caseInstance,
          worker,
          bindingName,
          io.casehub.api.spi.routing.RoutingOutcome.SUCCESS,
          contextBefore);
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: outcomeRecorder for case=%s", caseInstance.getUuid());
    }

    try {
      fireStepOutcomeObserver(
          caseInstance,
          worker,
          bindingName,
          io.casehub.api.spi.routing.RoutingOutcome.SUCCESS,
          workingLayerBefore,
          extractDurationMs(event));
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: stepOutcomeObserver for case=%s", caseInstance.getUuid());
    }

    try {
      personalitySignalRecorder.record(
          caseInstance,
          worker.name(),
          extractCapabilityTag(caseInstance, worker, bindingName),
          event.outcome());
    } catch (Exception ex) {
      LOG.warnf(
          ex, "Observer failed: personalitySignalRecorder for case=%s", caseInstance.getUuid());
    }

    try {
      agentExperienceRecorder.record(
          caseInstance,
          worker.name(),
          extractCapabilityTag(caseInstance, worker, bindingName),
          event.outcome(),
          bindingName);
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: agentExperienceRecorder for case=%s", caseInstance.getUuid());
    }

    try {
      behavioralComplianceRecorder.record(
          caseInstance,
          worker.name(),
          extractCapabilityTag(caseInstance, worker, bindingName),
          event.outcome(),
          extractDurationMs(event));
    } catch (Exception ex) {
      LOG.warnf(
          ex, "Observer failed: behavioralComplianceRecorder for case=%s", caseInstance.getUuid());
    }

    // --- Core: settlement AFTER output application ---
    if (event.signalId() != null) {
      settlementTracker.recordCompletion(event.signalId());
    }

    EventLog eventLog =
        buildEventLog(
            caseInstance,
            worker,
            rawOutput,
            event.idempotency(),
            now,
            diff,
            event.protocolMetadata(),
            event.reasoning());

    // Expectation validation — observer, before event log enrichment
    ExpectationValidationResult validationResult = null;
    try {
      final CaseDefinition definition =
          caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
      if (definition != null) {
        validationResult =
            expectationValidator.validate(caseInstance, definition, bindingName, null);
      }
      if (validationResult != null) {
        enrichMetadataWithValidation(eventLog, validationResult);
      }
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: expectationValidator for case=%s", caseInstance.getUuid());
    }

    // --- Core: event log persistence ---
    eventLogRepository.append(eventLog, caseInstance.tenancyId);

    // --- Core: resumption ---
    caseResumptionService.resumeIfWaiting(
        caseInstance,
        event.idempotency(),
        worker.name(),
        rawOutput,
        CaseHubEventType.WORK_COMPLETED);

    // --- Observers: notifications ---
    try {
      workerStatusListener.onWorkerCompleted(
          worker.name(),
          WorkResult.completed(
              event.idempotency(), rawOutput, worker.name(), caseInstance.getUuid()));
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: workerStatusListener for case=%s", caseInstance.getUuid());
    }

    try {
      lifecycleEventConsumer.accept(
          CaseLifecycleEvent.of(
              caseInstance,
              "ExecuteWorker",
              "WorkerExecutionCompleted",
              "system",
              "SYSTEM",
              traceId));
    } catch (Exception ex) {
      LOG.warnf(ex, "Observer failed: lifecycleEventConsumer for case=%s", caseInstance.getUuid());
    }

    try {
      workerDecisionEventConsumer.accept(
          new WorkerDecisionEvent(
              caseInstance.getUuid(),
              caseInstance.tenancyId,
              worker.name(),
              extractCapabilityTag(caseInstance, worker, bindingName),
              traceId,
              selectionContextStore.remove(caseInstance.getUuid(), worker.name()),
              event.reasoning()));
    } catch (Exception ex) {
      LOG.warnf(
          ex, "Observer failed: workerDecisionEventConsumer for case=%s", caseInstance.getUuid());
    }

    // Expectation violation event — observer
    final ExpectationValidationResult finalValidation = validationResult;
    try {
      if (finalValidation != null) {
        final CaseDefinition definition =
            caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
        if (definition != null
            && definition.getMonitoringConfig() != null
            && finalValidation.divergenceRatio()
                > definition.getMonitoringConfig().perCompletionThreshold()) {
          eventDispatcher.dispatch(
              new io.casehub.engine.common.internal.event.ExpectationViolationEvent(
                  caseInstance.getUuid(),
                  caseInstance.tenancyId,
                  finalValidation.compoundId(),
                  bindingName,
                  worker.name(),
                  finalValidation.divergenceRatio(),
                  finalValidation.violations()));
        }
      }
    } catch (Exception ex) {
      LOG.warnf(
          ex, "Observer failed: expectation violation event for case=%s", caseInstance.getUuid());
    }

    // --- Observers: tracking ---
    try {
      quiescenceTracker.onContextChangePublished(caseInstance.getUuid());
    } catch (Exception ex) {
      LOG.warnf(
          ex,
          "Observer failed: quiescenceTracker.onContextChangePublished for case=%s",
          caseInstance.getUuid());
    }

    try {
      quiescenceTracker.onWorkerCompleted(caseInstance.getUuid());
    } catch (Exception ex) {
      LOG.warnf(
          ex,
          "Observer failed: quiescenceTracker.onWorkerCompleted for case=%s",
          caseInstance.getUuid());
    }

    // --- Observer: context change dispatch ---
    try {
      eventDispatcher.dispatch(
          new CaseContextChangedEvent(
              caseInstance, caseInstance.getCaseContext().snapshot(), ContextLayer.WORKING));
    } catch (Exception ex) {
      LOG.warnf(
          ex,
          "Observer failed: CaseContextChangedEvent dispatch for case=%s",
          caseInstance.getUuid());
    }
  }

  private void handleWithPlannedAction(
      final WorkflowExecutionCompleted event,
      final PlannedAction plannedAction,
      final String traceId) {
    final CaseInstance caseInstance = event.caseInstance();
    final Worker worker = event.worker();
    final String bindingName = event.bindingName();

    if (caseInstance.getPendingActionGate() != null) {
      LOG.errorf(
          "Concurrent gate not supported in v1: caseId=%s worker=%s already has a pending gate"
              + " — proceeding as Autonomous for second action",
          caseInstance.getUuid(), worker.name());
      final WorkflowExecutionCompleted withoutAction =
          WorkflowExecutionCompleted.approved(
              caseInstance,
              worker,
              event.idempotency(),
              event.output(),
              bindingName,
              event.attemptId());
      handle(withoutAction);
      return;
    }

    final CaseDefinition definition =
        caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
    final io.casehub.api.spi.ClassificationContext classificationContext =
        new io.casehub.api.spi.ClassificationContext(
            worker.name(),
            caseInstance.getUuid(),
            caseInstance.tenancyId,
            definition != null ? definition.getName() : null,
            extractCapabilityTag(caseInstance, worker, bindingName),
            bindingName);

    RiskDecision decision;
    try {
      decision = actionRiskClassifier.classify(plannedAction, classificationContext);
    } catch (Exception t) {
      LOG.errorf(
          t,
          "ActionRiskClassifier threw for action type='%s' caseId=%s"
              + " — applying fail-safe GateRequired",
          plannedAction.actionType(),
          caseInstance.getUuid());
      decision =
          new RiskDecision.GateRequired(
              "Classifier error — manual review required before proceeding",
              true,
              null,
              null,
              null,
              null,
              null);
    }

    if (decision instanceof RiskDecision.Autonomous) {
      final WorkflowExecutionCompleted withoutAction =
          WorkflowExecutionCompleted.approved(
              caseInstance,
              worker,
              event.idempotency(),
              event.output(),
              bindingName,
              event.attemptId());
      handle(withoutAction);
    } else {
      handleGate(event, plannedAction, (RiskDecision.GateRequired) decision, traceId);
    }
  }

  private void handleSemanticFailure(final WorkflowExecutionCompleted event, final String traceId) {
    final CaseInstance caseInstance = event.caseInstance();
    final Worker worker = event.worker();
    final String bindingName = event.bindingName();
    final Instant now = Instant.now();

    final Binding binding = findBindingByName(caseInstance, bindingName);
    final OutcomePolicy policy =
        binding != null && binding.getOutcomePolicy() != null
            ? binding.getOutcomePolicy()
            : new OutcomePolicy();

    final String outcomeStatus;
    final String reason;
    final OutcomeAction action;
    final CaseHubEventType eventType;
    final io.casehub.api.spi.routing.RoutingOutcome routingOutcome;

    switch (event.outcome()) {
      case WorkerOutcome.Declined d -> {
        outcomeStatus = "DECLINED";
        reason = d.reason();
        action = policy.onDecline();
        eventType = CaseHubEventType.WORKER_OUTCOME_DECLINED;
        routingOutcome = io.casehub.api.spi.routing.RoutingOutcome.DECLINED;
      }
      case WorkerOutcome.Failed f -> {
        outcomeStatus = "FAILED";
        reason = f.reason();
        action = policy.onFailure();
        eventType = CaseHubEventType.WORKER_OUTCOME_FAILED;
        routingOutcome = io.casehub.api.spi.routing.RoutingOutcome.FAILURE;
      }
      case WorkerOutcome.Expired e -> {
        outcomeStatus = "EXPIRED";
        reason = e.reason();
        action = policy.onExpired();
        eventType = CaseHubEventType.WORKER_OUTCOME_EXPIRED;
        routingOutcome = io.casehub.api.spi.routing.RoutingOutcome.FAILURE;
      }
      case WorkerOutcome.Success s ->
          throw new IllegalStateException("Success should not reach handleSemanticFailure");
      case WorkerOutcome.Completed c ->
          throw new IllegalStateException("Completed should not reach handleSemanticFailure");
    }

    fireOutcomeRecorder(
        caseInstance,
        worker,
        bindingName,
        routingOutcome,
        caseInstance.getCaseContext().snapshot().asJsonNode());
    fireStepOutcomeObserver(
        caseInstance,
        worker,
        bindingName,
        routingOutcome,
        OBJECT_MAPPER.convertValue(
            caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode(), MAP_TYPE),
        extractDurationMs(event));
    String capabilityTag = extractCapabilityTag(caseInstance, worker, bindingName);
    personalitySignalRecorder.record(caseInstance, worker.name(), capabilityTag, event.outcome());
    goalOutcomeRecorder.record(caseInstance, worker.name(), capabilityTag, event.outcome());
    goalRevisionEvaluator.record(caseInstance, worker.name(), capabilityTag, event.outcome());
    agentExperienceRecorder.record(
        caseInstance, worker.name(), capabilityTag, event.outcome(), bindingName);
    behavioralComplianceRecorder.record(
        caseInstance, worker.name(), capabilityTag, event.outcome(), extractDurationMs(event));

    @SuppressWarnings("unchecked")
    final java.util.Map<String, Object> existingOutcomes =
        (java.util.Map<String, Object>) caseInstance.getCaseContext().get("_diagnostics");
    final ObjectNode outcomesRoot =
        existingOutcomes != null
            ? OBJECT_MAPPER.valueToTree(existingOutcomes).deepCopy()
            : OBJECT_MAPPER.createObjectNode();
    ObjectNode bindingOutcome =
        outcomesRoot.has(bindingName)
            ? (ObjectNode) outcomesRoot.get(bindingName)
            : OBJECT_MAPPER.createObjectNode();
    outcomesRoot.set(bindingName, bindingOutcome);

    final int attempts =
        bindingOutcome.has("attempts") ? bindingOutcome.get("attempts").asInt() + 1 : 1;
    final boolean exhausted =
        action == OutcomeAction.REROUTE && attempts >= policy.maxRerouteAttempts();

    final io.casehub.api.spi.FailureClassificationContext classificationCtx =
        new io.casehub.api.spi.FailureClassificationContext(
            worker.name(),
            caseInstance.getUuid(),
            caseInstance.tenancyId,
            bindingName,
            null,
            attempts,
            policy.maxRerouteAttempts());
    final io.casehub.api.model.FailureCategory category =
        failureClassifier.classify(event.outcome(), classificationCtx);

    final CaseDefinition failureDef =
        caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
    JsonNode workingLayer =
        caseInstance.getCaseContext() != null
            ? caseInstance
                .getCaseContext()
                .layer(io.casehub.api.context.ContextLayer.WORKING)
                .asJsonNode()
            : null;
    String critique =
        failureCritiqueService.generateCritique(
            io.casehub.api.model.FailureDiagnosis.of(category, worker.name(), outcomeStatus, now),
            workingLayer,
            failureDef);

    bindingOutcome.put("status", exhausted ? "REROUTES_EXHAUSTED" : outcomeStatus);
    bindingOutcome.put("attempts", attempts);

    ArrayNode history =
        bindingOutcome.has("history")
            ? (ArrayNode) bindingOutcome.get("history")
            : OBJECT_MAPPER.createArrayNode();
    ObjectNode historyEntry =
        OBJECT_MAPPER
            .createObjectNode()
            .put("agent", worker.name())
            .put("status", outcomeStatus)
            .put("reason", reason)
            .put("timestamp", now.toString())
            .put("category", category.categoryName());
    if (category instanceof io.casehub.api.model.FailureCategory.Knowledge k
        && k.missingContext() != null) {
      historyEntry.put("missingContext", k.missingContext());
    }
    if (critique != null) {
      historyEntry.put("critique", critique);
    }
    if (event.output() != null && !event.output().isEmpty()) {
      historyEntry.set("partialOutput", OBJECT_MAPPER.valueToTree(event.output()));
    }
    history.add(historyEntry);
    bindingOutcome.set("history", history);

    ObjectNode latestDiag = OBJECT_MAPPER.createObjectNode();
    latestDiag.put("category", category.categoryName());
    latestDiag.put("reason", category.reason());
    latestDiag.put("workerId", worker.name());
    latestDiag.put("outcomeStatus", outcomeStatus);
    latestDiag.put("timestamp", now.toString());
    if (category instanceof io.casehub.api.model.FailureCategory.Knowledge k2
        && k2.missingContext() != null) {
      latestDiag.put("missingContext", k2.missingContext());
    }
    if (critique != null) {
      latestDiag.put("critique", critique);
    }
    bindingOutcome.set("latestDiagnosis", latestDiag);
    if (critique != null) {
      bindingOutcome.put("critique", critique);
    }

    ArrayNode excluded =
        bindingOutcome.has("excludedAgents")
            ? (ArrayNode) bindingOutcome.get("excludedAgents")
            : OBJECT_MAPPER.createArrayNode();
    if (category instanceof io.casehub.api.model.FailureCategory.Transient) {
      excluded.add(worker.name());
      bindingOutcome.set("excludedAgents", excluded);
      ArrayNode transientExcluded =
          bindingOutcome.has("transientExcluded")
              ? (ArrayNode) bindingOutcome.get("transientExcluded")
              : OBJECT_MAPPER.createArrayNode();
      transientExcluded.add(worker.name());
      bindingOutcome.set("transientExcluded", transientExcluded);
    } else {
      excluded.add(worker.name());
      bindingOutcome.set("excludedAgents", excluded);
    }

    @SuppressWarnings("unchecked")
    final java.util.Map<String, Object> outcomesMap =
        OBJECT_MAPPER.convertValue(outcomesRoot, java.util.Map.class);
    caseInstance.getCaseContext().set("_diagnostics", outcomesMap);

    if (caseInstance.getCaseContext() instanceof MutableCaseContext mctx) {
      EpisodicLayerUpdater.recordWorkerCompletion(mctx, worker.name(), outcomeStatus);
    }

    final EventLog eventLog = new EventLog();
    eventLog.setCaseId(caseInstance.getUuid());
    eventLog.setWorkerId(worker.name());
    eventLog.setStreamType(EventStreamType.CASE);
    eventLog.setTimestamp(now);
    eventLog.setEventType(eventType);
    ObjectNode failureMetadata =
        OBJECT_MAPPER
            .createObjectNode()
            .put("bindingName", bindingName)
            .put("reason", reason)
            .put("attempts", attempts)
            .put(
                "disposition",
                action == OutcomeAction.FAULT ? "FAULT" : exhausted ? "EXHAUSTED" : "REROUTE")
            .put("failureCategory", category.categoryName());
    if (event.reasoning() != null) {
      failureMetadata.put("reasoning", event.reasoning());
    }
    eventLog.setMetadata(failureMetadata);

    final OutcomeDisposition disposition =
        action == OutcomeAction.FAULT
            ? OutcomeDisposition.FAULT
            : exhausted ? OutcomeDisposition.EXHAUSTED : OutcomeDisposition.REROUTE;

    final String capabilityName = extractCapabilityTag(caseInstance, worker, bindingName);

    final CaseDefinition failureDefinition =
        caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
    if (failureDefinition != null) {
      ExpectationValidationResult failureValidation =
          expectationValidator.validate(caseInstance, failureDefinition, bindingName, null);
      if (failureValidation != null) {
        enrichMetadataWithValidation(eventLog, failureValidation);
      }
    }

    eventLogRepository.append(eventLog, caseInstance.tenancyId);

    if (disposition == OutcomeDisposition.EXHAUSTED) {
      var recoveryCtx =
          new io.casehub.engine.common.spi.recovery.RecoveryContext(
              caseInstance.getUuid(),
              caseInstance.tenancyId,
              bindingName,
              worker.name(),
              capabilityName,
              event.outcome(),
              attempts,
              null);
      if (recoveryCoordinator.handleFailure(recoveryCtx)) {
        workerStatusListener.onWorkerCompleted(
            worker.name(),
            WorkResult.failed(event.idempotency(), worker.name(), caseInstance.getUuid()));
        return;
      }
    }

    final WorkResult workResult =
        switch (event.outcome()) {
          case WorkerOutcome.Declined d ->
              WorkResult.declined(event.idempotency(), worker.name(), caseInstance.getUuid());
          case WorkerOutcome.Failed f ->
              WorkResult.failed(event.idempotency(), worker.name(), caseInstance.getUuid());
          case WorkerOutcome.Expired e ->
              WorkResult.expired(event.idempotency(), worker.name(), caseInstance.getUuid());
          case WorkerOutcome.Success s ->
              throw new IllegalStateException("Success should not reach handleSemanticFailure");
          case WorkerOutcome.Completed c ->
              throw new IllegalStateException("Completed should not reach handleSemanticFailure");
        };
    workerStatusListener.onWorkerCompleted(worker.name(), workResult);
    caseResumptionService.resumeIfWaiting(
        caseInstance,
        event.idempotency(),
        worker.name(),
        null,
        io.casehub.api.model.event.CaseHubEventType.WORK_COMPLETED);

    lifecycleEventConsumer.accept(
        CaseLifecycleEvent.of(
            caseInstance,
            "WorkerOutcome",
            outcomeStatus + "Outcome",
            worker.name(),
            "WORKER",
            traceId));

    if (disposition == OutcomeDisposition.FAULT) {
      eventDispatcher.dispatch(
          new CaseStatusChanged(
              caseInstance, caseInstance.getState().name(), CaseStatus.FAULTED.name()));
    }
    eventDispatcher.dispatch(
        new WorkerOutcomeResolvedEvent(
            caseInstance, worker.name(), bindingName, capabilityName, disposition, category));
  }

  private void handleGate(
      final WorkflowExecutionCompleted event,
      final PlannedAction plannedAction,
      final RiskDecision.GateRequired gate,
      final String traceId) {
    final CaseInstance caseInstance = event.caseInstance();
    final Worker worker = event.worker();
    final Map<String, Object> rawOutput = event.output() == null ? Map.of() : event.output();
    final Instant now = Instant.now();
    final String bindingName = event.bindingName();
    final String capabilityName = extractCapabilityTag(caseInstance, worker, bindingName);

    if (actionGateScheduler.isEmpty()) {
      LOG.warnf(
          "No ActionGateScheduler on classpath — skipping gate for caseId=%s",
          caseInstance.getUuid());
      return;
    }

    Set<String> resolvedGroups;
    if (gate.candidateGroups() != null) {
      JsonNode contextNode = caseInstance.getCaseContext().layer(ContextLayer.WORKING).asJsonNode();
      try {
        resolvedGroups = gate.candidateGroups().evaluate(new CandidateSetContext(contextNode));
      } catch (Exception t) {
        LOG.warnf(
            t,
            "CandidateSetStrategy evaluation failed for caseId=%s"
                + " — proceeding with empty candidate groups",
            caseInstance.getUuid());
        resolvedGroups = Set.of();
      }
    } else {
      resolvedGroups = Set.of();
    }

    final EventLog gateEventLog =
        buildGateEventLog(
            caseInstance,
            worker,
            rawOutput,
            plannedAction,
            gate,
            event.idempotency(),
            now,
            event.reasoning());

    eventLogRepository.append(gateEventLog, caseInstance.tenancyId);

    caseInstance.setPendingActionGate(
        new PendingActionGate(
            gateEventLog.id,
            worker.name(),
            event.idempotency(),
            rawOutput,
            plannedAction,
            bindingName,
            capabilityName,
            gate.resolutionType(),
            event.attemptId()));
    caseInstanceRepository.update(caseInstance, caseInstance.tenancyId);

    actionGateScheduler
        .get()
        .schedule(
            new ActionGateScheduleRequest(
                caseInstance.getUuid(),
                caseInstance.tenancyId,
                gateEventLog.id,
                plannedAction,
                gate,
                resolvedGroups,
                gate.resolutionType() != null ? gate.resolutionType().getName() : null));

    lifecycleEventConsumer.accept(
        CaseLifecycleEvent.of(
            caseInstance, "ActionGate", "ActionGatePending", worker.name(), "WORKER", traceId));
  }

  private EventLog buildGateEventLog(
      final CaseInstance caseInstance,
      final Worker worker,
      final Map<String, Object> rawOutput,
      final PlannedAction plannedAction,
      final RiskDecision.GateRequired gate,
      final String idempotency,
      final Instant timestamp,
      final String reasoning) {
    final EventLog eventLog = new EventLog();
    eventLog.setCaseId(caseInstance.getUuid());
    eventLog.setWorkerId(worker.name());
    eventLog.setStreamType(EventStreamType.CASE);
    eventLog.setTimestamp(timestamp);
    eventLog.setEventType(CaseHubEventType.ACTION_GATE_PENDING);
    final ObjectNode payload = OBJECT_MAPPER.createObjectNode();
    payload.put("workerId", worker.name());
    payload.put("idempotency", idempotency);
    payload.set("deferredOutput", OBJECT_MAPPER.valueToTree(rawOutput));
    final ObjectNode actionNode = OBJECT_MAPPER.createObjectNode();
    actionNode.put("description", plannedAction.description());
    actionNode.put("actionType", plannedAction.actionType());
    actionNode.set("context", OBJECT_MAPPER.valueToTree(plannedAction.parameters()));
    payload.set("plannedAction", actionNode);
    final ObjectNode gateNode = OBJECT_MAPPER.createObjectNode();
    gateNode.put("reason", gate.reason());
    gateNode.put("reversible", gate.reversible());
    if (gate.expiresIn() != null) {
      gateNode.put("expiresInSeconds", gate.expiresIn().getSeconds());
    }
    payload.set("gateRequired", gateNode);
    eventLog.setPayload(payload);
    ObjectNode gateMetadata = OBJECT_MAPPER.createObjectNode().put("inputDataHash", idempotency);
    if (reasoning != null) {
      gateMetadata.put("reasoning", reasoning);
    }
    eventLog.setMetadata(gateMetadata);
    return eventLog;
  }

  private EventLog buildEventLog(
      CaseInstance caseInstance,
      Worker worker,
      Map<String, Object> output,
      String idempotency,
      Instant timestamp,
      JsonNode contextDiff,
      Map<String, Object> protocolMetadata,
      String reasoning) {
    EventLog eventLog = new EventLog();
    eventLog.setCaseId(caseInstance.getUuid());
    eventLog.setWorkerId(worker.name());
    eventLog.setStreamType(EventStreamType.CASE);
    eventLog.setTimestamp(timestamp);
    eventLog.setEventType(CaseHubEventType.WORKER_EXECUTION_COMPLETED);
    eventLog.setPayload(OBJECT_MAPPER.valueToTree(output == null ? Map.of() : output));
    eventLog.setMetadata(buildMetadata(idempotency, contextDiff, protocolMetadata, reasoning));
    return eventLog;
  }

  private JsonNode buildMetadata(
      String idempotency,
      JsonNode contextDiff,
      Map<String, Object> protocolMetadata,
      String reasoning) {
    ObjectNode metadata = OBJECT_MAPPER.createObjectNode();
    metadata.put("inputDataHash", idempotency);
    if (contextDiff != null) {
      metadata.set("contextChanges", contextDiff);
      var keys = OBJECT_MAPPER.createArrayNode();
      contextDiff.fieldNames().forEachRemaining(keys::add);
      if (!keys.isEmpty()) {
        metadata.set("producedKeys", keys);
      }
    }
    if (protocolMetadata != null && !protocolMetadata.isEmpty()) {
      protocolMetadata.forEach((key, value) -> metadata.set(key, OBJECT_MAPPER.valueToTree(value)));
    }
    if (reasoning != null) {
      metadata.put("reasoning", reasoning);
    }
    return metadata;
  }

  private void enrichMetadataWithValidation(EventLog eventLog, ExpectationValidationResult result) {
    if (eventLog.getMetadata() instanceof com.fasterxml.jackson.databind.node.ObjectNode metadata) {
      com.fasterxml.jackson.databind.node.ObjectNode validation = OBJECT_MAPPER.createObjectNode();
      if (result.compoundId() != null) {
        validation.put("compoundId", result.compoundId());
      }
      validation.put("totalExpectedEffects", result.expected().effects().size());
      validation.put("violatedEffectCount", result.violations().size());
      validation.put("divergenceRatio", result.divergenceRatio());
      validation.put("effectSource", result.expected().source().name());
      validation.put("adaptationGeneration", 0);
      com.fasterxml.jackson.databind.node.ArrayNode violationsArray =
          OBJECT_MAPPER.createArrayNode();
      for (ViolationRecord v : result.violations()) {
        com.fasterxml.jackson.databind.node.ObjectNode vNode = OBJECT_MAPPER.createObjectNode();
        vNode.put("key", v.effectKey());
        vNode.put("expected", v.expectedValue());
        vNode.put("actual", v.actualCondition().name());
        violationsArray.add(vNode);
      }
      validation.set("violations", violationsArray);
      metadata.set("expectationValidation", validation);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> applyExchangeProjection(
      CaseInstance caseInstance, Map<String, Object> rawOutput, String bindingName) {
    Object body = rawOutput.get("body");
    Map<String, Object> headers =
        rawOutput.containsKey("headers")
            ? (Map<String, Object>) rawOutput.get("headers")
            : Map.of();

    io.casehub.worker.api.Exchange<?> exchange =
        new io.casehub.worker.api.Exchange<>(body, headers, Map.of());

    if (!headers.isEmpty()) {
      caseInstance.mergeExchangeHeaders(headers);
    }

    Binding binding = findBindingByName(caseInstance, bindingName);
    String strategyId = binding != null ? binding.getExchangeProjectionStrategy() : null;
    if (strategyId == null) {
      strategyId = "full";
    }
    io.casehub.api.spi.ExchangeProjectionStrategy strategy =
        strategyResolver.resolve(io.casehub.api.spi.ExchangeProjectionStrategy.class, strategyId);

    String expression = binding != null ? binding.getExchangeProjectionExpression() : null;
    return strategy.project(
        exchange,
        new io.casehub.api.spi.ExchangeProjectionStrategy.ProjectionContext(
            bindingName, expression));
  }

  @SuppressWarnings("unchecked")
  private void recordSuccessOutcome(
      final CaseInstance caseInstance,
      final String workerName,
      final String bindingName,
      final Instant now) {
    if (bindingName == null) {
      return;
    }
    final java.util.Map<String, Object> existingOutcomes =
        (java.util.Map<String, Object>) caseInstance.getCaseContext().get("_diagnostics");
    if (existingOutcomes == null) {
      return;
    }
    final ObjectNode outcomesRoot = OBJECT_MAPPER.valueToTree(existingOutcomes).deepCopy();
    if (!outcomesRoot.has(bindingName)) {
      return;
    }
    ObjectNode bindingOutcome = (ObjectNode) outcomesRoot.get(bindingName);
    bindingOutcome.put("status", "COMPLETED");
    ArrayNode history =
        bindingOutcome.has("history")
            ? (ArrayNode) bindingOutcome.get("history")
            : OBJECT_MAPPER.createArrayNode();
    history.add(
        OBJECT_MAPPER
            .createObjectNode()
            .put("agent", workerName)
            .put("status", "COMPLETED")
            .put("timestamp", now.toString()));
    bindingOutcome.set("history", history);
    final java.util.Map<String, Object> outcomesMap =
        OBJECT_MAPPER.convertValue(outcomesRoot, java.util.Map.class);
    caseInstance.getCaseContext().set("_diagnostics", outcomesMap);
  }

  private Binding findBindingByName(final CaseInstance caseInstance, final String bindingName) {
    final CaseDefinition definition =
        caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
    if (definition == null || definition.getBindings() == null || bindingName == null) {
      return null;
    }
    return definition.getBindings().stream()
        .filter(b -> b.getName().equals(bindingName))
        .findFirst()
        .orElse(null);
  }

  private Binding findMatchingCapabilityBinding(
      final CaseInstance caseInstance, final Worker worker) {
    final CaseDefinition definition =
        caseDefinitionRegistry.getCaseDefinition(caseInstance.getCaseMetaModel());
    if (definition == null || definition.getBindings() == null || worker.capabilities() == null) {
      return null;
    }
    for (final Binding binding : definition.getBindings()) {
      if (!(binding.target() instanceof CapabilityTarget ct)) {
        continue;
      }
      final String capabilityName = ct.capability().name();
      if (worker.capabilities().contains(capabilityName)) {
        return binding;
      }
    }
    return null;
  }

  private String extractCapabilityTag(
      final CaseInstance caseInstance, final Worker worker, final String bindingName) {
    final Binding binding =
        bindingName != null
            ? findBindingByName(caseInstance, bindingName)
            : findMatchingCapabilityBinding(caseInstance, worker);
    return binding != null && binding.target() instanceof CapabilityTarget ct
        ? ct.capability().name()
        : null;
  }

  private void fireOutcomeRecorder(
      CaseInstance caseInstance,
      Worker worker,
      String bindingName,
      io.casehub.api.spi.routing.RoutingOutcome outcome,
      JsonNode contextSnapshot) {
    if (outcomeRecorder.isEmpty()) {
      return;
    }
    String capabilityName = extractCapabilityTag(caseInstance, worker, bindingName);
    if (capabilityName == null) {
      return;
    }
    var ctx =
        new AgentRoutingContext(
            caseInstance.getUuid(),
            capabilityName,
            contextSnapshot,
            caseInstance.tenancyId,
            List.of(),
            null,
            null);
    try {
      outcomeRecorder.get().record(ctx, worker.name(), bindingName, outcome, null);
    } catch (Exception err) {
      LOG.warnf(
          err,
          "Outcome recording failed for caseId=%s worker=%s",
          caseInstance.getUuid(),
          worker.name());
    }
  }

  private void fireStepOutcomeObserver(
      CaseInstance caseInstance,
      Worker worker,
      String bindingName,
      io.casehub.api.spi.routing.RoutingOutcome outcome,
      Map<String, Object> contextSnapshot,
      Long executionDurationMs) {
    if (stepOutcomeObservers.isEmpty()) {
      return;
    }
    String capabilityName = extractCapabilityTag(caseInstance, worker, bindingName);
    java.time.Duration duration =
        executionDurationMs != null ? java.time.Duration.ofMillis(executionDurationMs) : null;
    var event =
        new io.casehub.api.spi.StepOutcomeEvent(
            caseInstance.getUuid(),
            caseInstance.tenancyId,
            caseInstance.getCaseMetaModel().getName(),
            bindingName,
            capabilityName,
            worker.name(),
            outcome,
            contextSnapshot,
            duration);
    for (io.casehub.api.spi.StepOutcomeObserver observer : stepOutcomeObservers) {
      try {
        observer.onStepOutcome(event);
      } catch (Exception err) {
        LOG.warnf(
            err,
            "Step outcome observation failed for caseId=%s worker=%s binding=%s",
            caseInstance.getUuid(),
            worker.name(),
            bindingName);
      }
    }
  }
}
