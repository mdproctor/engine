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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.casehub.api.context.ContextLayer;
import io.casehub.api.context.MutableCaseContext;
import io.casehub.api.model.CaseDefinition;
import io.casehub.api.model.CaseStatus;
import io.casehub.api.model.event.CaseHubEventType;
import io.casehub.api.model.event.EventStreamType;
import io.casehub.api.spi.CaseChannelProvider;
import io.casehub.api.spi.event.EventDispatcher;
import io.casehub.api.spi.routing.CbrRetrievalResult;
import io.casehub.api.spi.routing.ExperienceAnalyser;
import io.casehub.api.spi.routing.RetrievedExperience;
import io.casehub.engine.common.internal.event.CaseContextChangedEvent;
import io.casehub.engine.common.internal.event.CaseMutation;
import io.casehub.engine.common.internal.event.CaseStartedEvent;
import io.casehub.engine.common.internal.history.EventLog;
import io.casehub.engine.common.internal.model.CaseInstance;
import io.casehub.engine.common.internal.model.CaseMetaModel;
import io.casehub.engine.common.spi.CaseDefinitionRegistry;
import io.casehub.engine.common.spi.CaseInstanceRepository;
import io.casehub.engine.common.spi.CaseMutationSubmitter;
import io.casehub.engine.common.spi.EventLogRepository;
import io.casehub.engine.common.spi.event.CaseLifecycleEvent;
import io.casehub.engine.runtime.context.WritableLayerImpl;
import io.casehub.engine.runtime.engine.QuiescenceTracker;
import io.casehub.engine.runtime.routing.CbrRetrievalService;
import io.casehub.engine.runtime.scheduler.SchedulerService;
import io.casehub.ledger.api.spi.LedgerTraceIdProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.jboss.logging.Logger;

/** Records a {@code CASE_STARTED} event and notifies listeners that the context has changed. */
@ApplicationScoped
public class CaseStartedEventHandler {

  private static final Logger LOG = Logger.getLogger(CaseStartedEventHandler.class);
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  @Inject EventDispatcher eventDispatcher;

  @Inject EventLogRepository eventLogRepository;

  @Inject SchedulerService schedulerService;

  @Inject Event<CaseLifecycleEvent> lifecycleEvents;

  @Inject CaseChannelProvider caseChannelProvider;

  @Inject CaseInstanceRepository caseInstanceRepository;

  @Inject LedgerTraceIdProvider traceIdProvider;

  @Inject CaseDefinitionRegistry caseDefinitionRegistry;

  @Inject CbrRetrievalService cbrRetrievalService;

  @Inject QuiescenceTracker quiescenceTracker;

  @Inject
  jakarta.enterprise.inject.Instance<io.casehub.engine.common.spi.GoalDecomposer> goalDecomposer;

  @Inject CaseMutationSubmitter caseMutationSubmitter;

  private static double computeOutcomeConsistency(List<RetrievedExperience> experiences) {
    return ExperienceAnalyser.outcomeConsistency(experiences);
  }

  public void onCaseStarted(CaseStartedEvent event) {
    final CaseInstance instance = event.instance();

    try {
      EventLog eventLog = new EventLog();
      eventLog.setCaseId(instance.getUuid());
      eventLog.setEventType(CaseHubEventType.CASE_STARTED);
      eventLog.setStreamType(EventStreamType.CASE);
      eventLog.setTimestamp(Instant.now());
      eventLog.setPayload(instance.getCaseContext().asJsonNode());
      eventLog.setMetadata(
          OBJECT_MAPPER.createObjectNode().put("status", instance.getState().name()));

      caseChannelProvider.openChannel(instance.getUuid(), "coordination");
      eventLogRepository.append(eventLog, instance.tenancyId);
    } catch (Exception e) {
      LOG.errorf(
          e,
          "Pre-mutation initialisation failed for caseId=%s — submitting StatusChange anyway",
          instance.getUuid());
    }

    caseMutationSubmitter.submit(
        new CaseMutation.StatusChange(
            instance.getUuid(),
            instance.tenancyId,
            CaseStatus.STARTING,
            CaseStatus.RUNNING,
            null,
            ci -> handleStartTransition(event, ci)));
  }

