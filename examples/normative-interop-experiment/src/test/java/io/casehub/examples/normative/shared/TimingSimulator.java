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

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class TimingSimulator {

  private static final Pattern ELAPSED_PATTERN = Pattern.compile("\\[elapsed:\\s*(\\d+)m]");

  private final Instant incidentStart;
  private Duration maxElapsed = Duration.ZERO;
  private final Map<String, String> openTasks = new ConcurrentHashMap<>();

  public TimingSimulator(Instant incidentStart) {
    this.incidentStart = incidentStart;
  }

  public void recordStatus(String agentId, String content) {
    Matcher m = ELAPSED_PATTERN.matcher(content);
    if (m.find()) {
      Duration elapsed = Duration.ofMinutes(Long.parseLong(m.group(1)));
      if (elapsed.compareTo(maxElapsed) > 0) {
        maxElapsed = elapsed;
      }
    }
  }

  public void recordOpenTask(String agentId, String taskName) {
    openTasks.put(agentId, taskName);
  }

  public void recordTaskComplete(String agentId) {
    openTasks.remove(agentId);
  }

  public Duration getSimulatedElapsed() {
    return maxElapsed;
  }

  public Instant getSimulatedNow() {
    return incidentStart.plus(maxElapsed);
  }

  public Optional<SlaBreach> checkSlaBreach(Duration threshold) {
    if (maxElapsed.compareTo(threshold) > 0) {
      for (Map.Entry<String, String> entry : openTasks.entrySet()) {
        return Optional.of(new SlaBreach(entry.getKey(), incidentStart.plus(threshold)));
      }
    }
    return Optional.empty();
  }

  public record SlaBreach(String agentId, Instant breachTime) {}
}
