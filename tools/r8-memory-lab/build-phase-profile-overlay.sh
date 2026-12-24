#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
    printf 'Usage: %s <pinned-r8-source-dir> <baseline-classpath.jar> <new-output.jar>\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
source_dir=$(cd -- "$1" && pwd)
baseline_jar=$(readlink -f -- "$2")
output_jar=$(mkdir -p -- "$(dirname -- "$3")" && cd -- "$(dirname -- "$3")" && pwd)/$(basename -- "$3")
source_file="$source_dir/src/main/java/com/android/tools/r8/R8.java"
jdk_home=${R8_BUILD_JAVA_HOME:-$source_dir/third_party/openjdk/jdk-11/linux}
javac="$jdk_home/bin/javac"
jar="$jdk_home/bin/jar"

if [[ ! -f "$source_file" || ! -f "$baseline_jar" || ! -x "$javac" || ! -x "$jar" ]]; then
    printf 'R8 source, baseline JAR, or pinned JDK 11 toolchain is missing.\n' >&2
    exit 2
fi
if [[ -e "$output_jar" ]]; then
    printf 'Refusing to overwrite phase-profile JAR: %s\n' "$output_jar" >&2
    exit 2
fi
tmp_root=${TMPDIR:-/dev/shm}
tmp_dir=$(mktemp -d "$tmp_root/r8-phase-overlay.XXXXXX")
cleanup() {
    rm -rf -- "$tmp_dir"
}
trap cleanup EXIT

mkdir -p "$tmp_dir/source/src/main/java/com/android/tools/r8" "$tmp_dir/classes"
python3 "$script_dir/instrument-r8-source.py" "$source_file" \
    "$tmp_dir/source/src/main/java/com/android/tools/r8/R8.java"

"$javac" -source 11 -target 11 -proc:none -sourcepath '' \
    -classpath "$baseline_jar" -d "$tmp_dir/classes" \
    "$tmp_dir/source/src/main/java/com/android/tools/r8/R8.java" \
    "$script_dir/R8PhaseProfiler.java"

cp -- "$baseline_jar" "$output_jar"
"$jar" uf "$output_jar" -C "$tmp_dir/classes" com/android/tools/r8
printf 'BASELINE_SHA256=%s\nSOURCE_R8_JAVA_SHA256=%s\nPROFILE_TRANSFORM_SHA256=%s\n' \
    "$(sha256sum "$baseline_jar" | cut -d ' ' -f 1)" \
    "$(sha256sum "$source_file" | cut -d ' ' -f 1)" \
    "$(sha256sum "$script_dir/instrument-r8-source.py" "$script_dir/R8PhaseProfiler.java" | sha256sum | cut -d ' ' -f 1)"
printf 'PROFILE_JAR_SHA256=%s\nPROFILE_JAR=%s\n' \
    "$(sha256sum "$output_jar" | cut -d ' ' -f 1)" "$output_jar"