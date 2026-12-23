#!/usr/bin/env python3
import pathlib
import re
import subprocess
import sys
import csv


def fail(message):
    raise SystemExit(message)


if len(sys.argv) != 4:
    fail("Usage: verify-corpus-output.py <heap-sweep-dir> <dexdump> <representative|scaled|multidex>")

root = pathlib.Path(sys.argv[1])
dexdump = sys.argv[2]
workload = sys.argv[3]
if workload not in {"representative", "scaled", "multidex"}:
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
if workload == "multidex" and len(dex_files) < 2:
    fail(f"Expected multidex output, found {len(dex_files)} DEX file(s)")

dumped = "\n".join(
    subprocess.run([dexdump, "-f", str(path)], check=True, capture_output=True, text=True).stdout
    for path in dex_files
)
if "Lbench/corpus/adapters/ReflectedCodec;" not in dumped:
    fail("The kept reflection target is missing from DEX")
if "Lbench/corpus/adapters/UnusedFeature;" in dumped:
    fail("The unused class survived tree shaking")

mapping = mapping_file.read_text(errors="replace")
obfuscation = re.search(
    r"^bench\.corpus\.adapters\.RetainedButObfuscatable -> ([^:]+):$",
    mapping,
    re.MULTILINE,
)
if not obfuscation or obfuscation.group(1) == "bench.corpus.adapters.RetainedButObfuscatable":
    fail("The retained, obfuscatable class was not renamed (or absent from the mapping)")

print(
    f"CORPUS_OUTPUT=PASSED workload={workload} heap={row['heap']} "
    f"dex_files={len(dex_files)} dex_bytes={row['dex_bytes']} "
    f"obfuscated_name={obfuscation.group(1)}"
)