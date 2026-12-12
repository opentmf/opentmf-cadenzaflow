package org.opentmf.cadenzaflow.config.sso;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RefusedLoginsTests {

  @AfterEach
  void installNone() {
    RefusedLogins.install(RefusedLogins.NONE);
  }

  @Test
  void theInstalledCounterIsTheOneLastInstalled() {
    RefusedLogins counted = new RefusedLogins(new SimpleMeterRegistry());

    RefusedLogins.install(counted);

    assertThat(RefusedLogins.installed()).isSameAs(counted);
  }

  @Test
  void withoutARegistryNothingIsCountedAndNothingFails() {
    RefusedLogins none = new RefusedLogins(null);

    assertThatCode(() -> {
      for (RefusedLogins.Reason reason : RefusedLogins.Reason.values()) {
        none.count(reason);
        RefusedLogins.NONE.count(reason);
      }
    }).doesNotThrowAnyException();
  }

  @Test
  void everyReasonHasItsSeriesAtZero_taggedByItsLowerCaseName() {
    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    new RefusedLogins(registry);

    assertThat(registry.find(RefusedLogins.METER).counters())
        .extracting(counter -> counter.getId().getTag(RefusedLogins.REASON_TAG))
        .containsExactlyInAnyOrder(
            "cross_origin", "no_user_claim", "not_user_token", "invalid_id_token",
            "reauthorize_expired", "authorize_failed", "unknown_user");
    assertThat(registry.find(RefusedLogins.METER).counters())
        .extracting(Counter::count)
        .containsOnly(0.0);
  }
}
