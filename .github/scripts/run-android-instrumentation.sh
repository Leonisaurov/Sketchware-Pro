#!/usr/bin/env bash
set -uo pipefail

target="$1"
output="$2"
mkdir -p "$(dirname "$output")"

set +e
adb shell am instrument -w -r "$target" 2>&1 | tee "$output"
adb_status=${PIPESTATUS[0]}
set -e

if [[ "$adb_status" -ne 0 ]]; then
  echo "ADB instrumentation command failed with status $adb_status."
  exit "$adb_status"
fi

if grep -Eq '^FAILURES!!!|^INSTRUMENTATION_FAILED|^INSTRUMENTATION_STATUS_CODE: -2' "$output"; then
  echo "JUnit reported an instrumentation failure for $target."
  exit 1
fi

if ! grep -Eq '^OK \([1-9][0-9]* tests?\)[[:space:]]*$' "$output"; then
  echo "Instrumentation did not report a non-empty successful JUnit run for $target."
  exit 1
fi

if ! grep -Eq '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$output"; then
  echo "Instrumentation did not report successful completion for $target."
  exit 1
fi