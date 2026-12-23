#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    printf 'Usage: %s <r8.jar> <new-output-directory>\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
r8_jar=$(readlink -f -- "$1")
if [[ ! -f "$r8_jar" || -e "$2" ]]; then
    printf 'R8 JAR must exist and output directory must be new.\n' >&2
    exit 2
fi
if [[ -z "${INPUT_JARS:-}" || -z "${LIBRARY_JARS:-}" || -z "${RULES_FILE:-}" ]]; then
    printf 'Set INPUT_JARS, LIBRARY_JARS, and RULES_FILE to fixed workload inputs.\n' >&2
    exit 2
fi
if [[ -z "${JAVA_HOME:-}" || ! -d "$JAVA_HOME" ]]; then
    printf 'Set JAVA_HOME to the JDK used for the runs.\n' >&2
    exit 2
fi

output_dir=$(mkdir -p -- "$2" && cd -- "$2" && pwd)
heap_list=${HEAPS:-256m,384m,512m,768m,1024m}
repetitions=${REPETITIONS:-3}
per_run_timeout=${RUN_TIMEOUT_SECONDS:-300}
total_timeout=${TOTAL_TIMEOUT_SECONDS:-1800}
max_output_bytes=${MAX_OUTPUT_BYTES:-536870912}
max_output_file_kib=${MAX_OUTPUT_FILE_KIB:-16384}
threads=${R8_THREADS:-4}
initial_heap=${XMS:-JVM_DEFAULT}

if [[ ! "$repetitions" =~ ^[1-3]$ || ! "$per_run_timeout" =~ ^[1-9][0-9]*$ \
        || ! "$total_timeout" =~ ^[1-9][0-9]*$ || ! "$max_output_bytes" =~ ^[1-9][0-9]*$ \
        || ! "$max_output_file_kib" =~ ^[1-9][0-9]*$ || ! "$threads" =~ ^[1-9][0-9]*$ ]]; then
    printf 'Invalid sweep limit or repetition count.\n' >&2
    exit 2
fi
if (( per_run_timeout > 300 || total_timeout > 1800 || max_output_bytes > 1073741824 \
        || max_output_file_kib > 32768 || threads > 8 )); then
    printf 'Sweep limits exceed caps: 5 min/run, 30 min total, 1 GiB output, 32 MiB/file, 8 workers.\n' >&2
    exit 2
fi

