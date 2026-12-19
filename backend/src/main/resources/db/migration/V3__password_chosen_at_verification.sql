-- #102 (design D16): the password is chosen when the e-mail address is confirmed, not at sign-up.
-- Sign-up only proves access to the mailbox; until then an account has no password at all.

-- A pending account has no password. Existing pending rows may hold a sign-up password from the
-- previous design; it is dropped, the owner chooses one with the link.
ALTER TABLE users ALTER COLUMN password_hash DROP NOT NULL;
UPDATE users SET password_hash = NULL WHERE account_status = 'PENDING';

-- Attempts no longer carry a password.
ALTER TABLE email_verification_tokens DROP COLUMN password_hash;

-- What a token may be used for: a sign-up link must never work as a password-reset link (#220)
-- and the other way round.
ALTER TABLE email_verification_tokens ADD COLUMN purpose varchar(32) NOT NULL DEFAULT 'SIGN_UP';
ALTER TABLE email_verification_tokens ALTER COLUMN purpose DROP DEFAULT;
ALTER TABLE email_verification_tokens
    ADD CONSTRAINT ck_evt_purpose CHECK (purpose IN ('SIGN_UP', 'PASSWORD_RESET'));

-- When the link was created: rows are kept for a day after that, so an older link of a confirmed
-- account can still answer "already confirmed", then deleted.
ALTER TABLE email_verification_tokens
    ADD COLUMN created_at timestamp(6) with time zone NOT NULL DEFAULT now();
ALTER TABLE email_verification_tokens ALTER COLUMN created_at DROP DEFAULT;

-- Wrong e-mail addresses entered with this link; the link stops working after a few, so a leaked
-- link cannot be combined with guessing the owner's address.
ALTER TABLE email_verification_tokens ADD COLUMN failed_checks integer NOT NULL DEFAULT 0;

DROP INDEX ix_evt_user_expires;
CREATE INDEX ix_evt_user_purpose_created ON email_verification_tokens (user_id, purpose, created_at);
