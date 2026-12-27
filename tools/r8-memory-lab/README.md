# R8 heap stress laboratory

This offline harness measures the same R8 command-line compiler against deterministic synthetic
program jars. The default `binary` graph preserves the original acyclic tree and input hashes. The
generator can also make `wide`, `deep`, and `mixed` forward-call trees for controlled topology
comparisons; those default fixtures are fully reachable and log unique messages. Corpus capacity
generation can pass an explicit reachable count for a binary graph: its reachable prefix uses
`bench.C*`, and its unreferenced suffix uses `bench.unused.U*` for explicit tree-shaking checks. The
input JAR's SHA-256 is recorded for repeatable comparisons.

The paired source comparator pre-generates one input and library JAR per shape/size and reuses their
paths for every baseline/candidate repetition; fixture generation stays outside the timed R8 process.
Standalone `run.sh` invocations accept either the legacy `INPUT_JAR`/`LIBRARY_JAR` overrides or
ordered, colon-separated `INPUT_JARS`/`LIBRARY_JARS` lists.

Default synthetic inputs are shared through `build/r8-memory-lab-input-cache`, keyed by generator
source and Java/Javac versions. Each run keeps its original `inputs/` path as a hard link when the
cache and run are on the same filesystem, or a copy otherwise; the per-run input hash remains in its
metadata. Set `R8_LAB_INPUT_CACHE_DIR` to use another cache location. To reclaim space, remove old
run directories as well as cache entries, since retained run inputs keep their hard-linked data.
If the cache location cannot be created, the runner warns and falls back to per-run generation.

The harness is intentionally not an Android/ART reproduction: it runs R8 on the host JDK, uses
minimal `java.lang.Object`, `java.lang.String`, and `android.util.Log` library stubs, and reports
Linux maximum RSS rather than Android PSS. It does not include real Android libraries, resource
processing, Sketchware's Java compiler, or APK packaging. It is a compiler-only baseline for
separating R8-version and heap/GC/thread effects. Do not treat a successful CLI run as proof that
Sketchware builds or that the output runs on ART.

## Run

The R8 artifacts must be supplied locally; the script never downloads dependencies. Use a fresh
output directory for every run. Example, comparing the versions implicated by the report and the
current Sketchware version:

```sh
JAVA_HOME=/path/to/jdk-21 \
SIZES=1000,10000,50000,100000 HEAP=512m GC=G1 R8_THREADS=4 \
tools/r8-memory-lab/run.sh /path/to/r8-8.11.18.jar build/r8-8.11.18-g1-4t

JAVA_HOME=/path/to/jdk-21 \
SIZES=1000,10000,50000,100000 HEAP=512m GC=G1 R8_THREADS=4 \
tools/r8-memory-lab/run.sh /path/to/r8-9.4.26.jar build/r8-9.4.26-g1-4t

JAVA_HOME=/path/to/jdk-21 \
SIZES=1000,10000,50000,100000 HEAP=512m GC=G1 R8_THREADS=4 \
tools/r8-memory-lab/run.sh /path/to/r8-9.5.35.jar build/r8-9.5.35-g1-4t
```

