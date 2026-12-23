package com.massivemarketmanager.backend.auth;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

/**
 * What the invitation command did (#244). In the database, because the log of a one-shot container
 * disappears with it. The application role may only add and read rows (afterMigrate.sql).
 */
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Immutable
@Entity
@Table(name = "security_events")
public class SecurityEvent {

  public enum Kind {
    INVITED,
    INVITATION_REVOKED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Enumerated(EnumType.STRING)
  @Column(name = "event", nullable = false, length = 32)
  private Kind kind;

  /** Only the number, no relation: the account may be deleted, the event stays. Never the address. */
  @Column(nullable = false)
  private Long userId;

  @Column(nullable = false)
  private Instant occurredAt;

  SecurityEvent(Kind kind, Long userId, Instant occurredAt) {
    this.kind = kind;
    this.userId = userId;
    this.occurredAt = occurredAt;
  }
}
