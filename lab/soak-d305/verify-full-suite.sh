#!/usr/bin/env bash
set -euo pipefail

read -r -a serials <<<"${LAB_ANDROID_SERIALS:?runner did not export emulator serials}"
[[ ${#serials[@]} -eq 2 ]]
test_count="$(wc -l < "$LAB_RESULTS/instrumented-tests.txt")"

for serial in "${serials[@]}"; do
  for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
    adb -s "$serial" shell settings put global "$scale" 0
    [[ "$(adb -s "$serial" shell settings get global "$scale" | tr -d '\r')" == 0 ]]
  done
done

run_lane() {
  local serial=$1 work=$2 gradle_home=$3 log=$4
  local lane_status=pass task_rc
  shift 4
  : > "$log"
  for task in "$@"; do
    printf '\n===== %s on %s =====\n' "$task" "$serial" | tee -a "$log"
    if LAB_ANDROID_SERIALS="$serial" LAB_ANDROID_WORK="$work" LAB_GRADLE_HOME="$gradle_home" \
      "${SOAK_D305_GRADLE_RUNNER:-lab/soak-d305/run-gradle.sh}" \
      "$task" --no-parallel --console=plain --stacktrace 2>&1 | tee -a "$log"; then
      task_rc=0
    else
      task_rc=${PIPESTATUS[0]}
      lane_status=fail
    fi
    printf '===== %s exit %s =====\n' "$task" "$task_rc" | tee -a "$log"
  done
  [[ $lane_status == pass ]]
}

feature_log="$LAB_RESULTS/android-oss-feature-map-instrumented.log"
other_log="$LAB_RESULTS/android-oss-other-instrumented.log"
run_lane "${serials[0]}" "$LAB_DATA/android-oss" "$LAB_DATA/gradle-home" "$feature_log" \
  :feature:map:connectedDebugAndroidTest &
feature_pid=$!
run_lane "${serials[1]}" "$LAB_DATA/android-oss-secondary" "$LAB_DATA/gradle-home-secondary" "$other_log" \
  :core:data-api:connectedDebugAndroidTest \
  :core:data-firebase:connectedDebugAndroidTest \
  :core:datastore:connectedDebugAndroidTest \
  :core:ui:connectedDebugAndroidTest \
  :app:connectedLocalDebugAndroidTest &
other_pid=$!

status=pass
wait "$feature_pid" || status=fail
wait "$other_pid" || status=fail

if [[ $status == pass ]]; then
  detail="all 6 connected test tasks passed across $test_count source files; each lane ran packages sequentially on its own emulator"
else
  detail="an instrumented lane failed; see android-oss-*-instrumented.log"
fi

jq -cn --arg id android-oss-full-instrumented-suite --arg status "$status" --arg detail "$detail" \
  '{id: $id, status: $status, detail: $detail}' >> "$LAB_RESULTS/lab-assertions.jsonl"
[[ $status == pass ]]
