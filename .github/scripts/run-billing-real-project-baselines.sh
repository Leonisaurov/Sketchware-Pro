#!/usr/bin/env bash
set -euo pipefail

if [[ "$#" -lt 3 || "$#" -gt 4 ]]; then
  echo "Usage: $0 <in_process|embedded_hotspot> <frozen-swb> <output-directory> [--profile-r8|--expect-d8-fallback|--expect-hotspot-r8]" >&2
  exit 2
fi

backend="$1"
snapshot="$2"
output_root="$3"
profile_r8=false
expect_d8_fallback=false
expect_hotspot_r8=false
if [[ "$#" -eq 4 ]]; then
  case "$4" in
    --profile-r8) profile_r8=true ;;
    --expect-d8-fallback) expect_d8_fallback=true ;;
    --expect-hotspot-r8) expect_hotspot_r8=true ;;
    *) echo "Unsupported option: $4" >&2; exit 2 ;;
  esac
fi
expected_snapshot_sha256=8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e
app_apk=app/build/outputs/apk/debug/app-debug.apk
test_apk=app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
target=pro.sketchware.test/androidx.test.runner.AndroidJUnitRunner
seen_project_ids=()
apk_temp_directory=

cleanup() {
  if [[ -n "$apk_temp_directory" ]]; then
    rm -rf -- "$apk_temp_directory"
  fi
}
trap cleanup EXIT

case "$backend" in
  in_process|embedded_hotspot) ;;
  *) echo "Unsupported R8 backend: $backend" >&2; exit 2 ;;
esac
if [[ "$profile_r8" == true && "$backend" != in_process ]]; then
  echo "Internal R8 timing profiles require the in-process ART backend." >&2
  exit 2
fi
if [[ "$expect_d8_fallback" == true && "$backend" != in_process ]]; then
  echo "Memory-constrained D8 fallback requires the in-process ART backend." >&2
  exit 2
fi
if [[ "$expect_hotspot_r8" == true && "$backend" != in_process ]]; then
  echo "Memory-constrained HotSpot routing requires the in-process ART request." >&2
  exit 2
fi
if [[ "$expect_d8_fallback" == true && "$expect_hotspot_r8" == true ]]; then
  echo "A single run cannot expect both D8 fallback and HotSpot R8." >&2
  exit 2
fi

[[ -s "$snapshot" ]] || { echo "Frozen Billing snapshot is missing: $snapshot" >&2; exit 1; }
printf '%s  %s\n' "$expected_snapshot_sha256" "$snapshot" | sha256sum --check

adb install -r -g "$app_apk"
device_api_level=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
[[ "$device_api_level" =~ ^[0-9]+$ ]] || {
  echo "Could not read the Android guest API level." >&2
  exit 1
}
if ((device_api_level >= 30)); then
  adb shell appops set pro.sketchware MANAGE_EXTERNAL_STORAGE allow
else
  echo "Using legacy external-storage permissions on API $device_api_level."
fi
adb shell mkdir -p /sdcard/Android/data/pro.sketchware/files
adb push "$snapshot" /sdcard/Android/data/pro.sketchware/files/GooglePlayBilling-v1.0.swb

run_count=3
if [[ "$profile_r8" == true ]]; then
  run_count=4
elif [[ "$expect_d8_fallback" == true ]]; then
  run_count=1
elif [[ "$expect_hotspot_r8" == true ]]; then
  run_count=1
