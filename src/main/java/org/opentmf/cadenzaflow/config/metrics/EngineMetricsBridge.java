package org.opentmf.cadenzaflow.config.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.cadenzaflow.bpm.engine.ManagementService;
import org.cadenzaflow.bpm.engine.ProcessEngine;
import org.cadenzaflow.bpm.engine.RuntimeService;
import org.cadenzaflow.bpm.engine.impl.cfg.ProcessEngineConfigurationImpl;
import org.cadenzaflow.bpm.engine.impl.metrics.reporter.DbMetricsReporter;
import org.cadenzaflow.bpm.engine.management.Metrics;
import org.cadenzaflow.bpm.engine.management.MetricsQuery;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Bridges the engine's built-in BPM metrics (ACT_RU_METER_LOG) and a few live counts
 * into Micrometer, so they appear on /actuator/prometheus alongside the JVM/HTTP
 * families. Without this bridge the engine metrics are only reachable via
 * {@code engine-rest/metrics}.
 *
 * <p>Each meter resolves lazily at scrape time (one bounded engine query per meter),
 * so an idle scrape interval costs a handful of aggregate queries. Disable with
 * {@code cadenzaflow.metrics.engine-bridge.enabled=false}.</p>
 *
 * <p>The nine counters read THIS engine's rows only (its metrics reporter id), plus the
 * count it has not flushed yet, so a sum over several pods is the real total. Their value
 * never falls: the engine's flush takes the count out of memory before its rows are
 * committed, and a read inside that gap would otherwise look like a restart. A read below
 * the published value is counted on {@value #READ_BELOW_HELD} and named once per flush
 * period at WARN.</p>
 */
@Component
@ConditionalOnProperty(name = "cadenzaflow.metrics.engine-bridge.enabled",
    havingValue = "true", matchIfMissing = true)
public class EngineMetricsBridge implements MeterBinder {

  private static final Logger log = LoggerFactory.getLogger(EngineMetricsBridge.class);

  private static final String PREFIX = "cadenzaflow.engine.";

  static final String READ_BELOW_HELD = PREFIX + "counter.read.below.held";

  /** The engine's own flush period, used when the engine does not report one. */
  private static final long DEFAULT_FLUSH_PERIOD_MILLIS = 15 * 60 * 1000L;

  /** Micrometer meter name -> engine metric name (cumulative sums, monotonic). */
  private static final Map<String, String> ENGINE_SUMS = Map.of(
      PREFIX + "root.process.instance.start", Metrics.ROOT_PROCESS_INSTANCE_START,
      PREFIX + "activity.instance.start", Metrics.ACTIVTY_INSTANCE_START,
      PREFIX + "activity.instance.end", Metrics.ACTIVTY_INSTANCE_END,
      PREFIX + "job.successful", Metrics.JOB_SUCCESSFUL,
      PREFIX + "job.failed", Metrics.JOB_FAILED,
      PREFIX + "job.acquisition.attempt", Metrics.JOB_ACQUISITION_ATTEMPT,
      PREFIX + "job.acquired.success", Metrics.JOB_ACQUIRED_SUCCESS,
      PREFIX + "job.acquired.failure", Metrics.JOB_ACQUIRED_FAILURE,
      PREFIX + "job.execution.rejected", Metrics.JOB_EXECUTION_REJECTED);

  private final ProcessEngine processEngine;

  public EngineMetricsBridge(ProcessEngine processEngine) {
    this.processEngine = processEngine;
  }

  /**
   * Registers the engine meters. Micrometer's own extension point: Spring Boot applies
   * every {@link MeterBinder} bean to each registry it creates, so the binding happens
   * once per registry rather than once in a constructor that would have to receive one.
   */
  @Override
  public void bindTo(MeterRegistry registry) {
    ManagementService managementService = processEngine.getManagementService();
    RuntimeService runtimeService = processEngine.getRuntimeService();
    DbMetricsReporter dbReporter = dbMetricsReporter();
    String reporterId = reporterIdOf(dbReporter);
    long flushPeriodMillis = flushPeriodMillisOf(dbReporter);

    if (reporterId == null) {
      log.info("The engine has no metrics reporter id; the engine counters read the rows of"
          + " every engine on this database, so a sum over several pods counts each pod's"
          + " work once per pod");
    }

    ENGINE_SUMS.forEach((meterName, engineMetric) -> {
      Counter readsBelow = Counter.builder(READ_BELOW_HELD)
          .tag("meter", meterName)
          .description("Reads of an engine counter that came in below its published value:"
              + " counts lost or not yet flushed")
          .register(registry);
      HeldSum held = new HeldSum(meterName, readsBelow, flushPeriodMillis,
          () -> sumOf(managementService, engineMetric, reporterId));
      FunctionCounter.builder(meterName, held, HeldSum::read)
          .description("Engine metric " + engineMetric + " of this engine (cumulative)")
          .register(registry);
    });

    Gauge.builder(PREFIX + "process.instances.active", runtimeService,
            rs -> rs.createProcessInstanceQuery().count())
        .description("Currently running process instances")
        .register(registry);

    Gauge.builder(PREFIX + "incidents.open", runtimeService,
            rs -> rs.createIncidentQuery().count())
        .description("Currently open incidents")
        .register(registry);
  }

  private static long sumOf(ManagementService managementService, String engineMetric,
      String reporterId) {
    MetricsQuery query = managementService.createMetricsQuery().name(engineMetric);
    if (reporterId != null) {
      query = query.reporter(reporterId);
    }
    return query.sum();
  }

  private DbMetricsReporter dbMetricsReporter() {
    if (processEngine.getProcessEngineConfiguration()
        instanceof ProcessEngineConfigurationImpl configuration) {
      return configuration.getDbMetricsReporter();
    }
    return null;
  }

  private static String reporterIdOf(DbMetricsReporter dbReporter) {
    if (dbReporter == null || dbReporter.getMetricsCollectionTask() == null) {
      return null;
    }
    return dbReporter.getMetricsCollectionTask().getReporter();
  }

  private static long flushPeriodMillisOf(DbMetricsReporter dbReporter) {
    if (dbReporter == null || dbReporter.getReportingIntervalInSeconds() <= 0) {
      return DEFAULT_FLUSH_PERIOD_MILLIS;
    }
    return dbReporter.getReportingIntervalInSeconds() * 1000L;
  }

  /** One counter's published value: the highest sum read so far. */
  private static final class HeldSum {

    private final String meterName;
    private final Counter readsBelow;
    private final long flushPeriodMillis;
    private final LongSupplier source;
    private final AtomicLong held = new AtomicLong(Long.MIN_VALUE);
    private final AtomicLong lastWarnMillis = new AtomicLong(Long.MIN_VALUE);

    HeldSum(String meterName, Counter readsBelow, long flushPeriodMillis,
        LongSupplier source) {
      this.meterName = meterName;
      this.readsBelow = readsBelow;
      this.flushPeriodMillis = flushPeriodMillis;
      this.source = source;
    }

    double read() {
      long value = source.getAsLong();
      long before = held.getAndAccumulate(value, Math::max);
      if (before != Long.MIN_VALUE && value < before) {
        readsBelow.increment();
        warnOncePerFlushPeriod(value, before);
        return before;
      }
      return Math.max(before, value);
    }

    private void warnOncePerFlushPeriod(long value, long published) {
      long now = System.currentTimeMillis();
      long last = lastWarnMillis.get();
      boolean due = last == Long.MIN_VALUE || now - last >= flushPeriodMillis;
      if (due && lastWarnMillis.compareAndSet(last, now)) {
        log.warn("Engine counter {} read {} below its published value {}; it stays at {}"
                + " until the stored sum passes it (counts lost or not yet flushed)",
            meterName, value, published, published);
      }
    }
  }
}
