#!/usr/bin/env bash
set -euo pipefail

read -r -a serials <<<"${LAB_ANDROID_SERIALS:?runner did not export emulator serials}"
[[ ${#serials[@]} -eq 1 ]]
serial="${serials[0]}"
test_count="$(wc -l < "$LAB_RESULTS/instrumented-tests.txt")"

if lab/soak-d305/run-gradle.sh fullInstrumentedTest --no-parallel --console=plain --stacktrace 2>&1 \
  | tee "$LAB_RESULTS/android-oss-instrumented.log"; then
  status=pass
  detail="fullInstrumentedTest completed serially on $serial across $test_count instrumented test source files"
else
  status=fail
  detail="fullInstrumentedTest failed on $serial; see android-oss-instrumented.log"
fi

jq -cn --arg id android-oss-full-instrumented-suite --arg status "$status" --arg detail "$detail" \
  '{id: $id, status: $status, detail: $detail}' >> "$LAB_RESULTS/lab-assertions.jsonl"
[[ $status == pass ]]
