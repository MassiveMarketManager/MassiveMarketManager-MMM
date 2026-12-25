package com.massivemarketmanager.backend.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import lombok.*;
import org.hibernate.annotations.OnDelete;
import org.hibernate.annotations.OnDeleteAction;

import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "refresh_token", indexes = {
    @Index(name = "ix_refresh_token_session", columnList = "session_id"),
    @Index(name = "ux_refresh_token_hash", columnList = "token_hash", unique = true)
})
public class RefreshToken {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "session_id", nullable = false)
  @OnDelete(action = OnDeleteAction.CASCADE)
  private Session session;

  @JsonIgnore
  @Column(nullable = false, length = 200)
  private String tokenHash;

  @Column(nullable = false)
  private Instant expiresAt;

  @Column(nullable = false)
  private Instant createdAt;

  /** Set once, by {@link RefreshTokenRepository#exchange}. The row stays, so a second use is noticed. */
  private Instant exchangedAt;
}
