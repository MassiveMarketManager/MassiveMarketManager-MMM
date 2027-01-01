#!/usr/bin/env bash
# Downloads both images of the newest published release: bash ops/scan/download-released.sh
# REGISTRY_USER and REGISTRY_TOKEN (read access) come from the environment; all tags of the repository must be there.
# Prints the names of the two images, or nothing if no release has been published. Everything else goes to
# standard error.
set -euo pipefail

: "${REGISTRY_USER:?}" "${REGISTRY_TOKEN:?}"
images=(ghcr.io/massivemarketmanager/massivemarketmanager-backend ghcr.io/massivemarketmanager/massivemarketmanager-migrate)

export DOCKER_CONFIG
DOCKER_CONFIG="$(mktemp -d)"
trap 'rm -rf -- "$DOCKER_CONFIG"' EXIT
docker login ghcr.io --username "$REGISTRY_USER" --password-stdin <<< "$REGISTRY_TOKEN" > /dev/null

# A tag alone is no release: the scan can have refused its images. Then the one before is the newest.
# Any other error than "not found" ends the script.
published() {
  local image answer
  for image in "${images[@]}"; do
    if ! answer="$(docker buildx imagetools inspect "$image:$1" 2>&1)"; then
      [[ "$answer" == *"$image:$1: not found"* ]] || { printf '%s\n' "$answer" >&2; exit 1; }
      return 1
    fi
  done
}

tags="$(git tag --list 'v*' --sort=-v:refname)"
while read -r tag; do
  # No rehearsals, and no releases from before the release workflow: they have no such images.
  [[ "$tag" =~ ^v[0-9.]+(-hotfix(\.[0-9]+)?)?$ ]] || continue
  git cat-file -e "$tag:.github/workflows/release-image.yml" 2> /dev/null || continue
  if published "$tag"; then
    for image in "${images[@]}"; do
      docker pull --quiet "$image:$tag" >&2
    done
    printf '%s\n' "${images[@]/%/:$tag}"
    exit 0
  fi
  echo "$tag is not published (completely), looking at the one before." >&2
done <<< "$tags"
echo "No release has been published yet." >&2
