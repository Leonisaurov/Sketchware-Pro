# R8 source checkout and profiling runbook

## Pinned source and current blocker

- Official repository: `https://r8.googlesource.com/r8/`.
- Required release and revision: `9.4.26`, commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`.
- The official Gitiles page resolves that revision to root tree
  `b9d2f15613ce9ab5dee1c4c282d84f847643efee`:
  `https://r8.googlesource.com/r8/+/bf6e13e25526b25c119a16066d5ea88c53347cfb/`.
- **Verified source snapshot:** The official source tree at commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb` was retrieved and its root tree matches Gitiles
  `b9d2f15613ce9ab5dee1c4c282d84f847643efee`. The source worktree is a session scratch checkout,
  not part of the Sketchware tree. Do not substitute a different R8 revision or repeat the rejected
  ProgramMethodSet and removed-node-list experiments.
- **Source build and toolchain:** R8 source classes were compiled with the checkout's OpenJDK 11
  build `11+28`; `IndexedItemTransaction.class` is class-file version 55. The source output
  `r8-full-exclude-deps.jar` has SHA-256
  `4f75e9cc83a47aa417805f68f6da859c1aea042b13024d58d573b7124920b56d` and intentionally omits
  dependencies, so `java -jar` alone fails on Guava. The runnable 49-MiB source-classpath JAR has
  SHA-256 `57dc840023d1500ce02be0bf9fafe06fdd63ec62e895f7fcc76d5c9b2be0ed7a` and reports
  `R8 9.4.26 (build engineering)`.
- **Incomplete canonical packaging:** The full `./tools/gradle.py r8` dependency/package task did
  not complete in this constrained environment. Its official ART archive is 368.8 MiB while `/`
  had about 326 MiB free; the downloader reported a CRC mismatch after the insufficient-space
  attempt. A later offline probe preserved all unrelated dependencies, downloaded only pinned
  `protoc`, then hit the `tcr` host-memory guard at `:resourceshrinker:compileJava`. The source
  classpath profiling artifact is usable, but canonical distribution packaging and the official R8
  test suite remain unverified.
- **Capacity and preserved data:** At the end of the run `/data` had 168,550,400 bytes free and
  `/dev/shm` had 3,386,343,424 bytes free. Existing shared caches, corpus inputs, build outputs, and
  repository `workspace/` were not deleted; the temporary R8 build output remains separate.
- The R8 source workflow pins JDK 11 for compilation, JDK 21 for profiling/MAT, and `depot_tools`
  commit `5aa429223a9311d10460e5e96947e68abb591119`. Its candidate selector still offers only the
  two rejected experiments; do not dispatch it as-is.

## Reproducible pinned source build

Use a new, empty source directory on the provisioned volume. Keep the official R8 checkout separate
from both the preserved corpus and candidate patches.

```sh
R8_SOURCE_COMMIT=bf6e13e25526b25c119a16066d5ea88c53347cfb
DEPOT_TOOLS_COMMIT=5aa429223a9311d10460e5e96947e68abb591119
R8_SOURCE_DIR=/path/on/provisioned-volume/r8-9.4.26
DEPOT_TOOLS_DIR=/path/on/provisioned-volume/depot_tools

git clone --depth 1 --branch 9.4.26 https://r8.googlesource.com/r8 "$R8_SOURCE_DIR"
test "$(git -C "$R8_SOURCE_DIR" rev-parse HEAD)" = "$R8_SOURCE_COMMIT"

git init "$DEPOT_TOOLS_DIR"
git -C "$DEPOT_TOOLS_DIR" remote add origin \
  https://chromium.googlesource.com/chromium/tools/depot_tools.git
git -C "$DEPOT_TOOLS_DIR" fetch --depth 1 origin "$DEPOT_TOOLS_COMMIT"
git -C "$DEPOT_TOOLS_DIR" checkout --detach FETCH_HEAD
test "$(git -C "$DEPOT_TOOLS_DIR" rev-parse HEAD)" = "$DEPOT_TOOLS_COMMIT"