`HEAP`, `XMS` (optional initial heap), `GC` (`G1`, `Serial`, `Parallel`, `ZGC`, or `Shenandoah`
when available), `R8_THREADS`, `SIZES`, `FAIL_FAST_OOM`, and `JFR` are configurable. `JFR_SETTINGS`
selects `profile`, `default`, or an existing `.jfc` file when `JFR=1`; `R8_JVM_OPTIONS` accepts
space-separated options forwarded only to the measured R8 invocation (for example phase-profiler
system properties).
`COMPACT_OBJECT_HEADERS=enabled|disabled`
selects the OpenJDK 25 header setting; `default` leaves the runtime's actual default unchanged.
Keep them identical for comparisons. `FAIL_FAST_OOM=1` adds HotSpot's
`-XX:+ExitOnOutOfMemoryError` so a Java OOM is recorded promptly instead of continuing GC retries;
it is off by default. `JFR=1` retains a JDK Flight Recorder profile for successful runs; it is also
off by default because profiling adds overhead. Runs have a 300-second timeout, heap maximum of 2 GiB,
and a default 32-MiB per-output-file cap; `MAX_OUTPUT_FILE_KIB` can explicitly raise that cap up to
1 GiB for diagnostic HPROFs. Override the timeout/file cap only within the script's hard limits. The
runner records the compiler version, compiler/library checksums, ordered input checksums and sizes,
exit classification (`SUCCESS`, `JAVA_OOM`, `JAVA_STACK_OVERFLOW`, `PROCESS_KILLED`, `TIMEOUT`, or
`OTHER_FAILURE`), elapsed time, maximum RSS, peak/final
used-heap observations from GC logs, last full-GC usage when present, pause time/count, and DEX
count/size in `results.csv`. GC-log values are not exact live-object counts; failed evacuations can
leave a high post-pause value, and some runs have no full GC. `metadata.txt` captures host RAM and
cgroup limits. Per-run stderr and raw GC logs are retained; temporary DEX output is removed after
its size is recorded unless `PRESERVE_DEX_OUTPUT=1`; that opt-in is intended for functional checks,
not timing comparisons. Do not compare runs if their `input_sha256` values differ.

For call-graph topology inputs, set `GRAPH_SHAPE` to `binary` (the unchanged default), `wide`,
`deep`, or `mixed`. The selected shape is recorded in `metadata.txt` and `results.csv`, and its
input JAR and run directory have shape-specific names. For example:

```sh
JAVA_HOME=/path/to/jdk-21 GRAPH_SHAPE=wide SIZES=1000,10000 HEAP=1g GC=G1 R8_THREADS=4 \
  tools/r8-memory-lab/run.sh /path/to/r8-9.4.26.jar build/r8-9.4.26-wide-1g-4t
```

These are deterministic fixture generators, not measured Experiment A/B results. Compare identical
R8 source commits and input sizes before drawing memory or CPU conclusions.

## Source-level R8 experiment

`patches/0001-programmethodset-presizing.patch` is an isolated, reproducible candidate against the
official R8 `9.4.26` source commit `bf6e13e25526b25c119a16066d5ea88c53347cfb`. It counts selected
call-graph nodes before extracting a wave and passes that count to `ProgramMethodSet.create(int)`.
This avoids repeated backing-map growth but adds a full graph traversal, so it is an experiment, not
an accepted optimization.

The `R8 source memory experiment` GitHub Actions workflow checks out that exact source commit,
builds an unmodified reference JAR and a second JAR with one isolated patch applied, runs the
candidate's official non-internal tests, and compares both JARs in the same JDK 21 measurement
environment. Source builds/tests use JDK 11, matching the pinned R8 build
guidance. The workflow defaults to four order-balanced repetitions at 10k, 50k, and 100k classes,
512 MiB, G1, four workers, and `binary`, `wide`, and `mixed` shapes. The `candidate_patch` dispatch
input selects `0001-programmethodset-presizing.patch` (Experiment A),
`0002-callgraph-removed-node-list.patch` (Experiment B),
`0003-taskcollection-exact-pending-capacity.patch` (Experiment C),
`0004-taskcollection-in-place-filter.patch` (Experiment D), or
`0005-taskcollection-bounded-presizing.patch` (Experiment E). Experiment C added a synchronized
two-scan pre-sizing path; its 300k source-built comparison was 41.5% slower than the source baseline
at the same tested heap, so it remains rejected. Experiment D uses `ArrayList.removeIf` with a
checked-exception wrapper and the `SynchronizedTaskCollection` monitor; the build script runs a
targeted pending-order/exception-atomicity harness before packaging it. Both C and D run the full
non-internal R8 suite; E uses one bounded initial-capacity hint in the original single-pass filter
and runs both the full suite and the focused semantics harness. A and B run the non-internal
`CallGraph` tests. The `deep` graph is excluded by default:
even 1k classes caused over 30 minutes of repeated young GC on the local runner because pinned R8
rescans remaining nodes per wave. Dispatch inputs can explicitly set `shapes=deep`, a positive
`max_deep_size`, `sizes=200000,400000`, and `heaps=256m,384m,512m,768m,1024m` where resources allow.
The paired CSV records all outcomes; the summary reports medians, per-variant and paired-delta MAD,
user/system CPU time, RSS, GC-log heap observations, elapsed time, and DEX size. JFR is
deliberately off during timings. A Java OOM, stack overflow, or
process kill remains a classified result rather than being hidden or treated as a successful compile.

