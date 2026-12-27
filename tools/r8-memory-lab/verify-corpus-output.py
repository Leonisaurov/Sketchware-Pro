#!/usr/bin/env python3
import pathlib
import re
import subprocess
import sys
import csv


def fail(message):
    raise SystemExit(message)


if len(sys.argv) != 4:
    fail("Usage: verify-corpus-output.py <heap-sweep-dir> <dexdump> "
         "<representative|scaled|multidex|multidex-capacity|multidex-large>")

root = pathlib.Path(sys.argv[1])
dexdump = sys.argv[2]
workload = sys.argv[3]
if workload not in {
    "representative", "scaled", "multidex", "multidex-capacity", "multidex-large"
}:
    fail(f"Unknown workload: {workload}")

run_dirs = sorted(root.glob("heap-*/repetition-*/runs/*"))
run_dirs.extend(sorted(root.glob("runs/*")))
successful = []
for run_dir in run_dirs:
    results_file = run_dir.parents[1] / "results.csv"
    if not results_file.is_file():
        continue
    with results_file.open(newline="") as handle:
        row = next(csv.DictReader(handle), None)
    if row is not None and row.get("outcome") == "SUCCESS":
        successful.append((run_dir, row))
if not successful:
    fail("No successful compile with preserved DEX and mapping was found")

run_dir, row = successful[-1]
mapping_file = run_dir / "mapping.txt"
dex_dir = run_dir / "dex-output"
dex_files = sorted(dex_dir.glob("*.dex"))
if not mapping_file.is_file() or not dex_files:
    fail("Successful run is missing mapping.txt or preserved DEX files")
if workload in {"multidex", "multidex-capacity", "multidex-large"} and len(dex_files) < 2:
    fail(f"Expected multidex output, found {len(dex_files)} DEX file(s)")
if workload == "multidex-capacity" and int(row.get("classes", 0)) < 200_000:
    fail(f"Expected at least 200,000 program classes, found {row.get('classes')}")
if workload == "multidex-large" and int(row.get("classes", 0)) < 200_000:
    fail(f"Expected at least 200,000 program classes, found {row.get('classes')}")

has_reflection_target = False
has_unused_feature = False
has_capacity_root = False
has_unused_capacity_class = False
for path in dex_files:
    process = subprocess.Popen(
        [dexdump, "-f", str(path)], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True
    )
    tail = []
    for line in process.stdout:
        has_reflection_target |= "Lbench/corpus/adapters/ReflectedCodec;" in line
        has_unused_feature |= "Lbench/corpus/adapters/UnusedFeature;" in line
        has_capacity_root |= "Lbench/C000000;" in line
        has_unused_capacity_class |= "Lbench/unused/U000000;" in line
        if len(tail) == 8:
            tail.pop(0)
        tail.append(line.rstrip())
    exit_code = process.wait()
    if exit_code != 0:
        fail(f"dexdump failed for {path.name} ({exit_code}): {' | '.join(tail)}")
if not has_reflection_target:
    fail("The kept reflection target is missing from DEX")
if has_unused_feature:
    fail("The unused class survived tree shaking")
if workload == "multidex-capacity" and not has_capacity_root:
    fail("The kept capacity-graph root is missing from DEX")
if workload == "multidex-capacity" and has_unused_capacity_class:
    fail("The unreferenced capacity-graph class survived tree shaking")

obfuscation_pattern = re.compile(
    r"^bench\.corpus\.adapters\.RetainedButObfuscatable -> ([^:]+):$",
)
unused_capacity_pattern = re.compile(r"^bench\.unused\.U000000 -> ([^:]+):$")
obfuscated_name = None
unused_capacity_mapping = False
with mapping_file.open(errors="replace") as mapping:
    for line in mapping:
        obfuscation = obfuscation_pattern.match(line)
        if obfuscation:
            obfuscated_name = obfuscation.group(1)
        unused_capacity_mapping |= unused_capacity_pattern.match(line) is not None
if not obfuscated_name or obfuscated_name == "bench.corpus.adapters.RetainedButObfuscatable":
    fail("The retained, obfuscatable class was not renamed (or absent from the mapping)")
if workload == "multidex-capacity" and unused_capacity_mapping:
    fail("The unreferenced capacity-graph class appears in mapping.txt")

print(
    f"CORPUS_OUTPUT=PASSED workload={workload} heap={row['heap']} "
    f"dex_files={len(dex_files)} dex_bytes={row['dex_bytes']} "
    f"obfuscated_name={obfuscated_name}"
)