#!/usr/bin/env bash
set -euo pipefail

image="$(cat "$LAB_BUNDLE_DIR/lab/soak-d305/android-build-image.txt")"
work="${LAB_ANDROID_WORK:-$LAB_DATA/android-oss}"
gradle_home="${LAB_GRADLE_HOME:-$LAB_DATA/gradle-home}"
device_args=()
if [[ -n ${LAB_ANDROID_SERIALS:-} ]]; then
  read -r -a serials <<<"$LAB_ANDROID_SERIALS"
  [[ ${#serials[@]} -eq 1 ]]
  device_args=(-e "ANDROID_SERIAL=${serials[0]}" -e ADB_SERVER_SOCKET=tcp:127.0.0.1:5037)
fi

docker run --rm --label "$LAB_LABEL" --network host \
  --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e GRADLE_USER_HOME=/gradle-home \
  -e JAVA_HOME=/opt/java/openjdk17 \
  "${device_args[@]}" \
  -v "$work:/work" -v "$gradle_home:/gradle-home" \
  -v "$LAB_DATA/jdk17:/opt/java/openjdk17:ro" -w /work \
  "$image" bash -lc \
    'export PATH="$JAVA_HOME/bin:$PATH"; exec ./gradlew "$@"' gradle "$@"
