# R8 9.4.26 phase and retained-heap investigation — 2026-12-24

## Workload and measurement contract

- Source revision: `bf6e13e25526b25c119a16066d5ea88c53347cfb`; source-classpath control JAR SHA-256
  `57dc840023d1500ce02be0bf9fafe06fdd63ec62e895f7fcc76d5c9b2be0ed7a`; phase-instrumented JAR
  SHA-256 `ec2470cc37a64d56811bcf624ef0e1f8da21ab72fc9cef79d1deb8c74356b70f`.
- Runtime: OpenJDK `25.0.5.1`; `-Xmx320m`, G1, four R8 workers, same ordered 67,660-class input,
  Android 35 library, and rules. Aggregate input SHA-256 is
  `9b164bd916d537cba3c311510fca322531f55d04d2e23704ec139b1ceb9005d2`.
- Control and instrumented sets each have three successful runs with the same custom JFR
  configuration (`jdk.ObjectAllocationSample`, throttle `1000/s`); per-run results and metadata are
  in `paired-overhead/`. The profiler samples used heap and `/proc/self/status` RSS every 100 ms,
  records GC count/time deltas and classes at phase boundaries, and emits matching JFR phase events.
- Sampled peaks can miss sub-100-ms transients. GC/phase spans overlap (tree shaking contains the
  enqueuer; graph/method preparation contains graph-lens work), so phase durations must not be added
  together. The corpus has no resource-shrinking workload, and method counts were not collected.

## Instrumentation overhead

| Metric | Control median (3) | Instrumented median (3) | Difference |
|---|---:|---:|---:|
| Wall time | 65.86 s | 66.58 s | +1.1% |
| Maximum RSS | 579,712 KiB | 589,528 KiB | +1.7% |
| GC pause time | 10,006.988 ms | 10,549.268 ms | +5.4% |
| GC pause count | 720 | 719 | -0.1% |

Both groups emitted three DEX files totaling `8,813,035` bytes. DEX and mapping outputs were
byte-identical between the instrumented run and its source-classpath control. These figures bound
the observer's overhead for this one host workload; they are not Android measurements.

## Phase results

Medians across the three instrumented repetitions; memory maxima are sampled, not instantaneous
hardware peaks.

| Phase | Wall time | Peak used heap | Peak RSS |
|---|---:|---:|---:|
| Application read | 2.103 s | 251.1 MiB | 424.1 MiB |
| Class synthesis/desugaring | 0.003 s | 257.2 MiB | 437.9 MiB |
| Root-set build | 0.922 s | 293.1 MiB | 456.6 MiB |
| Initial enqueuer | 10.213 s | 316.5 MiB | 504.6 MiB |
| Initial tree shaking | 12.522 s | 316.5 MiB | 506.8 MiB |
| IR optimization | 10.359 s | 315.8 MiB | 537.2 MiB |
| Graph-lens flatten | 0.129 s | 297.2 MiB | 537.3 MiB |
| Graph/method preparation | 14.956 s | 317.2 MiB | 537.3 MiB |
| Post-optimization tree shaking | 3.038 s | 303.5 MiB | 540.7 MiB |
| Library desugaring | 0.001 s | 293.5 MiB | 540.7 MiB |
| DEX finalization | 1.456 s | 292.9 MiB | 553.7 MiB |
| DEX output write | 25.380 s | 314.3 MiB | 575.1 MiB |

DEX output writing is the longest measured phase and has the highest sampled phase RSS. Graph/method
preparation and IR optimization are the next large wall-time phases. The `320m` value is the Java
heap ceiling; the observed process RSS is substantially higher.

## Retained heap (Eclipse MAT)

MAT `Top Components` retained-set histograms show the system class loader as the dominant root
(97% at initial enqueuing and 95% after IR optimization). The retained set contains `6,434,357`
objects with `227,598,552` bytes total shallow size after initial enqueuing, and `4,710,524` objects
with `162,706,408` bytes after IR optimization. These are retained-set totals after live HPROF
capture; survival across a checkpoint is not evidence of a leak.

The two checkpoints were captured in separate successful runs with identical pinned source revision,
inputs, JDK, heap, GC, and worker settings, but different instrumented JAR SHA-256 values:
`9c51dc8b67b4bfef7644c34bc9ea3635d18177e59a3cfe361aac9956dc18e466` at initial enqueuing and
`b64caa2bce2586e684b19e0c4ba3c65370df9f919324032276368117c1c34678` after IR. The latter and the
paired-overhead JAR `ec2470…` have identical `R8.class` and profiler-class bytes; the former JAR is
not retained for this equivalence check. Treat differences between the two HPROF histograms as
stage-matched evidence, not a controlled same-binary object-release measurement.

| Class | Initial-enqueuer objects / shallow bytes | Post-IR objects / shallow bytes |
|---|---:|---:|
| `byte[]` | 658,082 / 33,775,040 | 431,788 / 19,703,304 |
| `java.util.HashMap$Node` | 477,036 / 15,265,152 | 477,126 / 15,268,032 |
| `KeepAnnotationCollectionInfo.Builder` | 330,023 / 7,920,552 | 330,023 / 7,920,552 |
| `IntermediateKeepAnnotationCollectionInfo` | 330,023 / 7,920,552 | 330,023 / 7,920,552 |
| `DexProgramClass` | 67,663 / 7,578,256 | 66,035 / 7,395,920 |
| `java.util.HashMap` | 132,367 / 6,353,616 | 132,368 / 6,353,664 |
| `java.util.HashSet` | 132,211 / 2,115,376 | 132,211 / 2,115,376 |

