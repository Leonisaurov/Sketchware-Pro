# Compiler build observability and frozen-project validation

## Build records

Each build attempts to write a version-1 JSON record to the app-private
`files/compiler-observability/<build-uuid>.json` directory. A failed telemetry
write is swallowed and does not change compilation or transaction outcomes.
The record contains no signing credentials, absolute paths, project IDs, or
source contents. The machine-readable contract is
`tools/compiler-validation/build-observability.schema.json`.

## Measurement semantics

Durations use `System.nanoTime()` (monotonic elapsed time), never the wall clock.
`phaseTimings.*Nanos` adds each occurrence of that named phase; it is not a
partition of `totalBuildDurationNanos`. Phase scopes can be nested or overlap.
The build total starts when `BuildObservability` is constructed, before artifact
transaction acquisition, and stops after the final `build_end` memory sample.
It therefore includes setup, lock wait, compilation, validation, publication,
and prior telemetry writes, but excludes the final JSON serialization/write.
Do not add nested phases to the total or compare a child invocation duration as
if it were the whole build.

| Record fields | Exact measurement and process | Boundary / units | Availability and caveats |
| --- | --- | --- | --- |
| `backend`, `projectClassification` | Backend selected by the build path; classification explicitly supplied by the caller, otherwise `unclassified`. | One value per build; strings. | Backend may be inferred from the first observed compiler invocation only if no backend was set. `unclassified` is not a project-size estimate. |
| `toolchainVersions` | App version, Android API level, parent Java/VM runtime strings, bundled R8/D8 version label, and HotSpot runtime release when an invocation supplies it. | One string per tool; API level is serialized as a string. | A missing tool entry means it was not observed/set, not that its version is zero or identical to another run. |
| `buildResult` | Final `ProjectBuilder` outcome and failure category. | Final lifecycle state: `running`, `success`, `failed`, or `cancelled`. | Failed/cancelled records are retained; they are not successful performance samples. A telemetry write failure does not alter the build result. |
| `phaseTimings.*Nanos` | Caller-timed preparation, dependency resolution, resources, Java, DEX staging/merge, packaging, validation, publication, and inventory intervals. D8/R8 compiler invocations are also nested in their containing phases. | Each interval starts after its start-boundary sample and stops before its end-boundary sample; nanoseconds. Repeated same-name intervals are summed. | Nested phase totals overlap. AAB module/archive preparation and bundle-tool phases are separate. |
| `phaseTimings.compilerInvocations[]` | One entry per observed D8/R8/HotSpot attempt. D8 times only `D8.run`; R8 times `R8.run` after the start-observer callback; HotSpot times `HotSpotProcessRunner.run` from launch through wait/output collection. | `durationNanos` is monotonic. `childElapsedMillis` is derived from the same HotSpot elapsed nanoseconds and floored to whole milliseconds. | The three scopes differ: HotSpot includes process startup/exit and log collection; D8/R8 are in-process compiler calls. `programInputCount` is input files, not class count. Output DEX count/bytes describe observed staged outputs, not proof of publication. |
| `childExitCode`, `retryCount`, `failureCategory` | HotSpot launcher result and each attempt's outcome. Retry ordinal is `0` for the first attempt, `1` for the first retry; top-level `retryInformation.retryCount` is the maximum observed retry ordinal. | Exit code integer or null; retry count integer. | Launch/interruption paths may have null exit status. A failed attempt can have partial staged DEX outputs. Only the transaction's published-artifact records identify committed outputs. |
| `memory.parentProcess.rssBytes` | Parent app process `VmRSS` read from `/proc/self/status`, converted from KiB to bytes. | Instantaneous OS RSS snapshot at build/compiler/phase boundaries. | Null if `/proc` is unavailable or unreadable. It is the app process, not HotSpot's child. |
| `memory.parentProcess.pssKb` | Parent app process `Debug.getPss()`. | Instantaneous PSS in KiB. | Android OS proportional-set-size attribution; not interchangeable with RSS or Java heap. Null if the Android API is unavailable/fails. |
| `memory.parentProcess.heapUsedBytes`, `heapMaxBytes` | `Runtime.totalMemory() - Runtime.freeMemory()` and `Runtime.maxMemory()` in the parent ART/JVM. | Instantaneous managed-heap bytes at each boundary. | Not OS RSS/PSS and not child-JVM heap. `maxObservedBoundary*` is a high-water mark over samples only. |
| `memory.budgetDecisions[]` | Exact `BuildMemoryBudgetPolicy.Budget` snapshots at the `ProjectBuilder` pre-JAR ART admission gate and the `R8Compiler` backend gate. | One entry per observed policy decision, including current heap occupancy/headroom, physical memory inputs/reserve, runtime caps, worker recommendation, and `mayStartCompilation`. | ART's recommended incremental heap is bounded by both physical budget and `Runtime.maxMemory() - currentHeapUsed`; HotSpot retains its configured child-heap model. Both ART decisions run in the app process at different phases; later measurements can differ. These estimates are not reservations and do not measure other concurrent builds or cgroup usage. |
| `memory.periodicSampling` | A single shared, build-scoped sampler takes parent-process samples at a nominal one-second cadence while a project artifact transaction is active. It keeps only scalar maxima and timestamps, not an unbounded sample list. | `maxSampledRssBytes`, `maxSampledPssKb`, `maxSampledHeapUsedBytes`, and `maxSampledNativeHeapAllocatedBytes`; sample count and elapsed bounds are included. | Slow samples may stretch the cadence. These are periodic sampled maxima, not continuous peaks; brief spikes between samples can be missed. Native heap is allocated native heap, not all native RSS. `samplingComplete` confirms the sampler was stopped at build finalization. |
| `memory.gc` and sample `gcCount`/`gcTimeMs` | Android ART `Debug.getRuntimeStats()` GC count and time counters; top-level deltas subtract the first available sample from the latest available sample. | Count and milliseconds. | Null if those ART counters are unavailable. If the first sample lacks counters, the delta starts at the first later sample that exposes them. |
| `memory.childCompilerProcess.*` | Reserved child-process slots; no child RSS/PSS/heap source is sampled by this sampler. | All memory fields remain null. | The launcher PID/exit result does not imply child memory. The configured `-Xmx` value is reported separately as configuration, never as observed heap. |
| `workers.requested`, `configuredWorkers`, `configurationForCompiler` | Requested count and backend-specific setting. R8 `configuredWorkers` is the fixed executor capacity; HotSpot `configuredWorkers` is the value passed as R8 `--thread-count`. The compiler that supplied the top-level setting is named in `configurationForCompiler`. | Worker counts; one last attributed configuration per compiler record. | These are settings/capacities, not actual concurrency. Per-invocation `effectiveWorkers` and top-level `effectiveConfiguration` remain null because no backend directly exposes an effective running-worker count. D8's internal setting is unavailable. |
| `workers.observedMaximumConcurrentWorkers`, `observedForCompiler` | R8 executor's observed maximum simultaneously active tasks, measured by task lifecycle callbacks; the attribution records which compiler invocation supplied the high-water mark. | Concurrent task count, not CPU utilization. | D8 and the HotSpot child expose no reliable observed-concurrency hook, so these remain null. Do not substitute thread count or command arguments. |
| `dependencyStatistics.*` | Input-file count, class count when enumerable, and library/dependency-file count from the most recent non-DEX-merge compiler invocation. `measuredForCompiler` identifies that invocation. `uniqueDependencyPathCount` and `duplicateDependencyPathCount` count absolute, lexically normalized library paths; `dependencyPathInspectionNanos` measures that path-only scan. | Counts and nanoseconds. | This object is not a build-wide sum; unavailable class/dependency counts stay null. Path normalization does not resolve symlinks or detect byte-identical files at distinct paths. |
| `cacheStatistics` | Cache lookup hits/misses/reuse, known invalidations, unknown lookup/invalidation outcomes, preparation/lookup durations, confirmed-miss child invocation time, and separately supplied unreused-input processing time. | Counts and nanoseconds. | An unattempted/disabled cache remains null. A null lookup outcome increments `unknownLookupOutcomes`; only classified lookups contribute to `hits`/`misses`, and those fields remain null until a known outcome is observed. `cacheMissCompilerInvocationNanos` includes retries only when the lookup was a confirmed miss; it is compiler/process elapsed time, not input-processing time. Age/capacity pruning is not a key invalidation. |
| `dexInventory` | DEX file names, byte sizes, and per-file SHA-256 values in the committed project DEX directory; its top-level SHA-256 is the transaction's directory digest. | File count, DEX-only total bytes, digest strings. | The directory digest includes each tracked file's relative path, length, and contents; it is not a digest of DEX bytes alone. Earlier V1 records may omit per-file SHA-256 values. |
| `apkAabInventory`, `publishedArtifactHashes` | SHA-256/size of actual committed APK/AAB/mapping/DEX-set outputs. Packaged DEX entries include names, uncompressed sizes, and SHA-256 of their uncompressed bytes. A digest matching an unconsumed DEX in the active artifact transaction is labeled `project_build_transaction`, regardless of whether R8 or D8 produced it; otherwise it is `not_in_project_build_transaction`. | Raw artifact bytes for file hashes; DEX sizes in bytes. | Backend and compiler invocation records identify R8 versus D8; transaction provenance alone does not. DEX bytecode is not parsed. Paths are omitted. The validator independently hashes published outputs and requires agreement with `publishedArtifactHashes`. Earlier V1 records may use legacy `r8_transaction` labels or omit per-entry hashes/provenance. |
| `transactionTimings` | Transaction code's monotonic intervals: lock acquisition (includes wait), wait time, recovery, previous-output snapshot, journal operations, manifest preparation, commit, and staged artifact move; reader wait is recorded only for reader operations. | Nanoseconds; repeated events sum. | `lockWaitNanos` is measured zero when the lock is acquired without waiting. Lock wait is nested within lock acquisition; snapshot/journal/manifest/publication are nested within larger transaction/build intervals. A reader metric that was never attempted remains null. |
| `instrumentationOutputWriteFailures` | Failed best-effort JSON writes. | Count. | A failed final write may leave no usable record; the harness rejects missing/invalid telemetry rather than treating it as success. |

