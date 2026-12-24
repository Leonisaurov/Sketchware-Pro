#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 2 ]]; then
    printf 'Usage: %s <r8.jar> <new-output-directory>\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
r8_jar=$(readlink -f -- "$1")
output_dir=$(mkdir -p -- "$2" && cd -- "$2" && pwd)
java_bin=${JAVA:-${JAVA_HOME:+$JAVA_HOME/bin/java}}
javac_bin=${JAVAC:-${JAVA_HOME:+$JAVA_HOME/bin/javac}}
java_bin=${java_bin:-$(command -v java)}
javac_bin=${javac_bin:-$(command -v javac)}
heap=${HEAP:-512m}
initial_heap=${XMS:-}
gc=${GC:-G1}
threads=${R8_THREADS:-4}
if [[ -n "${INPUT_JARS:-${INPUT_JAR:-}}" ]]; then
    sizes=${SIZES:-1}
else
    sizes=${SIZES:-1000,10000,50000,100000}
fi
graph_shape=${GRAPH_SHAPE:-binary}
fail_fast_oom=${FAIL_FAST_OOM:-0}
jfr=${JFR:-0}
jfr_settings=${JFR_SETTINGS:-profile}
min_api=${MIN_API:-26}
run_timeout_seconds=${RUN_TIMEOUT_SECONDS:-300}
max_output_file_kib=${MAX_OUTPUT_FILE_KIB:-32768}
corpus_name=${CORPUS_NAME:-}
mapping_output=${MAPPING_OUTPUT:-0}
preserve_dex_output=${PRESERVE_DEX_OUTPUT:-0}
compact_headers=${COMPACT_OBJECT_HEADERS:-default}
input_jar_override=${INPUT_JAR:-}
input_jars_override=${INPUT_JARS:-}
library_jar_override=${LIBRARY_JAR:-}
library_jars_override=${LIBRARY_JARS:-}
rules_file_override=${RULES_FILE:-}
input_cache_dir=${R8_LAB_INPUT_CACHE_DIR:-"$script_dir/../../build/r8-memory-lab-input-cache"}
input_cache_enabled=0
generator_source_sha256=NA
generator_cache_key=NA
active_cache_temp=
r8_jvm_options=()
if [[ -n "${R8_JVM_OPTIONS:-}" ]]; then
    read -r -a r8_jvm_options <<< "$R8_JVM_OPTIONS"
fi

if [[ ! -f "$r8_jar" ]]; then
    printf 'R8 jar not found: %s\n' "$r8_jar" >&2
    exit 2
fi
if [[ -e "$output_dir/results.csv" || -e "$output_dir/metadata.txt" \
        || -e "$output_dir/inputs" || -e "$output_dir/runs" || -e "$output_dir/generator-classes" ]]; then
    printf 'Refusing to overwrite an existing run: %s\n' "$output_dir" >&2
    exit 2
fi
if [[ ! "$heap" =~ ^[1-9][0-9]*[kKmMgG]$ ]]; then
    printf 'HEAP must be a value such as 512m or 2g\n' >&2
    exit 2
fi
heap_value=${heap%?}
heap_unit=${heap: -1}
heap_mib=$heap_value
case "$heap_unit" in
    k|K) heap_mib=$(((heap_value + 1023) / 1024)) ;;
    g|G) heap_mib=$((heap_value * 1024)) ;;
esac
if (( heap_mib > 2048 )); then
    printf 'HEAP is capped at 2048 MiB\n' >&2
    exit 2
