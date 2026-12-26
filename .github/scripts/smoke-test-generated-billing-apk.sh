#!/usr/bin/env bash
set -uo pipefail

if [[ "$#" -ne 3 ]]; then
  printf 'Usage: %s <generated-apk> <output-directory> <run-label>\n' "$0" >&2
  exit 2
fi

apk="$1"
output_directory="$2"
run_label="$3"
expected_package=com.torun.hero
mkdir -p "$output_directory"
result_file="$output_directory/runtime-smoke.json"
focused_log="$output_directory/runtime-logcat.txt"
badging_file="$output_directory/apk-badging.txt"
install_file="$output_directory/install.txt"
launch_file="$output_directory/launch.txt"
activity_file="$output_directory/activity-state.txt"
process_file="$output_directory/process-state.txt"
activity_after_back_file="$output_directory/activity-after-back.txt"
activity_after_relaunch_file="$output_directory/activity-after-relaunch.txt"
ui_hierarchy_file=
ui_screenshot_file=
ui_rendering_file="$output_directory/ui-rendering.json"
failure_reason=
package_name=
activity_name=
component=
initial_pid=
final_pid=
install_succeeded=false
package_identity_verified=false
launch_succeeded=false
process_alive=false
activity_resumed=false
fatal_detected=false
warning_count=0
ui_hierarchy_captured=false
visible_ui_node_count=0
safe_back_navigation_succeeded=false
relaunch_succeeded=false
screen_width=0
screen_height=0

raw_log=$(mktemp "${RUNNER_TEMP:-/tmp}/billing-startup-logcat.XXXXXX")
cleanup() {
  rm -f -- "$raw_log"
  if [[ -n "$ui_hierarchy_file" ]]; then
    rm -f -- "$ui_hierarchy_file"
  fi
  if [[ -n "$ui_screenshot_file" ]]; then
    rm -f -- "$ui_screenshot_file"
  fi
}
trap cleanup EXIT

write_result() {
  if ! python3 - "$result_file" "$run_label" "$apk" "$expected_package" \
      "$package_name" "$activity_name" "$component" "$initial_pid" "$final_pid" \
      "$install_succeeded" "$package_identity_verified" "$launch_succeeded" \
      "$process_alive" "$activity_resumed" "$fatal_detected" "$warning_count" \
      "$failure_reason" "$ui_hierarchy_captured" "$visible_ui_node_count" \
      "$safe_back_navigation_succeeded" "$relaunch_succeeded" \
      "$screen_width" "$screen_height" <<'PY'
import hashlib
import json
import pathlib
import sys

(result_path, run_label, apk_path, expected_package, package_name, activity_name,
 component, initial_pid, final_pid, install_succeeded, package_identity_verified,
 launch_succeeded, process_alive, activity_resumed, fatal_detected,
 warning_count, failure_reason, ui_hierarchy_captured, visible_ui_node_count,
 safe_back_navigation_succeeded, relaunch_succeeded, screen_width,
 screen_height) = sys.argv[1:]
apk = pathlib.Path(apk_path)
digest = hashlib.sha256(apk.read_bytes()).hexdigest() if apk.is_file() else None
result = {
    "schemaVersion": 1,
    "run": run_label,
    "packageExpected": expected_package,
    "packageFromManifest": package_name or None,
    "launcherActivity": activity_name or None,
    "launchComponent": component or None,
    "installSucceeded": install_succeeded == "true",
    "packageIdentityVerified": package_identity_verified == "true",
    "launchSucceeded": launch_succeeded == "true",
    "processAliveAfterSmoke": process_alive == "true",
    "resumedActivityAfterSmoke": activity_resumed == "true",
    "fatalStartupExceptionDetected": fatal_detected == "true",
    "uiHierarchyCaptured": ui_hierarchy_captured == "true",
    "visibleUiNodeCount": int(visible_ui_node_count),
    "safeBackNavigationSucceeded": safe_back_navigation_succeeded == "true",
    "relaunchSucceeded": relaunch_succeeded == "true",
    "screenWidth": int(screen_width),
    "screenHeight": int(screen_height),
    "startupWarningCount": int(warning_count),
    "initialProcessId": initial_pid or None,
    "finalProcessId": final_pid or None,
    "boundedSmokeDurationSeconds": 8,
    "apkSizeBytes": apk.stat().st_size if apk.is_file() else None,
    "apkSha256": digest,
    "failureReason": failure_reason or None,
}
pathlib.Path(result_path).write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
PY
  then
    return 1
  fi
}

