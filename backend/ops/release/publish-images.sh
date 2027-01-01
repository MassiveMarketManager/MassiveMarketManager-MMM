#!/usr/bin/env bash
# Sends the two images built by build-images.sh to the private registry:
#   bash ops/release/publish-images.sh <tag for the local images> <release tag>
# REGISTRY_USER and REGISTRY_TOKEN come from the environment. Prints the two lines for .env as Markdown.
# A version is published once: it is never replaced.
set -euo pipefail

fail() {
  printf '%s\n' "$1" >&2
  exit 1
}

[ "$#" -eq 2 ] || fail "Usage: bash ops/release/publish-images.sh <tag for the local images> <release tag>"
: "${REGISTRY_USER:?}" "${REGISTRY_TOKEN:?}"
local_tag="$1"
release="$2"
registry="ghcr.io"
names=(app migrate)
declare -A repository=(
  [app]="massivemarketmanager/massivemarketmanager-backend"
  [migrate]="massivemarketmanager/massivemarketmanager-migrate")
declare -A variable=([app]="APP_IMAGE_DIGEST" [migrate]="MIGRATE_IMAGE_DIGEST")
declare -A digest

# The secrets are passed on standard input: arguments are visible to every process.
token() {
  local answer
  answer="$(printf 'user = "%s:%s"\n' "$REGISTRY_USER" "$REGISTRY_TOKEN" | curl --silent --show-error --fail --config - \
    "https://$registry/token?service=$registry&scope=repository:$1:pull,push")"
  python3 -c 'import json, sys; print(json.load(sys.stdin)["token"])' <<< "$answer"
}

# The HTTP status of a manifest
status() {
  printf 'header = "Authorization: Bearer %s"\n' "$(token "$1")" \
    | curl --silent --show-error --head --output /dev/null --write-out '%{http_code}' --config - \
      --header 'Accept: application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json' \
      "https://$registry/v2/$1/manifests/$2"
}

# Without a login the registry answers 401 for every image, also for a public one. The difference: for a public one
# it gives anybody a token.
check_private() {
  local answer
  answer="$(curl --silent --show-error --output /dev/null --write-out '%{http_code}' \
    "https://$registry/token?service=$registry&scope=repository:$1:pull")"
  case "$answer" in
    401 | 403) ;;
    200) fail "$1 is public: make the package private." ;;
    *) fail "The registry answered $answer when asked whether $1 is private." ;;
  esac
}

# Everything that can be known before, so that not only one of the two images is published
for name in "${names[@]}"; do
  check_private "${repository[$name]}"
  answer="$(status "${repository[$name]}" "$release")"
  case "$answer" in
    404) ;;
    200) fail "$name $release is already published. Delete $release of both packages in the registry, or use a new version." ;;
    *) fail "The registry answered $answer when asked for $name $release." ;;
  esac
done

export DOCKER_CONFIG
DOCKER_CONFIG="$(mktemp -d)"
trap 'rm -rf -- "$DOCKER_CONFIG"' EXIT
docker login "$registry" --username "$REGISTRY_USER" --password-stdin <<< "$REGISTRY_TOKEN" > /dev/null

for name in "${names[@]}"; do
  target="$registry/${repository[$name]}"
  docker tag "localhost/mmm-$name:$local_tag" "$target:$release"
  pushed=""
  for attempt in 1 2 3; do
    if docker push --quiet "$target:$release" >&2; then
      pushed=1
      break
    fi
    echo "Attempt $attempt to send $name failed." >&2
    sleep 5
  done
  [ -n "$pushed" ] || fail "$name was not published. Delete $release of both packages in the registry before the next run."
  digest[$name]="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$target:$release" \
    | sed -n "s|^$target@||p")"
  [[ "${digest[$name]}" =~ ^sha256:[0-9a-f]{64}$ ]] || fail "No digest for $name."
done

# Before the last checks: both images are published now, whatever these say.
printf '### Published: %s\n\nFor `.env` on the server, both lines together, only if this run is green:\n\n```\n' "$release"
for name in "${names[@]}"; do
  printf '%s=%s\n' "${variable[$name]}" "${digest[$name]}"
done
printf '```\n'

for name in "${names[@]}"; do
  answer="$(status "${repository[$name]}" "${digest[$name]}")"
  [ "$answer" = 200 ] || fail "The registry answered $answer for the digest of $name."
  # Again: a new package gets its visibility only with its first image.
  check_private "${repository[$name]}"
done
