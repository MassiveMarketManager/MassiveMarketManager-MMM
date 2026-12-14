package com.massivemarketmanager.backend.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.boot.diagnostics.FailureAnalysis;

class InvalidSecretFailureAnalyzerTest {

  @Test
  void reportsTheVariableAndWhatToDo() {
    var cause = new InvalidSecretException("JWT_SECRET", "must decode to at least 32 bytes, but has 4");
    var failure = new BeanCreationException("tokenServiceImpl", "Invocation of init method failed", cause);

    FailureAnalysis analysis = new InvalidSecretFailureAnalyzer().analyze(failure);

    assertThat(analysis).isNotNull();
    assertThat(analysis.getDescription())
        .isEqualTo("The secret JWT_SECRET must decode to at least 32 bytes, but has 4.");
    assertThat(analysis.getAction()).contains("JWT_SECRET").contains("backend/env.example");
  }
}