  private void handleStartTransition(CaseStartedEvent event, CaseInstance ci) {
    final String traceId = traceIdProvider.currentTraceId().orElse(null);

    ci.setState(CaseStatus.RUNNING);
    caseInstanceRepository.update(ci, ci.tenancyId);

    EventLog runningLog = new EventLog();
    runningLog.setCaseId(ci.getUuid());
    runningLog.setEventType(CaseHubEventType.CASE_STATUS_CHANGED);
    runningLog.setStreamType(EventStreamType.CASE);
    runningLog.setTimestamp(Instant.now());
    runningLog.setMetadata(
        OBJECT_MAPPER
            .createObjectNode()
            .put("oldStatus", CaseStatus.STARTING.name())
            .put("newStatus", CaseStatus.RUNNING.name()));
    eventLogRepository.append(runningLog, ci.tenancyId);

    schedulerService.registerScheduledTriggers(ci);

    // --- Observers: each in individual try-catch ---
    try {
      injectCbrExperiences(ci);
    } catch (Exception e) {
      LOG.warnf(e, "Observer failed: CBR experience injection for caseId=%s", ci.getUuid());
    }

    if (goalDecomposer.isResolvable()) {
      try {
        var metaModel = ci.getCaseMetaModel();
        if (metaModel != null) {
          var definition = caseDefinitionRegistry.getCaseDefinition(metaModel);
          goalDecomposer
              .get()
              .decompose(
                  ci, definition, (io.casehub.api.context.MutableCaseContext) ci.getCaseContext());
        }
      } catch (Exception e) {
        LOG.warnf(e, "Observer failed: goal decomposition for caseId=%s", ci.getUuid());
      }
    }

    try {
      lifecycleEvents
          .fireAsync(CaseLifecycleEvent.of(ci, "StartCase", "CaseStarted", null, "System", traceId))
          .whenComplete(
              (v, t) -> {
                if (t != null) {
                  LOG.warnf(
                      t,
                      "CaseLifecycleEvent observer failed for caseId=%s event=CaseStarted",
                      ci.getUuid());
                }
              });
    } catch (Exception e) {
      LOG.warnf(e, "Observer failed: lifecycle event for caseId=%s", ci.getUuid());
    }

    try {
      quiescenceTracker.onContextChangePublished(ci.getUuid());
    } catch (Exception e) {
      LOG.warnf(e, "Observer failed: quiescenceTracker for caseId=%s", ci.getUuid());
    }

    try {
      eventDispatcher.dispatch(
          new CaseContextChangedEvent(ci, ci.getCaseContext().snapshot(), null));
    } catch (Exception e) {
      LOG.warnf(e, "Observer failed: context changed dispatch for caseId=%s", ci.getUuid());
    }
  }

  private void injectCbrExperiences(CaseInstance instance) {
    CaseMetaModel metaModel = instance.getCaseMetaModel();
    if (metaModel == null) {
      return;
    }
    CaseDefinition definition = caseDefinitionRegistry.getCaseDefinition(metaModel);
    if (definition == null || definition.getCbrConfig() == null) {
      return;
    }
    CbrRetrievalResult result = cbrRetrievalService.retrieve(definition, instance);
    List<RetrievedExperience> experiences = result.experiences();
    if (!experiences.isEmpty()) {
      List<Map<String, Object>> serialised =
          OBJECT_MAPPER.convertValue(
              experiences, new TypeReference<List<Map<String, Object>>>() {});
      MutableCaseContext mutableContext = (MutableCaseContext) instance.getCaseContext();
      WritableLayerImpl layer =
          (WritableLayerImpl) mutableContext.writableLayer(ContextLayer.WORKING);
      layer.engineSet("cbrExperiences", serialised);
      layer.engineSet(
          "cbrBestSimilarity",
          experiences.stream().mapToDouble(RetrievedExperience::similarityScore).max().orElse(0.0));
      layer.engineSet("cbrMatchCount", experiences.size());
      layer.engineSet("cbrOutcomeConsistency", computeOutcomeConsistency(experiences));
      if (result.ensemble() != null) {
        Map<String, Object> ensembleMap =
            OBJECT_MAPPER.convertValue(
                result.ensemble(), new TypeReference<Map<String, Object>>() {});
        layer.engineSet("cbrEnsemble", ensembleMap);
      }
    }
  }
}
