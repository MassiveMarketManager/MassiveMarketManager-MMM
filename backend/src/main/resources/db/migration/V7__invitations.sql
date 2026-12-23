-- #244: accounts by invitation. An invitation is a link of its own kind, valid for longer than a
-- sign-up link and usable while public sign-up is closed.
ALTER TABLE email_verification_tokens DROP CONSTRAINT ck_evt_purpose;
ALTER TABLE email_verification_tokens
    ADD CONSTRAINT ck_evt_purpose CHECK (purpose IN ('SIGN_UP', 'INVITATION', 'PASSWORD_RESET'));

ALTER TABLE auth_mail_outbox DROP CONSTRAINT ck_auth_mail_outbox_kind;
ALTER TABLE auth_mail_outbox ADD CONSTRAINT ck_auth_mail_outbox_kind
    CHECK (kind IN ('SIGN_UP_LINK', 'INVITATION_LINK', 'SIGN_UP_NOTICE', 'ACCOUNT_ACTIVATED'));

-- What the invitation command did, without the e-mail address. In the database, because the log of a
-- one-shot container disappears with it. The application role may only read and add rows
-- (afterMigrate.sql).
CREATE TABLE security_events (
    id          bigint GENERATED ALWAYS AS IDENTITY,
    event       varchar(32)                 NOT NULL,
    -- No foreign key on purpose: it would keep unconfirmed accounts from being deleted.
    user_id     bigint                      NOT NULL,
    occurred_at timestamp(6) with time zone NOT NULL,
    CONSTRAINT pk_security_events PRIMARY KEY (id),
    CONSTRAINT ck_security_events_event CHECK (event IN ('INVITED', 'INVITATION_REVOKED'))
);
