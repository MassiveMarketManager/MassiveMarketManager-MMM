-- #102: each sign-up attempt keeps its own password until the address is confirmed, so a later
-- attempt by someone else cannot replace the password or invalidate the owner's link. The token
-- column has held the SHA-256 of the token since #102 and is renamed accordingly.
--
-- Existing rows held plain UUID tokens and no password; they cannot be verified under the new rules.
DELETE FROM email_verification_tokens;

ALTER TABLE email_verification_tokens RENAME COLUMN token TO token_hash;
ALTER TABLE email_verification_tokens RENAME CONSTRAINT idx_evt_token TO ux_evt_token_hash;
ALTER TABLE email_verification_tokens ADD COLUMN password_hash varchar(255) NOT NULL;

-- Live attempts are counted per user on every sign-up.
CREATE INDEX ix_evt_user_expires ON email_verification_tokens (user_id, expires_at);
