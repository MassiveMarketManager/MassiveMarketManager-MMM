"""Builds src/main/resources/passwords/common-long-passwords.txt (used by PasswordBlocklist).

    python build_blocklist.py <xato-net-10-million-passwords-1000000.txt> <output>

Source: SecLists (MIT License, Copyright (c) 2018 Daniel Miessler), commit
c205c36a445bff37f8e58a9ec829105cd4975c58,
Passwords/Common-Credentials/xato-net-10-million-passwords-1000000.txt

Only passwords our length rule would accept are kept (15 to 128 characters). The output holds
truncated SHA-256 digests, not the passwords: they were typed by real people and contain names and
e-mail addresses, which do not belong in a public repository.
"""
import hashlib
import sys
import unicodedata

SOURCE_SHA256 = "424a3e03a17df0a2bc2b3ca749d81b04e79d59cb7aeec8876a5a3f308d0caf51"

source, output = sys.argv[1:3]
with open(source, "rb") as f:
    raw = f.read()
if hashlib.sha256(raw).hexdigest() != SOURCE_SHA256:
    sys.exit("not the pinned source file")

passwords = {unicodedata.normalize("NFC", line).lower() for line in raw.decode("utf-8").splitlines()}
digests = sorted(hashlib.sha256(p.encode("utf-8")).hexdigest()[:16] for p in passwords if 15 <= len(p) <= 128)
with open(output, "w", encoding="ascii", newline="\n") as f:
    f.write("\n".join(digests) + "\n")
print(len(digests), "entries")
