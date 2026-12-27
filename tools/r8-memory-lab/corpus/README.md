# Representative R8 corpus

This fixture is separate from the preserved synthetic `binary`, `wide`, `deep`, and `mixed`
workloads. Gradle resolves pinned Maven coordinates from Google Maven and Maven Central; the
resolved dependency JARs and their SHA-256 values are retained with each run. The two project JARs
remain separate, and the dependency set includes AndroidX `annotation-jvm:1.9.1`, Apache Commons
Text `1.12.0`, its transitive Commons Lang dependency, and their resolved runtime dependencies.

The source exercises AndroidX annotations, an interface and inheritance, reflective construction,
kept names, obfuscation, an unused class/method, and real dependency calls. `rules.pro` tests the
normal case; `rules-scaled.pro` combines the app with a reachable 10,000-class mixed graph; and
`rules-multidex.pro` adds a 66,000-class binary graph or a 200,000-class mixed stress graph; both keep
their reachable graph and produce multidex output. The separate capacity tier has 300,000 binary
program classes, with the first 80,000 reachable from `bench.C000000` and the remaining 220,000 in an
unreferenced namespace. `rules-multidex-capacity.pro` keeps only the root and app sentinels, allowing
R8 to optimize/obfuscate the reachable graph and tree-shake the unused suffix. The strict verifier
requires valid DEX output and confirms the dead sentinel is absent from both DEX and mapping; the
other multidex tiers continue to require more than one DEX. The real source/dependency inputs remain
present in every tier.

Build into a fresh directory only after checking free disk. Defaults cap Gradle at 15 minutes, the
66k/10k synthetic fixtures at 5 minutes, the 200k/300k fixtures at 10 minutes, each output file at
128 MiB, total corpus output at 512 MiB, and require 1 GiB free before starting:

The capacity sweep can be run with `r8_variant=maven`, `source-baseline`, or `source-patched`. The
two source-built variants share the R8/depot_tools revisions and JDK 11; `heap-sweep.csv` records the
actual R8 JAR checksum, while the artifact includes source/patch sidecars without uploading compiler
binaries.

```sh
JAVA_HOME=/path/to/jdk-25 \
  bash tools/r8-memory-lab/corpus/build-corpus.sh /path/to/new-corpus
```

`INPUT_JARS` and `LIBRARY_JARS` in `run.sh` accept colon-separated JAR paths; each is included in
the input digest in order. `XMS` optionally sets the initial heap while `HEAP` sets its maximum.
`RULES_FILE`, `MIN_API`, `MAPPING_OUTPUT=1`, and `CORPUS_NAME` select
the matching R8 options and run metadata. A heap sweep is bounded to at most five heap values,
three repetitions, 30 minutes total by default, 5 minutes per compile, and a 512-MiB result folder.
It enables fail-fast OOM classification and writes a result row after every attempt, including OOMs
and timeouts, so partial measurements survive an interrupted sweep. The current constrained host
should not build this corpus locally;
the manual CI workflow runs one workload at a time.