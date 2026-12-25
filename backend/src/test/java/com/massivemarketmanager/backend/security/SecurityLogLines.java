package com.massivemarketmanager.backend.security;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.slf4j.LoggerFactory;

/** The lines {@link SecurityLog} writes during a test; can also fail like a broken appender. */
public final class SecurityLogLines extends AppenderBase<ILoggingEvent>
    implements BeforeEachCallback, AfterEachCallback {

  private final List<String> lines = new CopyOnWriteArrayList<>();
  private volatile Predicate<String> failing = _ -> false;

  public List<String> all() {
    return List.copyOf(lines);
  }

  /** For tests that do not control the clock. */
  public List<String> withoutTime() {
    return lines.stream().map(line -> line.replaceFirst("^at=\\S+Z ", "")).toList();
  }

  public void clear() {
    lines.clear();
  }

  public void failFor(Predicate<String> line) {
    failing = line;
  }

  /** Keeps thousands of lines out of the output of the build. */
  void onlyHere() {
    logger().setAdditive(false);
  }

  /** Not append(): AppenderBase would catch the exception. */
  @Override
  public void doAppend(ILoggingEvent event) {
    if (failing.test(event.getFormattedMessage())) {
      throw new IllegalStateException("the disk is full");
    }
    lines.add(event.getFormattedMessage());
  }

  @Override
  protected void append(ILoggingEvent event) {
    // see doAppend
  }

  @Override
  public void beforeEach(ExtensionContext context) {
    start();
    logger().addAppender(this);
  }

  @Override
  public void afterEach(ExtensionContext context) {
    logger().detachAppender(this);
    logger().setAdditive(true);
  }

  private static Logger logger() {
    return (Logger) LoggerFactory.getLogger(SecurityLog.LOGGER);
  }
}
