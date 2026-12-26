#!/usr/bin/env bash
set -uo pipefail

app_apk="$1"
test_apk="$2"
target="$3"
output="$4"
package="$5"
required_markers=()
instrumentation_args=()
if [[ "$#" -ge 6 ]]; then
  for argument in "${@:6}"; do
    if [[ "$argument" == --arg=* ]]; then
      IFS='=' read -r argument_name argument_value <<< "${argument#--arg=}"
      if [[ -z "$argument_name" || -z "$argument_value" ]]; then
        echo "Instrumentation arguments must use --arg=key=value."
        exit 2
      fi
      instrumentation_args+=(-e "$argument_name" "$argument_value")
    else
      required_markers+=("$argument")
    fi
  done
fi
log_directory=$(dirname "$output")
mkdir -p "$log_directory"

set +e
adb install -r -g "$app_apk"
test_status=$?
if [[ "$test_status" -eq 0 ]]; then
  adb install -r -g "$test_apk"
  test_status=$?
fi

if [[ "$test_status" -eq 0 ]]; then
  adb shell am instrument -w -r "${instrumentation_args[@]}" "$target" 2>&1 | tee "$output"
  adb_status=${PIPESTATUS[0]}
  if [[ "$adb_status" -ne 0 ]]; then
    echo "ADB instrumentation command failed with status $adb_status."
    test_status="$adb_status"
  elif grep -Eq '^FAILURES!!!|^INSTRUMENTATION_FAILED|^INSTRUMENTATION_STATUS_CODE: -2' "$output"; then
    echo "JUnit reported an instrumentation failure for $target."
    test_status=1
  elif ! grep -Eq '^OK \([1-9][0-9]* tests?\)[[:space:]]*$' "$output"; then
    echo "Instrumentation did not report a non-empty successful JUnit run for $target."
    test_status=1
  elif ! grep -Eq '^INSTRUMENTATION_CODE: -1[[:space:]]*$' "$output"; then
    echo "Instrumentation did not report successful completion for $target."
    test_status=1
  fi
fi

adb logcat -d > "$log_directory/logcat.txt" 2>&1 || true
adb shell dumpsys meminfo "$package" > "$log_directory/meminfo.txt" 2>&1 || true
if ! python3 - "$log_directory/logcat.txt" "$log_directory/compiler-results.json" <<'PY'
import json
import pathlib
import sys

source = pathlib.Path(sys.argv[1]).read_text(errors="replace")
marker = "HOTSPOT_RESULT_CACHE_JSON="
records = [line.split(marker, 1)[1].strip() for line in source.splitlines() if marker in line]
if records:
    result = json.loads(records[-1])
    pathlib.Path(sys.argv[2]).write_text(json.dumps(result, separators=(",", ":")) + "\n")

billing_marker = "BILLING_PROJECT_RESULT_JSON="
billing_chunks = {}
billing_total = None
for line in source.splitlines():
    if billing_marker not in line:
        continue
    header, chunk = line.split(billing_marker, 1)[1].strip().split(":", 1)
    index, total = (int(value) for value in header.split("/", 1))
    if billing_total is not None and billing_total != total:
        raise ValueError("Billing result chunks disagree on their total count")
    billing_total = total
    billing_chunks[index] = chunk

if billing_total is not None and set(billing_chunks) == set(range(1, billing_total + 1)):
    billing_result = json.loads("".join(billing_chunks[index]
                                         for index in range(1, billing_total + 1)))
    pathlib.Path(pathlib.Path(sys.argv[1]).parent,
                 "real-project-build-result.json").write_text(
        json.dumps(billing_result, separators=(",", ":")) + "\n")
PY
then
  echo "Could not parse the machine-readable compiler result from logcat."
  test_status=1
fi
for required_marker in "${required_markers[@]}"; do
  if [[ -n "$required_marker" ]] \
      && ! grep -Fq -- "$required_marker" "$log_directory/logcat.txt"; then
    echo "Required instrumentation evidence was not recorded: $required_marker"
    test_status=1
  fi
done
exit "$test_status"