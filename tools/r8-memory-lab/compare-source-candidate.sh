#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
    printf 'Usage: %s <baseline-r8.jar> <experimental-r8.jar> <new-output-directory>\n' "$0" >&2
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
baseline_jar=$(readlink -f -- "$1")
experimental_jar=$(readlink -f -- "$2")
if [[ ! -f "$baseline_jar" || ! -f "$experimental_jar" ]]; then
    printf 'Both R8 JARs must exist.\n' >&2
    exit 2
fi
if [[ "$(sha256sum "$baseline_jar" | cut -d ' ' -f 1)" == \
        "$(sha256sum "$experimental_jar" | cut -d ' ' -f 1)" ]]; then
    printf 'Baseline and experimental JARs have identical hashes.\n' >&2
    exit 2
fi
if [[ -e "$3" ]]; then
    printf 'Refusing to overwrite an existing comparison: %s\n' "$3" >&2
    exit 2
fi
output_dir=$(mkdir -p -- "$3" && cd -- "$3" && pwd)

sizes=${SIZES:-10000,100000}
heaps=${HEAPS:-512m}
repetitions=${REPETITIONS:-4}
threads=${R8_THREADS:-4}
max_deep_size=${MAX_DEEP_SIZE:-0}
shape_list=${SHAPES:-binary,wide,mixed}
if [[ ! "$repetitions" =~ ^[1-9][0-9]*$ || ! "$threads" =~ ^[1-9][0-9]*$ \
        || ! "$max_deep_size" =~ ^(0|[1-9][0-9]*)$ ]]; then
    printf 'REPETITIONS and R8_THREADS must be positive integers; MAX_DEEP_SIZE must be a non-negative integer.\n' >&2
    exit 2
fi

