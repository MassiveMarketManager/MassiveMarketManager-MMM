package com.massivemarketmanager.backend.auth;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;
import lombok.*;

/**
 * A mail waiting in the outbox. Written in the same transaction as the change that needs it and
 * deleted once sent, so mails are neither lost (full queue, SMTP outage, restart) nor sent for a
 * change that was rolled back.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"recipient", "token"})
@Entity
@Table(name = "auth_mail_outbox", indexes = {
    @Index(name = "ix_auth_mail_outbox_due", columnList = "next_attempt_at"),
    @Index(name = "ix_auth_mail_outbox_token", columnList = "token_id")})
public class AuthMail {

  public enum Kind {
    /** Link to confirm the address and choose a password; the token is generated when sending. */
    SIGN_UP_LINK,
    /** The same link for somebody we invited (#244). */
    INVITATION_LINK,
    /** Someone signed up with the address of an existing active account. */
    SIGN_UP_NOTICE,
    /** The address was confirmed and a password set. */
    ACCOUNT_ACTIVATED
  }

  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, length = 32)
  private Kind kind;

  @Column(nullable = false, length = 254)
  private String recipient;

  /** For SIGN_UP_LINK and INVITATION_LINK only. */
  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "token_id")
  private EmailVerificationToken token;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private Instant nextAttemptAt;

  /** Failed sending attempts; a claim alone does not count. */
  @Column(nullable = false)
  private int attempts;

  /** Set by the worker that claimed the row; only that worker may complete it. */
  private UUID claimId;
}
