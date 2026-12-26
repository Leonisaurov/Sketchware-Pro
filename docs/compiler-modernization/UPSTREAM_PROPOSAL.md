# Compiler modernization contribution proposal

**Status:** proposal only; no upstream pull request has been opened. Keep each component independently
reviewable and submit nothing until the owner approves the scope and the runtime redistribution gate
is resolved.

## Compatibility matrix

| Backend | Runtime and selection | Memory/cancellation boundary | Current evidence and limitations |
|---|---|---|---|
| ART inline | Existing R8 on Android ART; default in `ProguardHandler` | Runs in the app process under ART's heap; existing in-process behavior remains the default | Exercised on the same tiny generated ProjectBuilder fixture as HotSpot in the API 35 x86_64 CI run below; no physical-device or large-project evidence |
| ART worker | Android ART in an isolated worker process; explicit opt-in | Worker process can be cancelled/restarted independently; Android heap limits still apply | API 35 x86_64 worker instrumentation passed in the same CI run; no Samsung ARM64 or editor-recovery evidence |
| HotSpot | Embedded OpenJDK 25 child; requires `hotspotRuntimeEnabled=true`, supported packaged ABI, and explicit project backend selection | `BuildMemoryBudgetManager` estimates system budget and the backend applies an `Xmx` ceiling; cancellation kills the child; cache remains separately opt-in | One API 35 x86_64 synthetic ProjectBuilder run installed/launched ART and HotSpot APKs, but predates the cache implementation. No physical-device/large-project validation. Runtime packaging is not legally cleared |

The budget reserves system memory and estimates editor memory outside its ART heap, then caps the
recommended compiler heap by the configured HotSpot limit and 32-bit address-space limit. The
backend applies the heap ceiling and clamps the R8 executor capacity or HotSpot `--thread-count`
setting to the memory recommendation without exceeding the project's configured count. ART and
HotSpot report requested/configured worker settings; R8 task-lifecycle callbacks separately observe
active executor concurrency, while HotSpot child concurrency remains unavailable. The HotSpot cache
key and subprocess arguments use the same configured count. Missing/corrupt runtime failures are
fail-closed but are not all treated as resource failures for automatic D8 fallback.
Exercise editor recovery on device before proposing any backend-default change. ART remains the
production default; no GC, compact-header, or configured worker default is changed.

The installer verifies the bundled runtime archive before extraction and later accepts an extracted
runtime when its launcher and SHA marker exist; it does not rehash every extracted file on each
launch. Thus in-place corruption can pass the marker check and fail at launch. Java heap messages are
classified as OOM, while exit 137 is treated as service death rather than proven OOM. Output DEX and
mapping files are staged with lock/rollback recovery, but physical editor-survival behavior is not
validated here.

## Morphe source comparison

Identity was checked against the public sources at fixed revisions:

