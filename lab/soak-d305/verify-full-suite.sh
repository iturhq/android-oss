#!/usr/bin/env bash
set -euo pipefail

read -r -a serials <<<"${LAB_ANDROID_SERIALS:?runner did not export emulator serials}"
[[ ${#serials[@]} -eq 1 ]]
serial="${serials[0]}"
test_count="$(wc -l < "$LAB_RESULTS/instrumented-tests.txt")"
tasks=(
  :feature:map:connectedDebugAndroidTest
  :app:connectedLocalDebugAndroidTest
  :core:data-api:connectedDebugAndroidTest
  :core:data-firebase:connectedDebugAndroidTest
  :core:datastore:connectedDebugAndroidTest
  :core:ui:connectedDebugAndroidTest
)

for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  adb -s "$serial" shell settings put global "$scale" 0
  [[ "$(adb -s "$serial" shell settings get global "$scale" | tr -d '\r')" == 0 ]]
done

status=pass
: > "$LAB_RESULTS/android-oss-instrumented.log"
for task in "${tasks[@]}"; do
  printf '\n===== %s =====\n' "$task" | tee -a "$LAB_RESULTS/android-oss-instrumented.log"
  if ! lab/soak-d305/run-gradle.sh "$task" --no-parallel --console=plain --stacktrace 2>&1 \
    | tee -a "$LAB_RESULTS/android-oss-instrumented.log"; then
    status=fail
    failed_task="$task"
    break
  fi
done

if [[ $status == pass ]]; then
  status=pass
  detail="all ${#tasks[@]} connected test tasks completed sequentially on $serial across $test_count instrumented test source files"
else
  detail="$failed_task failed on $serial; see android-oss-instrumented.log"
fi

jq -cn --arg id android-oss-full-instrumented-suite --arg status "$status" --arg detail "$detail" \
  '{id: $id, status: $status, detail: $detail}' >> "$LAB_RESULTS/lab-assertions.jsonl"
[[ $status == pass ]]
