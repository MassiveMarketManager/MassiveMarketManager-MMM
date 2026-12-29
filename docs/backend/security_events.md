# Security events

The application writes security events to its log, with the logger `security-events` and the level INFO. `application.properties` sets this level for the logger itself, so a general one such as `LOGGING_LEVEL_ROOT=WARN` does not switch the events off. `LOGGING_THRESHOLD_CONSOLE` does: it filters the whole output, so do not set it above INFO. Most events are one line each; some are counted, see below. Other tools read these lines, so treat the format as an interface: change this page together with `SecurityLog`.

```
at=2026-12-25T15:40:00Z event=SIGN_IN outcome=FAILURE reason=INVALID_CREDENTIALS user=17 session=- client=203.0.113.7 count=1
```

In the output, the usual prefix of the application log (time, level, thread, logger) comes before `at=`. Select the lines by the logger `security-events`, never by searching for text such as `event=`: other log lines could contain text from a request, so somebody could imitate an event there.

## Fields

Every line has all fields, always in this order. `-` means unknown or not applicable, in a counted event also that the line leaves this detail out ([Counted events](#counted-events)).

| Field | Meaning |
|---|---|
| `at` | when the line was written, in UTC and whole seconds. For a counted event this is not the time of the event, which was up to a minute earlier |
| `event` | see below |
| `outcome` | `SUCCESS` or `FAILURE` |
| `reason` | why it failed, `-` for a success |
| `user` | id of the account, if it was known without an extra database query |
| `session` | id of the session |
| `client` | IPv4 address, or `v6/64:` and the first 16 hex digits of an IPv6 address, or `unknown` if there was no public address. Only in counted events also `v6/48:` and the first 12 hex digits, or `-` |
| `count` | how many events the line stands for, 1 except for counted events |

A line never contains a password, a token, a hash of one, an e-mail address or any other text from the client.

The lines are personal data all the same: they connect a client address and a time with the id of an account. Store, share and delete them accordingly.

## Events

| Event | Reasons |
|---|---|
| `REGISTRATION` | `ERROR` (the client still gets the usual answer); counted: `SIGN_UP_CLOSED` (the overall limit is used up) |
| `EMAIL_VERIFICATION` | `INVALID_LINK`, `INVALID_LINK_OR_EMAIL`, `LINK_EXPIRED`, `ALREADY_CONFIRMED`, `PASSWORD_COMPROMISED`, `BUSY`; counted: `INVALID_LINK` of an unknown link |
| `SIGN_IN` | `ACCOUNT_BLOCKED`, `ACCOUNT_DELETED`, `ACCOUNT_CHANGED`; counted: `INVALID_CREDENTIALS`, `BUSY`, `SIGN_IN_PAUSED`, `WRONG_PASSWORD_LIMIT` |
| `TOKEN_REFRESH` | counted: `INVALID_REFRESH_TOKEN`, `REFRESH_TOKEN_ALREADY_EXCHANGED`, `INVALID_INACTIVITY` |
| `TOKEN_REUSED` | `ALL_SESSIONS_ENDED` |
| `SIGN_OUT` | none, only successes are logged |
| `ACCESS_TOKEN_REJECTED` (counted) | `EXPIRED`, `INVALID`, `SESSION_OVER` (also if the account is blocked or deleted) |
| `CSRF_REFUSED` (counted) | `MISSING` (no usable CSRF cookie), `INVALID` (the header does not match the cookie) |

- `REGISTRATION` with `SUCCESS` means that the request was accepted. It does not say whether the address was new.
- `REGISTRATION` does not appear at all while public sign-up is closed (`app.auth.public-sign-up`, the default). `SIGN_UP_CLOSED` is something else: public sign-up is open, but its overall limit is used up.
- `BUSY` means that the server could not check or hash a password at that moment. The user is always `-`.
- `ACCOUNT_CHANGED` means that the password was right but the account changed during the sign-in, for example because of a new password. The client gets the same answer as for `BUSY`.
- `SIGN_IN_PAUSED` means that this client has to wait before it can try the same e-mail address again, because of wrong passwords. `WRONG_PASSWORD_LIMIT` means that the budget of wrong passwords for all addresses together is used up. For both reasons this client did not always send them itself: in an IPv6 network (/48) wrong passwords are also counted for the whole network, so they can come from neighbours. Successful sign-ins can use up the budget too, because each account gets only a limited number of attempts back. For both reasons no password was checked, so even the right one is refused, and the answer does not name the reason.
- A refresh token that is used again gives two lines: `TOKEN_REUSED` at once, and `TOKEN_REFRESH` with `INVALID_REFRESH_TOKEN`, which is counted and follows within a minute.
- `OTHER` is a reason that has no name yet. If you see it, add the name to `SecurityLog`.

## Counted events

These events can come in large numbers. So there is one line per minute for each client and reason, with the number in `count`:

- `ACCESS_TOKEN_REJECTED`, all reasons
- `CSRF_REFUSED`, all reasons
- `SIGN_IN` with `INVALID_CREDENTIALS`, `BUSY`, `SIGN_IN_PAUSED` or `WRONG_PASSWORD_LIMIT`
- `REGISTRATION` with `SIGN_UP_CLOSED`
- `TOKEN_REFRESH`, all failures
- `EMAIL_VERIFICATION` with `INVALID_LINK`, if the link is unknown

`user` and `session` are `-`, with these exceptions:

- `ACCESS_TOKEN_REJECTED` with `SESSION_OVER`, and `TOKEN_REFRESH` if the request had a genuine refresh cookie: one line for each user, session and client
- `SIGN_IN` with `INVALID_CREDENTIALS`, if the address has an account: one line for each user and client

All other failures are single lines, also `INVALID_LINK` of a known link.

Each reason of each event has at most 100 lines a minute and one common line. If it occurs with and without a known user, it has them twice. Of the 100, one user and one IPv6 network (/48) can have 5 with all details. What goes beyond is added up:

- with a known user, in one line for the user, with `session=-` and `client=-`
- otherwise, in one line for the network, with `client=v6/48:...`
- if the 100 lines are used up and there is no such line yet, in the common line, with `-` for all three, even if the user is known

So every event is in exactly one `count`, unless counts are lost. The counts are also written when the application shuts down normally. The counts since the last lines are lost if the process ends in another way: if it is killed, runs out of memory or ends itself with [exit code 70](local_setup.md#exit-code-70-of-the-backend). A line that cannot be written is lost too. The ordinary log can then say "A security event was not logged", but it does not always do so: if it says nothing, lines can be lost all the same.

Counted lines are written up to a minute after the events, all others at once. So the order of the lines is not always the order of the events: the line of a successful sign-in can stand before the line of the wrong passwords that came before it.

## For alarms

- `WRONG_PASSWORD_LIMIT` looks like somebody guessing across many accounts. It can also be a large office behind one address, or a script that signs in very often. Set the alarm on the reason itself, not on a high `count`: the number stays small, because the ordinary sign-in limit answers most of the further requests and those are not logged.
- `SIGN_IN_PAUSED` is often one person who forgot a password, or a script with an old one. A high `count` or many clients at once look like guessing.
- `TOKEN_REUSED` can mean a stolen token. It can also be a browser that never received the answer to its last refresh.
- `REFRESH_TOKEN_ALREADY_EXCHANGED` is usually harmless: a page asked twice within a few seconds.
- `ACCESS_TOKEN_REJECTED` with `EXPIRED` is normal: it also happens when a page was left open.
- `client=-` with `user=-` is the common line of a counted event: there were too many different lines in that minute, so the details were left out. The user can have been known all the same.
- `client=-` with a user stands for the events of this user that got no line with all details. Usually these are further sessions or clients; for `INVALID_CREDENTIALS`, further clients that tried this account.

## Not logged

- 403 while public sign-up is closed
- 403 for a request from a foreign origin (CORS). At the session endpoints the CSRF token is checked first, so such a request can still be a `CSRF_REFUSED`.
- 429, when an ordinary request limit is used up. Only the two refusals after wrong passwords are logged, see `SIGN_IN`.
- 400 for a request that is not valid
- 500, which the ordinary application log reports
- the check of a sign-up link without using it (`/api/auth/verify/check`)
- a sign-out that did not end any session
- requests without an access token
- the invitation command, which writes to the table `security_events`
