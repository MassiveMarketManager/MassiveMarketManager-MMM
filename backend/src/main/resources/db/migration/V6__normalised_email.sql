-- #102: users.email holds only the normalised form the application works with (EmailAddresses: lower
-- case, ASCII, strict syntax). The unique constraint compares exact text: without this rule, a write
-- that bypasses the application could store "Alice@example.com" next to "alice@example.com", or an
-- address its owner could never sign in with.
--
-- Same rule as EmailAddresses.isValid; EmailConstraintPostgresTest compares the two. Length: at most
-- 254 by the column type, at most 64 before the "@". COLLATE "C": a-z means exactly these letters,
-- whatever the language settings of the database.
--
-- If this migration fails, rows violate the rule and nothing has been changed. Decide per account;
-- lower-casing blindly could collide with another account.
ALTER TABLE users ADD CONSTRAINT ck_users_email_normalised CHECK (
    position('@' IN email) <= 65
    AND email COLLATE "C" ~ '^[a-z0-9!#$%&''*+/=?^_`{|}~-]+(\.[a-z0-9!#$%&''*+/=?^_`{|}~-]+)*@[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$'
);