fi
for ((run_index = 1; run_index <= run_count; run_index++)); do
  run_directory="$output_root/run-$run_index"
  mkdir -p "$run_directory"
  adb shell cat /proc/meminfo > "$run_directory/guest-proc-meminfo.txt"
  guest_mem_total_kib=$(awk '$1 == "MemTotal:" { print $2; exit }' \
    "$run_directory/guest-proc-meminfo.txt")
  guest_mem_available_kib=$(awk '$1 == "MemAvailable:" { print $2; exit }' \
    "$run_directory/guest-proc-meminfo.txt")
  [[ "$guest_mem_total_kib" =~ ^[0-9]+$ ]] || {
    echo "Could not read the Android guest's /proc/meminfo MemTotal." >&2
    exit 1
  }
  guest_mem_total_bytes=$((guest_mem_total_kib * 1024))
  if [[ "$guest_mem_available_kib" =~ ^[0-9]+$ ]]; then
    guest_mem_available_bytes=$((guest_mem_available_kib * 1024))
  else
    guest_mem_available_bytes=null
  fi
  if [[ "$run_index" -eq 1 ]]; then
    if [[ "$expect_d8_fallback" == true || "$expect_hotspot_r8" == true ]]; then
      run_temperature=measured_process_pressure_fresh_api_35_emulator
    else
      run_temperature=cold_fresh_emulator_and_project_workspace
    fi
  else
    run_temperature=warm_same_emulator_new_project_workspace
  fi
  if [[ "$backend" == embedded_hotspot || "$expect_hotspot_r8" == true ]]; then
    cache_configuration=hotspot_result_cache_enabled_recorded_per_run
  else
    cache_configuration=no_hotspot_result_cache_art_backend
  fi
  cat > "$run_directory/run-metadata.json" <<EOF
{
  "backend": "$backend",
  "runIndex": $run_index,
  "runTemperature": "$run_temperature",
  "cacheConfiguration": "$cache_configuration",
  "r8InternalTimingsEnabled": $profile_r8,
  "expectedD8Fallback": $expect_d8_fallback,
  "expectedHotSpotR8": $expect_hotspot_r8,
  "requestedEmulatorMemoryMiB": null,
  "requestedMemoryPressureBytes": $([[ "$expect_d8_fallback" == true || "$expect_hotspot_r8" == true ]] && printf 335544320 || printf null),
  "deviceApiLevel": $device_api_level,
  "guestMemTotalBytes": $guest_mem_total_bytes,
  "guestMemAvailableBytes": $guest_mem_available_bytes,
  "workspacePolicy": "new project ID and project workspace for every execution",
  "snapshotSha256": "$expected_snapshot_sha256"
}
EOF

  if ! adb logcat -c; then
    if [[ "$expect_d8_fallback" == true && "$run_index" -eq 1 ]]; then
      echo "Could not clear the fresh API $device_api_level emulator log buffer; continuing." >&2
    else
      echo "Could not clear emulator logs before a repeated baseline run." >&2
      exit 1
    fi
  fi
  required_markers=(
    BILLING_IMPORT_RESTORED=SUCCESS
    BILLING_PROJECT_BUILDER_BUILD=SUCCESS
    "BILLING_R8_BACKEND=$backend"
  )
  instrumentation_args=(
    --arg=class=mod.pranav.build.BillingProjectBuilderInstrumentationTest
    "--arg=r8_backend=$backend"
  )
  if [[ "$profile_r8" == true ]]; then
    required_markers+=(BILLING_R8_INTERNAL_TIMINGS=ENABLED)
    instrumentation_args+=(--arg=r8_internal_timings=true)
  fi
  if [[ "$expect_d8_fallback" == true ]]; then
    required_markers+=(BILLING_D8_FALLBACK=VERIFIED)
    instrumentation_args+=(--arg=expect_d8_fallback=true)
  elif [[ "$expect_hotspot_r8" == true ]]; then
    required_markers+=(BILLING_HOTSPOT_R8=VERIFIED)
    instrumentation_args+=(--arg=expect_hotspot_r8=true)
  fi
  bash .github/scripts/run-android-instrumentation.sh \
    "$app_apk" "$test_apk" "$target" \
    "$run_directory/instrumentation.txt" pro.sketchware \
    "${required_markers[@]}" \
    "${instrumentation_args[@]}"

  record="$run_directory/real-project-build-result.json"
  project_id=$(python3 - "$record" "$backend" "$run_directory/run-metadata.json" \
      "$profile_r8" "$expect_d8_fallback" "$expect_hotspot_r8" <<'PY'
import json
import jsonschema
import pathlib
import sys

record_path = pathlib.Path(sys.argv[1])
requested_backend = sys.argv[2]
metadata_path = pathlib.Path(sys.argv[3])
expected_profile = sys.argv[4] == "true"
expected_d8_fallback = sys.argv[5] == "true"
expected_hotspot_r8 = sys.argv[6] == "true"
expected_backend = ("d8_fallback" if expected_d8_fallback else
                    "embedded_hotspot" if expected_hotspot_r8 else requested_backend)
result = json.loads(record_path.read_text(encoding="utf-8"))
metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
assert result["inputArchive"]["sha256"] == (
    "8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e")
assert result["buildStatus"] == "success"
assert result["expectedD8Fallback"] is expected_d8_fallback
assert result["expectedHotSpotR8"] is expected_hotspot_r8
assert result["r8InternalTimingsEnabled"] is expected_profile
assert result["restore"]["durationMillis"] >= 0
assert result["preparation"]["fromRestoreCompletionToRunClickMillis"] >= 0
observability = result["observabilityRecord"]
observability_schema = json.loads(pathlib.Path(
    "tools/compiler-validation/build-observability.schema.json").read_text(encoding="utf-8"))
jsonschema.Draft202012Validator(
    observability_schema,
    format_checker=jsonschema.Draft202012Validator.FORMAT_CHECKER
).validate(observability)
assert observability["buildResult"]["status"] == "success"
assert observability["backend"] == expected_backend
if expected_d8_fallback or expected_hotspot_r8:
    counts = observability["compilerInvocationCounts"]
    assert metadata["deviceApiLevel"] == 35
    pressure = result["memoryPressure"]
    assert pressure["requestedBytes"] == metadata["requestedMemoryPressureBytes"]
    assert pressure["allocatedBytes"] == pressure["requestedBytes"]
    assert pressure["processPssIncreaseBytes"] >= 288 * 1024 * 1024
    assert pressure["availableMemoryDropBytes"] >= 96 * 1024 * 1024
    art_pre_jar_budget = next(
        decision for decision in observability["memory"]["budgetDecisions"]
        if decision["stage"] == "project_builder_r8_pre_jar")
    assert art_pre_jar_budget["mayStartCompilation"] is False
    sampling = observability["memory"]["periodicSampling"]
    assert sampling["sampleCount"] > 0 and sampling["samplingComplete"] is True
if expected_d8_fallback:
    counts = observability["compilerInvocationCounts"]
    assert counts.get("d8", 0) > 0 and counts.get("r8", 0) == 0
    assert counts.get("hotspotR8", 0) == 0
    assert result["memoryFallbackDiagnostics"]["admissionRejectionRecorded"] is True
    assert result["memoryFallbackDiagnostics"]["inputJarGenerated"] is False
elif expected_hotspot_r8:
    counts = observability["compilerInvocationCounts"]
    assert counts.get("hotspotR8", 0) > 0
    assert counts.get("r8", 0) == 0 and counts.get("d8", 0) == 0
    hotspot_pre_jar_budget = next(
        decision for decision in observability["memory"]["budgetDecisions"]
        if decision["stage"] == "project_builder_hotspot_r8_pre_jar")
    assert hotspot_pre_jar_budget["mayStartCompilation"] is True
    child_memory = observability["memory"]["childCompilerProcess"]
    assert child_memory["sampleCount"] > 0
    assert child_memory["processIdentities"]
    assert child_memory["maxSampledPssKb"] > 0
    assert child_memory["maxSampledProcessTreePssKb"] > child_memory["maxSampledPssKb"]
assert observability["dexInventory"]["count"] == len(
    observability["dexInventory"]["files"])
assert all(len(item["sha256"]) == 64
           for item in observability["dexInventory"]["files"])
assert result["dexProvenance"]["currentProjectBuildTransactionDexCount"] == (
    observability["dexInventory"]["count"])
assert result["apk"]["sha256"]
assert result["projectWorkspace"]["created"]
metadata["projectId"] = result["projectId"]
metadata["observedBackend"] = observability["backend"]
metadata_path.write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
print(result["projectId"])
PY
)

  if [[ "$profile_r8" == true || "$expect_d8_fallback" == true \
      || "$expect_hotspot_r8" == true ]]; then
    if [[ -z "$apk_temp_directory" ]]; then
      apk_temp_directory=$(mktemp -d "$RUNNER_TEMP/billing-apk-analysis.XXXXXX")
    fi
    apk_relative_path=$(python3 - "$record" <<'PY'
import json
import pathlib
import sys

result = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
relative = pathlib.PurePosixPath(result["apkPathRelativeToProject"])
if (not relative.parts or relative.is_absolute() or ".." in relative.parts
        or relative.parts[0] != "bin"
        or relative.suffix.lower() != ".apk"):
    raise SystemExit("ProjectBuilder reported an unsafe generated APK path")
print(relative.as_posix())
PY
)
    device_apk="/storage/emulated/0/.sketchware/mysc/$project_id/$apk_relative_path"
    local_apk="$apk_temp_directory/run-$run_index.apk"
    if ! adb pull "$device_apk" "$local_apk" >/dev/null; then
      echo "Could not pull the generated Billing APK into runner-temporary storage." >&2
      exit 1
    fi
    bash .github/scripts/smoke-test-generated-billing-apk.sh \
      "$local_apk" "$run_directory/runtime" "run-$run_index"
    python3 - "$run_directory/runtime/runtime-smoke.json" "$record" \
      "$run_directory/runtime/ui-rendering.json" <<'PY'
