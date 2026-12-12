package org.opentmf.cadenzaflow.config.metrics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opentmf.cadenzaflow.LogLines;
import org.slf4j.LoggerFactory;

/**
 * The engine's flush takes a pod's count out of memory before its rows are committed, so a
 * scrape inside that gap reads a lower sum than the scrape before. A counter that falls is a
 * restart to Prometheus, so the bridge publishes the highest value it has read, and counts and
 * names every read that came in below it: a counter that stays flat while that count rises
 * means counts were lost or not yet flushed.
 */
class EngineMetricsBridgeNeverFallsTests {

  private static final String ROOT_STARTS = "cadenzaflow.engine.root.process.instance.start";
  private static final String READ_BELOW = "cadenzaflow.engine.counter.read.below.held";

  private final Logger bridgeLog = (Logger) LoggerFactory.getLogger(EngineMetricsBridge.class);
  private final ListAppender<ILoggingEvent> logged = new ListAppender<>();
  private SimpleMeterRegistry registry;

  @BeforeEach
  void captureTheBridgesLog() {
    logged.start();
    bridgeLog.addAppender(logged);
  }

  @AfterEach
  void release() {
    bridgeLog.detachAppender(logged);
    if (registry != null) {
      registry.close();
    }
  }

  /** An engine whose stored sum reads the given values, one per scrape, for every meter. */
  private FunctionCounter rootStartsOver(long... reads) {
    ProcessEngine engine = mock(ProcessEngine.class, RETURNS_DEEP_STUBS);
    Long[] rest = new Long[reads.length - 1];
    for (int i = 1; i < reads.length; i++) {
      rest[i - 1] = reads[i];
    }
    when(engine.getManagementService().createMetricsQuery().name(anyString()).sum())
        .thenReturn(reads[0], rest);
    when(engine.getManagementService().createMetricsQuery().name(anyString())
            .reporter(anyString()).sum())
        .thenReturn(reads[0], rest);

    registry = new SimpleMeterRegistry();
    new EngineMetricsBridge(engine).bindTo(registry);
    return registry.find(ROOT_STARTS).functionCounter();
  }

  private double readsBelow() {
    Counter below = registry.find(READ_BELOW).tag("meter", ROOT_STARTS).counter();
    return below == null ? 0.0 : below.count();
  }

  @Test
  void aReadInsideTheFlushGap_doesNotGoBelowTheReadBefore() {
    FunctionCounter rootStarts = rootStartsOver(100L, 90L, 120L);

    assertThat(rootStarts.count()).isEqualTo(100.0);
    assertThat(rootStarts.count()).isEqualTo(100.0);
    assertThat(rootStarts.count()).isEqualTo(120.0);
    assertThat(readsBelow()).as("one read came in below the held value").isEqualTo(1.0);
  }

  @Test
  void anEngineWithoutAReporterId_saysAtInfoThatTheCountersReadEveryEnginesRows() {
    rootStartsOver(100L);

    LogLines.assertLine(logged.list, Level.INFO,
        "The engine has no metrics reporter id; the engine counters read the rows of"
            + " every engine on this database, so a sum over several pods counts each pod's"
            + " work once per pod");
  }

  @Test
  void readsBelowTheHeldValue_writeOneWarnPerFlushPeriod() {
    FunctionCounter rootStarts = rootStartsOver(100L, 90L, 80L);

    rootStarts.count();
    rootStarts.count();
    rootStarts.count();

    assertThat(readsBelow()).isEqualTo(2.0);
    assertThat(logged.list)
        .filteredOn(e -> e.getLevel() == Level.WARN)
        .as("two reads below within one flush period name it once")
        .hasSize(1)
        .first()
        .satisfies(e -> assertThat(e.getFormattedMessage()).contains(ROOT_STARTS));
    LogLines.assertLine(logged.list, Level.WARN,
        "Engine counter {} read {} below its published value {}; it stays at {}"
            + " until the stored sum passes it (counts lost or not yet flushed)");
  }
}