export DEPOT_TOOLS_UPDATE=0
export PATH="$DEPOT_TOOLS_DIR:$PATH"
export JAVA_HOME=/path/to/pinned-jdk-11
export PATH="$JAVA_HOME/bin:$PATH"
(cd "$R8_SOURCE_DIR" && ./tools/gradle.py r8)
test -s "$R8_SOURCE_DIR/build/libs/r8-full-exclude-deps.jar"
sha256sum "$R8_SOURCE_DIR/build/libs/r8-full-exclude-deps.jar"
```

Record the source commit, depot_tools commit, JDK vendor/version, build command, source-built JAR
hash, and any patch hash. The existing `.github/workflows/r8-source-memory-experiment.yml` contains
the same pins, but its candidate selector only offers the two rejected experiments; do not dispatch
that workflow as-is for a new candidate evaluation.

## Required profiling and candidate decision

Whole-run JFR is not phase evidence. The new source-classpath recordings do resolve allocation
samples to R8 classes and methods, but no phase markers or live/post-GC HPROFs were collected. Add
lightweight source markers only after locating the relevant code in the pinned checkout. Mark
entry/exit and elapsed time for application reading, tree shaking, call-graph construction, method
processing, IR optimization, and DEX emission; do not infer phase ownership from whole-run samples.
Emit matching JFR phase events and capture allocation profiles plus live and post-GC HPROFs at the
same phase boundaries.

Use the existing `tools/r8-memory-lab/heap_dump.sh`, `run.sh`, and MAT steps in the source workflow
as the harness, not as evidence that phase profiling is already implemented. Preserve baseline
JFR/HPROF files and summaries beside their source hash. Analyze top allocating stacks and dominators
within each phase; select one narrowly scoped candidate only if the profile identifies a concrete
avoidable allocation or retained reference. Then compare a clean baseline build and one isolated
patch using identical R8 source, inputs, JDK, GC, `Xmx`, initial heap, worker count, and repetitions.

Run relevant official R8 tests (the existing workflow includes
`./tools/test.py --no_internal CallGraph`), plus shrinking/obfuscation/mapping/DEX verification on
the same corpus. Require repeated reductions in minimum successful heap or peak/retained memory and
semantic equality before accepting a candidate. Otherwise preserve the patch and evidence as
rejected. The 2026-12-24 lazy-set candidate below was evaluated and rejected; no internal patch is
accepted.

## Candidate evaluation — 2026-12-24

- **Patch:** `tools/r8-memory-lab/r8-indexed-item-lazy-sets.patch` lazily creates the seven
  per-class identity sets in `IndexedItemTransaction`; unneeded sets are not allocated. The patch
  applies to the exact pinned source and is retained independently from the Sketchware application.
- **Workload and runtime:** the 67,660-class multidex corpus, Android 35 library, identical ordered
  inputs/rules, R8 9.4.26 source-classpath JARs, OpenJDK 25.0.5.1, G1, `-Xmx320m`, default `-Xms`,
  and four workers. Baseline JAR SHA-256 is `57dc8400…`; candidate is `91ec81b3…`. The complete
  source build artifact is `r8-full-exclude-deps.jar` (SHA-256 `4f75e9cc…`); the runnable profiling
  classpath JAR includes dependencies.
- **JFR allocation evidence:** allocation-event weights estimate 54,197,880 bytes on baseline
  `IndexedItemTransaction.setupForTracing` map/set wrappers (0.235% of sampled weight) versus
  24,716,008 bytes across candidate lazy-set call sites (0.109%), about 54.4% less in that targeted
  category. Whole-run `IdentityHashMap` weight fell from 690,132,504 (2.987%) to 623,616,648
  (2.753%); `Object[]` remained dominant at 34.916%/33.772%. These are weighted samples, not exact
  allocation totals or retained-heap measurements. Per-stack rows and JFR hashes are in
  `results/r8-9.4.26-openjdk-25/indexed-item-lazy-set-jfr-allocations-2026-12-24.csv`.
  Full baseline and candidate repetition-2 recording paths and checksums are in
  `results/r8-9.4.26-openjdk-25/indexed-item-lazy-set-checksums-2026-12-24.txt`; both raw recordings
  remain under `/data/workspace/junie-r8-source-profile-2026-12-24/`. Candidate repetition 1's JFR
  was truncated by two bytes and is not retained, but its DEX/mapping output, GC log, and run metadata
  remain available there.
  Regenerate the stack summary with the JDK 25 helper:

  ```sh
  "$JAVA_HOME/bin/javac" -d /tmp/r8-jfr-report tools/r8-memory-lab/JfrAllocationStackReport.java
  "$JAVA_HOME/bin/java" -cp /tmp/r8-jfr-report JfrAllocationStackReport \
    /path/to/baseline/r8.jfr /path/to/candidate/r8.jfr
  ```
- **Performance and correctness:** one baseline run took 246.50 s with 641,660 KiB peak RSS. Two
  candidate runs took 272.95/269.91 s and 649,968/661,180 KiB; the two-run candidate medians are
  10.1% slower and 2.2% higher RSS than the single baseline, so they are not stable-minimum evidence.
  The semantic verifier passed baseline and both candidate runs. All three DEX and mapping hashes
  matched byte-for-byte; the exact hashes are in `results/r8-9.4.26-openjdk-25/`.
- **Decision and limits:** reject the candidate: its measured allocation reduction is too small to
  offset slower compilation and higher RSS. Only one baseline and two candidate timing samples exist;
  the first candidate JFR ended two bytes short, while candidate repetition 2 is complete. The
  baseline metadata also reports a nonexistent `java.io.tmpdir`, unlike the candidate, so the timing
  comparison is exploratory. No phase instrumentation, stage-matched heap dumps, official R8 tests,
  or retained-memory dominator analysis were completed.