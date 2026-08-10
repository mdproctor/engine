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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TimingSimulatorTest {

  @Test
  void parsesElapsedTimeFromStatusContent() {
    var sim = new TimingSimulator(Instant.parse("2026-04-28T14:03:22Z"));
    sim.recordStatus("rollback", "Attempting schema rollback [elapsed: 5m]");
    assertEquals(Duration.ofMinutes(5), sim.getSimulatedElapsed());
  }

  @Test
  void tracksMaxElapsed() {
    var sim = new TimingSimulator(Instant.parse("2026-04-28T14:03:22Z"));
    sim.recordStatus("diagnosis", "Root cause found [elapsed: 15m]");
    sim.recordStatus("rollback", "Attempting rollback [elapsed: 10m]");
    assertEquals(
        Duration.ofMinutes(15), sim.getSimulatedElapsed(), "Should track max elapsed, not last");
  }

  @Test
  void detectsSlaBreach() {
    var sim = new TimingSimulator(Instant.parse("2026-04-28T14:03:22Z"));
    sim.recordStatus("communication", "Waiting for scope [elapsed: 31m]");
    sim.recordOpenTask("communication", "user-notification");
    var breach = sim.checkSlaBreach(Duration.ofMinutes(30));
    assertTrue(breach.isPresent());
    assertEquals("communication", breach.get().agentId());
  }

  @Test
  void noBreachWhenUnderThreshold() {
    var sim = new TimingSimulator(Instant.parse("2026-04-28T14:03:22Z"));
    sim.recordStatus("diagnosis", "Investigating [elapsed: 10m]");
    sim.recordOpenTask("diagnosis", "root-cause-analysis");
    var breach = sim.checkSlaBreach(Duration.ofMinutes(30));
    assertTrue(breach.isEmpty());
  }

  @Test
  void completedTaskNotCountedForBreach() {
    var sim = new TimingSimulator(Instant.parse("2026-04-28T14:03:22Z"));
    sim.recordStatus("communication", "Waiting [elapsed: 35m]");
    sim.recordOpenTask("communication", "user-notification");
    sim.recordTaskComplete("communication");
    var breach = sim.checkSlaBreach(Duration.ofMinutes(30));
    assertTrue(breach.isEmpty(), "Completed task should not breach");
  }

  @Test
  void simulatedNowCalculatesFromStart() {
    var start = Instant.parse("2026-04-28T14:03:22Z");
    var sim = new TimingSimulator(start);
    sim.recordStatus("agent", "Working [elapsed: 20m]");
    assertEquals(start.plus(Duration.ofMinutes(20)), sim.getSimulatedNow());
  }
}