fi
initial_heap_label=${initial_heap:-JVM_DEFAULT}
if [[ -n "$initial_heap" ]]; then
    if [[ ! "$initial_heap" =~ ^[1-9][0-9]*[kKmMgG]$ ]]; then
        printf 'XMS must be a value such as 64m or 1g\n' >&2
        exit 2
    fi
    initial_heap_value=${initial_heap%?}
    initial_heap_unit=${initial_heap: -1}
    initial_heap_mib=$initial_heap_value
    case "$initial_heap_unit" in
        k|K) initial_heap_mib=$(((initial_heap_value + 1023) / 1024)) ;;
        g|G) initial_heap_mib=$((initial_heap_value * 1024)) ;;
    esac
    if (( initial_heap_mib > heap_mib )); then
        printf 'XMS must not exceed HEAP\n' >&2
        exit 2
    fi
fi
case "$gc" in
    G1) gc_option=-XX:+UseG1GC ;;
    Serial) gc_option=-XX:+UseSerialGC ;;
    Parallel) gc_option=-XX:+UseParallelGC ;;
    ZGC) gc_option=-XX:+UseZGC ;;
    Shenandoah) gc_option=-XX:+UseShenandoahGC ;;
    *)
        printf 'GC must be G1, Serial, Parallel, ZGC, or Shenandoah\n' >&2
        exit 2
        ;;
esac
if [[ "$compact_headers" != default && "$compact_headers" != enabled \
        && "$compact_headers" != disabled ]]; then
    printf 'COMPACT_OBJECT_HEADERS must be default, enabled, or disabled\n' >&2
    exit 2
fi
if [[ ! "$threads" =~ ^[1-9][0-9]*$ ]]; then
    printf 'R8_THREADS must be a positive integer\n' >&2
    exit 2
fi
if [[ "$graph_shape" != binary && "$graph_shape" != wide \
        && "$graph_shape" != deep && "$graph_shape" != mixed ]]; then
    printf 'GRAPH_SHAPE must be binary, wide, deep, or mixed\n' >&2
    exit 2
fi
if [[ "$fail_fast_oom" != 0 && "$fail_fast_oom" != 1 ]]; then
    printf 'FAIL_FAST_OOM must be 0 or 1\n' >&2
    exit 2
fi
if [[ "$jfr" == 1 && "$jfr_settings" != profile && "$jfr_settings" != default \
        && ! -f "$jfr_settings" ]]; then
    printf 'JFR_SETTINGS must be profile, default, or an existing .jfc file\n' >&2
    exit 2
fi
if [[ "$jfr" != 0 && "$jfr" != 1 ]]; then
    printf 'JFR must be 0 or 1\n' >&2
    exit 2
fi
if [[ ! "$min_api" =~ ^[1-9][0-9]*$ || ! "$run_timeout_seconds" =~ ^[1-9][0-9]*$ \
        || ! "$max_output_file_kib" =~ ^[1-9][0-9]*$ ]]; then
    printf 'MIN_API, RUN_TIMEOUT_SECONDS, and MAX_OUTPUT_FILE_KIB must be positive integers\n' >&2
    exit 2
fi
if (( run_timeout_seconds > 3600 || max_output_file_kib > 1048576 )); then
    printf 'RUN_TIMEOUT_SECONDS is capped at 3600 and MAX_OUTPUT_FILE_KIB at 1048576 KiB\n' >&2
    exit 2
fi
if [[ "$mapping_output" != 0 && "$mapping_output" != 1 ]]; then
    printf 'MAPPING_OUTPUT must be 0 or 1\n' >&2
    exit 2
fi
if [[ "$preserve_dex_output" != 0 && "$preserve_dex_output" != 1 ]]; then
    printf 'PRESERVE_DEX_OUTPUT must be 0 or 1\n' >&2
    exit 2
fi
if [[ -n "$corpus_name" && ! "$corpus_name" =~ ^[A-Za-z0-9._-]+$ ]]; then
    printf 'CORPUS_NAME may contain only letters, digits, dot, underscore, and dash\n' >&2
    exit 2
fi
if [[ -z "${JAVA_HOME:-}" || ! -d "$JAVA_HOME" ]]; then
    printf 'Set JAVA_HOME to the JDK used for the run\n' >&2
    exit 2
fi

