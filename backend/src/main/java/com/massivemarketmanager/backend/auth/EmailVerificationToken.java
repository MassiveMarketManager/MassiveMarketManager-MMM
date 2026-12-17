package com.massivemarketmanager.backend.auth;


import com.massivemarketmanager.backend.user.User;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Getter
@Setter
@AllArgsConstructor
@NoArgsConstructor
@Builder
@ToString
@Entity
@Table(name = "email_verification_tokens",
        indexes = {@Index(name = "ux_evt_token_hash", columnList = "token_hash", unique = true),
                   @Index(name = "ix_evt_user_expires", columnList = "user_id, expires_at")})
public class EmailVerificationToken {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** SHA-256 (hex) of the token sent by mail; the token itself is never stored. */
    @Column(name = "token_hash", nullable = false, unique = true, length = 128)
    private String tokenHash;

    /**
     * Password hash of the sign-up attempt that issued this token. It becomes the account's
     * password only when this token is verified, so attempts cannot overwrite each other.
     */
    @ToString.Exclude
    @Column(name = "password_hash", nullable = false)
    private String passwordHash;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id")
    private User user;

    @Column(nullable = false)
    private Instant expiresAt;

    @Column(nullable = false)
    private boolean used = false;

    private Instant usedAt;
}
