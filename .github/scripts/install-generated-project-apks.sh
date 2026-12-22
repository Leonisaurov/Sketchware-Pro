#!/usr/bin/env bash
set -euo pipefail

logcat_file="$1"
output_directory="$2"
mkdir -p "$output_directory"

metadata=$(python3 - "$logcat_file" <<'PY'
import re
import sys

log_path = sys.argv[1]
marker = "HOTSPOT_PROJECT_BUILDER_APKS "
records = []
with open(log_path, encoding="utf-8", errors="replace") as log:
    for line in log:
        if marker not in line:
            continue
        fields = {}
        for field in line.split(marker, 1)[1].split():
            if "=" in field:
                key, value = field.split("=", 1)
                fields[key] = value
        records.append(fields)

for fields in reversed(records):
    package = fields.get("package", "")
    art = fields.get("art", "")
    hotspot = fields.get("hotspot", "")
    if not package.startswith("pro.sketchware.test.hotspot"):
        continue
    pattern = r"/storage/emulated/0/Download/hotspot_ci_[0-9a-f]{32}-(art|hotspot)\.apk"
    if re.fullmatch(pattern, art) and re.fullmatch(pattern, hotspot):
        print(package)
        print(art)
        print(hotspot)
        break
PY
)

mapfile -t artifact_metadata <<< "$metadata"
if [[ "${#artifact_metadata[@]}" -ne 3 ]]; then
  printf 'ProjectBuilder instrumentation did not report two valid APK paths.\n' >&2
  exit 1
fi
package_name="${artifact_metadata[0]}"
art_apk="${artifact_metadata[1]}"
hotspot_apk="${artifact_metadata[2]}"

cleanup() {
  if [[ -n "$package_name" ]]; then
    adb shell pm uninstall "$package_name" \
      >"$output_directory/uninstall.txt" 2>&1 || true
  fi
  if [[ -n "$art_apk" && -n "$hotspot_apk" ]]; then
    adb shell rm -f "$art_apk" "$hotspot_apk" \
      "/data/local/tmp/$(basename "$art_apk")" \
      "/data/local/tmp/$(basename "$hotspot_apk")" \
      >"$output_directory/remove-test-apks.txt" 2>&1 || true
  fi
}
trap cleanup EXIT

install_and_launch() {
  local backend="$1"
  local apk_path="$2"
  local install_path="/data/local/tmp/$(basename "$apk_path")"
  local copy_output
  local install_output
  local launch_output
  local attempt

  if ! adb shell test -r "$apk_path"; then
    printf '%s APK is not readable by adb shell: %s\n' "$backend" "$apk_path" >&2
    return 1
  fi
  if ! copy_output=$(adb shell cp "$apk_path" "$install_path" 2>&1); then
    printf '%s APK staging copy failed:\n%s\n' "$backend" "$copy_output" >&2
    printf '%s\n' "$copy_output" >"$output_directory/${backend}-stage.txt"
    return 1
  fi
  adb shell chmod 644 "$install_path"
  printf 'Staged %s APK at %s\n%s\n' "$backend" "$install_path" "$copy_output" \
    | tee "$output_directory/${backend}-stage.txt"
  adb shell am force-stop "$package_name"
  adb logcat -c
  if ! install_output=$(adb shell pm install -r -t -g "$install_path" 2>&1); then
    printf '%s APK installation command failed:\n%s\n' "$backend" "$install_output" >&2
    printf '%s\n' "$install_output" >"$output_directory/${backend}-install.txt"
    return 1
  fi
  printf '%s\n' "$install_output" | tee "$output_directory/${backend}-install.txt"
  if [[ "$install_output" != *Success* ]]; then
    printf '%s APK installation was rejected.\n' "$backend" >&2
    return 1
  fi

  if ! launch_output=$(adb shell am start -W -n "$package_name/.MainActivity" 2>&1); then
    printf '%s APK launch command failed:\n%s\n' "$backend" "$launch_output" >&2
    printf '%s\n' "$launch_output" >"$output_directory/${backend}-launch.txt"
    return 1
  fi
  printf '%s\n' "$launch_output" | tee "$output_directory/${backend}-launch.txt"
  if [[ "$launch_output" != *"Status: ok"* ]]; then
    printf '%s APK Activity did not start successfully.\n' "$backend" >&2
    return 1
  fi

  for attempt in {1..15}; do
    adb logcat -d -s SketchwareProjectBuilderSample:I \
      >"$output_directory/${backend}-activity.log"
    if python3 -c 'import sys; sys.exit(0 if "HOTSPOT_PROJECT_APK_OK" in open(sys.argv[1], encoding="utf-8", errors="replace").read() else 1)' \
        "$output_directory/${backend}-activity.log"; then
      printf '%s APK executed its generated Activity successfully.\n' "$backend"
      return 0
    fi
    sleep 1
  done
  printf '%s APK Activity did not emit its success marker.\n' "$backend" >&2
  return 1
}

install_and_launch art "$art_apk"
install_and_launch hotspot "$hotspot_apk"