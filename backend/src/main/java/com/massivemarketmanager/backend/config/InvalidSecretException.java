package com.massivemarketmanager.backend.config;

/** A required secret is missing or does not meet its format or length rules. Never carries the value. */
public class InvalidSecretException extends IllegalStateException {

  private final String secretName;
  private final String problem;

  public InvalidSecretException(String secretName, String problem) {
    super(secretName + " " + problem);
    this.secretName = secretName;
    this.problem = problem;
  }

  public String getSecretName() {
    return secretName;
  }

  public String getProblem() {
    return problem;
  }
}
