# Compiler modernization contribution proposal

**Status:** proposal only; no upstream pull request has been opened. Keep each component independently
reviewable and submit nothing until the owner approves the scope and the runtime redistribution gate
is resolved.

## Compatibility matrix

| Backend | Runtime and selection | Memory/cancellation boundary | Current evidence and limitations |
|---|---|---|---|
| ART inline | Existing R8 on Android ART; default in `ProguardHandler` | Runs in the app process under ART's heap; existing in-process behavior remains the default | Existing production path; no new Android validation in this session |
| ART worker | Android ART in an isolated worker process; explicit opt-in | Worker process can be cancelled/restarted independently; Android heap limits still apply | Existing experimental integration and device procedure in `DEVICE_TESTING.md`; no attached device or emulator was available here |
| HotSpot | Embedded OpenJDK 25 child; requires `hotspotRuntimeEnabled=true`, supported packaged ABI, and explicit project backend selection | `BuildMemoryBudgetManager` estimates system budget and the backend applies an `Xmx` ceiling; cancellation kills the child; cache remains separately opt-in | Host-only cache tests and R8 heap evidence; no physical/emulator production integration. Runtime packaging is not legally cleared |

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
   restore. The Android `ProjectBuilder` integration and repeated-build timing remain unexecuted;
   do not enable by default without them.
6. **R8 internal optimization (only if accepted):** develop as a separate patch against official R8
   `9.4.26` source commit `bf6e13e25526b25c119a16066d5ea88c53347cfb`. Require source-level, phase-matched
   allocation/retained-memory evidence, official R8 tests, repeated minimum-heap or peak-memory
   improvement, and DEX/mapping semantic verification. No candidate is accepted or proposed yet.

## Reproducible demonstrations and measured results

- Fresh host cache suite: `:app:testDebugUnitTest --tests mod.pranav.build.HotSpotResultCacheTest`;
  JUnit XML reports 10 tests, zero skips/failures/errors. The separate-JVM test took 1.294 seconds
  and required overlapping reader/writer activity plus exact DEX/mapping content verification.
- Host multidex threshold: official R8 `9.4.26` JAR hash
  `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`, OpenJDK `25.0.5.1`, G1,
  four workers, 67,660 classes, 320-MiB `Xmx`: three of three successful runs, each functionally
  verified. The three DEX files total 8,812,967 bytes and DEX/mapping hashes match across runs.
  CSV and artifact checksums are in `results/r8-9.4.26-openjdk-25/`.
- The 256-MiB failures and isolated 288-MiB successes remain as previously documented. Three
  successes at 320 MiB establish the lowest repeatedly/functionally verified point from this
  follow-up, not a proven stable minimum; three functionally verified 288-MiB runs are still needed
  before calling 320 MiB the reliable minimum.
- No cache speedup is claimed: the host process test validates publication/restoration, while actual
  cold/cache-hit ProjectBuilder timings require Android instrumentation. Existing CI is blocked by
  the owner-level Actions restriction; do not attempt activation or trigger-only pushes.
- Emulator, physical Samsung, Android OOM/cancellation recovery, and HotSpot APK execution are
  unexecuted. Use `HOTSPOT_DEVICE_VALIDATION.md` and label results by environment.

## Upstream review sequence

Keep the six components as separate commits/patches, each with tests and a short compatibility note.
Attach exact build inputs, source/JAR hashes, commands, raw benchmark summaries, and known limitations.
Do not fold rejected candidates into a new patch, combine GC/header tuning, publish runtime-bearing
APKs, or open a pull request until the owner approves scope and legal review is complete.