import json
import pathlib
import sys

smoke = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
build = json.loads(pathlib.Path(sys.argv[2]).read_text(encoding="utf-8"))
ui = json.loads(pathlib.Path(sys.argv[3]).read_text(encoding="utf-8"))
assert smoke["packageExpected"] == "com.torun.hero"
assert smoke["packageFromManifest"] == smoke["packageExpected"]
assert smoke["installSucceeded"] and smoke["packageIdentityVerified"]
assert smoke["launchSucceeded"] and smoke["resumedActivityAfterSmoke"]
assert smoke["processAliveAfterSmoke"]
assert smoke["uiHierarchyCaptured"] and smoke["visibleUiNodeCount"] > 0
assert smoke["safeBackNavigationSucceeded"] and smoke["relaunchSucceeded"]
assert smoke["screenWidth"] == ui["screenWidth"]
assert smoke["screenHeight"] == ui["screenHeight"]
assert ui["package"] == smoke["packageExpected"]
assert ui["visibleUiNodeCount"] == smoke["visibleUiNodeCount"]
assert "Free" in ui["visibleTextLabels"]
assert ui["safeBackControl"]["resourceId"] == "com.torun.hero:id/backButton"
assert ui["screenshotSizeBytes"] > 24
assert len(ui["screenshotSha256"]) == 64
assert smoke["initialProcessId"] == smoke["finalProcessId"]
assert not smoke["fatalStartupExceptionDetected"]
assert smoke["apkSha256"] == build["apk"]["sha256"]
assert smoke["apkSizeBytes"] == build["apk"]["sizeBytes"]
print("Verified generated APK install, rendered Billing UI, safe back/relaunch, runtime health, and build hash.")
PY
  fi

  for previous_project_id in "${seen_project_ids[@]}"; do
    if [[ "$previous_project_id" == "$project_id" ]]; then
      echo "ProjectBuilder reused project workspace ID $project_id" >&2
      exit 1
    fi
  done
  seen_project_ids+=("$project_id")
