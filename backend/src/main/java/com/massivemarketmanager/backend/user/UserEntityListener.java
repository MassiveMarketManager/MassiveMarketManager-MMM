package com.massivemarketmanager.backend.user;

import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;

import java.time.LocalDateTime;
import java.time.ZoneId;

public class UserEntityListener {

  @PrePersist
  public void prePersist(User user) {
    var now = LocalDateTime.now(ZoneId.systemDefault());
    user.setCreatedAt(now);
    user.setUpdatedAt(now);
    user.setEmail(normalizeEmail(user.getEmail()));
  }

  @PreUpdate
  public void preUpdate(User user) {
    user.setUpdatedAt(LocalDateTime.now(ZoneId.systemDefault()));
    user.setEmail(normalizeEmail(user.getEmail()));
  }

  private String normalizeEmail(String email) {
    // The same normalisation as everywhere else (EmailAddresses); locale-independent.
    return email == null ? null : EmailAddresses.normalize(email);
  }
}

