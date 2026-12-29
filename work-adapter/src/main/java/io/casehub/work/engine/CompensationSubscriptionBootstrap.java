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
package io.casehub.work.engine;

import static io.casehub.platform.api.identity.TenancyConstants.PLATFORM_TENANT_ID;

import io.casehub.qhorus.api.notification.NotificationSeverity;
import io.casehub.qhorus.api.subscription.EventFieldDescriptor;
import io.casehub.qhorus.api.subscription.EventTypeDescriptor;
import io.casehub.qhorus.api.subscription.EventTypeRegistry;
import io.casehub.qhorus.api.subscription.NotificationTarget;
import io.casehub.qhorus.api.subscription.NotificationTemplate;
import io.casehub.qhorus.api.subscription.Subscription;
import io.casehub.qhorus.api.subscription.SubscriptionInput;
import io.casehub.qhorus.api.subscription.SubscriptionScope;
import io.casehub.qhorus.api.subscription.SubscriptionStore;
import io.casehub.qhorus.api.subscription.TargetType;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.jboss.logging.Logger;

public class CompensationSubscriptionBootstrap {

  private static final Logger LOG = Logger.getLogger(CompensationSubscriptionBootstrap.class);
  private static final String OWNER_ID = "system:compensation";
  private static final String COMPENSATION_PREFIX = "io.casehub.engine.case.compensation.";
  private static final String WORK_COMPENSATION_PREFIX = "io.casehub.work.workitem.compensation_";

  private final Optional<SubscriptionStore> subscriptionStore;
  private final Optional<EventTypeRegistry> eventTypeRegistry;

  public CompensationSubscriptionBootstrap(
      Optional<SubscriptionStore> subscriptionStore,
      Optional<EventTypeRegistry> eventTypeRegistry) {
    this.subscriptionStore = subscriptionStore;
    this.eventTypeRegistry = eventTypeRegistry;
  }

  public void init() {
    if (subscriptionStore.isEmpty()) {
      return;
    }
    SubscriptionStore store = subscriptionStore.get();

    Set<String> existing =
        store
            .findAllEnabled()
            .filter(
                s ->
                    s.eventType().startsWith(COMPENSATION_PREFIX)
                        || s.eventType().startsWith(WORK_COMPENSATION_PREFIX))
            .map(Subscription::eventType)
            .collect(Collectors.toSet());

    registerWorkSubscription(
        store,
        existing,
        "started",
        "assigneeId",
        "WorkItem compensation started",
        NotificationSeverity.WARNING);
    registerWorkSubscription(
        store,
        existing,
        "completed",
        "assigneeId",
        "WorkItem compensation completed",
        NotificationSeverity.INFO);

    registerCaseSubscription(
        store,
        existing,
        "started",
        "Case compensation started: {caseDefinitionName}",
        NotificationSeverity.URGENT);
    registerCaseSubscription(
        store,
        existing,
        "completed",
        "Case compensation completed: {caseDefinitionName}",
        NotificationSeverity.INFO);
    registerCaseSubscription(
        store,
        existing,
        "faulted",
        "Case compensation FAULTED: {caseDefinitionName}",
        NotificationSeverity.URGENT);

    eventTypeRegistry.ifPresent(this::registerCaseEventTypes);
  }

  private void registerWorkSubscription(
      SubscriptionStore store,
      Set<String> existing,
      String suffix,
      String targetField,
      String titlePattern,
      NotificationSeverity severity) {
    String eventType = WORK_COMPENSATION_PREFIX + suffix;
    if (existing.contains(eventType)) {
      return;
    }
    try {
      store.store(
          new SubscriptionInput(
              OWNER_ID,
              PLATFORM_TENANT_ID,
              "work.compensation." + suffix,
              eventType,
              List.of(),
              List.of(new NotificationTarget(TargetType.EVENT_FIELD, targetField)),
              false,
              new NotificationTemplate(
                  titlePattern,
                  null,
                  severity,
                  "work.compensation." + suffix,
                  null,
                  "workitem",
                  "workItemId",
                  "actor",
                  null),
              true,
              SubscriptionScope.SYSTEM));
      LOG.infof("Registered compensation subscription for %s", eventType);
    } catch (Exception e) {
      LOG.warnf(
          "Failed to register compensation subscription for %s: %s", eventType, e.getMessage());
    }
  }

  private void registerCaseSubscription(
      SubscriptionStore store,
      Set<String> existing,
      String suffix,
      String titlePattern,
      NotificationSeverity severity) {
    String eventType = COMPENSATION_PREFIX + suffix;
    if (existing.contains(eventType)) {
      return;
    }
    try {
      store.store(
          new SubscriptionInput(
              OWNER_ID,
              PLATFORM_TENANT_ID,
              "case.compensation." + suffix,
              eventType,
              List.of(),
              List.of(new NotificationTarget(TargetType.EVENT_FIELD, "actorId")),
              false,
              new NotificationTemplate(
                  titlePattern,
                  null,
                  severity,
                  "case.compensation." + suffix,
                  null,
                  "case",
                  "caseId",
                  "actorId",
                  null),
              true,
              SubscriptionScope.SYSTEM));
      LOG.infof("Registered compensation subscription for %s", eventType);
    } catch (Exception e) {
      LOG.warnf(
          "Failed to register compensation subscription for %s: %s", eventType, e.getMessage());
    }
  }

  private void registerCaseEventTypes(EventTypeRegistry registry) {
    List<EventFieldDescriptor> fields =
        List.of(
            new EventFieldDescriptor("caseId", "Case ID", "string"),
            new EventFieldDescriptor("caseDefinitionName", "Case Definition", "string"),
            new EventFieldDescriptor("caseStatus", "Case Status", "string"),
            new EventFieldDescriptor("actorId", "Actor", "string"));
    for (CaseCompensationEvent.Kind kind : CaseCompensationEvent.Kind.values()) {
      String eventType = "io.casehub.engine.case.compensation." + kind.name().toLowerCase();
      String displayName = "Case compensation " + kind.name().toLowerCase();
      registry.register(new EventTypeDescriptor(eventType, displayName, null, fields));
    }
    LOG.info("Registered 3 case compensation event types with subscription engine");
  }
}