Profiling is a separate phase after normal comparisons: it captures paired live and post-GC HPROFs
for both builds and a paired 50k JFR allocation recording, then runs Eclipse MAT 1.17.0 reports
(`suspects`, `overview`, and `top_components`) on each HPROF. Profiling times and process RSS must
not be mixed into the normal benchmark summary. Compare MAT's retained-size/dominator data separately
from JFR allocation sampling and from runtime heap/GC-log snapshots.

## HotSpot source-built R8 artifact

The official Maven R8 9.4.26 JAR is a transformed distribution and does not contain the source
class `com/android/tools/r8/threading/TaskCollection.class`; a single-class overlay is not valid.
HotSpot therefore consumes a complete R8 JAR built from the pinned source with the patch applied.
The normal app dependency and ART backend continue to use the original Maven artifact.

`build-patched-r8.sh` requires a clean R8 checkout at `bf6e13e25526b25c119a16066d5ea88c53347cfb`,
JDK 11, and `depot_tools` at `5aa429223a9311d10460e5e96947e68abb591119`. It verifies the source and
patch checksums, applies `0004-taskcollection-in-place-filter.patch`, runs `./tools/gradle.py r8`
from the fresh checkout, verifies the CLI version, then compiles/runs `TaskCollectionSemanticsTest`
against the candidate JAR. It writes the JAR, a source diff, and `<jar>.metadata.properties`
containing source, patch, build-JDK, and artifact hashes. It refuses to replace existing outputs.

The source workflow uses the same script for its candidate JAR. To build a HotSpot-enabled APK
manually, put the pinned source and `depot_tools` checkouts on disk, build the candidate, then pass
its path to Gradle:

```sh
git clone --depth 1 --branch 9.4.26 https://r8.googlesource.com/r8 /tmp/r8-9.4.26
test "$(git -C /tmp/r8-9.4.26 rev-parse HEAD)" = \
  bf6e13e25526b25c119a16066d5ea88c53347cfb
git init /tmp/depot_tools-r8
git -C /tmp/depot_tools-r8 remote add origin \
  https://chromium.googlesource.com/chromium/tools/depot_tools.git
git -C /tmp/depot_tools-r8 fetch --depth 1 origin \
  5aa429223a9311d10460e5e96947e68abb591119
git -C /tmp/depot_tools-r8 checkout --detach FETCH_HEAD
JAVA_HOME=/path/to/jdk-11 PATH="/tmp/depot_tools-r8:$PATH" \
  bash tools/r8-memory-lab/build-patched-r8.sh /tmp/r8-9.4.26 \
  /tmp/r8-9.4.26-hotspot.jar

./gradlew --no-daemon -PhotspotRuntimeEnabled=true \
  -PhotspotR8PatchedJarPath=/tmp/r8-9.4.26-hotspot.jar \
  :app:assembleDebug
```

The app build verifies the sidecar metadata and JAR checksum, records the source/patch provenance
inside `runtime-metadata.properties`, and packages the source-built JAR only for the isolated
HotSpot child. No R8 source tree or generated JAR is committed to the repository.

