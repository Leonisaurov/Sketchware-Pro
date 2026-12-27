#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
    printf 'Usage: %s <new-corpus-output-directory>\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
lab_dir=$(cd -- "$script_dir/.." && pwd)
repo_dir=$(cd -- "$script_dir/../../.." && pwd)
output_parent=$(cd -- "$(dirname -- "$1")" && pwd)
output_dir="$output_parent/$(basename -- "$1")"
build_timeout_seconds=${BUILD_TIMEOUT_SECONDS:-900}
max_output_bytes=${MAX_OUTPUT_BYTES:-536870912}
max_output_file_kib=${MAX_OUTPUT_FILE_KIB:-131072}
max_free_bytes=${MIN_FREE_BYTES:-1073741824}

if [[ -e "$output_dir" ]]; then
    printf 'Refusing to overwrite corpus output: %s\n' "$output_dir" >&2
    exit 2
fi
if [[ ! "$build_timeout_seconds" =~ ^[1-9][0-9]*$ || ! "$max_output_bytes" =~ ^[1-9][0-9]*$ \
        || ! "$max_output_file_kib" =~ ^[1-9][0-9]*$ || ! "$max_free_bytes" =~ ^[1-9][0-9]*$ ]]; then
    printf 'Build and storage limits must be positive integers\n' >&2
    exit 2
fi
if (( build_timeout_seconds > 1800 || max_output_bytes > 2147483648 \
        || max_output_file_kib > 262144 )); then
    printf 'Limits exceed the corpus builder caps (30 min, 2 GiB total, 256 MiB per file)\n' >&2
    exit 2
fi
available_bytes=$(df -B1 --output=avail "$output_parent" | tail -n 1 | tr -d ' ')
if (( available_bytes < max_free_bytes )); then
    printf 'Insufficient free space: need at least %s bytes, have %s\n' \
        "$max_free_bytes" "$available_bytes" >&2
    exit 2
fi

mkdir -- "$output_dir"
corpus_artifacts="$output_dir/program"
mkdir -- "$corpus_artifacts"
timeout --signal=TERM --kill-after=15s "$build_timeout_seconds" \
    "$repo_dir/gradlew" --no-daemon --max-workers=2 \
    --project-cache-dir "$output_dir/gradle-project-cache" \
    -p "$script_dir" -PcorpusOutputDir="$corpus_artifacts" corpusArtifacts

ulimit -f "$max_output_file_kib"
generator_classes="$output_dir/generator-classes"
mkdir -- "$generator_classes"
"${JAVA_HOME:?Set JAVA_HOME to JDK 25}/bin/javac" -d "$generator_classes" \
    "$lab_dir/SyntheticJarGenerator.java"
timeout --signal=TERM --kill-after=10s 300s \
    "$JAVA_HOME/bin/java" -Xms64m -Xmx512m -XX:+UseG1GC \
    -cp "$generator_classes" SyntheticJarGenerator 66000 \
    "$corpus_artifacts/multidex-binary-66000.jar" binary
timeout --signal=TERM --kill-after=10s 600s \
    "$JAVA_HOME/bin/java" -Xms64m -Xmx512m -XX:+UseG1GC \
    -cp "$generator_classes" SyntheticJarGenerator 300000 \
    "$corpus_artifacts/multidex-binary-300000-reachable-80000.jar" binary 80000
timeout --signal=TERM --kill-after=10s 600s \
    "$JAVA_HOME/bin/java" -Xms64m -Xmx512m -XX:+UseG1GC \
    -cp "$generator_classes" SyntheticJarGenerator 200000 \
    "$corpus_artifacts/multidex-mixed-200000.jar" mixed
timeout --signal=TERM --kill-after=10s 180s \
    "$JAVA_HOME/bin/java" -Xms64m -Xmx512m -XX:+UseG1GC \
    -cp "$generator_classes" SyntheticJarGenerator 10000 \
    "$corpus_artifacts/scaled-mixed-10000.jar" mixed

cp -- "$script_dir/rules.pro" "$corpus_artifacts/rules.pro"
cp -- "$script_dir/rules-scaled.pro" "$corpus_artifacts/rules-scaled.pro"
cp -- "$script_dir/rules-multidex.pro" "$corpus_artifacts/rules-multidex.pro"
cp -- "$script_dir/rules-multidex-capacity.pro" \
    "$corpus_artifacts/rules-multidex-capacity.pro"
printf 'workload=multidex-capacity generated_classes=300000 reachable_classes=80000 unreferenced_classes=220000 synthetic_run_methods=300000 topology=binary\nworkload=multidex-large generated_classes=200000 reachable_classes=200000 unreferenced_classes=0 synthetic_run_methods=200000 topology=mixed\n' \
    > "$output_dir/corpus-workloads.txt"
(
    cd -- "$corpus_artifacts"
    for jar in ./*.jar ./dependencies/*.jar; do
        [[ -f "$jar" ]] && sha256sum "$jar"
    done | LC_ALL=C sort
) > "$output_dir/corpus.sha256"
printf 'BUILD_TIMEOUT_SECONDS=%s\nMAX_OUTPUT_BYTES=%s\nMAX_OUTPUT_FILE_KIB=%s\n' \
    "$build_timeout_seconds" "$max_output_bytes" "$max_output_file_kib" \
    > "$output_dir/limits.txt"
actual_output_bytes=$(du -sb -- "$output_dir" | cut -f 1)
if (( actual_output_bytes > max_output_bytes )); then
    printf 'Corpus output exceeded storage budget: %s > %s bytes\n' \
        "$actual_output_bytes" "$max_output_bytes" >&2
    exit 1
fi
printf 'CORPUS_OUTPUT_BYTES=%s\n' "$actual_output_bytes" >> "$output_dir/limits.txt"