declare -a program_jars=()
if [[ -n "$input_jars_override" ]]; then
    IFS=':' read -r -a program_jars <<< "$input_jars_override"
elif [[ -n "$input_jar_override" ]]; then
    program_jars=("$input_jar_override")
fi
for index in "${!program_jars[@]}"; do
    program_jars[$index]=$(readlink -f -- "${program_jars[$index]}")
    if [[ ! -f "${program_jars[$index]}" ]]; then
        printf 'Program JAR not found: %s\n' "${program_jars[$index]}" >&2
        exit 2
    fi
done

declare -a library_jars=()
if [[ -n "$library_jars_override" ]]; then
    IFS=':' read -r -a library_jars <<< "$library_jars_override"
elif [[ -n "$library_jar_override" ]]; then
    library_jars=("$library_jar_override")
fi
for index in "${!library_jars[@]}"; do
    library_jars[$index]=$(readlink -f -- "${library_jars[$index]}")
    if [[ ! -f "${library_jars[$index]}" ]]; then
        printf 'Library JAR not found: %s\n' "${library_jars[$index]}" >&2
        exit 2
    fi
done
if [[ -n "$rules_file_override" ]]; then
    rules_file_override=$(readlink -f -- "$rules_file_override")
    if [[ ! -f "$rules_file_override" ]]; then
        printf 'RULES_FILE not found: %s\n' "$rules_file_override" >&2
        exit 2
    fi
fi

