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

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import org.junit.jupiter.api.Test;

class UseTest {

  @Test
  void defaultConstructor_initializesEmptySets() {
    Use use = new Use();
    assertThat(use.getSecrets()).isEmpty();
    assertThat(use.getConfigMaps()).isEmpty();
  }

  @Test
  void setSecrets_replacesExistingSet() {
    Use use = new Use();
    use.setSecrets(Set.of("openai", "anthropic"));
    assertThat(use.getSecrets()).containsExactlyInAnyOrder("openai", "anthropic");
  }

  @Test
  void setConfigMaps_replacesExistingSet() {
    Use use = new Use();
    use.setConfigMaps(Set.of("app-config", "feature-flags"));
    assertThat(use.getConfigMaps()).containsExactlyInAnyOrder("app-config", "feature-flags");
  }

  @Test
  void equals_sameContent_isEqual() {
    Use a = new Use();
    a.setSecrets(Set.of("s1"));
    a.setConfigMaps(Set.of("c1"));

    Use b = new Use();
    b.setSecrets(Set.of("s1"));
    b.setConfigMaps(Set.of("c1"));

    assertThat(a).isEqualTo(b);
    assertThat(a.hashCode()).isEqualTo(b.hashCode());
  }

  @Test
  void equals_differentSecrets_isNotEqual() {
    Use a = new Use();
    a.setSecrets(Set.of("s1"));

    Use b = new Use();
    b.setSecrets(Set.of("s2"));

    assertThat(a).isNotEqualTo(b);
  }

  @Test
  void equals_differentConfigMaps_isNotEqual() {
    Use a = new Use();
    a.setConfigMaps(Set.of("c1"));

    Use b = new Use();
    b.setConfigMaps(Set.of("c2"));

    assertThat(a).isNotEqualTo(b);
  }

  @Test
  void equals_bothEmpty_isEqual() {
    assertThat(new Use()).isEqualTo(new Use());
  }

  @Test
  void equals_null_isNotEqual() {
    assertThat(new Use()).isNotEqualTo(null);
  }

  @Test
  void equals_sameInstance_isEqual() {
    Use use = new Use();
    assertThat(use).isEqualTo(use);
  }

  @Test
  void hashCode_consistentForEqualObjects() {
    Use a = new Use();
    a.setSecrets(Set.of("openai"));
    a.setConfigMaps(Set.of("app-config"));

    Use b = new Use();
    b.setSecrets(Set.of("openai"));
    b.setConfigMaps(Set.of("app-config"));

    assertThat(a.hashCode()).isEqualTo(b.hashCode());
  }

  @Test
  void toString_containsFieldValues() {
    Use use = new Use();
    use.setSecrets(Set.of("openai"));
    use.setConfigMaps(Set.of("app-config"));

    String s = use.toString();
    assertThat(s).contains("openai");
    assertThat(s).contains("app-config");
  }

  @Test
  void toString_emptyUse_doesNotThrow() {
    assertThat(new Use().toString()).isNotNull();
  }
}
