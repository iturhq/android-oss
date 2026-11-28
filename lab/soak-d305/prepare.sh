#!/usr/bin/env bash
set -euo pipefail

image="$(cat lab/soak-d305/android-build-image.txt)"
java_image="$(cat lab/soak-d305/java-build-image.txt)"
docker pull "$image"
docker pull "$java_image"

jdk="$LAB_DATA/jdk17"
mkdir -p "$jdk"
container="$(docker create --label "$LAB_LABEL" "$java_image")"
trap 'docker rm -f "$container" >/dev/null 2>&1 || true' EXIT
docker cp "$container:/opt/java/openjdk/." "$jdk/"
docker rm "$container" >/dev/null
trap - EXIT

{
  printf 'androidReference=%s\njavaReference=%s\n' "$image" "$java_image"
  docker image inspect "$image" --format 'id={{.Id}} repoDigests={{json .RepoDigests}}'
  docker image inspect "$java_image" --format 'id={{.Id}} repoDigests={{json .RepoDigests}}'
} > "$LAB_RESULTS/android-build-image.txt"
