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
gc=${GC:-G1}
threads=${R8_THREADS:-4}
sizes=${SIZES:-1000,10000,50000,100000}
graph_shape=${GRAPH_SHAPE:-binary}
fail_fast_oom=${FAIL_FAST_OOM:-0}
jfr=${JFR:-0}
input_jar_override=${INPUT_JAR:-}
library_jar_override=${LIBRARY_JAR:-}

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
if [[ "$gc" != G1 && "$gc" != Serial ]]; then
    printf 'GC must be G1 or Serial\n' >&2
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
if [[ "$jfr" != 0 && "$jfr" != 1 ]]; then
    printf 'JFR must be 0 or 1\n' >&2
    exit 2
fi
if [[ -z "${JAVA_HOME:-}" || ! -d "$JAVA_HOME" ]]; then
    printf 'Set JAVA_HOME to the JDK used for the run\n' >&2
    exit 2
fi
if [[ -n "$input_jar_override" ]]; then
    input_jar_override=$(readlink -f -- "$input_jar_override")
    if [[ ! -f "$input_jar_override" ]]; then
        printf 'INPUT_JAR not found: %s\n' "$input_jar_override" >&2
        exit 2
    fi
fi
if [[ -n "$library_jar_override" ]]; then
    library_jar_override=$(readlink -f -- "$library_jar_override")
    if [[ ! -f "$library_jar_override" ]]; then
        printf 'LIBRARY_JAR not found: %s\n' "$library_jar_override" >&2
        exit 2
    fi
fi

mkdir -p -- "$output_dir/inputs" "$output_dir/runs"
if [[ -z "$input_jar_override" || -z "$library_jar_override" ]]; then
    classes_dir="$output_dir/generator-classes"
    mkdir -- "$classes_dir"
    "$javac_bin" -d "$classes_dir" "$script_dir/SyntheticJarGenerator.java"
fi
if [[ -n "$library_jar_override" ]]; then
    library_jar=$library_jar_override
else
    library_jar="$output_dir/inputs/minimal-java-base.jar"
    "$java_bin" -cp "$classes_dir" SyntheticJarGenerator --library "$library_jar"
fi
java_options=("-Xmx$heap" "-XX:+Use${gc}GC")
if [[ "$fail_fast_oom" == 1 ]]; then
    java_options+=("-XX:+ExitOnOutOfMemoryError")
fi

