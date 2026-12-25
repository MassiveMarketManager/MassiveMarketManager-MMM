package com.massivemarketmanager.backend.auth;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.massivemarketmanager.backend.user.User;
import jakarta.persistence.*;
import lombok.*;

import java.time.Instant;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@Entity
@Table(name = "refresh_token", indexes = {
    @Index(name = "ix_refresh_user", columnList = "user_id"),
    @Index(name = "ix_refresh_token_hash", columnList = "token_hash")
})
public class RefreshToken {
  @Id
  @GeneratedValue(strategy = GenerationType.IDENTITY)
  private Long id;

  @ManyToOne(fetch = FetchType.LAZY)
  @JoinColumn(name = "user_id", nullable = false)
  private User user;

  @JsonIgnore
  @Column(nullable = false, length = 200)
  private String tokenHash;

  @Column(nullable = false)
  private Instant expiresAt;

  @Column(nullable = false)
  private Instant createdAt;

  @Column(nullable = false)
  private boolean revoked;
}