IFS=',' read -r -a heaps <<< "$heap_list"
if (( ${#heaps[@]} == 0 || ${#heaps[@]} > 5 )); then
    printf 'HEAPS must contain one to five values.\n' >&2
    exit 2
fi
previous_heap_mib=0
for heap in "${heaps[@]}"; do
    if [[ ! "$heap" =~ ^([1-9][0-9]*)([mMgG])$ ]]; then
        printf 'Invalid heap size: %s\n' "$heap" >&2
        exit 2
    fi
    heap_value=${BASH_REMATCH[1]}
    heap_unit=${BASH_REMATCH[2],,}
    heap_mib=$heap_value
    if [[ "$heap_unit" == g ]]; then
        heap_mib=$((heap_value * 1024))
    fi
    if (( heap_mib <= previous_heap_mib || heap_mib > 2048 )); then
        printf 'HEAPS must be strictly increasing and no larger than 2048 MiB.\n' >&2
        exit 2
    fi
    previous_heap_mib=$heap_mib
done

started=$SECONDS
status=NO_STABLE_HEAP_IN_RANGE
printf 'sweep_heap,repetition,harness_exit,r8_version,r8_sha256,library_sha256,graph_shape,classes,input_sha256,input_bytes,heap,initial_heap,gc,threads,outcome,exit_code,elapsed_seconds,max_rss_kb,gc_pause_ms,peak_post_gc_used_heap_kb,final_post_gc_used_heap_kb,last_full_gc_used_heap_kb,gc_pause_count,dex_files,dex_bytes,user_cpu_seconds,system_cpu_seconds\n' \
    > "$output_dir/heap-sweep.csv"
printf 'R8_SHA256=%s\nJDK=%s\nHEAPS=%s\nINITIAL_HEAP=%s\nREPETITIONS=%s\nFAIL_FAST_OOM=1\nRUN_TIMEOUT_SECONDS=%s\nTOTAL_TIMEOUT_SECONDS=%s\nMAX_OUTPUT_BYTES=%s\nMAX_OUTPUT_FILE_KIB=%s\nR8_THREADS=%s\n' \
    "$(sha256sum "$r8_jar" | cut -d ' ' -f 1)" \
    "$("$JAVA_HOME/bin/java" -version 2>&1 | head -n 1)" \
    "$heap_list" "$initial_heap" "$repetitions" "$per_run_timeout" "$total_timeout" \
    "$max_output_bytes" "$max_output_file_kib" "$threads" \
    > "$output_dir/metadata.txt"

stop=0
for heap in "${heaps[@]}"; do
    heap_successes=0
    for ((repetition = 1; repetition <= repetitions; repetition++)); do
        elapsed=$((SECONDS - started))
        remaining=$((total_timeout - elapsed))
        if (( remaining <= 0 )); then
            status=TOTAL_TIME_LIMIT_REACHED
            stop=1
            break
        fi
        run_timeout=$per_run_timeout
        if (( run_timeout > remaining )); then
            run_timeout=$remaining
        fi
        run_dir="$output_dir/heap-$heap/repetition-$repetition"
        run_status=0
        if env HEAP="$heap" R8_THREADS="$threads" RUN_TIMEOUT_SECONDS="$run_timeout" \
                MAX_OUTPUT_FILE_KIB="$max_output_file_kib" FAIL_FAST_OOM=1 JFR=0 MAPPING_OUTPUT=1 \
                PRESERVE_DEX_OUTPUT=1 bash "$script_dir/run.sh" "$r8_jar" "$run_dir"; then
            run_status=0
        else
            run_status=$?
        fi
        if [[ ! -s "$run_dir/results.csv" ]]; then
            printf 'HEAP=%s\nREPETITION=%s\nHARNESS_EXIT=%s\n' \
                "$heap" "$repetition" "$run_status" >> "$output_dir/failures.txt"
            status=HARNESS_FAILURE
            stop=1
            break
        fi
        python3 - "$run_dir/results.csv" "$output_dir/heap-sweep.csv" \
                "$heap" "$repetition" "$run_status" <<'PY'
import csv
import pathlib
import sys

source = pathlib.Path(sys.argv[1])
target = pathlib.Path(sys.argv[2])
with source.open(newline="") as handle:
    row = next(csv.DictReader(handle))
with target.open("a", newline="") as handle:
    writer = csv.writer(handle)
    writer.writerow([sys.argv[3], sys.argv[4], sys.argv[5], *row.values()])
PY
        outcome=$(python3 - "$run_dir/results.csv" <<'PY'
import csv
import sys
with open(sys.argv[1], newline="") as handle:
    print(next(csv.DictReader(handle))["outcome"])
PY
)
        if [[ "$outcome" == SUCCESS ]]; then
            heap_successes=$((heap_successes + 1))
        fi
        if (( run_status != 0 )); then
            status=HARNESS_FAILURE
            stop=1
            break
        fi
        output_bytes=$(du -sb -- "$output_dir" | cut -f 1)
        if (( output_bytes > max_output_bytes )); then
            status=STORAGE_LIMIT_REACHED
            stop=1
            break
        fi
        printf 'SAVED_HEAP=%s REPETITION=%s OUTCOME=%s OUTPUT_BYTES=%s\n' \
            "$heap" "$repetition" "$outcome" "$output_bytes" >> "$output_dir/progress.txt"
    done
    if (( stop )); then
        break
    fi
    if (( heap_successes == repetitions )); then
        status="MIN_HEAP_${heap}"
        break
    fi
done

printf 'STATUS=%s\nELAPSED_SECONDS=%s\n' "$status" "$((SECONDS - started))" \
    >> "$output_dir/metadata.txt"
printf '%s\n' "$status" > "$output_dir/status.txt"
if [[ "$status" == TOTAL_TIME_LIMIT_REACHED ]]; then
    exit 124
fi
if [[ "$status" == NO_STABLE_HEAP_IN_RANGE || "$status" == HARNESS_FAILURE \
        || "$status" == STORAGE_LIMIT_REACHED ]]; then
    exit 1
fi