# Security events

The application writes security events to its log, with the logger `security-events` and the level INFO. Each event is one line. Other tools read these lines, so treat the format as an interface: change this page together with `SecurityLog`.

```
at=2026-12-25T15:40:00Z event=SIGN_IN outcome=FAILURE reason=INVALID_CREDENTIALS user=17 session=- client=203.0.113.7 count=1
```

In the output, the usual prefix of the application log (time, level, thread, logger) comes before `at=`. Select the lines by the logger `security-events`, never by searching for text such as `event=`: other log lines could contain text from a request, so somebody could imitate an event there.

## Fields

Every line has all fields, always in this order. `-` means unknown or not applicable.

| Field | Meaning |
|---|---|
| `at` | when the line was written, in UTC and whole seconds |
| `event` | see below |
| `outcome` | `SUCCESS` or `FAILURE` |
| `reason` | why it failed, `-` for a success |
| `user` | id of the account, if it was known without an extra database query |
| `session` | id of the session |
| `client` | IPv4 address, or `v6/64:` and the first 16 hex digits of an IPv6 address, or `unknown` if there was no public address |
| `count` | how many events the line stands for, 1 except for counted events |

A line never contains a password, a token, a hash of one, an e-mail address or any other text from the client.

## Events

| Event | Reasons |
|---|---|
| `REGISTRATION` | `ERROR` (the client still gets the usual answer), `SIGN_UP_CLOSED` (the overall limit is used up) |
| `EMAIL_VERIFICATION` | `INVALID_LINK`, `INVALID_LINK_OR_EMAIL`, `LINK_EXPIRED`, `ALREADY_CONFIRMED`, `PASSWORD_COMPROMISED`, `BUSY` |
| `SIGN_IN` | `INVALID_CREDENTIALS`, `ACCOUNT_BLOCKED`, `ACCOUNT_DELETED`, `BUSY`; counted: `SIGN_IN_PAUSED`, `WRONG_PASSWORD_LIMIT` |
| `TOKEN_REFRESH` | `INVALID_REFRESH_TOKEN`, `REFRESH_TOKEN_ALREADY_EXCHANGED`, `INVALID_INACTIVITY` |
| `TOKEN_REUSED` | `ALL_SESSIONS_ENDED` |
| `SIGN_OUT` | none, only successes are logged |
| `ACCESS_TOKEN_REJECTED` (counted) | `EXPIRED`, `INVALID`, `SESSION_OVER` (also if the account is blocked or deleted) |
| `CSRF_REFUSED` (counted) | `MISSING` (no usable CSRF cookie), `INVALID` (the header does not match the cookie) |

- `REGISTRATION` with `SUCCESS` means that the request was accepted. It does not say whether the address was new.
- `BUSY` means that the server could not check or hash a password at that moment. `SIGN_IN` also has it if the password was right but the account changed during the sign-in, for example because of a new password. The user is always `-`.
- `SIGN_IN_PAUSED` means that this client has to wait before it can try the same e-mail address again, because of wrong passwords. `WRONG_PASSWORD_LIMIT` means that the budget of wrong passwords for all addresses together is used up. This client did not always send them itself: an IPv6 network (/48) also has a common budget, which neighbours can use up. Successful sign-ins can use it up too, because each account gets only a limited number of attempts back. For both reasons no password was checked, so even the right one is refused, and the answer does not name the reason.
- A refresh token that is used again gives two lines, `TOKEN_REUSED` and `TOKEN_REFRESH` with `INVALID_REFRESH_TOKEN`.
- `OTHER` is a reason that has no name yet. If you see it, add the name to `SecurityLog`.

## Counted events

Anybody can cause these events in large numbers, without an account or a genuine token. So there is one line per minute for each client and reason, with the number in `count`. `user` and `session` are always `-`. These five kinds are counted:

- `ACCESS_TOKEN_REJECTED`, all reasons
- `CSRF_REFUSED`, all reasons
- `SIGN_IN` with `SIGN_IN_PAUSED` or `WRONG_PASSWORD_LIMIT`
- `TOKEN_REFRESH` with `INVALID_REFRESH_TOKEN`, if the request had no genuine refresh cookie
- `EMAIL_VERIFICATION` with `INVALID_LINK`, if the link is unknown

With a genuine refresh cookie or a known link, the last two are single lines with the user. All other failures are single lines too.

At most 100 combinations of client and reason are counted separately for each event. The rest is added up in one line per reason with `client=-`. The counts are also written when the application shuts down, but they are lost if it is killed.

## For alarms

- `WRONG_PASSWORD_LIMIT` looks like somebody guessing across many accounts. It can also be a large office behind one address, or a script that signs in very often. Set the alarm on the reason itself, not on a high `count`: the number stays small, because the ordinary sign-in limit answers most of the further requests and those are not logged.
- `SIGN_IN_PAUSED` is often one person who forgot a password, or a script with an old one. A high `count` or many clients at once look like guessing.
- `TOKEN_REUSED` can mean a stolen token. It can also be a browser that never received the answer to its last refresh.
- `REFRESH_TOKEN_ALREADY_EXCHANGED` is usually harmless: a page asked twice within a few seconds.
- `ACCESS_TOKEN_REJECTED` with `EXPIRED` is normal: it also happens when a page was left open.
- `client=-` in a counted event means that very many clients caused it in the same minute. They can all belong to one IPv6 network with many addresses.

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
