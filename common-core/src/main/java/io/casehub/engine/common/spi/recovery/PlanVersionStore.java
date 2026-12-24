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
package io.casehub.engine.common.spi.recovery;

import io.casehub.engine.planning.execution.PlanVersion;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Blocking SPI for plan version persistence. Stores immutable snapshots of the case plan at each
 * adaptation cycle, enabling version history, rollback, and audit.
 *
 * <p>Implementations handle their own transactions. tenancyId is explicit on all tenant-scoped
 * methods. {@link #evict(UUID)} is cross-tenant (keyed by globally unique caseId).
 */
public interface PlanVersionStore {
  void store(PlanVersion version, String tenancyId);

  List<PlanVersion> getHistory(UUID caseId, String tenancyId);

  Optional<PlanVersion> getVersion(UUID caseId, int version, String tenancyId);

  Optional<PlanVersion> getLatest(UUID caseId, String tenancyId);

  void evict(UUID caseId);
}