r8_version=$("$java_bin" -cp "$r8_jar" com.android.tools.r8.R8 --version 2>&1 | tr '\n' ' ')
r8_sha256=$(sha256sum "$r8_jar" | cut -d ' ' -f 1)
library_sha256=$(sha256sum "$library_jar" | cut -d ' ' -f 1)
{
    printf 'R8=%s\nR8_SHA256=%s\nLIBRARY_SHA256=%s\nJDK=%s\nJAVA_HOME=%s\n' \
        "$r8_version" "$r8_sha256" "$library_sha256" \
        "$("$java_bin" -version 2>&1 | head -n 1)" "$JAVA_HOME"
    printf 'HEAP=%s\nGC=%s\nR8_THREADS=%s\nFAIL_FAST_OOM=%s\nJFR=%s\nMIN_API=26\n' \
        "$heap" "$gc" "$threads" "$fail_fast_oom" "$jfr"
    printf 'GRAPH_SHAPE=%s\n' "$graph_shape"
    printf 'INPUT_JAR=%s\nLIBRARY_JAR=%s\n' \
        "${input_jar_override:-generated-per-run}" "${library_jar_override:-generated-per-run}"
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

printf 'r8_version,r8_sha256,library_sha256,graph_shape,classes,input_sha256,input_bytes,heap,gc,threads,outcome,exit_code,elapsed_seconds,max_rss_kb,gc_pause_ms,peak_post_gc_used_heap_kb,final_post_gc_used_heap_kb,last_full_gc_used_heap_kb,gc_pause_count,dex_files,dex_bytes,user_cpu_seconds,system_cpu_seconds\n' \
    > "$output_dir/results.csv"

cleanup_output() {
    if [[ -n "${active_dex_dir:-}" && -d "$active_dex_dir" ]]; then
        rm -rf -- "$active_dex_dir"
    fi
}
trap cleanup_output EXIT

IFS=',' read -r -a class_counts <<< "$sizes"
for count in "${class_counts[@]}"; do
    if [[ ! "$count" =~ ^[1-9][0-9]*$ ]]; then
        printf 'Invalid class count in SIZES: %s\n' "$count" >&2
        exit 2
    fi

    keep_rules="$output_dir/inputs/keep-$graph_shape-$count.pro"
    if [[ -n "$input_jar_override" ]]; then
        input_jar=$input_jar_override
    else
        input_jar="$output_dir/inputs/classes-$graph_shape-$count.jar"
        if [[ ! -e "$input_jar" ]]; then
            "$java_bin" -cp "$classes_dir" SyntheticJarGenerator \
                "$count" "$input_jar" "$graph_shape"
        fi
    fi
    if [[ ! -e "$keep_rules" ]]; then
        printf -- '-keep class bench.C000000 { public static void run(); }\n' > "$keep_rules"
    fi

    run_dir="$output_dir/runs/shape-$graph_shape-classes-$count"
    mkdir -- "$run_dir"
    active_dex_dir=$(mktemp -d "$output_dir/dex-output.XXXXXX")
    time_file="$run_dir/time.txt"
    gc_log="$run_dir/gc.log"
    stdout_log="$run_dir/stdout.log"
    stderr_log="$run_dir/stderr.log"
    run_java_options=("${java_options[@]}")
    if [[ "$jfr" == 1 ]]; then
        run_java_options+=("-XX:StartFlightRecording=filename=$run_dir/r8.jfr,settings=profile,dumponexit=true")
    fi

    set +e
    /usr/bin/time -f '%e,%M,%U,%S' -o "$time_file" \
        "$java_bin" "${run_java_options[@]}" \
        "-Xlog:gc:file=$gc_log:uptime,level,tags" \
        -cp "$r8_jar" com.android.tools.r8.R8 \
        --release --min-api 26 --thread-count "$threads" \
        --lib "$library_jar" --pg-conf "$keep_rules" \
        --output "$active_dex_dir" "$input_jar" \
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

    input_sha256=$(sha256sum "$input_jar" | cut -d ' ' -f 1)
    input_bytes=$(wc -c < "$input_jar" | tr -d ' ')
    dex_files=0
    dex_bytes=0
    if [[ -d "$active_dex_dir" ]]; then
        shopt -s nullglob
        dex_paths=("$active_dex_dir"/*.dex)
        dex_files=${#dex_paths[@]}
        dex_bytes=$(du -sb -- "$active_dex_dir" | cut -f 1)
    fi

    printf '%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s\n' \
        "$r8_version" "$r8_sha256" "$library_sha256" "$graph_shape" "$count" "$input_sha256" "$input_bytes" \
        "$heap" "$gc" "$threads" "$outcome" "$exit_code" "$elapsed_seconds" \
        "$max_rss_kb" "$gc_pause_ms" "$peak_post_gc_used_heap_kb" "$final_post_gc_used_heap_kb" \
        "$last_full_gc_used_heap_kb" "$gc_pause_count" "$dex_files" "$dex_bytes" \
        "$user_cpu_seconds" "$system_cpu_seconds" \
        >> "$output_dir/results.csv"
    printf '%s %s-graph classes: %s (exit %s), %s s, CPU %s user/%s system s, max RSS %s KiB, GC pauses %s ms\n' \
        "$graph_shape" "$count" "$outcome" "$exit_code" "$elapsed_seconds" \
        "$user_cpu_seconds" "$system_cpu_seconds" "$max_rss_kb" "$gc_pause_ms"

    rm -rf -- "$active_dex_dir"
    active_dex_dir=
done