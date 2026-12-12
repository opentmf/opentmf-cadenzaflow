package org.opentmf.cadenzaflow;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import org.slf4j.LoggerFactory;

/**
 * The log lines one class writes during a test, and the check that pins a line an operator acts
 * on: its level and its fixed words. The fixed words are the line's message template, the pattern
 * with its {@code {}} placeholders before any value is filled in, so the check holds whatever the
 * values are and still tells apart two lines that start with the same words.
 */
public final class LogLines implements AutoCloseable {

  private final Logger logger;
  private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

  private LogLines(Class<?> source) {
    logger = (Logger) LoggerFactory.getLogger(source);
    appender.start();
    logger.addAppender(appender);
  }

  /** Starts collecting the lines the given class logs; {@link #close()} stops it. */
  public static LogLines capture(Class<?> source) {
    return new LogLines(source);
  }

  /** The lines collected so far, oldest first. */
  public List<ILoggingEvent> events() {
    return List.copyOf(appender.list);
  }

  /** Exactly one collected line has the given template, and it is written at the given level. */
  public void assertLine(Level level, String template) {
    assertLine(events(), level, template);
  }

  /**
   * Exactly one of the given lines has the given template, and it is written at the given level.
   * A line whose fixed words changed no longer matches, and the failure lists what was written.
   */
  public static void assertLine(List<ILoggingEvent> events, Level level, String template) {
    List<ILoggingEvent> matching =
        events.stream().filter(event -> template.equals(event.getMessage())).toList();
    List<String> written =
        events.stream().map(event -> event.getLevel() + " " + event.getMessage()).toList();
    assertThat(matching)
        .as("one line with the fixed text \"%s\"; written: %s", template, written)
        .hasSize(1);
    assertThat(matching.get(0).getLevel())
        .as("the level of \"%s\"", template)
        .isEqualTo(level);
  }

  @Override
  public void close() {
    logger.detachAppender(appender);
    appender.stop();
  }
}