fail() {
  failure_reason="$1"
  if [[ -n "$package_name" ]]; then
    adb logcat -d -v threadtime >"$raw_log" 2>/dev/null || true
    analyze_logcat || true
  fi
  write_result || true
  printf 'Billing APK smoke test failed: %s\n' "$failure_reason" >&2
  exit 1
}

analyze_logcat() {
  local analysis
  if ! analysis=$(python3 - "$raw_log" "$focused_log" "$expected_package" <<'PY'
import pathlib
import re
import sys

raw = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
focused_path = pathlib.Path(sys.argv[2])
package = sys.argv[3]
lines = raw.splitlines()
fatal_patterns = (
    re.compile(r"FATAL EXCEPTION", re.IGNORECASE),
    re.compile(r"Fatal signal", re.IGNORECASE),
    re.compile(r"ANR in\s+" + re.escape(package)),
    re.compile(r"Unable to start activity.*" + re.escape(package)),
    re.compile(r"Force finishing activity.*" + re.escape(package)),
    re.compile(r"Process:\s*" + re.escape(package)),
    re.compile(r"am_crash.*" + re.escape(package)),
    re.compile(r"am_anr.*" + re.escape(package)),
)
fatal_lines = [line for line in lines if any(pattern.search(line) for pattern in fatal_patterns)]
relevant = []
include_stack = False
for line in lines:
    if any(pattern.search(line) for pattern in fatal_patterns):
        include_stack = True
    if (package in line or "AndroidRuntime" in line or "BillingClient" in line
            or any(pattern.search(line) for pattern in fatal_patterns)
            or ("ActivityTaskManager" in line and package in line)
            or (include_stack and (line.startswith(" ") or line.startswith("\t")))):
        relevant.append(line)
    elif include_stack and line.strip() and not line.startswith(" "):
        include_stack = False
focused_path.write_text(
    "\n".join(relevant) + ("\n" if relevant else "No package-specific startup diagnostics.\n"),
    encoding="utf-8")
warning_lines = [line for line in relevant
                 if re.search(r"\b[Ww]/|\s[Ww]\s|\bWARN\b|\bWarning\b", line)]
print(("fatal" if fatal_lines else "clear") + "\t" + str(len(warning_lines)))
PY
  ); then
    return 1
  fi
  IFS=$'\t' read -r fatal_state warning_count <<<"$analysis"
  [[ "$fatal_state" == fatal || "$fatal_state" == clear ]] || return 1
  [[ "$fatal_state" == fatal ]] && fatal_detected=true || fatal_detected=false
}

activity_has_state() {
  local activity_state_file="$1"
  local expected_state="$2"
  python3 - "$activity_state_file" "$component" "$expected_state" <<'PY'
import pathlib
import re
import sys

text = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
expected_package, expected_activity = sys.argv[2].split("/", 1)
expected_state = sys.argv[3]
resumed_lines = [line for line in text.splitlines()
                 if re.search(r"mResumedActivity|ResumedActivity", line)]
if not resumed_lines:
    raise SystemExit(1)
matches_expected = False
for line in resumed_lines:
    match = re.search(re.escape(expected_package) + r"/([^\s}]+)", line)
    if not match:
        continue
    actual_activity = match.group(1).rstrip(",;")
    if actual_activity.startswith("."):
        actual_activity = expected_package + actual_activity
    if actual_activity == expected_activity:
        matches_expected = True
        break
if (expected_state == "present") != matches_expected:
    raise SystemExit(1)
PY
}

if [[ ! -s "$apk" ]]; then
  fail "generated APK is missing or empty"
fi
aapt="$ANDROID_HOME/build-tools/37.0.0/aapt"
if ! "$aapt" dump badging "$apk" >"$badging_file" 2>&1; then
  fail "manifest inspection failed"
