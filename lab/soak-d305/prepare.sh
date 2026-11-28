#!/usr/bin/env bash
set -euo pipefail

image="$(cat lab/soak-d305/android-build-image.txt)"
docker pull "$image"
{
  printf 'reference=%s\n' "$image"
  docker image inspect "$image" --format 'id={{.Id}} repoDigests={{json .RepoDigests}}'
} > "$LAB_RESULTS/android-build-image.txt"
