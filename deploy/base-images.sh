#!/usr/bin/env bash
# Puts the images a CI job needs into its Docker daemon without depending on any one registry answering.
#
#   deploy/base-images.sh <cache.tar> <fresh|cached> <image|Dockerfile>...
#
# Each image is named as public.ecr.aws/docker/library/<name>:<tag>, or taken from a Dockerfile's FROM lines. The images
# in <cache.tar>, which the job keeps in GitHub's cache, are loaded first. With `cached`, an image found there is used
# as it is. With `fresh`, each is also pulled again, for base-image fixes, and the cached one is what remains if nobody
# will serve it. A pull is tried from three registries that serve the same Docker Official Images. Whatever ends up
# loaded is written back to <cache.tar>.
#
# Public registries refuse GitHub's runners in turn: Docker Hub on 2026-12-16, public.ecr.aws on four runs around
# 2026-12-25. docs/design/ci.md, "The base images", has the reasoning.
set -euo pipefail

[ $# -ge 3 ] || { echo "usage: $0 <cache.tar> <fresh|cached> <image|Dockerfile>..." >&2; exit 2; }
cache=$1 mode=$2
shift 2
case $mode in fresh | cached) ;; *) echo "expected fresh or cached, not '$mode'" >&2; exit 2 ;; esac

mirror=public.ecr.aws/docker/library/
images=()
for arg in "$@"; do
  if [ -f "$arg" ]; then
    mapfile -t from < <(sed -nE "s#^FROM +($mirror[^ ]+).*#\1#p" "$arg" | sort -u)
    [ ${#from[@]} -gt 0 ] || { echo "$arg names no $mirror image" >&2; exit 2; }
    images+=("${from[@]}")
  else
    images+=("$arg")
  fi
done

has() { docker image inspect "$1" > /dev/null 2>&1; }

# A cache that will not load is a cache miss, not a failed build.
if [ -s "$cache" ]; then docker load -i "$cache" || echo "::warning::$cache did not load; pulling instead"; fi

pull() {
  local image=$1 name=${1#"$mirror"} round source
  for round in 1 2 3; do
    for source in "$image" "mirror.gcr.io/library/$name" "docker.io/library/$name"; do
      if docker pull --quiet "$source"; then
        [ "$source" = "$image" ] || docker tag "$source" "$image"
        echo "$image: pulled from ${source%%/*}"
        return 0
      fi
    done
    # Someone has an answer already; do not wait for a newer one.
    has "$image" && return 1
    [ "$round" = 3 ] || sleep "${BASE_IMAGES_PAUSE:-20}"
  done
  return 1
}

changed=no
for image in "${images[@]}"; do
  case $image in "$mirror"*) ;; *) echo "expected an image under $mirror, not '$image'" >&2; exit 2 ;; esac
  if [ "$mode" = cached ] && has "$image"; then
    echo "$image: from the cache"
  elif pull "$image"; then
    changed=yes
  elif has "$image"; then
    echo "::warning::no registry would serve $image; using the cached one"
  else
    echo "::error::no registry would serve $image, and it is not in the cache"
    exit 1
  fi
done

if [ "$changed" = yes ]; then
  mkdir -p "$(dirname "$cache")"
  docker save -o "$cache.new" "${images[@]}"
  mv "$cache.new" "$cache"
fi
# Whether <cache.tar> now holds something a registry answered with, and so is worth saving.
[ -z "${GITHUB_OUTPUT:-}" ] || echo "changed=$changed" >> "$GITHUB_OUTPUT"
