"""Decides whether an image may be released, from the results of the scanner (scan.sh).

Not allowed: every critical vulnerability, and every high one that has a fix. Everything else is only listed, an
unknown severity at the top. For system packages the severity is the one of the distribution (Ubuntu, Alpine).

There are no exceptions for critical ones. exceptions.json holds the high ones accepted for a limited time, as a list of
  {"id": "CVE-2026-1", "package": "name", "reason": "why it does not matter here", "expires": "2027-01-31"}
An exception counts up to and including this day, at most 90 days ahead.
"""
import datetime
import json
import sys

LONGEST = datetime.timedelta(days=90)
ORDER = ["Critical", "High", "Medium", "Low", "Negligible"]


def read(path):
    with open(path, encoding="utf-8") as file:
        return json.load(file)


def read_exceptions(path, today):
    exceptions = {}
    for entry in read(path):
        if set(entry) != {"id", "package", "reason", "expires"} or not all(
                isinstance(v, str) and v.strip() for v in entry.values()):
            raise ValueError("every exception needs exactly id, package, reason and expires, as text")
        key = (entry["id"], entry["package"])
        if key in exceptions:
            raise ValueError(f"{key} is there twice")
        expires = datetime.date.fromisoformat(entry["expires"])
        if expires > today + LONGEST:
            raise ValueError(f"{key} expires more than {LONGEST.days} days ahead")
        exceptions[key] = (expires, entry["reason"])
    return exceptions


def cell(text):
    """Names come from packages of others: they must not change the report."""
    return "".join(c if c.isalnum() or c in " .,:;+~/@_()-" else "?" for c in str(text))


def main(name, found, packages, exceptions, today):
    matches = read(found)["matches"]
    if not isinstance(matches, list):
        raise ValueError("no list of matches")
    # The list also names single files.
    count = sum(c["type"] == "library" for c in read(packages)["components"])
    if count < 10:
        raise ValueError(f"the scanner saw only {count} packages in the image: this is no result")
    exceptions = read_exceptions(exceptions, today)

    rows, used = {}, set()
    for match in matches:
        vulnerability, package = match["vulnerability"], match["artifact"]
        severity, versions = vulnerability["severity"], vulnerability["fix"].get("versions") or []
        fixed = vulnerability["fix"]["state"] == "fixed" or bool(versions)
        ids = {vulnerability["id"], *(r["id"] for r in match.get("relatedVulnerabilities") or [])}
        bad = severity == "Critical" or severity == "High" and fixed
        verdict = "**not allowed**" if bad else ""
        for key in sorted(k for k in exceptions if k[0] in ids and k[1] == package["name"]):
            used.add(key)
            expires, reason = exceptions[key]
            if severity == "Critical":
                verdict += " no exceptions for critical"
            elif expires < today:
                verdict += f" exception expired on {expires}"
            elif bad:
                bad, verdict = False, f"exception until {expires}: {cell(reason)}"
        row = (ORDER.index(severity) if severity in ORDER else -1, vulnerability["id"], package["name"],
               package["version"])
        # The same row can come twice, e.g. once without and once with a fix: "not allowed" wins.
        if row not in rows or bad and not rows[row][0]:
            rows[row] = (bad, severity, ", ".join(versions) or ("yes" if fixed else "none known"), verdict)

    refused = sum(row[0] for row in rows.values())
    print(f"### {cell(name)}: {'NOT ALLOWED' if refused else 'allowed'}\n")
    print(f"{count} packages, {len(rows)} known vulnerabilities, {refused} of them not allowed.\n")
    if rows:
        print("| Severity | Vulnerability | Package | Version | Fix | |\n|---|---|---|---|---|---|")
    for (_, identifier, package, version), (_, severity, fix, verdict) in sorted(rows.items()):
        print(f"| {cell(severity)} | {cell(identifier)} | {cell(package)} | {cell(version)} "
              f"| {cell(fix)} | {verdict} |")
    for key in sorted(set(exceptions) - used):
        print(f"\nException without a match in this image: {cell(key[0])}, {cell(key[1])}")
    print()
    return 1 if refused else 0


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:], datetime.datetime.now(datetime.timezone.utc).date()))