mkdir -p -- "$output_dir/inputs" "$output_dir/runs"
need_generator=0
if [[ ${#program_jars[@]} -eq 0 || ${#library_jars[@]} -eq 0 ]]; then
    need_generator=1
fi
if (( need_generator )); then
    classes_dir="$output_dir/generator-classes"
    mkdir -- "$classes_dir"
    "$javac_bin" -d "$classes_dir" "$script_dir/SyntheticJarGenerator.java"
    if mkdir -p -- "$input_cache_dir" 2>/dev/null; then
        if resolved_cache_dir=$(cd -- "$input_cache_dir" && pwd); then
            if cache_probe=$(mktemp "$resolved_cache_dir/.write-probe.XXXXXX" 2>/dev/null); then
                if rm -f -- "$cache_probe"; then
                    input_cache_dir=$resolved_cache_dir
                    input_cache_enabled=1
                fi
            fi
        fi
    fi
    if (( ! input_cache_enabled )); then
        printf 'Warning: synthetic input cache unavailable; generating inputs per run\n' >&2
        input_cache_dir=
    fi
    generator_source_sha256=$(sha256sum "$script_dir/SyntheticJarGenerator.java" \
        | cut -d ' ' -f 1)
    generator_java_version=$("$java_bin" -version 2>&1)
    generator_javac_version=$("$javac_bin" -version 2>&1)
    generator_cache_key=$(printf '%s\n%s\n%s\n' "$generator_source_sha256" \
        "$generator_java_version" "$generator_javac_version" | sha256sum | cut -d ' ' -f 1)
fi
if [[ ${#library_jars[@]} -eq 0 ]]; then
    library_jar="$output_dir/inputs/minimal-java-base.jar"
    "$java_bin" -cp "$classes_dir" SyntheticJarGenerator --library "$library_jar"
    library_jars=("$library_jar")
fi
library_sha256=$( {
    for jar in "${library_jars[@]}"; do
        printf '%s %s %s\n' "$(basename -- "$jar")" \
            "$(sha256sum "$jar" | cut -d ' ' -f 1)" "$(wc -c < "$jar" | tr -d ' ')"
    done
} | sha256sum | cut -d ' ' -f 1)
java_options=("-Xmx$heap" "$gc_option")
if [[ -n "$initial_heap" ]]; then
    java_options+=("-Xms$initial_heap")
fi
case "$compact_headers" in
    enabled) java_options+=(-XX:+UseCompactObjectHeaders) ;;
    disabled) java_options+=(-XX:-UseCompactObjectHeaders) ;;
esac
if [[ "$fail_fast_oom" == 1 ]]; then
    java_options+=("-XX:+ExitOnOutOfMemoryError")
fi

r8_version=$("$java_bin" -cp "$r8_jar" com.android.tools.r8.R8 --version 2>&1 | tr '\n' ' ')
r8_sha256=$(sha256sum "$r8_jar" | cut -d ' ' -f 1)
{
    printf 'R8=%s\nR8_SHA256=%s\nLIBRARY_SHA256=%s\nJDK=%s\nJAVA_HOME=%s\n' \
        "$r8_version" "$r8_sha256" "$library_sha256" \
        "$("$java_bin" -version 2>&1 | head -n 1)" "$JAVA_HOME"
    printf 'HEAP=%s\nINITIAL_HEAP=%s\nGC=%s\nCOMPACT_OBJECT_HEADERS=%s\nR8_THREADS=%s\nFAIL_FAST_OOM=%s\nJFR=%s\nJFR_SETTINGS=%s\nR8_JVM_OPTIONS=%s\nMIN_API=%s\n' \
        "$heap" "$initial_heap_label" "$gc" "$compact_headers" "$threads" "$fail_fast_oom" "$jfr" "$jfr_settings" "${R8_JVM_OPTIONS:-}" "$min_api"
    printf 'RUN_TIMEOUT_SECONDS=%s\nMAX_OUTPUT_FILE_KIB=%s\nMAPPING_OUTPUT=%s\n' \
        "$run_timeout_seconds" "$max_output_file_kib" "$mapping_output"
    printf 'PRESERVE_DEX_OUTPUT=%s\n' "$preserve_dex_output"
    printf 'GRAPH_SHAPE=%s\nCORPUS_NAME=%s\n' "$graph_shape" "${corpus_name:-synthetic}"
    printf 'SYNTHETIC_GENERATOR_SHA256=%s\nSYNTHETIC_INPUT_CACHE_KEY=%s\n' \
        "$generator_source_sha256" "$generator_cache_key"
    for index in "${!library_jars[@]}"; do
        printf 'LIBRARY_JAR_%s=%s\nLIBRARY_SHA256_%s=%s\n' \
            "$index" "${library_jars[$index]}" "$index" \
            "$(sha256sum "${library_jars[$index]}" | cut -d ' ' -f 1)"
    done
    for index in "${!program_jars[@]}"; do
        printf 'PROGRAM_JAR_%s=%s\nPROGRAM_SHA256_%s=%s\n' \
            "$index" "${program_jars[$index]}" "$index" \
            "$(sha256sum "${program_jars[$index]}" | cut -d ' ' -f 1)"
    done
    printf 'RULES_FILE=%s\n' "${rules_file_override:-generated-per-run}"
    printf 'AVAILABLE_PROCESSORS=%s\nMEMTOTAL_KB=%s\nMEMAVAILABLE_KB=%s\n' \
        "$(nproc)" "$(awk '$1 == "MemTotal:" { print $2 }' /proc/meminfo)" \
        "$(awk '$1 == "MemAvailable:" { print $2 }' /proc/meminfo)"
    cgroup_path=$(awk -F: '$1 == "0" { print $3; exit }' /proc/self/cgroup)
    cgroup_dir="/sys/fs/cgroup${cgroup_path:-/}"
    cgroup_memory_max=NA
    cgroup_memory_high=NA
    if [[ -r "$cgroup_dir/memory.max" ]]; then
        IFS= read -r cgroup_memory_max < "$cgroup_dir/memory.max"
    fi
    if [[ -r "$cgroup_dir/memory.high" ]]; then
        IFS= read -r cgroup_memory_high < "$cgroup_dir/memory.high"
    fi
    printf 'CGROUP_PATH=%s\nCGROUP_MEMORY_MAX=%s\nCGROUP_MEMORY_HIGH=%s\n' \
        "$cgroup_path" "$cgroup_memory_max" "$cgroup_memory_high"
    uname -a
} > "$output_dir/metadata.txt"

printf 'r8_version,r8_sha256,library_sha256,graph_shape,classes,input_sha256,input_bytes,heap,initial_heap,gc,threads,outcome,exit_code,elapsed_seconds,max_rss_kb,gc_pause_ms,peak_post_gc_used_heap_kb,final_post_gc_used_heap_kb,last_full_gc_used_heap_kb,gc_pause_count,dex_files,dex_bytes,user_cpu_seconds,system_cpu_seconds\n' \
    > "$output_dir/results.csv"

cleanup_output() {
    if [[ -n "${active_dex_dir:-}" && -d "$active_dex_dir" ]]; then
        rm -rf -- "$active_dex_dir"
    fi
    if [[ -n "${active_cache_temp:-}" ]]; then
        rm -f -- "$active_cache_temp"
    fi
}
trap cleanup_output EXIT

IFS=',' read -r -a class_counts <<< "$sizes"
if [[ ${#program_jars[@]} -gt 0 ]]; then
    if [[ ${#class_counts[@]} -ne 1 ]]; then
        printf 'Custom INPUT_JARS require exactly one SIZES value (normally SIZES=1)\n' >&2
        exit 2
    fi
    class_count=0
    for jar in "${program_jars[@]}"; do
        jar_classes=$("$JAVA_HOME/bin/jar" tf "$jar" \
            | awk '/\.class$/ { count++ } END { print count + 0 }')
        class_count=$((class_count + jar_classes))
    done
    if (( class_count == 0 )); then
        printf 'INPUT_JARS contain no class files\n' >&2
        exit 2
    fi
    class_counts=("$class_count")
fi
for count in "${class_counts[@]}"; do
    if [[ ! "$count" =~ ^[1-9][0-9]*$ ]]; then
        printf 'Invalid class count in SIZES: %s\n' "$count" >&2
        exit 2
    fi

    run_shape=$graph_shape
    if [[ ${#program_jars[@]} -gt 0 ]]; then
        run_shape="corpus-${corpus_name:-multi-jar}"
        input_jars=("${program_jars[@]}")
    else
        input_jar="$output_dir/inputs/classes-$graph_shape-$count.jar"
        if [[ ! -e "$input_jar" ]]; then
            if (( input_cache_enabled )); then
                cached_input="$input_cache_dir/classes-$graph_shape-$count-$generator_cache_key.jar"
                if [[ ! -s "$cached_input" ]]; then
                    active_cache_temp=$(mktemp \
                        "$input_cache_dir/.classes-$graph_shape-$count-$generator_cache_key.tmp.XXXXXX")
                    "$java_bin" -cp "$classes_dir" SyntheticJarGenerator \
                        "$count" "$active_cache_temp" "$graph_shape"
                    if [[ ! -s "$active_cache_temp" ]]; then
                        printf 'Synthetic input generation produced no JAR for %s classes\n' \
                            "$count" >&2
                        exit 1
                    fi
                    if ! ln -- "$active_cache_temp" "$cached_input" 2>/dev/null \
                            && [[ ! -s "$cached_input" ]]; then
                        mv --no-clobber -- "$active_cache_temp" "$cached_input"
                    fi
                    if [[ ! -s "$cached_input" ]]; then
                        printf 'Could not publish synthetic input cache entry: %s\n' \
                            "$cached_input" >&2
                        exit 1
                    fi
                    rm -f -- "$active_cache_temp"
                    active_cache_temp=
                fi
                if ! ln -- "$cached_input" "$input_jar" 2>/dev/null; then
                    cp --reflink=auto -- "$cached_input" "$input_jar"
                fi
            else
                "$java_bin" -cp "$classes_dir" SyntheticJarGenerator \
                    "$count" "$input_jar" "$graph_shape"
            fi
        fi
        input_jars=("$input_jar")
    fi
    keep_rules="$output_dir/inputs/keep-$run_shape-$count.pro"
    if [[ -n "$rules_file_override" ]]; then
        keep_rules=$rules_file_override
    elif [[ ! -e "$keep_rules" ]]; then
        printf -- '-keep class bench.C000000 { public static void run(); }\n' > "$keep_rules"
    fi

    run_dir="$output_dir/runs/shape-$run_shape-classes-$count"
    mkdir -- "$run_dir"
    active_dex_dir=$(mktemp -d "$output_dir/dex-output.XXXXXX")
    time_file="$run_dir/time.txt"
    gc_log="$run_dir/gc.log"
    stdout_log="$run_dir/stdout.log"
    stderr_log="$run_dir/stderr.log"
    run_java_options=("${java_options[@]}" "${r8_jvm_options[@]}")
    if [[ "$jfr" == 1 ]]; then
        run_java_options+=("-XX:StartFlightRecording=filename=$run_dir/r8.jfr,settings=$jfr_settings,dumponexit=true")
    fi
    r8_arguments=(--release --min-api "$min_api" --thread-count "$threads")
    for library in "${library_jars[@]}"; do
        r8_arguments+=(--lib "$library")
    done
    r8_arguments+=(--pg-conf "$keep_rules")
    if [[ "$mapping_output" == 1 ]]; then
        r8_arguments+=(--pg-map-output "$run_dir/mapping.txt")
    fi
    r8_arguments+=(--output "$active_dex_dir" "${input_jars[@]}")

    ulimit -f "$max_output_file_kib"
    set +e
    /usr/bin/time -f '%e,%M,%U,%S' -o "$time_file" \
        timeout --signal=TERM --kill-after=10s "$run_timeout_seconds" \
        "$java_bin" "${run_java_options[@]}" \
        "-Xlog:gc:file=$gc_log:uptime,level,tags" \
        -cp "$r8_jar" com.android.tools.r8.R8 \
        "${r8_arguments[@]}" \
        > "$stdout_log" 2> "$stderr_log"
    exit_code=$?
    set -e

    if [[ $exit_code -eq 0 ]]; then
        outcome=SUCCESS
    elif python3 - "$stderr_log" "$stdout_log" <<'PY'
import pathlib
import sys
text = "\n".join(pathlib.Path(path).read_text(errors="replace") for path in sys.argv[1:])
sys.exit(0 if "OutOfMemoryError" in text else 1)
PY
    then
        outcome=JAVA_OOM
    elif python3 - "$stderr_log" "$stdout_log" <<'PY'
import pathlib
import sys
text = "\n".join(pathlib.Path(path).read_text(errors="replace") for path in sys.argv[1:])
sys.exit(0 if "StackOverflowError" in text else 1)
PY
    then
        outcome=JAVA_STACK_OVERFLOW
    elif [[ $exit_code -eq 137 ]]; then
        outcome=PROCESS_KILLED
    elif [[ $exit_code -eq 124 ]]; then
        outcome=TIMEOUT
    else
        outcome=OTHER_FAILURE
    fi

    time_line=$(tail -n 1 "$time_file")
    if [[ "$time_line" =~ ^([0-9]+([.][0-9]+)?),([0-9]+),([0-9]+([.][0-9]+)?),([0-9]+([.][0-9]+)?)$ ]]; then
        elapsed_seconds=${BASH_REMATCH[1]}
        max_rss_kb=${BASH_REMATCH[3]}
        user_cpu_seconds=${BASH_REMATCH[4]}
        system_cpu_seconds=${BASH_REMATCH[6]}
    else
        elapsed_seconds=NA
        max_rss_kb=NA
        user_cpu_seconds=NA
        system_cpu_seconds=NA
    fi

    gc_metrics=$(python3 - "$gc_log" <<'PY'
import pathlib
import re
import sys
pause_total_ms = 0.0
pause_count = 0
post_gc_heap_kb = []
full_gc_heap_kb = []
unit_scale = {"K": 1, "M": 1024, "G": 1024 * 1024}
for line in pathlib.Path(sys.argv[1]).read_text(errors="replace").splitlines():
    if "[info][gc]" not in line:
        continue
    if "Pause" in line:
        pause_count += 1
        pause_match = re.search(r"\bGC\(\d+\) Pause\b.*?\s([0-9]+(?:\.[0-9]+)?)ms\b", line)
        if pause_match:
            pause_total_ms += float(pause_match.group(1))
    heap_match = re.search(r"\b[0-9]+(?:\.[0-9]+)?[KMG]->([0-9]+(?:\.[0-9]+)?)([KMG])\(", line)
    if heap_match:
        used_kb = float(heap_match.group(1)) * unit_scale[heap_match.group(2)]
        post_gc_heap_kb.append(round(used_kb))
        if "Pause Full" in line:
            full_gc_heap_kb.append(round(used_kb))
if post_gc_heap_kb:
    last_full_gc = full_gc_heap_kb[-1] if full_gc_heap_kb else "NA"
    print(f"{pause_total_ms:.3f},{max(post_gc_heap_kb)},{post_gc_heap_kb[-1]},{last_full_gc},{pause_count}")
else:
    print(f"{pause_total_ms:.3f},NA,NA,NA,{pause_count}")
PY
)
    IFS=',' read -r gc_pause_ms peak_post_gc_used_heap_kb final_post_gc_used_heap_kb \
        last_full_gc_used_heap_kb gc_pause_count <<< "$gc_metrics"

    input_sha256=$( {
        for jar in "${input_jars[@]}"; do
            printf '%s %s %s\n' "$(basename -- "$jar")" \
                "$(sha256sum "$jar" | cut -d ' ' -f 1)" "$(wc -c < "$jar" | tr -d ' ')"
        done
    } | sha256sum | cut -d ' ' -f 1)
    input_bytes=0
    for jar in "${input_jars[@]}"; do
        input_bytes=$((input_bytes + $(wc -c < "$jar")))
    done
    dex_files=0
    dex_bytes=0
    if [[ -d "$active_dex_dir" ]]; then
        shopt -s nullglob
        dex_paths=("$active_dex_dir"/*.dex)
        dex_files=${#dex_paths[@]}
        dex_bytes=$(du -sb -- "$active_dex_dir" | cut -f 1)
    fi

    printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' \
        "$r8_version" "$r8_sha256" "$library_sha256" "$run_shape" "$count" "$input_sha256" "$input_bytes" \
        "$heap" "$initial_heap_label" "$gc" "$threads" "$outcome" "$exit_code" "$elapsed_seconds" \
        "$max_rss_kb" "$gc_pause_ms" "$peak_post_gc_used_heap_kb" "$final_post_gc_used_heap_kb" \
        "$last_full_gc_used_heap_kb" "$gc_pause_count" "$dex_files" "$dex_bytes" \
        "$user_cpu_seconds" "$system_cpu_seconds" \
        >> "$output_dir/results.csv"
    printf '%s %s-graph classes: %s (exit %s), %s s, CPU %s user/%s system s, max RSS %s KiB, GC pauses %s ms\n' \
        "$graph_shape" "$count" "$outcome" "$exit_code" "$elapsed_seconds" \
        "$user_cpu_seconds" "$system_cpu_seconds" "$max_rss_kb" "$gc_pause_ms"

    if [[ "$preserve_dex_output" == 1 && "$outcome" == SUCCESS ]]; then
        mv -- "$active_dex_dir" "$run_dir/dex-output"
        active_dex_dir=
    else
        rm -rf -- "$active_dex_dir"
        active_dex_dir=
    fi
done