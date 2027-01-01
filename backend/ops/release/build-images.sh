#!/usr/bin/env bash
# Builds both images of a release and checks what is in them:
#   bash ops/release/build-images.sh <folder of the frontend> <tag for the local images>
# The images are then localhost/mmm-app:<tag> and localhost/mmm-migrate:<tag>. Nothing is sent anywhere.
set -euo pipefail

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

[ "$#" -eq 2 ] || fail "Usage: bash ops/release/build-images.sh <folder of the frontend> <tag for the local images>"
[ -f "$1/package-lock.json" ] || fail "No frontend in $1: a release without the page is not built."
frontend="$(cd -- "$1" && pwd)"
app="localhost/mmm-app:$2"
migrate="localhost/mmm-migrate:$2"
page="localhost/mmm-page:$2"
cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.."

# The stages with the security updates are always built again: from a cache they would bring old packages.
build() {
  docker build --no-cache-filter migrate,runtime --provenance=false --build-context "frontend=$frontend" --target "$1" --tag "$2" .
}
build page "$page"
build release "$app"
build migrate "$migrate"

work="$(mktemp -d)"
containers=()
cleanup() {
  [ "${#containers[@]}" -eq 0 ] || docker rm --volumes "${containers[@]}" > /dev/null
  rm -rf -- "$work"
}
trap cleanup EXIT

# Copies a folder out of an image without starting anything in it.
copy() {
  local id
  id="$(docker create --network none "$1")"
  containers+=("$id")
  docker cp --quiet "$id:$2" "$3"
}

# .dockerignore can keep a file out of the image while all tests stay green.
copy "$migrate" /flyway/sql "$work/sql"
diff -r src/main/resources/db/migration "$work/sql" || fail "The migrations in the image are not those of the repository."

copy "$app" /opt/app "$work/app"
[ "$(ls -A "$work/app")" = $'app.jar\nlib' ] || fail "/opt/app holds more or less than app.jar and lib."
mkdir "$work/jar"
python3 -m zipfile -e "$work/app/app.jar" "$work/jar"
copy "$page" /page/dist "$work/page"
diff -r "$work/page" "$work/jar/static" || fail "The page in the image is not the one that was just built."
[ -s "$work/jar/static/index.html" ] && [ -n "$(ls -A "$work/jar/static/assets")" ] || fail "The page is not complete."
# The page must not load icons, and with them HTML, from a server of others.
if grep -rlF 'api.iconify.design' "$work/jar/static"; then
  fail "The page loads icons from api.iconify.design."
fi
[ -z "$(find "$work/app" "$work/jar" -name '.env*')" ] || fail "There is a .env file in the image."

user() {
  docker image inspect --format '{{.Config.User}}' "$1"
}
[ "$(user "$app")" = "app" ] || fail "The application does not run as app."
[ "$(user "$migrate")" = "65534:65534" ] || fail "The migrations do not run as 65534:65534."

# The application must not be able to change its own files.
writable="$(docker run --rm --network none --entrypoint sh "$app" -c 'find /opt/app -writable')"
[ -z "$writable" ] || fail "The application can write to /opt/app."

# Lists and files of the package managers are not needed in a finished image. Root only for this look: some of
# the folders are closed for others.
left="$(docker run --rm --network none --user 0 --entrypoint sh "$app" -c \
  'find /var/lib/apt/lists /var/cache/apt/archives -type f ! -name lock')"
left+="$(docker run --rm --network none --user 0 --entrypoint sh "$migrate" -c 'find /var/cache/apk -type f')"
[ -z "$left" ] || fail "Files of a package manager are left in an image."

# Flyway looks at all its drivers when it starts: one that is missing can stop it.
docker run --rm --network none "$migrate" --version > /dev/null || fail "Flyway does not start."

printf 'Built and checked: %s, %s\n' "$app" "$migrate"