Run the workflow manually to explore additional sizes and heaps. Do not accept the patch solely
because it builds: compare repeated outcomes and CPU cost across `binary`, `wide`, `deep`, and
`mixed`, and keep the original R8 artifact as the control. HPROFs and JFR files are diagnostics, not
performance runs; retained-memory claims must cite the MAT reports and the exact profile metadata.

The synthetic classes are minimal Java 8 class files, not a model of library-heavy apps. The separate
[`corpus/`](corpus/README.md) fixture now resolves AndroidX and Apache Commons Maven JARs, compiles
two app JARs, and offers representative, 10k mixed-graph, 66k binary multidex, 300k-input binary
capacity (80k reachable/220k unreferenced), and 200k all-reachable mixed stress workload tiers. The
capacity and stress tiers preserve at least 200,000 program input classes, cap per-file output at
32 MiB during the heap sweep, and stream DEX/mapping verification to avoid retaining full compiler
output in the verifier. The corpus workflow supports the Maven control, unmodified pinned-source R8,
and the source-patched R8 child. Both source variants use the same source/depot_tools revisions and
JDK 11; the feature-branch capacity run uses the source-patched variant. Use
`corpus/build-corpus.sh` and `heap-sweep.sh` for bounded, three-repeat minimum-successful-heap
searches; the manual/feature-branch workflow runs only one tier/configuration at a time. These host
DEX checks still do not replace ART execution or support device-level conclusions.

## Heap dumps

`heap_dump.sh` runs the same pinned R8 artifact and takes a HotSpot heap dump either while R8 is
running or after it returns and a full GC is requested. It records the R8/JDK/input hashes, heap,
GC, worker count, min API, elapsed time, RSS, and GC log in a fresh output directory. Set
`DUMP_DURING_RUN_MS=15000` to capture a live snapshot 15 seconds after compilation begins; leave
it at `0` for the post-compilation snapshot. The live capture pauses R8 briefly while the heap is
written, so it is for retention/dominator inspection, not a performance benchmark.

```sh
JAVA_HOME=/path/to/jdk-21 HEAP=512m GC=G1 R8_THREADS=4 \
  DUMP_DURING_RUN_MS=15000 \
  tools/r8-memory-lab/heap_dump.sh /path/to/r8-9.4.26.jar \
  build/r8-9.4.26-live-100k \
  build/r8-memory-lab/inputs/classes-100000.jar
```

The harness uses a method boundary between `R8.run()` and the post-GC dump so the `R8Command` local
does not artificially retain the analysis graph. Heap dumps can be large; retain them as local or
CI artifacts, not in source control. The synthetic binary-tree fixture still does not replace
real Sketchware/AndroidX/Firebase projects.

## Phase-level R8 source profiling

For source commit `bf6e13e25526b25c119a16066d5ea88c53347cfb`,
`build-phase-profile-overlay.sh` compiles an isolated, pinned-source overlay with
`R8PhaseProfiler.java`; it verifies the unmodified `R8.java` hash and applies exact source anchors to
a temporary copy. It does not edit the source checkout. Set `JFR_SETTINGS` to
`r8-phase-profile.jfc` and `R8_JVM_OPTIONS` to a new `r8.phase.profile` output directory to write
phase CSV plus JFR events. To request one live HPROF, add `r8.phase.dump.phase` and
`r8.phase.dump.path`; set `MAX_OUTPUT_FILE_KIB=1048576` to permit large dumps. The profiler samples
heap/RSS every 100 ms, so very brief spikes can be missed; the CSV's GC/phase spans overlap and must
not be summed.

The 2026-12-24 host results, three-run observer-overhead comparison, MAT reports, and limits are in
[`docs/compiler-modernization/results/r8-9.4.26-openjdk-25/phase-memory-2026-12-24/REPORT.md`](../../docs/compiler-modernization/results/r8-9.4.26-openjdk-25/phase-memory-2026-12-24/REPORT.md).
The KeepInfo lazy-reason-set candidate is exploratory only: it has one successful run with exact
DEX/mapping parity, but its performance and allocation analysis are inconclusive and official R8
tests did not execute.