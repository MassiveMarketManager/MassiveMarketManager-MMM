package com.massivemarketmanager.backend.config;

import org.springframework.boot.diagnostics.AbstractFailureAnalyzer;
import org.springframework.boot.diagnostics.FailureAnalysis;

/**
 * Turns an {@link InvalidSecretException} during startup into a short "APPLICATION FAILED TO
 * START" report instead of a long stack trace. Registered in META-INF/spring.factories.
 */
public class InvalidSecretFailureAnalyzer extends AbstractFailureAnalyzer<InvalidSecretException> {

  @Override
  protected FailureAnalysis analyze(Throwable rootFailure, InvalidSecretException cause) {
    return new FailureAnalysis(
        "The secret " + cause.getSecretName() + " " + cause.getProblem() + ".",
        "Generate a new value for " + cause.getSecretName()
            + " as described in backend/env.example and set it; do not reuse a known or example value.",
        cause);
  }
}
