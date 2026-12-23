# Rules for "Sign in with ..." (OAuth 2.0 / OpenID Connect)

These rules apply to any sign-in through an external identity provider. Read them before adding one.

Connecting a provider identity to a local account is a common source of account takeover. In a pre-hijacking attack (Sudhodanan & Paverd, 2022) the attacker creates or prepares an account for the victim's address before the victim uses it, and keeps access after the victim starts using it.

---

## Accepted identities
- Only **providers on a fixed list** are accepted, and for each one it is checked beforehand how it verifies e-mail addresses.  
  `email_verified = true` is only worth as much as the provider's own check.
- Only identities with a **verified e-mail address** (`email_verified = true`) are accepted.  
  An unverified address does not show that the person at the provider controls it.
- After linking, the user is identified by the provider's **issuer** and **`sub`**, never by the e-mail address.  
  An address can change or pass to another person.

---

## Existing accounts

### `PENDING`
- A verified provider address **may activate** the account. While registration is closed, this also needs a valid invitation (see [Closed registration](#closed-registration)).
- Activation **voids the account's sign-up links**, so that a link from an earlier sign-up attempt cannot be used on the activated account.

### `ACTIVE` with a password
- The provider identity is **never merged automatically**: a matching address alone does not show that the account and the identity belong to the same person.
- Linking requires **signing in with the password first**, or a password reset.

### `BLOCKED` or `DELETED`
- The account is **never linked, activated or signed in** through a provider, even if the provider was linked before.
- The answer **does not reveal the state** of the account.

---

## Closed registration
While registration is closed:
- Signing in through a provider **does not create an account**.
- A `PENDING` account is activated **only if it has a valid invitation**.

---

## Notices
- **Every newly linked sign-in method** triggers a notice to the account's e-mail address, so the owner learns of a link they did not make.

---

## Tests
An implementation needs a test for each rule, including the refusals:
- [ ] An identity from a provider that is not on the list is refused, also with `email_verified = true`.
- [ ] An unverified address is rejected.
- [ ] A linked user is found by issuer and `sub`, also after the address has changed.
- [ ] A `PENDING` account is activated and its sign-up links no longer work.
- [ ] An `ACTIVE` account with a password is not linked without that password or a password reset.
- [ ] A `BLOCKED` or `DELETED` account is neither linked nor activated, and the answer does not reveal its state.
- [ ] For an account linked while `ACTIVE` and blocked or deleted later, sign-in through the provider is refused without revealing the state.
- [ ] While registration is closed, no account is created, and a `PENDING` account without a valid invitation stays `PENDING`.
- [ ] A newly linked sign-in method sends a notice.
- [ ] An `ACTIVE` account without a password is not linked automatically to a further provider.

---

## Open question
- How is a further provider linked to an `ACTIVE` account **without a password**?  
  Until this is decided: **never link automatically**.