fi
readarray -t manifest_values < <(python3 - "$badging_file" <<'PY'
import re
import sys

text = open(sys.argv[1], encoding="utf-8", errors="replace").read()
package = re.search(r"^package: name='([^']+)'", text, re.MULTILINE)
activity = re.search(r"^launchable-activity: name='([^']+)'", text, re.MULTILINE)
print(package.group(1) if package else "")
print(activity.group(1) if activity else "")
PY
)
package_name="${manifest_values[0]:-}"
activity_name="${manifest_values[1]:-}"
if [[ "$package_name" != "$expected_package" ]]; then
  fail "manifest package identity was '$package_name', expected '$expected_package'"
fi
if [[ -z "$activity_name" ]]; then
  fail "APK manifest does not declare a launcher activity"
fi
if [[ "$activity_name" == .* ]]; then
  activity_name="$package_name$activity_name"
elif [[ "$activity_name" != *.* ]]; then
  activity_name="$package_name.$activity_name"
fi
component="$package_name/$activity_name"

adb uninstall "$expected_package" >"$output_directory/uninstall.txt" 2>&1 || true
if ! adb logcat -c; then
  fail "could not clear logcat before installation"
fi
if ! adb install -r -g "$apk" >"$install_file" 2>&1; then
  fail "install command failed"
fi
if ! grep -Fxq 'Success' "$install_file"; then
  fail "install did not report Success"
fi
install_succeeded=true
installed_packages=$(adb shell pm list packages "$expected_package" 2>&1 || true)
if ! grep -Fxq "package:$expected_package" <<<"$installed_packages"; then
  fail "installed package identity could not be verified"
fi
package_paths=$(adb shell pm path "$expected_package" 2>&1 || true)
if [[ "$package_paths" != *"package:"*"base.apk"* ]]; then
  fail "PackageManager did not report the installed base APK"
fi
package_identity_verified=true

if ! adb shell am start -W -n "$component" >"$launch_file" 2>&1; then
  fail "launch command failed"
fi
if ! grep -Fq 'Status: ok' "$launch_file"; then
  fail "main activity launch did not report Status: ok"
fi
if ! python3 - "$launch_file" "$component" <<'PY'
import pathlib
import re
import sys

text = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
match = re.search(r"^Activity:\s+(\S+)", text, re.MULTILINE)
if not match:
    raise SystemExit(1)
expected_package, expected_activity = sys.argv[2].split("/", 1)
actual_package, actual_activity = match.group(1).split("/", 1)
if actual_activity.startswith("."):
    actual_activity = actual_package + actual_activity
if actual_package != expected_package or actual_activity != expected_activity:
    raise SystemExit(1)
PY
then
  fail "Android did not report the expected launcher activity"
fi
launch_succeeded=true

for attempt in {1..10}; do
  initial_pid=$(adb shell pidof -s "$expected_package" 2>/dev/null | tr -d '\r' || true)
  [[ -n "$initial_pid" ]] && break
  sleep 1
done
if [[ -z "$initial_pid" ]]; then
  fail "application process did not appear after launch"
fi
sleep 8
final_pid=$(adb shell pidof -s "$expected_package" 2>/dev/null | tr -d '\r' || true)
if [[ -n "$final_pid" && "$final_pid" == "$initial_pid" ]]; then
  process_alive=true
fi
if [[ "$process_alive" != true ]]; then
  fail "application process did not remain alive for the bounded smoke interval"
fi
adb shell dumpsys activity activities >"$activity_file" 2>&1 || true
activity_resumed=$(python3 - "$activity_file" "$component" <<'PY'
import pathlib
import re
import sys

text = pathlib.Path(sys.argv[1]).read_text(encoding="utf-8", errors="replace")
expected_package, expected_activity = sys.argv[2].split("/", 1)
for line in text.splitlines():
    if not re.search(r"mResumedActivity|ResumedActivity", line):
        continue
    match = re.search(re.escape(expected_package) + r"/([^\s}]+)", line)
    if not match:
        continue
    actual_activity = match.group(1).rstrip(",;")
    if actual_activity.startswith("."):
        actual_activity = expected_package + actual_activity
    if actual_activity == expected_activity:
        print("true")
        break
else:
    print("false")
PY
)
printf 'initialPid=%s\nfinalPid=%s\nsmokeDurationSeconds=8\n' \
  "$initial_pid" "$final_pid" >"$process_file"
