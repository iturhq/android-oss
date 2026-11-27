#!/usr/bin/env bash
set -euo pipefail

read -r -a serials <<<"${LAB_ANDROID_SERIALS:?runner did not export emulator serials}"
[[ ${#serials[@]} -eq 1 ]]
serial="${serials[0]}"

cat > local.properties <<EOF
sdk.dir=${ANDROID_SDK_ROOT:?runner did not provide Android SDK}
MAPLIBRE_API_KEY=stub
MAPTILER_API_KEY=stub
GOOGLE_WEB_CLIENT_ID=stub
EOF
trap 'rm -f local.properties' EXIT

if ANDROID_SERIAL="$serial" ./gradlew connectedAndroidTest --console=plain --stacktrace 2>&1 \
  | tee "$LAB_RESULTS/android-oss-instrumented.log"; then
  status=pass
  detail="connectedAndroidTest completed on $serial"
else
  status=fail
  detail="connectedAndroidTest failed on $serial; see android-oss-instrumented.log"
fi

jq -cn --arg id android-oss-full-instrumented-suite --arg status "$status" --arg detail "$detail" \
  '{id: $id, status: $status, detail: $detail}' >> "$LAB_RESULTS/lab-assertions.jsonl"
[[ $status == pass ]]
