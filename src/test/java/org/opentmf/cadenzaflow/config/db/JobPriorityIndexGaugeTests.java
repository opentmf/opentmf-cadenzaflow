package org.opentmf.cadenzaflow.config.db;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.opentmf.cadenzaflow.LogLines;

class JobPriorityIndexGaugeTests {

  private static final Duration INTERVAL = Duration.ofMinutes(5);

  private final AtomicLong now = new AtomicLong(1_000L);
  private final AtomicInteger reads = new AtomicInteger();

  @Test
  void theBootValueIsServedWithoutADatabaseReadWithinOneInterval() {
    JobPriorityIndexGauge gauge = new JobPriorityIndexGauge(true, () -> {
      reads.incrementAndGet();
      return false;
    }, INTERVAL, now::get);

    assertThat(gauge.value()).isEqualTo(1.0);
    now.addAndGet(INTERVAL.toNanos() - 1);
    assertThat(gauge.value()).isEqualTo(1.0);
    assertThat(reads).hasValue(0);
  }

  @Test
  void afterOneIntervalTheStateIsReadOnceAndServedUntilTheNext() {
    JobPriorityIndexGauge gauge = new JobPriorityIndexGauge(false, () -> {
      reads.incrementAndGet();
      return true;
    }, INTERVAL, now::get);

    now.addAndGet(INTERVAL.toNanos());

    assertThat(gauge.value()).as("an index created by hand is seen").isEqualTo(1.0);
    assertThat(gauge.value()).isEqualTo(1.0);
    assertThat(reads).hasValue(1);
  }

  @Test
  void aFailedRereadKeepsTheLastValueAndSaysSoInOneWarn() {
    JobPriorityIndexGauge gauge = new JobPriorityIndexGauge(true, () -> {
      reads.incrementAndGet();
      throw new SQLException("connection refused");
    }, INTERVAL, now::get);
    now.addAndGet(INTERVAL.toNanos());

    try (LogLines lines = LogLines.capture(JobPriorityIndexGauge.class)) {
      assertThat(gauge.value()).as("a failed read never turns the gauge to missing")
          .isEqualTo(1.0);
      lines.assertLine(Level.WARN,
          "Could not re-read the state of index {}: {} - the gauge {} keeps its last"
              + " value {}");
    }
    assertThat(reads).hasValue(1);
  }
}