done

if [[ "$profile_r8" == true ]]; then
  analysis_arguments=(
    --apksigner "$ANDROID_HOME/build-tools/37.0.0/apksigner"
    --output-json "$output_root/apk-reproducibility.json"
    --output-summary "$output_root/apk-reproducibility.txt"
  )
  for ((run_index = 1; run_index <= run_count; run_index++)); do
    analysis_arguments+=(
      --apk "run-$run_index=$apk_temp_directory/run-$run_index.apk"
      --result "run-$run_index=$output_root/run-$run_index/real-project-build-result.json"
    )
  done
  python3 .github/scripts/analyze-billing-apk-reproducibility.py \
    "${analysis_arguments[@]}"
  python3 - "$output_root/apk-reproducibility.json" <<'PY'
import json
import pathlib
import sys

report = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
comparison = report["comparison"]
assert comparison["apkHashesIdentical"], "Repeated ART Billing APKs are not byte-identical"
assert comparison["signingMaterialStable"], "Repeated APK signing material differs"
assert not comparison["differenceCauses"], comparison["differenceCauses"]
assert not report["changedEntryDetails"], "Repeated APK ZIP entries differ"
print("Verified repeated Billing APK bytes, signatures, and ZIP entries are identical.")
PY
fi

printf '%s  %s\n' "$expected_snapshot_sha256" "$snapshot" | sha256sum --check