IFS=',' read -r -a class_counts <<< "$sizes"
IFS=',' read -r -a heap_sizes <<< "$heaps"
IFS=',' read -r -a shapes <<< "$shape_list"
if [[ ${#shapes[@]} -eq 0 ]]; then
    printf 'SHAPES must contain at least one graph shape.\n' >&2
    exit 2
fi
for shape in "${shapes[@]}"; do
    if [[ "$shape" != binary && "$shape" != wide && "$shape" != deep && "$shape" != mixed ]]; then
        printf 'Invalid graph shape: %s\n' "$shape" >&2
        exit 2
    fi
done
if [[ " ${shapes[*]} " == *" deep "* ]] && (( max_deep_size == 0 )); then
    printf 'Set MAX_DEEP_SIZE above zero when requesting the deep graph.\n' >&2
    exit 2
fi
for count in "${class_counts[@]}"; do
    if [[ ! "$count" =~ ^[1-9][0-9]*$ ]]; then
        printf 'Invalid class count: %s\n' "$count" >&2
        exit 2
    fi
done
for heap in "${heap_sizes[@]}"; do
    if [[ ! "$heap" =~ ^[1-9][0-9]*[kKmMgG]$ ]]; then
        printf 'Invalid heap size: %s\n' "$heap" >&2
        exit 2
    fi
done

baseline_sha=$(sha256sum "$baseline_jar" | cut -d ' ' -f 1)
experimental_sha=$(sha256sum "$experimental_jar" | cut -d ' ' -f 1)
printf 'BASELINE_SHA256=%s\nEXPERIMENTAL_SHA256=%s\nSIZES=%s\nSHAPES=%s\nHEAPS=%s\nREPETITIONS=%s\nR8_THREADS=%s\nMAX_DEEP_SIZE=%s\nGC=G1\n' \
    "$baseline_sha" "$experimental_sha" "$sizes" "$shape_list" "$heaps" "$repetitions" "$threads" "$max_deep_size" \
    > "$output_dir/comparison-metadata.txt"

if [[ -z "${JAVA_HOME:-}" || ! -d "$JAVA_HOME" ]]; then
    printf 'Set JAVA_HOME to the JDK used for the runs.\n' >&2
    exit 2
fi
java_bin=${JAVA:-$JAVA_HOME/bin/java}
javac_bin=${JAVAC:-$JAVA_HOME/bin/javac}
input_cache="$output_dir/input-cache"
if [[ -n "${INPUT_CACHE_DIR:-}" ]]; then
    mkdir -p -- "$INPUT_CACHE_DIR"
    input_cache=$(cd -- "$INPUT_CACHE_DIR" && pwd)
fi
generator_classes="$output_dir/generator-cache/classes"
mkdir -p -- "$input_cache" "$generator_classes"
"$javac_bin" -d "$generator_classes" "$script_dir/SyntheticJarGenerator.java"
library_jar="$input_cache/minimal-java-base.jar"
if [[ ! -s "$library_jar" ]]; then
    "$java_bin" -cp "$generator_classes" SyntheticJarGenerator --library "$library_jar"
fi
for shape in "${shapes[@]}"; do
    for count in "${class_counts[@]}"; do
        if [[ "$shape" == deep ]] && (( count > max_deep_size )); then
            continue
        fi
        input_jar="$input_cache/classes-$shape-$count.jar"
        if [[ ! -s "$input_jar" ]]; then
            "$java_bin" -cp "$generator_classes" SyntheticJarGenerator \
                "$count" "$input_jar" "$shape"
        fi
    done
done

for heap in "${heap_sizes[@]}"; do
    for shape in "${shapes[@]}"; do
        for count in "${class_counts[@]}"; do
            if [[ "$shape" == deep ]] && (( count > max_deep_size )); then
                printf 'Skipping deep graph with %s classes (MAX_DEEP_SIZE=%s)\n' "$count" "$max_deep_size"
                continue
            fi
            for ((repetition = 1; repetition <= repetitions; repetition++)); do
                if (( repetition % 2 == 1 )); then
                    variants=(baseline experimental)
                else
                    variants=(experimental baseline)
                fi
                for variant in "${variants[@]}"; do
                    if [[ "$variant" == baseline ]]; then
                        r8_jar=$baseline_jar
                    else
                        r8_jar=$experimental_jar
                    fi
                    run_dir="$output_dir/$heap/$shape/$count/repeat-$repetition/$variant"
                    HEAP="$heap" GC=G1 R8_THREADS="$threads" SIZES="$count" \
                        GRAPH_SHAPE="$shape" INPUT_JAR="$input_cache/classes-$shape-$count.jar" \
                        LIBRARY_JAR="$library_jar" FAIL_FAST_OOM=1 JFR=0 \
                        bash "$script_dir/run.sh" "$r8_jar" "$run_dir"
                done
            done
        done
    done
done

python3 - "$output_dir" "$sizes" "$heaps" "$repetitions" "$max_deep_size" "$shape_list" <<'PY'
import csv
import itertools
import pathlib
import statistics
import sys

root = pathlib.Path(sys.argv[1])
sizes = [value for value in sys.argv[2].split(",") if value]
heaps = [value for value in sys.argv[3].split(",") if value]
repetitions = int(sys.argv[4])
max_deep_size = int(sys.argv[5])
shapes = [value for value in sys.argv[6].split(",") if value]
variants = ["baseline", "experimental"]
records = []
by_pair = {}

for result_file in root.rglob("results.csv"):
    parts = result_file.relative_to(root).parts
    if len(parts) != 6:
        continue
    heap, shape, size, repetition_name, variant, _ = parts
    if shape not in shapes or variant not in variants:
        continue
    repetition = int(repetition_name.removeprefix("repeat-"))
    with result_file.open(newline="") as handle:
        rows = list(csv.DictReader(handle))
    assert len(rows) == 1, (result_file, rows)
    record = dict(rows[0])
    record.update(variant=variant, repetition=repetition)
    records.append(record)
    key = (heap, shape, size, repetition)
    assert variant not in by_pair.setdefault(key, {}), (key, variant)
    by_pair[key][variant] = record

expected = {
    (heap, shape, size, repetition)
    for heap, shape, size, repetition in itertools.product(
        heaps, shapes, sizes, range(1, repetitions + 1)
    )
    if shape != "deep" or int(size) <= max_deep_size
}
assert expected, "No workloads selected after applying MAX_DEEP_SIZE"
assert set(by_pair) == expected, (len(by_pair), len(expected), sorted(expected - set(by_pair)))
for key, pair in by_pair.items():
    assert set(pair) == set(variants), (key, pair.keys())
    baseline, experimental = pair["baseline"], pair["experimental"]
    for field in ("input_sha256", "input_bytes", "library_sha256", "heap", "gc", "threads", "classes", "graph_shape"):
        assert baseline[field] == experimental[field], (key, field, baseline[field], experimental[field])
    assert baseline["input_sha256"] and baseline["outcome"] in {
        "SUCCESS", "JAVA_OOM", "JAVA_STACK_OVERFLOW", "PROCESS_KILLED", "OTHER_FAILURE"
    }, (key, baseline)
    assert experimental["outcome"] in {
        "SUCCESS", "JAVA_OOM", "JAVA_STACK_OVERFLOW", "PROCESS_KILLED", "OTHER_FAILURE"
    }, (key, experimental)

comparison_fields = ["variant", "repetition"] + list(records[0].keys())[:-2]
with (root / "comparison.csv").open("w", newline="") as handle:
    writer = csv.DictWriter(handle, fieldnames=comparison_fields)
    writer.writeheader()
    for record in records:
        writer.writerow(record)

metrics = [
    "elapsed_seconds",
    "user_cpu_seconds",
    "system_cpu_seconds",
    "max_rss_kb",
    "peak_post_gc_used_heap_kb",
    "final_post_gc_used_heap_kb",
    "gc_pause_ms",
    "dex_bytes",
]
summary_fields = [
    "heap", "graph_shape", "classes", "repetitions", "paired_successes",
    "baseline_successes", "experimental_successes", "metric", "baseline_median",
    "baseline_mad", "experimental_median", "experimental_mad",
    "reduction_percent", "median_paired_reduction_percent", "paired_reduction_mad_pp",
]
summary_rows = []
for heap, shape, size in itertools.product(heaps, shapes, sizes):
    if (heap, shape, size, 1) not in by_pair:
        continue
    pairs = [by_pair[(heap, shape, size, repetition)] for repetition in range(1, repetitions + 1)]
    paired_successes = [
        pair for pair in pairs
        if pair["baseline"]["outcome"] == "SUCCESS"
        and pair["experimental"]["outcome"] == "SUCCESS"
    ]
    for metric in metrics:
        values = {}
        for variant in variants:
            values[variant] = [
                float(pair[variant][metric]) for pair in paired_successes
                if pair[variant][metric] not in ("", "NA")
            ]
        baseline_values = values["baseline"]
        experimental_values = values["experimental"]
        baseline_median = statistics.median(baseline_values) if baseline_values else "NA"
        experimental_median = statistics.median(experimental_values) if experimental_values else "NA"
        baseline_mad = statistics.median(abs(value - baseline_median) for value in baseline_values) if baseline_values else "NA"
        experimental_mad = statistics.median(abs(value - experimental_median) for value in experimental_values) if experimental_values else "NA"
        reductions = [
            100.0 * (float(pair["baseline"][metric]) - float(pair["experimental"][metric]))
            / float(pair["baseline"][metric])
            for pair in paired_successes
            if pair["baseline"][metric] not in ("", "NA")
            and pair["experimental"][metric] not in ("", "NA")
            and float(pair["baseline"][metric]) != 0
        ]
        reduction = (
            100.0 * (baseline_median - experimental_median) / baseline_median
            if baseline_values and experimental_values and baseline_median != 0
            else "NA"
        )
        median_paired_reduction = statistics.median(reductions) if reductions else "NA"
        paired_reduction_mad = (
            statistics.median(abs(value - median_paired_reduction) for value in reductions)
            if reductions
            else "NA"
        )
        summary_rows.append({
            "heap": heap,
            "graph_shape": shape,
            "classes": size,
            "repetitions": repetitions,
            "paired_successes": len(paired_successes),
            "baseline_successes": sum(pair["baseline"]["outcome"] == "SUCCESS" for pair in pairs),
            "experimental_successes": sum(pair["experimental"]["outcome"] == "SUCCESS" for pair in pairs),
            "metric": metric,
            "baseline_median": baseline_median,
            "baseline_mad": baseline_mad,
            "experimental_median": experimental_median,
            "experimental_mad": experimental_mad,
            "reduction_percent": reduction,
            "median_paired_reduction_percent": median_paired_reduction,
            "paired_reduction_mad_pp": paired_reduction_mad,
        })

with (root / "summary.csv").open("w", newline="") as handle:
    writer = csv.DictWriter(handle, fieldnames=summary_fields)
    writer.writeheader()
    writer.writerows(summary_rows)

successes = sum(record["outcome"] == "SUCCESS" for record in records)
print(f"Validated {len(records)} paired runs; {successes} completed successfully, all outcomes classified.")
regressions = [
    (key, pair["baseline"]["outcome"], pair["experimental"]["outcome"])
    for key, pair in by_pair.items()
    if pair["baseline"]["outcome"] == "SUCCESS"
    and pair["experimental"]["outcome"] != "SUCCESS"
]
if regressions:
    for key, baseline_outcome, experimental_outcome in regressions:
        print(
            f"Candidate failed where baseline succeeded: {key}: "
            f"{baseline_outcome} -> {experimental_outcome}",
            file=sys.stderr,
        )
    sys.exit(1)
PY