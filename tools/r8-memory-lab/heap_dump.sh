#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 3 ]]; then
    printf 'Usage: %s <r8.jar> <new-output-directory> <program.jar> [program.jar ...]\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
r8_jar=$(readlink -f -- "$1")
if [[ -e "$2" ]]; then
    printf 'Refusing to overwrite an existing output directory: %s\n' "$2" >&2
    exit 2
fi
output_dir=$(mkdir -p -- "$2" && cd -- "$2" && pwd)
shift 2
program_jars=()
for jar in "$@"; do
    program_jars+=("$(readlink -f -- "$jar")")
done

java_bin=${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}
java_bin=${java_bin:-$(command -v java)}
javac_bin=${JAVAC:-${JAVA_HOME:+$JAVA_HOME/bin/javac}}
javac_bin=${javac_bin:-$(command -v javac)}
heap=${HEAP:-512m}
gc=${GC:-G1}
workers=${R8_THREADS:-4}
min_api=${MIN_API:-26}
dump_delay_ms=${DUMP_DURING_RUN_MS:-0}
dump_path="$output_dir/retained.hprof"
library_jar="$output_dir/minimal-java-base.jar"
rules_file="$output_dir/keep.pro"
dex_output="$output_dir/dex"

if [[ ! -f "$r8_jar" ]]; then
    printf 'R8 jar not found: %s\n' "$r8_jar" >&2
    exit 2
fi
if [[ -e "$output_dir/metadata.txt" || -e "$dump_path" || -e "$output_dir/dex" \
        || -e "$output_dir/generator-classes" || -e "$output_dir/harness-classes" ]]; then
    printf 'Refusing to overwrite an existing heap-dump run: %s\n' "$output_dir" >&2
    exit 2
fi
if [[ ! "$heap" =~ ^[1-9][0-9]*[kKmMgG]$ ]]; then
    printf 'HEAP must be a value such as 512m or 1g\n' >&2
    exit 2
fi
if [[ ! "$workers" =~ ^[1-9][0-9]*$ ]]; then
    printf 'R8_THREADS must be a positive integer\n' >&2
    exit 2
fi
if [[ ! "$dump_delay_ms" =~ ^[0-9]+$ ]]; then
    printf 'DUMP_DURING_RUN_MS must be zero or a positive integer\n' >&2
    exit 2
fi
if [[ "$gc" != G1 && "$gc" != Serial ]]; then
    printf 'GC must be G1 or Serial\n' >&2
    exit 2
fi
if [[ -z "${JAVA_HOME:-}" || ! -d "$JAVA_HOME" ]]; then
    printf 'Set JAVA_HOME to the JDK used for the run\n' >&2
    exit 2
fi

mkdir -p -- "$output_dir"
"$java_bin" -cp "$r8_jar" com.android.tools.r8.R8 --version > "$output_dir/r8-version.txt" 2>&1
generator_classes="$output_dir/generator-classes"
harness_classes="$output_dir/harness-classes"
mkdir -- "$generator_classes" "$harness_classes"
"$javac_bin" -d "$generator_classes" "$script_dir/SyntheticJarGenerator.java"
"$javac_bin" -cp "$r8_jar" -d "$harness_classes" "$script_dir/R8HeapDumpHarness.java"
"$java_bin" -cp "$generator_classes" SyntheticJarGenerator --library "$library_jar"
printf -- '-keep class bench.C000000 { public static void run(); }\n' > "$rules_file"
mkdir -- "$dex_output"

{
    printf 'R8_SHA256=%s\n' "$(sha256sum "$r8_jar" | cut -d ' ' -f 1)"
    printf 'JDK=%s\n' "$("$java_bin" -version 2>&1 | head -n 1)"
    printf 'HEAP=%s\nGC=%s\nR8_THREADS=%s\nMIN_API=%s\nDUMP_DURING_RUN_MS=%s\n' \
        "$heap" "$gc" "$workers" "$min_api" "$dump_delay_ms"
    printf 'LIBRARY_SHA256=%s\n' "$(sha256sum "$library_jar" | cut -d ' ' -f 1)"
    for jar in "${program_jars[@]}"; do
        printf 'PROGRAM_JAR=%s\nPROGRAM_SHA256=%s\n' "$jar" "$(sha256sum "$jar" | cut -d ' ' -f 1)"
    done
} > "$output_dir/metadata.txt"

java_options=("-Xmx$heap" "-XX:+Use${gc}GC" \
    "-Dr8.heapdump.delay.ms=$dump_delay_ms" \
    "-Xlog:gc:file=$output_dir/gc.log:uptime,level,tags")
set +e
/usr/bin/time -f '%e,%M' -o "$output_dir/time.txt" \
    "$java_bin" "${java_options[@]}" -cp "$r8_jar:$harness_classes" \
    R8HeapDumpHarness "$min_api" "$workers" "$library_jar" \
    "$rules_file" "$dex_output" "$output_dir/mapping.txt" "$dump_path" "${program_jars[@]}" \
    > "$output_dir/stdout.log" 2> "$output_dir/stderr.log"
exit_code=$?
set -e
printf 'EXIT_CODE=%s\n' "$exit_code" >> "$output_dir/metadata.txt"
if [[ $exit_code -ne 0 ]]; then
    printf 'Heap-dump harness failed with exit code %s; inspect %s\n' "$exit_code" "$output_dir/stderr.log" >&2
    exit "$exit_code"
fi
printf 'Heap dump run completed: %s\n' "$dump_path"