if [[ "$activity_resumed" != true ]]; then
  fail "main application activity was not resumed after the smoke interval"
fi

safe_run_label=${run_label//[^A-Za-z0-9._-]/_}
remote_hierarchy="/sdcard/${safe_run_label}-ui.xml"
remote_screenshot="/sdcard/${safe_run_label}-ui.png"
ui_hierarchy_file=$(mktemp "${RUNNER_TEMP:-/tmp}/billing-ui-hierarchy.XXXXXX.xml")
ui_screenshot_file=$(mktemp "${RUNNER_TEMP:-/tmp}/billing-ui-screen.XXXXXX.png")
if ! adb shell uiautomator dump --compressed "$remote_hierarchy" \
    >"$output_directory/uiautomator-dump.txt" 2>&1; then
  fail "could not capture the Billing accessibility hierarchy"
fi
if ! adb pull "$remote_hierarchy" "$ui_hierarchy_file" \
    >"$output_directory/ui-hierarchy-pull.txt" 2>&1; then
  fail "could not retrieve the Billing accessibility hierarchy"
fi
if ! adb shell screencap -p "$remote_screenshot" \
    >"$output_directory/screencap.txt" 2>&1; then
  fail "could not capture the rendered Billing screen"
fi
if ! adb pull "$remote_screenshot" "$ui_screenshot_file" \
    >"$output_directory/ui-screenshot-pull.txt" 2>&1; then
  fail "could not retrieve the rendered Billing screen"
fi
if ! ui_metrics=$(python3 .github/scripts/analyze-billing-ui.py \
    --hierarchy "$ui_hierarchy_file" --screenshot "$ui_screenshot_file" \
    --package "$expected_package" --output "$ui_rendering_file" \
    2>"$output_directory/ui-analysis-error.txt"); then
  fail "rendered Billing UI did not satisfy its visual/accessibility checks"
fi
IFS=$'\t' read -r visible_ui_node_count screen_width screen_height back_tap_x back_tap_y \
  <<<"$ui_metrics"
ui_hierarchy_captured=true

if ! adb shell input tap "$back_tap_x" "$back_tap_y" \
    >"$output_directory/safe-back-navigation.txt" 2>&1; then
  fail "could not activate the source-verified safe back control"
fi
sleep 1
if ! adb shell dumpsys activity activities >"$activity_after_back_file" 2>&1; then
  fail "could not inspect activity state after safe back navigation"
fi
if ! activity_has_state "$activity_after_back_file" absent; then
  fail "safe back control did not leave the Billing main activity"
fi
safe_back_navigation_succeeded=true

if ! adb shell am start -W -n "$component" >"$output_directory/relaunch.txt" 2>&1; then
  fail "could not relaunch the Billing main activity after safe navigation"
fi
if ! grep -Fq 'Status: ok' "$output_directory/relaunch.txt"; then
  fail "Billing main activity relaunch did not report Status: ok"
fi
sleep 1
if ! adb shell dumpsys activity activities >"$activity_after_relaunch_file" 2>&1; then
  fail "could not inspect activity state after relaunch"
fi
if ! activity_has_state "$activity_after_relaunch_file" present; then
  fail "Billing main activity was not resumed after relaunch"
fi
relaunch_succeeded=true

if ! adb logcat -d -v threadtime >"$raw_log" 2>/dev/null; then
  fail "could not collect startup logcat"
fi
if ! analyze_logcat; then
  fail "could not analyze startup logcat"
fi
if [[ "$fatal_detected" == true ]]; then
  fail "startup exception or fatal crash was recorded in logcat"
fi
if ! write_result; then
  printf 'Billing APK smoke test could not write its JSON result.\n' >&2
  exit 1
fi
printf 'Installed and launched %s (%s); PID %s remained alive for 8 seconds.\n' \
  "$package_name" "$activity_name" "$final_pid"