-- #102: how often a link was used to ask the breach database about a password. Refusing a password
-- does not use up the link, so without a limit one link could cause any number of outgoing requests.
ALTER TABLE email_verification_tokens ADD COLUMN password_lookups integer NOT NULL DEFAULT 0;

-- Passwords are stored with Argon2id now and other hashes cannot be read any more. Without a hash an
-- account is treated like an unknown address at sign-in: same time, same answer, nothing logged.
UPDATE users SET password_hash = NULL
WHERE password_hash IS NOT NULL AND password_hash NOT LIKE '$argon2id$%';
