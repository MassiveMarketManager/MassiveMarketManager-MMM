package com.massivemarketmanager.backend.auth;


import com.fasterxml.jackson.annotation.JsonIgnore;
import com.massivemarketmanager.backend.user.User;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

/** A token sent by e-mail; one row per sign-up attempt (or, later, password reset request). */
@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
@ToString(exclude = {"tokenHash", "user"}) // no secret material, no lazy load in a log line
@Entity
@Table(name = "email_verification_tokens",
        indexes = {@Index(name = "ux_evt_token_hash", columnList = "token_hash", unique = true),
                   @Index(name = "ix_evt_user_purpose_created", columnList = "user_id, purpose, created_at")})
public class EmailVerificationToken {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** SHA-256 (hex) of the token sent by mail; the token itself is never stored. */
    @JsonIgnore
    @Column(name = "token_hash", nullable = false, unique = true, length = 128)
    private String tokenHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private TokenPurpose purpose;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id")
    private User user;

    @Column(nullable = false)
    private Instant createdAt;

    @Column(nullable = false)
    private Instant expiresAt;

    /** Used, or void: another link of the same account was used, or the invitation was revoked. */
    @Column(nullable = false)
    private boolean used = false;

    private Instant usedAt;

    /** Wrong e-mail addresses entered with this link. */
    @Column(nullable = false)
    private int failedChecks = 0;

    /** Passwords this link made the server ask the breach database about. */
    @Column(nullable = false)
    private int passwordLookups = 0;
}
