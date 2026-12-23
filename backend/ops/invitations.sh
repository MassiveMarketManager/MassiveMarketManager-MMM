#!/usr/bin/env bash
# Invites somebody to create an account, or revokes the invitations of an address (#244):
#
#   bash ops/invitations.sh invite
#   bash ops/invitations.sh revoke
#
# The command asks for the e-mail address. Never pass it as an argument: it would end up in the
# history of the shell and in the list of processes.
#
# It runs in a container of its own (service "invitations" in compose.yaml), with exactly the image the
# running application was started from. An image that was only built, or an older one, could write
# rows the running application cannot read.
#
# Exit codes: 0 done, 1 failed, 2 wrong usage or address, 4 not confirmed, 5 nothing changed (the
# message says why).
set -euo pipefail

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

if [ "$#" -ne 1 ] || { [ "$1" != "invite" ] && [ "$1" != "revoke" ]; }; then
  # Not repeated: an argument could be an address.
  printf '%s\n' "Usage: bash ops/invitations.sh invite|revoke" \
    "The command asks for the e-mail address; never pass it as an argument." >&2
  exit 2
fi

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

docker info >/dev/null 2>&1 || fail "Docker cannot be reached. Is it running, and may this user use it?"

# container_name of the services app and app-dev in compose.yaml
prod="mmm_backend"
dev="mmm_backend_dev"

is_running() {
  [ "$(docker inspect --type container --format '{{.State.Status}}' "$1" 2>/dev/null || true)" = "running" ]
}

container=""
if is_running "$prod"; then
  container="$prod"
  profile="prod"
fi
if is_running "$dev"; then
  [ -z "$container" ] || fail "Both $prod and $dev are running. Stop the one you do not mean."
  container="$dev"
  profile="dev"
fi
[ -n "$container" ] || fail "The application is not running ($prod or $dev). Start it first: it also sends the mail."

image="$(docker inspect --type container --format '{{.Image}}' "$container")"
[ -n "$image" ] || fail "The image of $container cannot be determined."

# Set in the Dockerfile. An older image would ignore the command and try to start the web application.
supported="$(docker inspect --type image --format '{{index .Config.Labels "com.massivemarketmanager.invitations"}}' "$image")"
[ "$supported" = "1" ] || fail "The version of the application in $container does not know invitations. Update it first."

printf 'Working for %s (%s).\n' "$container" "$profile" >&2

# exec: the exit code of the command is the exit code of this script.
export INVITATIONS_IMAGE="$image"
exec docker compose run --rm invitations "$1"