- [`MorpheApp/morphe-manager`](https://github.com/MorpheApp/morphe-manager/tree/ad23db98208b8bd650a051ed70295890b5d660eb), commit `ad23db98208b8bd650a051ed70295890b5d660eb`.
- [`MorpheApp/morphe-jvm`](https://github.com/MorpheApp/morphe-jvm/tree/eea3d096264aa21048329248e1ba45b771da3ec4), commit `eea3d096264aa21048329248e1ba45b771da3ec4`, release `jdk-25.0.5.1-3`.

Morphe Manager patches existing Android APKs; it is not an Android Java-source-to-DEX build system.
Its `EmbeddedJvm` starts the Java-based patcher in a process separate from ART, while `morphe-jvm`
packages a Termux-built OpenJDK with Morphe-specific changes. This is relevant evidence for runtime
isolation and packaging, but its patch workload, inputs, outputs, and memory profile are not
equivalent to Sketchware's Java compilation, R8, DEX publication, and APK assembly pipeline.

Compatible architectural lessons are a separately killable JVM process, pinned ABI-specific runtime
inputs, explicit runtime availability/failure handling, and preserving provenance/notices. Sketchware
already has its own HotSpot process runner and installer; no Morphe source has been copied. The
manager repository is GPL-3.0, while the OpenJDK base uses GPL-2.0 with the Classpath Exception and
the applied Termux/Morphe patches still require per-file provenance and license review. No code
transfer should be considered without a separate compatibility and licensing review.

| Aspect | Morphe evidence | Sketchware relevance |
|---|---|---|
| Runtime/execution | The patcher runs in the `:patcher` service process; its default embedded OpenJDK is a child process. ART is an alternate VM. | Sketchware's production default remains ART; its optional HotSpot compiler is already a child process. Keep backend policy unchanged until matched device evidence exists. |
| Workload | Morphe patches an existing APK; it does not compile Sketchware Java sources or run this project's R8/D8 pipeline. | No direct performance or memory comparison is valid; compare only process and packaging patterns. |
| Memory/failure | The `patcher-core` README describes a configurable heap budget based on device memory, a 512-MiB starting heap, child termination on cancellation, and ART fallback when the JVM cannot start. A public issue records exit 137 during memory pressure. | These are architectural observations, not proof that the same budget fits Sketchware. Preserve failure categories and existing DEX/mapping transactionally; distinguish startup failure from an OS-killed compiler. |
| Dependencies/storage | Runtime archives are ABI-specific and checksum-pinned; packaging keeps required JDK modules, native libraries, source/recipe archives, and notices. | Reuse the provenance/checksum discipline, not the runtime or patches. Sketchware's staged DEX publication and app-cache lifecycle remain separate. |
| Cache | The checked Morphe README/build configuration documents runtime packaging and patch execution, not a comparable Java-to-DEX/R8 result cache. | No cache equivalence or speedup can be inferred; validate Sketchware's production cache against its own invalidation matrix. |

The upstream references are [`patcher-core`](https://github.com/MorpheApp/morphe-manager/tree/ad23db98208b8bd650a051ed70295890b5d660eb/patcher-core),
[`morphe-jvm`](https://github.com/MorpheApp/morphe-jvm/tree/eea3d096264aa21048329248e1ba45b771da3ec4),
and the [reported memory-pressure failure](https://github.com/MorpheApp/morphe-manager/issues/1169).

## Independently reviewable components

1. **Compiler diagnostics:** retain phase/category, heap/PSS, PID, and cancellation/failure context
   without changing successful compilation behavior. Demonstrate category correctness for compiler
   errors, Java OOM, child death, cancellation, missing runtime, and malformed output.
2. **ART worker isolation:** review IPC, child lifecycle, cancellation, output ownership, and fallback
   independently of HotSpot. Demonstrate the existing device instrumentation and editor survival.
3. **Experimental HotSpot backend:** keep it gated by packaged runtime and explicit user selection.
   Demonstrate startup, runtime-missing/corruption failures, child cancellation/termination, DEX and
   mapping parity, APK execution, and consecutive builds on physical ARM64.
4. **Memory budgeting:** review the calculation and telemetry separately. Demonstrate that `Xmx`
   respects available memory/address-space/configuration and measure the effect of worker selection
   on real devices before applying recommended workers.
5. **Result caching:** keep a separate opt-in change. Current host evidence covers 10 unit tests,
   including concurrent separate-process reader/writer publication and byte-identical DEX/mapping
   restore. The existing emulator ProjectBuilder run predates the cache implementation; current-code
   Android cache integration and repeated-build timing remain unexecuted. Do not enable by default
   without them.
6. **R8 internal optimization (only if accepted):** develop as a separate patch against official R8
   `9.4.26` source commit `bf6e13e25526b25c119a16066d5ea88c53347cfb`. Require source-level, phase-matched
   allocation/retained-memory evidence, official R8 tests, repeated minimum-heap or peak-memory
   improvement, and DEX/mapping semantic verification. The lazy per-class identity-set candidate
   evaluated on 2026-12-24 was rejected for slower compilation and higher RSS. The separate
   `KeepInfo.Joiner` lazy-reason-set trial has only one successful sample, byte-identical output, and
   no completed official tests; it is exploratory, not accepted or proposed upstream.

## Reproducible demonstrations and measured results

The production-oriented comparison table is intentionally unpopulated until actual matched
Sketchware projects have been measured. A dash means **unmeasured**, not zero or “no regression”; the
API 35 generated fixture and host-only R8 corpus do not fill these production cells.

| Metric | Original baseline | Modernized ART | Experimental HotSpot | Optimized candidate |
|---|---|---|---|---|
| Cold build time | — | — | — | — |
| Repeated build time | — | — | — | — |
| Peak heap | — | — | — | — |
| Peak total memory | — | — | — | — |
| Maximum successful workload | — | — | — | — |
| OOM behavior | — | — | — | — |
| Output correctness | — | — | — | — |

- Fresh host cache suite: `:app:testDebugUnitTest --tests mod.pranav.build.HotSpotResultCacheTest`;
  JUnit XML reports 10 tests, zero skips/failures/errors. The separate-JVM test took 1.294 seconds
  and required overlapping reader/writer activity plus exact DEX/mapping content verification.
- Fresh cache-test rerun on 2026-12-24 used Gradle `9.8.2`; the test task was forced to execute and
  JUnit XML reported 10 tests, zero failures/errors/skips, in 4.108 seconds. This is host unit-test
  evidence only; Android ProjectBuilder integration and repeated-build timing remain unexecuted.
- Android emulator: GitHub Actions run `51119302523`, commit
  `90cb331fbbcbcb3248daec1eeb036ca5d8ad3178`, API 35 `google_apis` x86_64. The ProjectBuilder fixture
  produced equal 65-class ART/HotSpot DEX sets and nonempty mappings; both generated APKs installed
  and launched to `HOTSPOT_PROJECT_APK_OK`. The job reported `OK (7 tests)` and retained
  `compiler-modernization-hotspot-project-builder-logs-90cb331...` (artifact ID `17574100750`). This
  commit predates the result cache, so it supplies no cache correctness or performance evidence;
  `hotspotHeapBytes` in its log is a heap cap, not measured memory usage.
- Host multidex threshold: official R8 `9.4.26` JAR hash
  `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`, OpenJDK `25.0.5.1`, G1,
  four workers, 67,660 classes, 320-MiB `Xmx`: three of three successful runs, each functionally
  verified. The three DEX files total 8,812,967 bytes and DEX/mapping hashes match across runs.
  CSV and artifact checksums are in `results/r8-9.4.26-openjdk-25/`.
- The 256-MiB failures and isolated 288-MiB successes remain as previously documented. Three
  successes at 320 MiB establish the lowest repeatedly/functionally verified point from this
  follow-up, not a proven stable minimum; three functionally verified 288-MiB runs are still needed
  before calling 320 MiB the reliable minimum.
- Pinned R8 source phase profiling on the 67,660-class host corpus measured a 65.86-s control median
  versus 66.58 s with phase probes (+1.1%), and 579,712 versus 589,528 KiB median maximum RSS
  (+1.7%). MAT retained-set histograms and phase maxima are documented in
  `results/r8-9.4.26-openjdk-25/phase-memory-2026-12-24/REPORT.md`; the results are host-only and do
  not establish Android memory behavior. A candidate lazy-reason-set run lowered observed RSS by
  5.3% but took 15.1% longer than the control median in one sample; no stable candidate benefit is
  claimed.
- No cache speedup is claimed: the prior emulator run predates the cache code, while current host
  process tests validate publication/restoration only. The Android instrumentation now compares
  ART and HotSpot with a shared dependency classpath and measures production-cache cold/hit, source,
  dependency, rules, compiler-configuration invalidation, and cache-directory size; its current
  fixture remains synthetic and the updated gate has not yet run remotely.
- No current-commit Android workflow run is claimed. The feature-branch workflow is absent from
  default branch `main`, so manual dispatch is unavailable; the push-path-eligible `8943488` still
  produced no observed run despite the API reporting Actions enabled. The push-side restriction remains
  unresolved and no repository settings were changed.
- One synthetic x86_64 API 35 emulator run did install and launch generated ART/HotSpot APKs. Physical
  Samsung ARM64, large real-project ART OOM, editor recovery/cancellation, and representative
  real-project behavior remain unexecuted. Use `HOTSPOT_DEVICE_VALIDATION.md` and label results by
  environment.

## Upstream review sequence

Keep the six components as separate commits/patches, each with tests and a short compatibility note.
Attach exact build inputs, source/JAR hashes, commands, raw benchmark summaries, and known limitations.
Do not fold rejected candidates into a new patch, combine GC/header tuning, publish runtime-bearing
APKs, or open a pull request until the owner approves scope and legal review is complete.