#!/usr/bin/env bash
# Checks images that exist locally for known vulnerabilities: bash ops/scan/scan.sh <image>...
# Rules and exceptions: evaluate.py. The report goes to standard output as Markdown. Ends with an error if one of
# the images is not allowed, or could not be checked.
#
# The scanner is a program of others, so it gets as little as possible: a file with the image, no access to Docker
# or the registry, and no network while it has the image. Only its database is downloaded, in a separate step.
set -euo pipefail

[ "$#" -ge 1 ] || { echo "Usage: bash ops/scan/scan.sh <image>..." >&2; exit 2; }
here="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"

work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir "$work/db" "$work/tmp"

docker build --quiet --tag localhost/grype "$here" > /dev/null

grype() {
  docker run --rm --read-only --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
    --volume "$work/tmp:/tmp" --env GRYPE_CHECK_FOR_APP_UPDATE=false --env GRYPE_DB_CACHE_DIR=/db "$@"
}

grype --volume "$work/db:/db" localhost/grype db update >&2

# The database is checked again here: older than five days, or damaged, is an error.
offline() {
  grype --network none --env GRYPE_DB_AUTO_UPDATE=false --volume "$work/db:/db" "$@"
}

check() {
  local folder="$work/$1" image="$2" control
  mkdir "$folder" "$folder/image" "$folder/out"
  docker save --output "$folder/image/image.tar" "$image" || return 1
  offline --volume "$folder/image:/image:ro" --volume "$folder/out:/out" \
    localhost/grype docker-archive:/image/image.tar --output json=/out/found.json \
    --output cyclonedx-json=/out/packages.json >&2 || return 1
  # Together with the database (more than 3 GB) the files could fill the disk.
  rm -f -- "$folder/image/image.tar"
  # Does the database know the system of the image at all? Otherwise it is silent about its packages.
  control="$(python3 "$here/evaluate.py" control "$folder/out/found.json")" || return 1
  offline --volume "$folder/out:/out" localhost/grype "$control" --output json=/out/control.json >&2 || return 1
  python3 "$here/evaluate.py" "${image##*/}" "$folder/out/found.json" "$folder/out/packages.json" \
    "$folder/out/control.json" "$here/exceptions.json" || return 1
}

number=0
failed=0
for image in "$@"; do
  number=$((number + 1))
  # Always go on: the report shows all images.
  check "$number" "$image" || { echo "Not allowed or not checked: $image" >&2; failed=1; }
done
exit "$failed"
