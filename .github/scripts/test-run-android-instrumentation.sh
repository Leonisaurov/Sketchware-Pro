#!/usr/bin/env bash
set -euo pipefail

helper="$(cd "$(dirname "$0")" && pwd)/run-android-instrumentation.sh"
temporary_directory=$(mktemp -d)
trap 'rm -rf "$temporary_directory"' EXIT

adb() {
  if [[ "${1:-}" == install ]]; then
    return 0
  fi
  if [[ "${1:-}" == shell && "${2:-}" == am && "${3:-}" == instrument ]]; then
    printf 'OK (1 test)\nINSTRUMENTATION_CODE: -1\n'
    return 0
  fi
  if [[ "${1:-}" == shell && "${2:-}" == dumpsys ]]; then
    printf 'mock meminfo\n'
    return 0
  fi
  if [[ "${1:-}" == logcat ]]; then
    printf '%s\n' "${FAKE_LOGCAT:-}"
    return 0
  fi
  return 1
}
export -f adb

run_helper() {
  local fake_logcat="$1"
  shift
  FAKE_LOGCAT="$fake_logcat" bash "$helper" app.apk test.apk target \
      "$temporary_directory/instrumentation.txt" sample.package \
      "$@" \
      >"$temporary_directory/driver-output.txt" 2>&1
}

if ! run_helper 'I/HotSpotDiagnosticTest: HOTSPOT_MEMORY_COMPARISON=PASSED
I/HotSpotProjectBuilderTest: HOTSPOT_D8_FALLBACK=PASSED
I/HotSpotProjectBuilderTest: HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED' \
    HOTSPOT_MEMORY_COMPARISON=PASSED HOTSPOT_D8_FALLBACK=PASSED \
    HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED \
    --arg=class=mod.pranav.build.BillingProjectBuilderInstrumentationTest \
    --arg=r8_backend=in_process; then
  printf 'Instrumentation evidence gate rejected the explicit pass marker.\n' >&2
  exit 1
fi

if ! run_helper 'I/HotSpotProjectBuilderTest: HOTSPOT_RESULT_CACHE_JSON={"schemaVersion":1,"cacheStorageBytes":12}' \
    HOTSPOT_RESULT_CACHE_JSON=; then
  printf 'Instrumentation evidence gate rejected valid JSON output.\n' >&2
  exit 1
fi
python3 - "$temporary_directory/compiler-results.json" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as results_file:
    results = json.load(results_file)
assert results["schemaVersion"] == 1
assert results["cacheStorageBytes"] == 12
PY

if run_helper 'I/HotSpotDiagnosticTest: HOTSPOT_MEMORY_COMPARISON=PASSED' \
    HOTSPOT_MEMORY_COMPARISON=PASSED HOTSPOT_D8_FALLBACK=PASSED \
    HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED; then
  printf 'Instrumentation evidence gate accepted a missing cache marker.\n' >&2
  exit 1
fi

if run_helper 'I/HotSpotDiagnosticTest: HOTSPOT_MEMORY_COMPARISON=SKIPPED
I/HotSpotProjectBuilderTest: HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED' \
    HOTSPOT_MEMORY_COMPARISON=PASSED HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED; then
  printf 'Instrumentation evidence gate accepted a skipped memory comparison.\n' >&2
  exit 1
fi

if run_helper '' --arg=class=; then
  printf 'Instrumentation helper accepted an empty argument value.\n' >&2
  exit 1
fi

printf 'Instrumentation evidence gate tests passed.\n'