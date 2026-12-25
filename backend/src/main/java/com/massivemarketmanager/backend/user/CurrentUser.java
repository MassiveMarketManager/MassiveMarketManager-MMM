package com.massivemarketmanager.backend.user;

/** Who sends the request, and in which session: the principal of every request with an access token. */
public record CurrentUser(Long id, UserRole role, Long sessionId) {
}
