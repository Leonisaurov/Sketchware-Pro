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
  classpath profiling artifact was usable. The previous candidate C (patch `0003`) full source JAR
  was built and packaged in run `52067678809` (SHA-256
  `f74fae85e8428cb44b0bc6d8477ab8c4f212faee2083920761a4b1eb19a9fae8`); Billing run `52069555108`
  used that artifact for normal/constrained HotSpot R8 and APK smoke validation. Those results are
  historical and do not qualify current candidate D (patch `0004`); its source build/test run is
  pending.
- **Capacity and preserved data:** At the end of the run `/data` had 168,550,400 bytes free and
  `/dev/shm` had 3,386,343,424 bytes free. Existing shared caches, corpus inputs, build outputs, and
  repository `workspace/` were not deleted; the temporary R8 build output remains separate.
- The R8 source workflow pins JDK 11 for compilation, JDK 21 for profiling/MAT, and `depot_tools`
  commit `5aa429223a9311d10460e5e96947e68abb591119`. The current candidate is R8 commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`, source file
  `src/main/java/com/android/tools/r8/threading/TaskCollection.java` (SHA-256
  `151e285f256b2edb0b6251e80c7057622f53b78ef9d9555edde4939eac8fae38`), patched by
  `0004-taskcollection-in-place-filter.patch` (SHA-256
  `09c0dff7163fd1eb8b19d8677f4012e7adeb7ed3d49235c8f907259e913038c0`). It compacts the existing
  `ArrayList` in place, checks completed-future exceptions before mutation, and uses the collection
  monitor only for `SynchronizedTaskCollection`, with trimming guarded by an `ArrayList` type check.
  `build-patched-r8.sh` runs the focused order/exception/monitor harness and records source, patch,
  applied-diff, and JAR checksums. The unguarded `ec12…` package build in `52083025770` is preliminary
  and not the current artifact.
- Earlier `0003-taskcollection-exact-pending-capacity.patch` (SHA-256
  `a44efb7efd5139325dd2d7262ed2ed0975281539cf84c2d7a0bb691a036dd60e`) is rejected: at 300k input
  classes its source-built candidate was 49.21 s versus 34.77 s for the unmodified source JAR (+41.5%),
  with the same tested `640m` boundary and no RSS reduction. Its compile attempt also exposed the
  `List.trimToSize()` type error before the `ArrayList` fix. The corrected candidate `0004` still
  requires its focused harness, official non-internal tests, and matched large-workload measurements.
  `0001` and `0002` remain rejected experiments.
- Candidate E `0005-taskcollection-bounded-presizing.patch` has SHA-256
  `502d2ab24262b16f4cd9f57f576f139429ab5e5bc42441239d55bf3874589d8f`. It reserves at most 64
  pending-future slots in the original single-pass filter, preserving the method's list assignment
  and exception behavior. Source run `52093543959` built the reference and candidate JARs and passed
  its focused semantics harness; the official non-internal suite is still running. No Candidate E
  timing/JFR or large-workload memory result is available yet.
- The Maven R8 9.4.26 JAR (SHA-256 `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`)
  does not contain `com/android/tools/r8/threading/TaskCollection.class`; a single-class overlay
  cannot integrate this source change. The feature branch now uses `build-patched-r8.sh` to build a
  complete JAR from the pinned source, and `app/build.gradle` requires its sidecar provenance before
  packaging it for the HotSpot child. The ART dependency remains the original Maven artifact; this
  source build works in CI, but Candidate E app packaging and its official test suite are still
  pending.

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
hash, and patch hash. The feature-branch `.github/workflows/r8-source-memory-experiment.yml` now
offers the isolated `TaskCollection` candidate and runs its official non-internal tests; the two
earlier candidates remain selectable only for historical comparison, not acceptance.

## Phase-level profiling and retained heap

### Warm API 35 Billing profile

The production R8 9.4.26 ART path can expose its own `Timing` report without
changing compiler options: the API 35 Billing instrumentation sets the pinned
R8 `com.android.tools.r8.printtimes` system property only when
`profile_billing_art_r8_internal_timings` is selected at workflow dispatch.
The profile mode uses the frozen Billing archive and normal ProjectBuilder
workflow, performs one initial run followed by three warm runs, and leaves the
ordinary six-run ART/HotSpot baseline path unchanged. Captured instrumentation
logs contain R8's internal report; each V1 observability record separately
contains Sketchware request/classpath, input-JAR, staging, command-construction,
`R8.run`, and DEX-publication intervals. Internal timers and caller timers have
different boundaries; do not subtract or sum them unless the report identifies
non-overlapping scopes. The completed API 35 run `51996099017` showed that R8
9.4.26's report is one aggregate `R8 9.4.26: <elapsed>ms` line per run, with no
internal subphase durations; its measured values and limits are recorded in
`REAL_PROJECT_BASELINE.md`. No cache or R8 semantic/worker setting is changed.

The profile writes JSON/log-only CI artifacts and does not upload the `.swb`,
APK, JAR, or DEX outputs. It is deliberately separate from the desktop source
profiler and synthetic corpus studies below; Billing-device results must be
reported from the captured API 35 runs rather than inferred from those studies.
Because GitHub only dispatches workflow files present on the default branch, a
branch-only profile can instead be selected by pushing a commit that touches
one of this workflow's configured push paths and whose message contains
`[billing-art-r8-profile]`. That marker runs only the four-run ART profile;
`[billing-real-project]` remains the distinct six-run ART/HotSpot baseline
trigger.

Phase profiling was executed on the pinned source-classpath build. The isolated helpers are
`tools/r8-memory-lab/R8PhaseProfiler.java`, `instrument-r8-source.py`,
`build-phase-profile-overlay.sh`, and `r8-phase-profile.jfc`. The source transformer requires the
exact pinned `R8.java` SHA-256 and 16 unique anchors. `run.sh` accepts an optional custom
`JFR_SETTINGS` file and space-separated `R8_JVM_OPTIONS`; these options apply only to the measured
compiler invocation. The helper samples used heap and process RSS every 100 ms, records phase
timings, GC count/time deltas and program-class counts to CSV/JFR, and can request a live HPROF at
one phase boundary. A failed optional dump is logged and does not abort R8.

The paired control/instrumented three-run results and per-phase CSVs are in
`results/r8-9.4.26-openjdk-25/phase-memory-2026-12-24/paired-overhead/`; the measured findings,
MAT class histograms, candidate decision, and reproduction commands are in that directory's
`REPORT.md`. Control and instrumented medians were 65.86/66.58 s wall time, 579,712/589,528 KiB
maximum RSS, and 10,006.988/10,549.268 ms GC pause time. Thus the low-rate phase observer added
about 1.1% wall time and 1.7% RSS on this host workload; do not generalize those overheads to Android.

MAT reports were generated at initial-enqueuer and post-IR checkpoints. The system class-loader
retained set contained 6,434,357 objects / 227,598,552 bytes shallow heap at initial enqueuer and
4,710,524 / 162,706,408 bytes after IR. Persistent structures include 132,211 `HashSet`s,
132,367–132,368 `HashMap`s, 330,023 each of `KeepAnnotationCollectionInfo.Builder` and
`IntermediateKeepAnnotationCollectionInfo`, and hundreds of thousands of `HashMap$Node`s. These are
reachable retained objects at checkpoints, not proof of a leak. The initial-enqueuer raw dump is no
longer available but its MAT report ZIP is retained; the 287-MB post-IR HPROF is gzip-preserved in
`/data/workspace/junie-r8-deep-memory-2026-12-24/`. A separate post-write HPROF was generated, but
MAT analysis of that dump did not complete.

Whole-run JFR allocation samples remain separate from phase and retained-heap evidence. In the
baseline profile, `[Ljava.lang.Object;` was 35.581% of sampled weight; notable allocation stacks
were `TaskCollection.removeCompletedFutures` (5.106%) and
`IndexedItemTransaction.setupForTracing` (4.332%). Sample weights are estimates, not exact
allocation totals. The previous indexed-item lazy-set candidate remains rejected as described below.

The source transformer passes all 16 exact-source anchors. `R8PhaseProfiler.java` compiles standalone
with the pinned JDK 11, and `JfrAllocationStackReport.java` compiles with JDK 25; the integrated
`R8.java` overlay build was terminated by the `tcr` free-RAM reserve. The full-corpus profile
measurements were produced by the separately built instrumented JAR SHA-256
`ec2470cc37a64d56811bcf624ef0e1f8da21ab72fc9cef79d1deb8c74356b70f`. Do not claim that the new
builder script itself completed until it is rebuilt on a machine with adequate available RAM.

## Candidate evaluation — indexed-item lazy sets — 2026-12-24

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
  comparison is exploratory. Phase-level and retained-heap evidence was collected later against the
  unmodified baseline, but does not change this rejection. The indexed-item candidate still lacks
  candidate-specific retained-heap comparisons and official R8 tests.

## Candidate evaluation — lazy `KeepInfo.Joiner` reason sets — exploratory

`tools/r8-memory-lab/instrument-keepinfo-lazy-reasons.py` changes the per-joiner reason set to a
shared empty set until mutation and adds a non-materializing read-only accessor for internal callers.
The transformation verifies source hashes for `KeepInfo.java` and `KeepInfoCollection.java`; the
build script requires the exact source-classpath control JAR hash `57dc8400…`. Candidate JAR SHA-256
was `7065bba12ffcf0d44dbf2124cb945ee673f40d92df921de0e3be320fefbaf8c4`; it remained in session
scratch and is reproducible with the checked-in build recipe.

One full-corpus run at 320-MiB `Xmx`, G1, four workers and the same custom JFR configuration
completed in 75.81 s with 548,852 KiB maximum RSS and 11,367.656 ms GC pause time. Relative to the
three-run control medians, that single sample is 15.1% slower, 5.3% lower RSS and 13.6% higher GC
pause time. All three DEX files and `mapping.txt` were byte-identical to the source-built baseline;
`verify-corpus-output.py` passed. This does not establish a stable speed or memory benefit.

The candidate allocation recording is preserved, but its comparison analysis was stopped by the
host RAM reserve before it reached that recording. A second candidate run attempt was terminated
without an outcome row; the zero-byte JFR, header-only results, and partial GC log are retained in
`/data/workspace/junie-r8-deep-memory-2026-12-24/keepinfo-lazy-candidate-r2-incomplete/`, with no
termination cause established. The focused official
`WhyAreYouKeepingTest` task did not execute because `:testbase:assembleDepsJar` could not resolve the
missing `jdwp-tests` third-party archive. The candidate is not accepted or proposed upstream; obtain
repeated successful measurements and run the relevant official tests before making a decision.