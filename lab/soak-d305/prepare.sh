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

work="$LAB_DATA/android-oss"
mkdir -p "$work" "$LAB_DATA/gradle-home"
cp -a "$LAB_BUNDLE_DIR/." "$work/"
cat > "$work/local.properties" <<EOF
sdk.dir=/opt/android-sdk-linux
MAPLIBRE_API_KEY=stub
MAPTILER_API_KEY=stub
GOOGLE_WEB_CLIENT_ID=stub
EOF
cp "$LAB_BUNDLE_DIR/lab/soak-d305/google-services.stub.json" "$work/app/google-services.json"

find "$work" -path '*/src/androidTest/*' -name '*.kt' -print \
  | sed "s|^$work/|./|" | LC_ALL=C sort > "$LAB_RESULTS/instrumented-tests.txt"

lab/soak-d305/run-gradle.sh \
  :app:assembleLocalDebug :app:assembleLocalDebugAndroidTest \
  :app:assembleProdDebug :app:assembleProdDebugAndroidTest \
  :core:data-api:assembleDebugAndroidTest \
  :core:data-firebase:assembleDebugAndroidTest \
  :core:datastore:assembleDebugAndroidTest \
  :core:ui:assembleDebugAndroidTest \
  :feature:map:assembleDebugAndroidTest \
  --console=plain --stacktrace 2>&1 \
  | tee "$LAB_RESULTS/android-oss-assemble.log"
