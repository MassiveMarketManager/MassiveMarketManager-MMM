"""Decides whether an image may be released, from the results of the scanner (scan.sh).

Not allowed: every critical vulnerability, and every high one that has a fix. For the packages of Ubuntu the scanner
takes the severity from Ubuntu. If the general database (NVD) says critical and the scanner something lower, the
vulnerability is not allowed once it has a fix; without one it is marked in the report. Everything else is only
listed, an unknown severity at the top.

exceptions.json holds the vulnerabilities accepted for a limited time, as a list of
  {"id": "CVE-2026-1", "package": "name", "reason": "why it is accepted",
   "accepted": "2027-01-20", "expires": "2027-01-31"}
An exception counts up to and including the last day, for both images. From the first day to the last it may be at
most 14 days if the scanner or NVD says critical, otherwise 90.
"""
import datetime
import json
import re
import sys

LONGEST = datetime.timedelta(days=90)
LONGEST_CRITICAL = datetime.timedelta(days=14)
ORDER = ["Critical", "High", "Medium", "Low", "Negligible"]
PACKAGES = {"ubuntu": "deb", "alpine": "apk"}


def read(path):
    with open(path, encoding="utf-8") as file:
        return json.load(file)


def system(results):
    """Name and version of the system in the image."""
    name, version = results["distro"]["name"], results["distro"]["version"]
    if name not in PACKAGES or not re.fullmatch(r"[0-9]+(\.[0-9]+)+", version):
        raise ValueError(f"not a system this scan knows: {cell(name)} {cell(version)}")
    return name, version


def control(found):
    """An old openssl for the same system. It has many known vulnerabilities, some of them critical in NVD: if the
    scanner does not find them, it would be silent about the packages of the image too."""
    name, version = system(read(found))
    return f"pkg:{PACKAGES[name]}/{name}/openssl@0.1?distro={name}-{version}"


def critical_in_nvd(match):
    return any(r["namespace"].startswith("nvd:") and r["severity"] == "Critical"
               for r in match.get("relatedVulnerabilities") or [])


def check_control(found, control_results):
    name, version = system(found)
    if system(control_results) != (name, version):
        raise ValueError("the control is for another system")
    # For an unknown version of Alpine the scanner takes the entries of other versions: only those of this one count.
    prefix = f"{name}:distro:{name}:"
    known = {m["vulnerability"]["namespace"] for m in control_results["matches"]}
    if not any(n.startswith(prefix) and f"{version}.".startswith(n.removeprefix(prefix) + ".") for n in known):
        raise ValueError(f"the database of the scanner does not know {name} {version}: this is no result")
    if not any(critical_in_nvd(m) for m in control_results["matches"]):
        raise ValueError("the scanner gives no severities of NVD: this is no result")


def read_exceptions(path, today):
    exceptions = {}
    for entry in read(path):
        if set(entry) != {"id", "package", "reason", "accepted", "expires"} or not all(
                isinstance(v, str) and v.strip() for v in entry.values()):
            raise ValueError("every exception needs exactly id, package, reason, accepted and expires, as text")
        key = (entry["id"], entry["package"])
        if key in exceptions:
            raise ValueError(f"{key} is there twice")
        accepted, expires = (datetime.date.fromisoformat(entry[k]) for k in ("accepted", "expires"))
        if accepted > today:
            raise ValueError(f"{key} is accepted in the future")
        if expires > accepted + LONGEST:
            raise ValueError(f"{key} is longer than {LONGEST.days} days")
        exceptions[key] = (accepted, expires, entry["reason"])
    return exceptions


def cell(text):
    """Names come from packages of others: they must not change the report."""
    return "".join(c if c.isalnum() or c in " .,:;+~/@_()-" else "?" for c in str(text))


def main(name, found, packages, control_results, exceptions, today):
    results = read(found)
    matches = results["matches"]
    if not isinstance(matches, list):
        raise ValueError("no list of matches")
    check_control(results, read(control_results))
    # The list also names single files.
    libraries = [c.get("purl", "") for c in read(packages)["components"] if c["type"] == "library"]
    for kind in (PACKAGES[results["distro"]["name"]], "maven"):
        count = sum(purl.startswith(f"pkg:{kind}/") for purl in libraries)
        if count < 10:
            raise ValueError(f"the scanner saw only {count} packages of the kind {kind}: this is no result")
    exceptions = read_exceptions(exceptions, today)

    rows, used = {}, set()
    for match in matches:
        vulnerability, package = match["vulnerability"], match["artifact"]
        severity, versions = vulnerability["severity"], vulnerability["fix"].get("versions") or []
        fixed = vulnerability["fix"]["state"] == "fixed" or bool(versions)
        ids = {vulnerability["id"], *(r["id"] for r in match.get("relatedVulnerabilities") or [])}
        critical = severity == "Critical" or critical_in_nvd(match)
        bad = severity == "Critical" or fixed and (critical or severity == "High")
        verdict = "**not allowed**" if bad else ""
        for key in sorted(k for k in exceptions if k[0] in ids and k[1] == package["name"]):
            used.add(key)
            accepted, expires, reason = exceptions[key]
            if expires < today:
                verdict += f" exception expired on {expires}"
            elif critical and expires > accepted + LONGEST_CRITICAL:
                verdict += f" exception for a critical one: at most {LONGEST_CRITICAL.days} days"
            elif bad:
                bad, verdict = False, f"exception until {expires}: {cell(reason)}"
        if critical and severity != "Critical":
            verdict = f"**critical in NVD** {verdict}".rstrip()
        # What is critical anywhere stands at the top.
        order = -1 if severity not in ORDER else 0 if critical else ORDER.index(severity)
        row = (order, vulnerability["id"], package["name"], package["version"])
        # The same row can come twice, e.g. once without and once with a fix: "not allowed" wins.
        if row not in rows or bad and not rows[row][0]:
            rows[row] = (bad, severity, ", ".join(versions) or ("yes" if fixed else "none known"), verdict)

    refused = sum(row[0] for row in rows.values())
    print(f"### {cell(name)}: {'NOT ALLOWED' if refused else 'allowed'}\n")
    print(f"{len(libraries)} packages, {len(rows)} known vulnerabilities, {refused} of them not allowed.\n")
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
    if sys.argv[1] == "control":
        print(control(*sys.argv[2:]))
    else:
        sys.exit(main(*sys.argv[1:], datetime.datetime.now(datetime.timezone.utc).date()))
