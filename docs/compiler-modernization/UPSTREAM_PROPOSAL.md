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
backend applies the heap ceiling; `recommendedWorkers` is currently advisory and the requested worker
count is still passed to R8. Missing/corrupt runtime failures are fail-closed but are not all treated
as resource failures for automatic D8 fallback. Exercise editor recovery on device before proposing
any policy change. No global backend, GC, compact-header, or worker default is changed.

The installer verifies the bundled runtime archive before extraction and later accepts an extracted
runtime when its launcher and SHA marker exist; it does not rehash every extracted file on each
launch. Thus in-place corruption can pass the marker check and fail at launch. Java heap messages are
classified as OOM, while exit 137 is treated as service death rather than proven OOM. Output DEX and
mapping files are staged with lock/rollback recovery, but physical editor-survival behavior is not
validated here.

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
  process tests validate publication/restoration only. The workflow now requires an explicit cache
  success marker, but that gate has not yet run remotely.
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