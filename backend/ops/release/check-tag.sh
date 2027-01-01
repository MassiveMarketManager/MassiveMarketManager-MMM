#!/usr/bin/env bash
# Decides whether a tag may become a release: bash ops/release/check-tag.sh <tag>
# Needs the whole history and all branches of origin. The tagged commit must be checked out.
#
#   v1.2.3          release, only on release-*
#   v1.2.3-hotfix   hotfix, only on hotfix-* (another one for the same version: v1.2.3-hotfix.2)
#   v1.2.3-rc.1     rehearsal, on dev or release-*; its version is not compared with the files
set -euo pipefail

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

[ "$#" -eq 1 ] || fail "Usage: bash ops/release/check-tag.sh <tag>"
tag="$1"
cd -- "$(git -C "$(dirname -- "${BASH_SOURCE[0]}")" rev-parse --show-toplevel)"

number='(0|[1-9][0-9]*)'
version="v$number\.$number\.$number"
if [[ "$tag" =~ ^$version$ ]]; then
  branches=('release-*')
elif [[ "$tag" =~ ^$version-hotfix(\.$number)?$ ]]; then
  branches=('hotfix-*')
elif [[ "$tag" =~ ^$version-rc\.$number$ ]]; then
  branches=('dev' 'release-*')
else
  fail "Not a tag for a release: expected v1.2.3, v1.2.3-hotfix or v1.2.3-rc.1."
fi

commit="$(git rev-parse --verify 'HEAD^{commit}')"
[ "$(git rev-parse --verify "refs/tags/$tag^{commit}")" = "$commit" ] || fail "The tag $tag is not on the commit that is checked out."

# --first-parent: only commits that were the state of the branch itself, not those of branches merged into it.
found=""
while read -r branch; do
  history="$(git rev-list --first-parent "$branch")"
  if grep -qxF "$commit" <<< "$history"; then
    found="$branch"
  fi
done < <(git for-each-ref --format='%(refname)' "${branches[@]/#/refs/remotes/origin/}")
[ -n "$found" ] || fail "The commit of $tag is on none of these branches: ${branches[*]}."

if ! [[ "$tag" =~ -rc\. ]]; then
  python3 - "${tag#v}" <<'PY'
import json
import sys
import xml.etree.ElementTree as ET

expected = sys.argv[1]
with open("frontend/package.json", encoding="utf-8") as file:
    package = json.load(file)
with open("frontend/package-lock.json", encoding="utf-8") as file:
    lock = json.load(file)
found = {
    "backend/pom.xml": ET.parse("backend/pom.xml").getroot().findtext("{http://maven.apache.org/POM/4.0.0}version"),
    "frontend/package.json": package["version"],
    "frontend/package-lock.json": lock["version"],
    "frontend/package-lock.json, packages": lock["packages"][""]["version"],
}
wrong = [f"{file} says {version}" for file, version in found.items() if version != expected]
if wrong:
    sys.exit(f"The tag says {expected}, but " + ", ".join(wrong) + ".")
PY
fi

printf 'Tag %s on %s.\n' "$tag" "${found#refs/remotes/}"