The MAT histograms and `KeepInfo.Joiner` allocation stacks make the per-joiner reason collections a
bounded candidate: the retained set contains about 8.08 MiB shallow in `HashSet` and `HashMap`
instances, while baseline JFR attributes some of these allocations to `KeepInfo.Joiner` and its
class/method subclasses. This is an upper-bound population, not proof that every map is an empty
reason set or reclaimable. A second investigation target is the 330,023 retained annotation builders
and matching intermediate values; their lifetime/ownership needs source-level tracing before any
change. The baseline `Object[]` share is 35.581% of sampled weight; notable allocation stacks were
`TaskCollection.removeCompletedFutures` (5.106%) and `IndexedItemTransaction.setupForTracing`
(4.332%). These stack rows come from the separate existing baseline JFR SHA-256
`7894ba8d89fa1b9eb6fa284ee13d8e44d9a57d19f78dc56702e613661892de07`, not the paired custom-JFC
overhead recordings. JFR weights are sampling estimates, not exact allocated bytes or retained heap.

The initial-enqueuer MAT archive is `mat-top-components-initial-enqueuer.zip`; the post-IR archive is
`mat-top-components-ir-optimization.zip`. The 287,337,851-byte post-IR HPROF is gzip-preserved at
`/data/workspace/junie-r8-deep-memory-2026-12-24/ir-optimization-live.hprof.gz` (compressed SHA-256
`cbbf2d4f568e1fb1aae11c806be22e42d5e49e1446ba70f718fefcc4f5d435dc`; original SHA-256
`a699e2db39f015e4ade7ec94d373020c2b471276edce27360e699fde9580bb64`). The initial-enqueuer raw
dump is no longer available, but its MAT report is retained. A separate post-write HPROF was
generated, but its MAT analysis did not complete; no dominator claim is based on that dump.

## Candidate: lazy `KeepInfo.Joiner` reason sets

The isolated candidate changes `KeepInfo.Joiner` to allocate its reason `HashSet` only on mutation
and gives internal read-only callers a non-materializing accessor. The exact-source transformer and
build recipe are `tools/r8-memory-lab/instrument-keepinfo-lazy-reasons.py` and
`build-keepinfo-lazy-reasons-candidate.sh`; they verify the pinned baseline JAR and source-file
hashes. The previously built candidate JAR SHA-256 is
`7065bba12ffcf0d44dbf2124cb945ee673f40d92df921de0e3be320fefbaf8c4`; a fresh build from the
checked-in recipe could not be completed under the current host RAM reserve. The candidate artifact
was present in session tmpfs and its hash matches the run metadata; it is not copied into Git or the
persistent workspace. The exact source-to-candidate file hashes are in `checksums.txt`.

One full-corpus run succeeded at the same heap, GC, worker count, input, and custom JFR settings:
`75.81 s`, `548,852 KiB` max RSS, and `11,367.656 ms` GC pause time. Relative to the three-run
control medians, that single sample is 15.1% slower, 5.3% lower RSS, and 13.6% higher GC pause time;
it is insufficient to establish a benefit or regression. All three DEX files and `mapping.txt`
match the source-classpath baseline byte-for-byte, and `verify-corpus-output.py` passed. The candidate
run, metadata, logs, mapping, DEX, and JFR are preserved under
`/data/workspace/junie-r8-deep-memory-2026-12-24/keepinfo-lazy-candidate-r1/`.

The candidate is **not accepted**. A second attempt was terminated before producing an outcome row;
its empty result file, zero-byte JFR, and partial GC log are retained at
`/data/workspace/junie-r8-deep-memory-2026-12-24/keepinfo-lazy-candidate-r2-incomplete/`, but its
termination cause is not established and it is not counted as a run. The JFR candidate-vs-control
allocation analysis was stopped by the `tcr` host-memory reserve before it reached the candidate
recording. The targeted R8
`WhyAreYouKeepingTest` task did not execute: `:testbase:assembleDepsJar` stopped on the missing
`jdwp-tests` third-party archive after the available Jasmin artifact was restored. No official R8
tests or repeated successful candidate runs are claimed. Do not propose this patch upstream until safe repeated
measurements, allocation analysis, and relevant official tests pass.

## Executable profiling recipe

`R8PhaseProfiler.java` is an isolated source-build helper. It samples heap/RSS, records phase
timings/counts/GC deltas in CSV and JFR, and can request one live (`dumpHeap(..., true)`) HPROF at a named
phase. The helper compiled standalone with pinned JDK 11, and `JfrAllocationStackReport.java`
compiled with JDK 25; the optional non-fatal HPROF-error path was not exercised. Build the integrated
instrumented overlay from the pinned source-classpath JAR with:

```sh
R8_BUILD_JAVA_HOME="$R8_SOURCE_DIR/third_party/openjdk/jdk-11/linux" TMPDIR=/dev/shm \
  bash tools/r8-memory-lab/build-phase-profile-overlay.sh \
  "$R8_SOURCE_DIR" "$BASELINE_CLASSPATH_JAR" /dev/shm/r8-phase-profile.jar
```

Then pass `JFR_SETTINGS=tools/r8-memory-lab/r8-phase-profile.jfc` and
`R8_JVM_OPTIONS="-Dr8.phase.profile=true -Dr8.phase.profile.dir=/fresh/profile-dir"` to `run.sh`.
For a selected live dump, add `-Dr8.phase.dump.phase=ir-optimization` and a new
`-Dr8.phase.dump.path=/fresh/heap.hprof`, with `MAX_OUTPUT_FILE_KIB=1048576`. The default output cap
is unchanged. The source transformer passed its 16 pinned-source anchor checks, but this session's
attempt to compile a fresh integrated overlay was terminated by the host RAM reserve; the successfully
executed profile JAR and measurements above remain from the separately built `ec2470…` artifact.