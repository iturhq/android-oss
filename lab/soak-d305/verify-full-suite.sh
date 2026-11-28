#!/usr/bin/env bash
set -euo pipefail

read -r -a serials <<<"${LAB_ANDROID_SERIALS:?runner did not export emulator serials}"
[[ ${#serials[@]} -eq 1 ]]
serial="${serials[0]}"
image="$(cat lab/soak-d305/android-build-image.txt)"
work="$LAB_DATA/android-oss"

mkdir -p "$work" "$LAB_DATA/gradle-home"
cp -a "$LAB_BUNDLE_DIR/." "$work/"
cd "$work"

find . -path '*/src/androidTest/*' -name '*.kt' -print \
  | LC_ALL=C sort > "$LAB_RESULTS/instrumented-tests.txt"
test_count="$(wc -l < "$LAB_RESULTS/instrumented-tests.txt")"

cat > local.properties <<EOF
sdk.dir=/opt/android-sdk-linux
MAPLIBRE_API_KEY=stub
MAPTILER_API_KEY=stub
GOOGLE_WEB_CLIENT_ID=stub
EOF

if docker run --rm --label "$LAB_LABEL" --network host \
  --user "$(id -u):$(id -g)" \
  -e HOME=/tmp -e GRADLE_USER_HOME=/gradle-home \
  -e JAVA_HOME=/opt/java/openjdk17 \
  -e ANDROID_SERIAL="$serial" -e ADB_SERVER_SOCKET=tcp:127.0.0.1:5037 \
  -v "$work:/work" -v "$LAB_DATA/gradle-home:/gradle-home" \
  -v "$LAB_DATA/jdk17:/opt/java/openjdk17:ro" -w /work \
  "$image" bash -lc \
    'export PATH="$JAVA_HOME/bin:$PATH"; exec ./gradlew connectedAndroidTest --console=plain --stacktrace' 2>&1 \
    | tee "$LAB_RESULTS/android-oss-instrumented.log"; then
  status=pass
  detail="connectedAndroidTest completed on $serial across $test_count instrumented test source files"
else
  status=fail
  detail="connectedAndroidTest failed on $serial; see android-oss-instrumented.log"
fi

jq -cn --arg id android-oss-full-instrumented-suite --arg status "$status" --arg detail "$detail" \
  '{id: $id, status: $status, detail: $detail}' >> "$LAB_RESULTS/lab-assertions.jsonl"
[[ $status == pass ]]