### D8 fallback is a distinct product outcome

`backend: "d8_fallback"` identifies an R8 shrinker/resource failure followed by
ordinary D8 class compilation; it is not equivalent to a successful R8 build.
D8 does not apply the requested R8 shrinking, obfuscation, or optimization
passes, so APK size, names, optimization, and mapping availability may differ.
The fallback path also includes prebuilt local-library DEX as needed and removes
the failed shrinker's mapping output. Packaged DEX matched to the active build
transaction is labeled `project_build_transaction`; the backend and compiler
invocation counts identify which compiler actually ran. A successful D8 return
alone is insufficient evidence: validate DEX contents, transaction publication,
APK signature/install, and application launch.

R8 has additional Sketchware-side preparation intervals: `r8RequestPreparationNanos`
covers ProGuard rule/library setup through `CompilationRequest` creation, while the
nested `r8ClasspathPreparationNanos` measures `getProguardClasspath()` and splitting
the resulting paths. `inputPreparationNanos` measures project-JAR generation;
`r8MemoryBudgetPreparationNanos`, `r8StagingPreparationNanos`, and
`r8CommandConstructionNanos` are recorded by `R8Compiler`; `r8DexPublicationNanos`
measures staged DEX publication after `R8.run`. The V1 compiler invocation duration
continues to measure only `R8.run` (including R8's own input reading and DEX writing);
the later ProjectBuilder artifact-publication phase is distinct. The R8 9.4.26
`com.android.tools.r8.printtimes` report is emitted to captured instrumentation logs
only when the dedicated Billing diagnostic argument is enabled; it is not inferred
from total elapsed time or folded into V1 phase records. The request/classpath scopes
overlap by design and must not be summed. The API 35 Billing profile in workflow
run `51996099017` confirmed that this R8 9.4.26 report contains only the aggregate
compiler duration; it does not expose internal phase breakdowns.

### Missing measurements retained as null

| Measurement | Investigation result |
| --- | --- |
| D8 observed worker concurrency | D8's in-process API here exposes no task-lifecycle signal; thread configuration or thread count would not prove simultaneous work. No polling/thread sampling was added. |
| HotSpot observed worker concurrency | `--thread-count` is now serialized only as `configuredWorkers`; it is not runtime utilization. The child has no low-overhead task observer. |
| Effective Compact Object Headers activation | `compactHeadersConfigured` records selection of the JDK-25 runtime flag/argument. `compactHeadersActuallyActive` stays null because the child VM's effective flag is not queried authoritatively. |
| Child JVM memory | The Android parent can read its own `/proc/self/status` and ART/JVM heap only. The child process does not export a trusted memory sample; parent memory is never attributed to it. |
| Cgroup and child-process peaks | The current build-scoped sampler observes the parent process only. Cgroup counters and HotSpot child JVM RSS/PSS/heap remain unavailable, and ART and HotSpot child heaps cannot yet be compared from these records. |
| Continuous memory peaks | Periodic samples are one second apart and can miss shorter peaks. `maxSampled*` is a sampled maximum, not a platform high-water mark or continuous peak; `maxObservedBoundary*` remains a separate boundary-only maximum. |

No device or Android runtime evidence is available in this VM. An Android SDK is installed at `/data/workspace/android-sdk` (API 35/37), but `ANDROID_HOME`, `ANDROID_SDK_ROOT`, and project `local.properties` are unset. The focused Gradle test task was not attempted: available memory was about 1.8 GiB, leaving under 0.8 GiB above the documented 1 GiB `tcr` reserve for an Android app compile. No Android PSS/ART claim is made.

### Existing desktop profiler overhead (not this build-record instrumentation)

The pre-existing [R8 phase-memory report](results/r8-9.4.26-openjdk-25/phase-memory-2026-12-24/REPORT.md)
contains a separate matched desktop study: three successful source-classpath
control runs and three successful phase/JFR-instrumented runs, all using the
same ordered synthetic 67,660-class input, JDK 25.0.5.1, `-Xmx320m`, G1, four
R8 workers, Android 35 library, and rules. Control/instrumented medians were:

| Metric | Control median (3) | R8-profiler median (3) | Difference |
| --- | ---: | ---: | ---: |
| Wall time | 65.86 s | 66.58 s | +1.1% |
| Sampled maximum RSS | 579,712 KiB | 589,528 KiB | +1.7% |
| GC pause time | 10,006.988 ms | 10,549.268 ms | +5.4% |
| GC pause count | 720 | 719 | -0.1% |

The profiled and source-classpath outputs had three DEX files totaling
8,813,035 bytes and byte-identical DEX/mapping artifacts. This bounds overhead
for that **desktop R8 source profiler/JFR setup only**; it does not measure
`BuildObservability`, Android callbacks, or an ART build, and the synthetic
workload is not used to select the next compiler bottleneck.

## Frozen-project harness

`tools/compiler-validation/validate_snapshot.py` accepts a caller-supplied
snapshot and manifest. It never creates or labels a real Sketchware project and
does not execute project code itself. A caller wrapper may import a `.swb` into
a disposable working project; the registered frozen input stays read-only.
Supported classifications are `small`, `medium`, `large`, and `synthetic`;
synthetic fixture results remain explicitly synthetic.

Manifest schema: `tools/compiler-validation/project-snapshot-manifest.schema.json`.
The manifest lists relative input paths and their expected SHA-256 values, plus
artifact roles/paths expected in the run output. Symlinks, traversal paths,
missing inputs, and hash mismatches are rejected. The runner fingerprints the
entire input tree before and after the build, refuses a result directory inside
the snapshot, and records the relevant manifest input hashes. If the build
modifies the snapshot, the result is a failure. `.swb` is just a frozen input
file to this generic harness; its importer/version compatibility belongs to the
authorized build wrapper and is not inferred by the validator.

Example manifest shape (replace the digest with the actual input digest):

```json
{
  "schemaVersion": 1,
  "projectClassification": "small",
  "inputs": [
    {"path": "project.json", "sha256": "0000000000000000000000000000000000000000000000000000000000000000"}
  ],
  "artifacts": [
    {"role": "apk", "path": "artifacts/app.apk"},
    {"role": "dex_set", "path": "artifacts/dex"}
  ]
}
```

Example invocation for an authorized build wrapper that runs Sketchware's
existing build procedure and copies its app-private JSON record to
`$SKETCHWARE_BUILD_RESULT_DIR/instrumentation.json`:

```sh
python3 tools/compiler-validation/validate_snapshot.py \
  --manifest /private/snapshots/project.manifest.json \
  --snapshot /private/snapshots/project \
  --result-dir /private/results/project-baseline \
  --run-role baseline \
  --comparison-group project-2026-01 \
  -- /private/wrappers/build-sketchware-project
```

Run the candidate with the same snapshot and manifest, the same comparison
group, `--run-role candidate`, a separate result directory, and the candidate
build wrapper. The command is passed as an argument vector (not through a
shell). Its output directory is exposed through environment variables; command
text and absolute paths are not copied into the JSON result.

A run is successful only when the command exits zero, the input tree remains
unchanged, required instrumentation fields are valid and report `success`, and
every expected artifact is present and integrity-checked, with no extra
instrumentation-reported artifacts left unverified. APK/AAB files must
have valid ZIP CRCs and the expected structural entries; actual output SHA-256
and size must match the instrumentation record's published-artifact entry. DEX
sets use the transaction's relative-path/length/content directory digest.
Missing, corrupt, incomplete, failed, or cancelled builds cannot become
successful runs. The result schema is
`tools/compiler-validation/validation-result.schema.json`.

Each JSON result is a run record, not an automatic speedup calculation. A
baseline/candidate comparison is valid only when snapshot manifest and hashes,
import/migration path, toolchain versions/settings, backend, Android API/minSdk,
cache state, and build conditions are materially identical. Compare repeated,
paired runs with comparable warm-up/cache state; if an item differs or is
unknown, report the comparison as inconclusive rather than a performance
improvement. Desktop, synthetic, real-project, Android-device, and CI evidence
must remain separate.

`tools/compiler-validation/test_validate_snapshot.py` has 13 passing host tests
for manifest/hash rejection, identical and repeated synthetic input/artifact
fingerprints, compiler failure/cancellation, incomplete instrumentation,
snapshot mutation, corrupt/missing APK/AAB outputs, published-hash agreement,
and DEX-set digest compatibility. The APK/AAB fixtures are deterministic
archive-shaped ZIPs, not compiled applications. These tests establish harness
behavior only; they are not compiler or performance results.

`tools/compiler-validation/corpus-registry.json` records one public small
Sketchware backup as an external-only candidate with its pinned repository
revision, source hash, license, inventory, and caveats. Its binary is not
stored in this repository. It has not been restored on an Android device or
compiled here, and there is no medium/large real-project baseline or candidate
result yet. The registry documents the authorization and toolchain requirements
for accepting external snapshots without changing the validator.

The host-JVM `BuildObservabilityOverheadTest` ran in Android unit-test job
`52062702821`. Its five-warm-up/20-pair 4 MiB SHA-256 case measured 1.979 ms
baseline versus 3.253 ms instrumented (+64.43% on this tiny operation); the
artifact-transaction case measured 5.026 ms versus 6.130 ms (+20.81%). The
enabled phase medians were 1.979/1.967 ms, and the 7,326-byte record flush
median was 0.880 ms. These are host microbenchmarks, not end-to-end compiler
overhead; no instrumentation-neutrality claim is made.

The same test compared serialization allocation for a growing 1,024-child-sample
record: the 453,774-byte JSON snapshot allocated 2,588,752 bytes through the
legacy `String`+byte-array path versus 530,336 bytes for the streaming UTF-8
writer across three measured runs (2,058,416 fewer bytes; 79.5%); median flush
time was 8.995 ms and the parsed sample count was unchanged. This measures JVM
thread allocations and serialization cost, not parent PSS or aggregate compile
peak memory. The Billing CI run records actual parent/child samples separately.