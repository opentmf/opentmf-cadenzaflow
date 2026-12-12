package org.opentmf.cadenzaflow.config.db;

import java.sql.SQLException;
import java.time.Duration;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The value of the gauge {@value #METER}: 1 while the job-priority index is present and
 * valid, 0 while it is missing or invalid.
 *
 * <p>The index's state is read from the database at most once per re-read interval; between
 * two reads the last value is served, so a scrape costs no database call and the value can be
 * as old as one interval. The first value is the plugin's own result at boot. A re-read that
 * fails keeps the last value and says so in one WARN; it never turns the gauge to missing.
 *
 * @author Cezmi Aslan
 */
final class JobPriorityIndexGauge {

  /** The gauge's name. */
  static final String METER = "cadenzaflow.job.priority.index.valid";

  private static final Logger log = LoggerFactory.getLogger(JobPriorityIndexGauge.class);

  /** Reads whether the index is present and valid now. */
  @FunctionalInterface
  interface ValidityReader {
    boolean read() throws SQLException;
  }

  private final ValidityReader reader;
  private final long intervalNanos;
  private final LongSupplier nanoTime;
  private double value;
  private long readAt;

  /**
   * @param validAtBoot the plugin's result at boot, served until the first re-read
   * @param reader reads the index's state from the database
   * @param interval the least time between two reads
   * @param nanoTime the clock, {@link System#nanoTime()} outside tests
   */
  JobPriorityIndexGauge(
      boolean validAtBoot, ValidityReader reader, Duration interval, LongSupplier nanoTime) {
    this.reader = reader;
    this.intervalNanos = interval.toNanos();
    this.nanoTime = nanoTime;
    this.value = validAtBoot ? 1.0 : 0.0;
    this.readAt = nanoTime.getAsLong();
  }

  /** The value to publish: re-read when the last read is at least one interval old. */
  synchronized double value() {
    long now = nanoTime.getAsLong();
    if (now - readAt >= intervalNanos) {
      readAt = now;
      try {
        value = reader.read() ? 1.0 : 0.0;
      } catch (SQLException | RuntimeException e) {
        log.warn("Could not re-read the state of index {}: {} - the gauge {} keeps its last"
                + " value {}",
            JobPriorityIndexPlugin.INDEX_NAME, e.getMessage(), METER, value);
      }
    }
    return value;
  }
}
