package com.massivemarketmanager.backend.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@ExtendWith(OutputCaptureExtension.class)
class ThrottledWarningTest {

  @Test
  void atMostOneLinePerIntervalWithTheNumberOfSuppressedOccurrences(CapturedOutput output) {
    var now = new Instant[] {Instant.parse("2026-12-18T10:00:00Z")};
    Clock clock = new Clock() {
      @Override public ZoneId getZone() { return ZoneOffset.UTC; }
      @Override public Clock withZone(ZoneId zone) { return this; }
      @Override public Instant instant() { return now[0]; }
    };
    var warning = new ThrottledWarning(LoggerFactory.getLogger(ThrottledWarningTest.class),
        "Something an outsider can trigger", Duration.ofMinutes(1), clock);

    for (int i = 0; i < 1000; i++) {
      warning.occurred("detail");
    }
    now[0] = now[0].plusSeconds(61);
    warning.occurred("detail");

    String log = output.getAll();
    assertThat(log.split("Something an outsider can trigger", -1)).hasSize(3); // two lines
    assertThat(log).contains("(detail; 0 more since the last warning)")
        .contains("(detail; 999 more since the last warning)");
  }
}
