# Invitations

Accounts are created by invitation, and public sign-up is closed. For local development you can open the sign-up API with `DEV_PUBLIC_SIGN_UP=open` in `backend/.env`. The website has no sign-up form.

## Invite somebody or revoke an invitation

The application has to be running, in dev or prod, because it sends the mail.

```bash
cd backend
bash ops/invitations.sh invite   # or: revoke
```

The command asks for the e-mail address and for a confirmation. Type the address there. Never pass it as an argument or through `echo`, because it would stay in the history of your shell.

The link in the mail is valid for 24 hours. An invitation can be revoked until it is used.

| Exit code | Meaning |
|---|---|
| 0 | done |
| 1 | failed |
| 2 | wrong usage or address |
| 4 | not confirmed |
| 5 | nothing changed, the message says why |

## Confirm an account without the frontend

In dev the mail lands in Mailpit at [http://localhost:8025](http://localhost:8025). Take the `token` from the link in the mail and call `POST /api/auth/verify` with this JSON body:

```json
{"token": "...", "email": "...", "password": "..."}
```

Never put the token into the URL of a request, because URLs end up in access logs.

## If no mail arrives

- The command only puts the mail into a queue, and the application sends it. If the mail server does not accept it, the application tries again for about an hour and a half.
- After the last attempt the invitation is void. Only the application log says so, with the text "Gave up sending an auth e-mail" and without the address. In this case invite again.
- A failed attempt is logged with the text "Sending an auth e-mail failed". If several mails fail shortly after each other, not every one gets a line of its own, for both texts. The next line with the same text says how many were left out.
- If the log says nothing, you cannot conclude that the mail was sent. The application does not log a mail that the mail server accepted. It does not log either that it dropped a mail because the invitation was revoked, had expired in the queue, or the account was no longer waiting for its confirmation.
- In this case check that the application is running, then the address, the spam folder and the log of the mail provider. If the provider does not know the mail after two hours, invite again. If the command says that there are already two valid invitations, revoke them first.
