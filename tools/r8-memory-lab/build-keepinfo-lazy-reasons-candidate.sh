#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
    printf 'Usage: %s <pinned-r8-source-dir> <baseline-classpath.jar> <new-output.jar>\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
source_dir=$(cd -- "$1" && pwd)
source_shaking_dir="$source_dir/src/main/java/com/android/tools/r8/shaking"
baseline_jar=$(readlink -f -- "$2")
output_jar=$(mkdir -p -- "$(dirname -- "$3")" && cd -- "$(dirname -- "$3")" && pwd)/$(basename -- "$3")
expected_baseline_sha256=57dc840023d1500ce02be0bf9fafe06fdd63ec62e895f7fcc76d5c9b2be0ed7a
jdk_home=${R8_BUILD_JAVA_HOME:-$source_dir/third_party/openjdk/jdk-11/linux}
javac="$jdk_home/bin/javac"
jar="$jdk_home/bin/jar"

if [[ ! -f "$source_shaking_dir/KeepInfo.java" || ! -f "$source_shaking_dir/KeepInfoCollection.java" \
        || ! -f "$baseline_jar" || ! -x "$javac" || ! -x "$jar" ]]; then
    printf 'Pinned R8 source, baseline JAR, or JDK 11 toolchain is missing.\n' >&2
    exit 2
fi
if [[ -e "$output_jar" ]]; then
    printf 'Refusing to overwrite candidate JAR: %s\n' "$output_jar" >&2
    exit 2
fi
actual_baseline_sha256=$(sha256sum "$baseline_jar" | cut -d ' ' -f 1)
if [[ "$actual_baseline_sha256" != "$expected_baseline_sha256" ]]; then
    printf 'Unexpected baseline classpath JAR SHA-256: %s\n' "$actual_baseline_sha256" >&2
    exit 2
fi

tmp_root=${TMPDIR:-/dev/shm}
tmp_dir=$(mktemp -d "$tmp_root/r8-keepinfo-lazy-reasons.XXXXXX")
cleanup() {
    rm -rf -- "$tmp_dir"
}
trap cleanup EXIT

mkdir -p "$tmp_dir/source" "$tmp_dir/classes"
python3 "$script_dir/instrument-keepinfo-lazy-reasons.py" \
    "$source_shaking_dir" "$tmp_dir/source"
"$javac" -source 11 -target 11 -proc:none -sourcepath '' \
    -classpath "$baseline_jar" -d "$tmp_dir/classes" \
    "$tmp_dir/source/KeepInfo.java" \
    "$tmp_dir/source/KeepInfoCollection.java"

cp -- "$baseline_jar" "$output_jar"
"$jar" uf "$output_jar" -C "$tmp_dir/classes" com/android/tools/r8/shaking
printf 'BASELINE_SHA256=%s\nTRANSFORM_SHA256=%s\n' \
    "$actual_baseline_sha256" \
    "$(sha256sum "$script_dir/instrument-keepinfo-lazy-reasons.py" | cut -d ' ' -f 1)"
printf 'CANDIDATE_SHA256=%s\nCANDIDATE_JAR=%s\n' \
    "$(sha256sum "$output_jar" | cut -d ' ' -f 1)" "$output_jar"