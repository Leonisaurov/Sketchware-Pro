#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    printf 'Usage: %s <clean-r8-source-checkout> <output-jar>\n' "$0" >&2
    exit 2
fi

source_dir=$(cd -- "$1" && pwd)
output_jar=$(realpath -m -- "$2")
output_dir=$(dirname -- "$output_jar")
mkdir -p -- "$output_dir"
metadata_file="$output_jar.metadata.properties"
diff_file="$output_jar.source.diff"

r8_source_commit=bf6e13e25526b25c119a16066d5ea88c53347cfb
depot_tools_commit=5aa429223a9311d10460e5e96947e68abb591119
r8_source_file=src/main/java/com/android/tools/r8/threading/TaskCollection.java
r8_source_file_sha256=151e285f256b2edb0b6251e80c7057622f53b78ef9d9555edde4939eac8fae38
r8_patch_file=0004-taskcollection-in-place-filter.patch
r8_patch_sha256=ec12e87e1414f4644d3a221fdf9ecbb4dea833872c2995de8631926a5695ab17
r8_version=9.4.26

script_dir=$(cd -- "$(dirname -- "$0")" && pwd)
repo_dir=$(cd -- "$script_dir/../.." && pwd)
patch="$repo_dir/tools/r8-memory-lab/patches/$r8_patch_file"

fail() {
    printf 'build-patched-r8: %s\n' "$1" >&2
    exit 1
}

[[ -d "$source_dir/.git" ]] || fail "R8 source checkout is missing: $source_dir"
[[ ! -e "$source_dir/build" ]] \
    || fail 'Use a fresh R8 checkout with no existing build directory'
[[ -n "${JAVA_HOME:-}" && -x "$JAVA_HOME/bin/java" ]] \
    || fail 'Set JAVA_HOME to the pinned R8 source-build JDK 11'
command -v gclient >/dev/null 2>&1 || fail 'Pinned depot_tools must be on PATH'
actual_depot_tools_commit=$(git -C "$(dirname -- "$(command -v gclient)")" rev-parse HEAD)
[[ "$actual_depot_tools_commit" == "$depot_tools_commit" ]] \
    || fail "Expected depot_tools $depot_tools_commit, found $actual_depot_tools_commit"
[[ ! -e "$output_jar" && ! -e "$metadata_file" && ! -e "$diff_file" ]] \
    || fail "Refusing to overwrite an existing output in $output_dir"

actual_source_commit=$(git -C "$source_dir" rev-parse HEAD)
[[ "$actual_source_commit" == "$r8_source_commit" ]] \
    || fail "Expected R8 $r8_source_commit, found $actual_source_commit"
[[ -z "$(git -C "$source_dir" status --porcelain --untracked-files=no)" ]] \
    || fail 'R8 source checkout has tracked modifications before applying the candidate'

source_file="$source_dir/$r8_source_file"
printf '%s  %s\n' "$r8_source_file_sha256" "$source_file" | sha256sum --check --status \
    || fail 'Pinned R8 source file checksum mismatch'
printf '%s  %s\n' "$r8_patch_sha256" "$patch" | sha256sum --check --status \
    || fail 'Pinned R8 patch checksum mismatch'

source_java_version=$("$JAVA_HOME/bin/java" -version 2>&1 | head -n 1)
[[ "$source_java_version" == *'11.'* ]] \
    || fail "Expected JDK 11 for the R8 source build, found: $source_java_version"
export DEPOT_TOOLS_UPDATE=0

awk '1' "$patch" | git -C "$source_dir" apply --check -
awk '1' "$patch" | git -C "$source_dir" apply -
git -C "$source_dir" diff --check
changed_files=$(git -C "$source_dir" diff --name-only)
[[ "$changed_files" == "$r8_source_file" ]] \
    || fail "Patch changed unexpected source files: $changed_files"
git -C "$source_dir" diff --binary > "$diff_file"

(cd -- "$source_dir" && ./tools/gradle.py r8)
changed_files=$(git -C "$source_dir" diff --name-only)
[[ "$changed_files" == "$r8_source_file" ]] \
    || fail "R8 build modified unexpected tracked source files: $changed_files"
source_jar="$source_dir/build/libs/r8.jar"
[[ -s "$source_jar" ]] || fail 'Pinned R8 source build did not produce build/libs/r8.jar'
cp -- "$source_jar" "$output_jar"

r8_version_output=$("$JAVA_HOME/bin/java" -cp "$output_jar" \
    com.android.tools.r8.R8 --version 2>&1)
[[ "$r8_version_output" == *"$r8_version"* ]] \
    || fail "Built artifact did not report R8 $r8_version: $r8_version_output"
test_classes="$source_dir/build/taskcollection-contract-classes"
mkdir -p -- "$test_classes"
"$JAVA_HOME/bin/javac" --release 11 -classpath "$output_jar" \
    -d "$test_classes" "$repo_dir/tools/r8-memory-lab/TaskCollectionSemanticsTest.java"
"$JAVA_HOME/bin/java" -classpath "$output_jar:$test_classes" \
    com.android.tools.r8.threading.TaskCollectionSemanticsTest
r8_built_jar_sha256=$(sha256sum "$output_jar" | cut -d ' ' -f 1)
r8_built_jar_bytes=$(stat -c '%s' "$output_jar")
r8_applied_diff_sha256=$(sha256sum "$diff_file" | cut -d ' ' -f 1)

printf 'r8_version=%s\nr8_source_commit=%s\ndepot_tools_commit=%s\n' \
    "$r8_version" "$r8_source_commit" "$depot_tools_commit" > "$metadata_file"
printf 'r8_source_file=%s\nr8_source_file_sha256=%s\n' \
    "$r8_source_file" "$r8_source_file_sha256" >> "$metadata_file"
printf 'r8_patch_file=%s\nr8_patch_sha256=%s\n' \
    "$r8_patch_file" "$r8_patch_sha256" >> "$metadata_file"
printf 'r8_applied_diff_sha256=%s\nr8_built_jar_sha256=%s\nr8_built_jar_bytes=%s\nr8_build_java_version=%s\n' \
    "$r8_applied_diff_sha256" "$r8_built_jar_sha256" "$r8_built_jar_bytes" \
    "$source_java_version" \
    >> "$metadata_file"

printf 'PATCHED_R8_JAR=%s\nPATCHED_R8_SHA256=%s\nPATCHED_R8_METADATA=%s\n' \
    "$output_jar" "$r8_built_jar_sha256" "$metadata_file"