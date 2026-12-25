package com.massivemarketmanager.backend.auth;

import java.time.Instant;

/**
 * Application event: an exchanged refresh token was used again, and all sessions of the user have been
 * ended. For the security event of #171.
 *
 * <p>Published after the commit, so a listener that fails cannot bring the sessions back; the failure is
 * logged and the answer stays the same (TokenServiceImpl). Because there is no transaction any more, a
 * {@code @TransactionalEventListener} would never be called: use {@code @EventListener}.
 */
public record RefreshTokenReused(Long userId, Instant at) {
}
