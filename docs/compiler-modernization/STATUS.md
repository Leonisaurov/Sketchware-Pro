# Sketchware Pro compiler modernization — status

Research snapshot: 2026-12-21. This file is the hand-off record for the next implementation and
validation pass. Source comments, proposals, and this report are written in English for upstream
review.

## Upstream issue history

- [Issue #2197](https://github.com/Sketchware-Pro/Sketchware-Pro/issues/2197) reports
  `OutOfMemoryError` on Sketchware `7.0.0v`, R8 `8.11.18`, Iqoo Z9x / Android 16, with ART's
  reported 536,870,912-byte growth limit. The stack is in R8 tree-shaking and ends at
  `ConcurrentHashMap.computeIfAbsent`. The author confirmed “Problem solved after Updated to latest
  nightly build” on the same day, but did not identify a build/commit; this is not proof that the
  current `9.4.26` dependency or every project is fixed.
- [Issue #2158](https://github.com/Sketchware-Pro/Sketchware-Pro/issues/2158) (Sketchware `7.0.0`,
  Infinix Hot 30 / Android 13) proposed adding `largeHeap` and was closed after the maintainer
  suggested adding it through the XML command manager; no code fix was linked. The current base
  already has `android:largeHeap="true"` at `app/src/main/AndroidManifest.xml:26`. This does not
  establish that `largeHeap` removes ART's growth limit.
- Earlier reports [#1643](https://github.com/Sketchware-Pro/Sketchware-Pro/issues/1643) and
  [#1811](https://github.com/Sketchware-Pro/Sketchware-Pro/issues/1811) also reproduce the same
  512-MiB ART growth-limit OOM with R8 `8.7.18` and `8.9.35`, respectively. #1643 mentions a device
  with 12 GB physical RAM plus Samsung virtual RAM; #1811 reports a Galaxy M32 / Android 13 / 6 GB
  device and also a UI-thread OOM in `Drawable.setBackground` during the failure. They are
  historical evidence, not reproductions on the current checkout.
- [PR #2108](https://github.com/Sketchware-Pro/Sketchware-Pro/pull/2108), merged as
  `3e280ff8c0b87d520cf97b0a4f5df00cbaa8ec5e`, integrated R8 and reported a 130-library / 4-worker
  OOM on a 12-GB phone whose ART heap limit was still 512 MiB. Its early thread-cap claim was later
  re-evaluated in PR #2157.
- [PR #2157](https://github.com/Sketchware-Pro/Sketchware-Pro/pull/2157), merged as
  `c50ddd7831a1c9e63e96de7edb40f8eeca498029`, unified shrinker settings and added the explicit D8
  fallback/diagnostics. Its on-device comparison reported **2 workers: 29.5 s / 331 MB peak** vs
  **system-selected 8 workers: 24.1 s / 244 MB peak** on one 512-MB device. That is evidence
  against a universal “fewer threads means less memory” rule, but not a general policy benchmark.

## Repository and scope

- Upstream: [Sketchware-Pro/Sketchware-Pro](https://github.com/Sketchware-Pro/Sketchware-Pro).
- Authenticated fork remote: `origin` → `Leonisaurov/Sketchware-Pro`; `upstream` points to the
  official repository. Work is on the independent branch `feat/compiler-modernization`.
- Base commit: `5dd72b428c476d8407684a92be283d0e14034720` (2026-12-20). No main/default branch was
  changed. The feature branch contains the initial diagnostics and synthetic R8 lab.
- Current checkpoint at session start: `a2dcb69` (`docs: record passing R8 memory CI`); work remains
  on `feat/compiler-modernization`, with `origin` pointing to Leonisaurov's fork and `upstream` to
  Sketchware-Pro. No upstream PR has been opened.
- Current Gradle catalog pins `com.android.tools:r8:9.4.26`; the relevant issue report used R8
  `8.11.18`. The newest tagged release found is R8 `9.5.35` (source commit
  `f581d8714500a4ea958184bb76ed0841eb452e3e`); its official JAR SHA-256 is recorded in
  `baseline.csv`. Current upstream `main` is unversioned commit
  `91d1f92f6aa1026fbfaa61ebe6ef014bd2187f80` (`Version.LABEL = "main"`), not a released artifact.

## Findings in the current Sketchware pipeline

- `ProjectBuilder.runR8()` gathers generated program classes, selected Full Mode libraries, rule
  files, and the ProGuard classpath, then calls `R8Compiler.compile()` in the build process.
- `R8Compiler` builds `R8Command` with `OutputMode.DexIndexed` and invokes the app-pinned
  `R8.run()` on an executor. It now implements `CompilerBackend`, and the default control path still
  runs in the editor process.
- `ProguardHandler.getR8Threads()` defaults to all available processors; a project-level
  `r8_threads` value can lower this, but no current adaptive policy uses available memory or
  pressure. A comment claiming “few low priority threads” was inaccurate and is corrected.
- On `VirtualMachineError` (including OOM) or executor rejection, `ProguardHandler.start()` has an
  existing explicit compatibility path: it writes `shrinker_error.log`, marks `shrinkerSkipped`,
  shows a toast, then continues with D8. This is not silent, but the resulting APK does **not** get
  R8 shrinking/obfuscation. Preserve that distinction in any new build result/UI; do not describe
  D8 fallback as a successful R8 build.
- The current base manifest already uses `android:largeHeap="true"`; no duplicate manifest change
  was made.

The existing stage telemetry in `ProjectBuilder.logShrinkerTelemetry()` records process PSS split
into Dalvik/native/other, native heap allocation, and available/total system memory. The new
`BuildDiagnostics` reports worker heap used/max and PSS on completion or failure. These values are
snapshots, not peak memory; the application does not change R8's heap limit.

## M2 implementation status

- **M2.0 Android build:** debug app and Android-test APK now build without any Google Services JSON;
  Google Services/Crashlytics plugins are applied only when a real project file or the private
  `GOOGLE_SERVICES_JSON` secret is present. Release task graphs explicitly require real config, and
  generated secret files are removed at the end of the Gradle invocation. No fake Firebase data is
  used. NDK is not needed for the ART worker implementation.
- **M2.1 corpus:** the prior synthetic lab is preserved. The new instrumentation fixture compiles
  two JAR inputs (one program JAR and one library-stub JAR), includes an unused class, and checks a
  kept class. Real Sketchware, AndroidX, Firebase, multidex, reflection, and annotation fixtures
  remain unbuilt.
- **M2.2 ART worker:** `CompilerBackend`, request/result/diagnostic contracts, a private
  `:r8_compiler` service, Messenger progress/result IPC, cancellation, failure categories, and DEX
  path return are implemented. The original in-process backend remains the default; the per-project
  switch is opt-in and off by default. Both paths use the same `R8Compiler` and request options.
  Android compilation passed; service execution still awaits emulator/physical-device validation.
- **M2.3 HotSpot:** not implemented. Existing Morphe/OpenJDK source and license findings remain
  above; no GPLv3 manager/patcher code was copied, and no OpenJDK runtime is packaged.
- **M2.4 retained memory:** live and post-compilation HotSpot HPROF captures were produced for the
  pinned R8 workload. MAT analysis of the live capture identifies retained call-graph/wave data;
  the post-GC HPROF has not yet been indexed. An evidence-based pre-sizing candidate is recorded in
  R8 source review below; no internal R8 change has been made.
- **M2.5 benchmarks:** the existing single-run baselines remain exploratory. A separate
  manual-only workflow now runs repeated 100k-class cases with 1/2/4/8 workers and fixed JDK/heap/
  GC/input/fail-fast settings. It has not been run on GitHub, and no R8 version is declared faster.
- **M2.6 memory budget:** conservative, testable recommendations account for available/total RAM,
  pressure, outside-heap estimate, runtime heap, process architecture, and worker count. Five unit
  tests cover 3/4/6/8/12-GB, high pressure, 32-bit, and physical-vs-runtime limits. The recommendation
  is logged but not applied automatically.
- **M2.7 / M3.0 Android CI repair:** runs `50900602904` and `50901160693` failed in “Set up Android
  SDK”; their logs identify the obsolete `sdkmanager tools` package requested by
  `android-actions/setup-android@v3`. Run `50901071806` was cancelled. R8 lab run `50900602733`
  completed successfully. The workflow now uses `setup-android@v4` and installs the exact project
  packages `platforms;android-37.0` and `build-tools;37.0.0` (plus `platform-tools`). Instrumentation
  output is captured and the step rejects failed JUnit markers, absent/empty `OK (N tests)` summaries,
  or missing completion codes even if ADB exits zero. These new changes still need a green remote
  run. The local host has no attached Android device or usable emulator.

## Session commits and validation

- `c5aacf82b78c824752d41118c1c27899bf89a7ac` — add the opt-in isolated R8 worker and instrumentation
  smoke tests.
- `6a2ba1263cb5e1bd9ad23b3a37f45b7ae8617a70` — add the conservative memory-budget policy and five
  unit tests.
- `fa97e5c44e183ad3ca30281e78333ad0655e040e` — add Android CI, the manual exhaustive worker sweep,
  heap-dump tooling, and update this status/baseline.
- `70c2f14fa96a42b0fa2c378a097758c26d2c5edf` — record M2 implementation evidence and validation.
- `9a4ba060` — record the queued current-head workflow runs.
- Local command
  `ANDROID_HOME=/data/workspace/android-sdk ANDROID_SDK_ROOT=/data/workspace/android-sdk tcr -v -c 4 -m 4G -r 512M ./gradlew --no-daemon --max-workers=2 :app:assembleDebug :app:assembleDebugAndroidTest :app:testDebugUnitTest`
  completed with `BUILD SUCCESSFUL` in 37 seconds without any `google-services.json`; the JUnit
  report records 5 tests, 0 failures, 0 errors, and both debug APKs were assembled. A release assembly
  without real Firebase config fails at configuration with the intended explicit requirement.
- The new `R8HeapDumpHarness.java` compiled against the pinned R8 JAR SHA-256 and
  `heap_dump.sh` completed a 1k-class post-GC smoke dump. The 100k live/post-GC runs and MAT evidence
  are separately recorded in `baseline.csv` and above; dump-generation timing is not benchmark data.
- Local Android devices: direct SDK `adb devices -l` reports no devices; `/dev/kvm` and the emulator
  binary are absent. The instrumentation APK is compiled but not executed locally. The previous
  Android failures listed above stopped before build/test execution, and the previous R8-lab success
  does not validate Android behavior. This repair has not yet been pushed; record its remote run ID,
  instrumented test count, and final conclusion after Actions completes. No PR is open.

## Reproduction and measurements

`tools/r8-memory-lab/` is offline and takes locally supplied R8 JARs. It generates deterministic
Java 8 class files in a reachable binary tree; every node makes a side-effecting `Log.d` call, and
the root keep rule leaves shrinking and optimization enabled. The same stub library, input JAR
hash, min API 26, heap, GC, and worker count are used for each paired comparison. The script records
compiler and input hashes, exit classification, time, Linux maximum RSS, GC-log used-heap
observations, DEX size, and optional JFR.

**Observed host results are not Android results.** R8 `8.11.18`, `9.4.26`, and `9.5.35` all OOM at
400,000 synthetic classes with `-Xmx512m`, G1, and four workers; all three have completed the same
class count at 1 GiB in separate runs. At 100,000 classes the measured RSS is similar, but wall
time is not reproducible: a controlled `9.4.26` run took 259 s, while one `9.5.35` run took 26.56 s
and a repeat exceeded the 180 s timeout. Earlier 100k/1GiB runs used different/unrecorded host
limits. Do not infer a version speed or memory win from these samples. The single-worker G1 and
SerialGC runs are also exploratory; there is no evidence here for a universal thread cap or GC
default. Exact rows, hashes, cgroup limits, and caveats are in `baseline.csv`.

The 400k fixture is deliberately large and synthetic: 400k classes / methods, one 141,290,273-byte
input JAR, three minimal library stubs, no real dependencies, resources, Java compilation, or APK
packaging. HotSpot's `-Xmx512m` is not identical to ART's growth limit. RSS includes JVM/native
memory; PSS and native allocation breakdown were not collected in these host runs. GC logs report
used-heap values, not exact live-object counts; a failed G1 evacuation can leave post-pause usage
near the limit. The first 8.11.18 OOM row was manually classified from its captured stdout because
the initial runner checked stderr only; the runner now checks both streams.

JFR is optional (`JFR=1`) and its output is retained per run. The 1k/2k smoke verified per-run
recordings. A 50k `9.5.35` profile sampled allocation pressure led by `Object[]` (31.4% by class),
`IdentityHashMap.init` (21.0% by site), and R8 structural visitors; `Enqueuer.trace` was 0.96% of
the sampled allocation pressure. This is allocation sampling, not retained size.

For `9.4.26`, JDK `21.0.12.1`, G1, `-Xmx512m`, four workers and the 100k fixture (input SHA-256
`f5bd11073ad831d0774037fb29454011f7177517af0c67511d65c0cdc349ec98`), a live HPROF was captured
15 seconds into R8. MAT's live dominator/leak-suspect report shows approximately 45.6 MB under a
call-graph node set, 28.0 MB under a second graph collection, 20.3 MB under `DexItemFactory`, and
17.4 MB retained by `PrimaryMethodProcessor` wave data; a backing `Object[]` accounts for 13.0 MB
of that wave suspect. These objects were reachable during analysis, not after compilation. The
dump pause is included in recorded wall time and RSS, so that row is not a performance benchmark.

A separate post-compilation run of the same input with two workers completed and produced one DEX;
after two requested GCs, `Runtime` reported 6,345,280 bytes used with a 536,870,912-byte max heap.
Its 12,656,466-byte HPROF is retained as a local build artifact; MAT is unavailable to index this
second dump. The wrapper's reported 142.23 seconds includes heap-dump generation and must not be
compared to the normal CLI run. Exact conditions and hashes are in `baseline.csv` and the local
`build/r8-memory-lab/` run metadata.

## R8 source review

- Exact upstream sources: R8 `8.11.18` build commit
  [`fda894596f9d6572ddaa184a50482d83bed5619d`](https://r8.googlesource.com/r8/+/fda894596f9d6572ddaa184a50482d83bed5619d/)
  and `9.4.26` build commit
  [`bf6e13e25526b25c119a16066d5ea88c53347cfb`](https://r8.googlesource.com/r8/+/bf6e13e25526b25c119a16066d5ea88c53347cfb/).
- The newest tagged release at this snapshot is `9.5.35`, source commit
  [`f581d8714500a4ea958184bb76ed0841eb452e3e`](https://r8.googlesource.com/r8/+/f581d8714500a4ea958184bb76ed0841eb452e3e/).
  Its 57 MiB official JAR was fetched from
  `https://storage.googleapis.com/r8-releases/raw/9.5.35/r8.jar` (SHA-256 in `baseline.csv`);
  Maven Central and Google Maven URLs tested returned 404. Do not silently change the app's Gradle
  dependency based only on this binary test.
  The later, unreleased main commit
  [`e4c6897c7ac5b7826f1820edd408a3495685b389`](https://r8.googlesource.com/r8/+/e4c6897c7ac5b7826f1820edd408a3495685b389/)
  replaces two `Enqueuer` conversion loops with `SetUtils.mapReferenceOpenHashSet()`, which
  pre-sizes the resulting reference set. This avoids growth/resizing in those final conversions;
  it does not change the tree-shaking map in the reported OOM stack, and it is not in `9.5.35`.
- Source entry points at the `9.5.35` commit: [`ArchiveClassFileProvider.java`](https://r8.googlesource.com/r8/+/f581d8714500a4ea958184bb76ed0841eb452e3e/src/main/java/com/android/tools/r8/ArchiveClassFileProvider.java),
  [`ApplicationReader.java`](https://r8.googlesource.com/r8/+/f581d8714500a4ea958184bb76ed0841eb452e3e/src/main/java/com/android/tools/r8/dex/ApplicationReader.java),
  [`DexItemFactory.java`](https://r8.googlesource.com/r8/+/f581d8714500a4ea958184bb76ed0841eb452e3e/src/main/java/com/android/tools/r8/graph/DexItemFactory.java),
  and [`Enqueuer.java`](https://r8.googlesource.com/r8/+/f581d8714500a4ea958184bb76ed0841eb452e3e/src/main/java/com/android/tools/r8/shaking/Enqueuer.java).
- `ArchiveClassFileProvider` builds a descriptor index and reads class entries individually, but
  inflates each entry to a `byte[]`; this is not streaming classfile parsing. `ApplicationReader`
  still preloads some classes and has a TODO to preload fewer. These are constraints/opportunities,
  not proof that lazy loading alone will reduce peak memory.
- Current `DexItemFactory` has concurrent pending canonicalization maps and ordinary committed
  maps; `commitPendingItems()` copies pending entries then clears those maps after task batches
  finish. This upstream lifecycle optimization is already present in R8 `9.4.26`; do not duplicate
  it in Sketchware. The OOM report's stack instead points at R8 tree-shaking (`ConcurrentHashMap`
  in the obfuscated `shaking` package).
- The R8 source `LICENSE` is BSD-3-Clause (the `LICENSE` file's 3-clause conditions); see the
  [official source at `9.5.35`](https://r8.googlesource.com/r8/+/f581d8714500a4ea958184bb76ed0841eb452e3e/LICENSE).
- `CallGraph.extractNodes()` currently constructs a default `ProgramMethodSet` and fills it after
  testing each node. `ProgramMethodSet.create(int)` already supports capacity-aware identity sets;
  a concrete candidate is to pre-count selected leaves and pre-size the wave set, reducing
  `IdentityHashMap` resizes/temporary arrays. This should target allocation churn, not the retained
  final wave array. A two-pass scan may cost CPU on deep graphs, so it remains unimplemented until
  repeated benchmarks on both broad and deep call graphs show a net benefit. Lazy wave extraction
  was rejected as a candidate because it could retain graph edges while methods are processed.
- No R8 source was modified. Keep any future R8 experiment in the separate source checkout and
  compare it to the same commit, JDK, heap, GC, inputs, workers, and OOM behavior before proposing
  it upstream.

## Morphe and other project references

- Morphe manager source snapshot:
  [`ad23db98208b8bd650a051ed70295890b5d660eb`](https://github.com/MorpheApp/morphe-manager/tree/ad23db98208b8bd650a051ed70295890b5d660eb).
  It embeds OpenJDK `jdk-25.0.5.1-3` from
  [`morphe-jvm` commit `eea3d096264aa21048329248e1ba45b771da3ec4`](https://github.com/MorpheApp/morphe-jvm/tree/eea3d096264aa21048329248e1ba45b771da3ec4),
  pinned per-ABI by SHA-256. Supported packaged ABIs are ARM64, ARM32, and x86-64 (not x86).
- Source evidence: [PatcherProcesses.kt](https://github.com/MorpheApp/morphe-manager/blob/ad23db98208b8bd650a051ed70295890b5d660eb/app/src/main/java/app/morphe/manager/patcher/runtime/PatcherProcesses.kt),
  [EmbeddedJvm.kt](https://github.com/MorpheApp/morphe-manager/blob/ad23db98208b8bd650a051ed70295890b5d660eb/app/src/main/java/app/morphe/manager/patcher/runtime/jvm/EmbeddedJvm.kt),
  [JvmInstallation.kt](https://github.com/MorpheApp/morphe-manager/blob/ad23db98208b8bd650a051ed70295890b5d660eb/app/src/main/java/app/morphe/manager/patcher/runtime/jvm/JvmInstallation.kt),
  [patching-process guide](https://github.com/MorpheApp/morphe-manager/blob/ad23db98208b8bd650a051ed70295890b5d660eb/docs/patching-process.md),
  and [the OpenJDK 25 build delta](https://github.com/MorpheApp/morphe-jvm/blob/eea3d096264aa21048329248e1ba45b771da3ec4/openjdk-25/build.sh.diff).
- Morphe patcher source snapshot is commit
  [`745b7364f1f848a7dbfb97e6d4079f2115ca7c59`](https://github.com/MorpheApp/morphe-patcher/tree/745b7364f1f848a7dbfb97e6d4079f2115ca7c59).
- Morphe runs HotSpot in a separate child process from ART, launched through its native
  `process_spawner`; the app binds a patcher service and passes commands/events through file
  descriptor pipes. Events carry start/progress/log/finish state; process death is distinguished
  with Android exit records. Cancellation kills the child; startup can retry with the minimum
  heap, and OOM is classified separately from patcher failures and OS kills.
- Its heap is based on **total** RAM (64-bit: one-third clamped to 2–3 GiB, with the minimum capped
  at 40% of RAM; 32-bit: one-half clamped to 1–1.5 GiB). This is a project-specific ceiling, not a
  memory-pressure-aware policy. On 64-bit it enables `UseCompactObjectHeaders`; 32-bit GC selection
  uses Parallel GC for heaps at least 1,280 MiB and G1 below that, based on the patcher's own
  TikTok measurements. These values/workload results must not be copied as Sketchware defaults.
- Morphe's JVM install is bundled/compressed and unpacked on first use; it uses an AOT cache for
  later JVM startup. HotSpot class loading and AOT are not substitutes for R8's global whole-program
  analysis. `JvmInstallation.kt` streams the compressed asset to disk during extraction; no custom
  app-level mmap-based R8 input provider was found in the inspected paths. HotSpot's own class/module
  mapping and lazy class loading are JVM internals, not a way to make R8's graph incremental.
- **Transferability:** process isolation, structured progress/log events, cancellation, exit-reason
  classification, and an adaptive *ceiling* are useful architecture patterns. The heap policy must
  be redesigned for a foreground editor, system memory pressure, and HotSpot native/runtime
  overhead; total RAM alone is insufficient, and Android can still kill the child/app. Compact
  object headers and Morphe's GC/compiler tuning are HotSpot/JDK-25-specific. AOT improves JVM
  startup, not R8's whole-program peak. R8 archive reads already materialize one class entry as a
  byte array, so streaming/mapping would need an R8 API/source change and measurement. APKC's
  content-addressed D8 bucket cache is useful inspiration for invalidation, but cannot be reused as
  an R8 result cache: shrinking/obfuscation depend on the complete input graph, keep rules, min API,
  compiler build, and all options.
- User-owned experiment refs: [`apkc` master `e7bfd01`](https://github.com/Leonisaurov/apkc/tree/e7bfd01bdd76f829fe6a714dabb0749298efb629)
  (MIT; [README](https://github.com/Leonisaurov/apkc/blob/e7bfd01bdd76f829fe6a714dabb0749298efb629/README.md));
  [`apkc-web` integration `f5ad824`](https://github.com/Leonisaurov/apkc-web/tree/f5ad8242fbd3d6aca21c083d179f314428425f8e)
  (MIT; [real-JAR ART bank](https://github.com/Leonisaurov/apkc-web/blob/f5ad8242fbd3d6aca21c083d179f314428425f8e/banco/art-jar-real/README.md),
  [ART verifier](https://github.com/Leonisaurov/apkc-web/blob/f5ad8242fbd3d6aca21c083d179f314428425f8e/banco/art-verificador/README.md));
  [`apkc-emulador` integration `6d7b626`](https://github.com/Leonisaurov/apkc-emulador/tree/6d7b6269b1b624a46d89f383ce590436468b9619)
  (no declared repository license; [D8 proof](https://github.com/Leonisaurov/apkc-emulador/blob/6d7b6269b1b624a46d89f383ce590436468b9619/laboratorio/openjdk-desktop/debian-i386/d8-proof/README.md));
  [`termux-nix` main `8fe0fa7`](https://github.com/Leonisaurov/termux-nix/tree/8fe0fa72e2ea544c98fd9063f54fd070cb2e17e8)
  (GPL-3.0). Also inspected [`chatgpt/dalvik-development`](https://github.com/Leonisaurov/apkc-emulador/tree/971ddb3d9e91ee1435c592462d811ed9f21d6cd8),
  [`chatgpt/aosp-runtime-l6-6`](https://github.com/Leonisaurov/apkc-web/tree/23e0155dd732b9d6ca6fc4f586e5c9b4d62961aa),
  and [`java-se-preview`](https://github.com/Leonisaurov/apkc-emulador/tree/8d2d106d2fd688b15fa451ac754a4127d9808c25).
- APKC Emulator has two distinct checks: [desktop `compat-d8`](https://github.com/Leonisaurov/apkc-emulador/blob/6d7b6269b1b624a46d89f383ce590436468b9619/laboratorio/terminal/compat-d8/README.md)
  runs official D8 8.3.37 (JAR SHA-256 `59753e70a74f918389cc87f1b7d66b5c0862932559167425708ded159e3de439`)
  on host OpenJDK 21 and checks a 656-byte DEX; the [D8 proof](https://github.com/Leonisaurov/apkc-emulador/blob/6d7b6269b1b624a46d89f383ce590436468b9619/laboratorio/openjdk-desktop/debian-i386/d8-proof/README.md)
  boots a dedicated offline i386 Debian/OpenJDK 17 guest and dexes only a prebuilt `Hello.class`.
  Neither is an Android application build or arbitrary-JAR compiler. APKC Web's `art-jar-real`
  report uses its `Droidloom` device serial and documents 17 bad static values in APKC's own DEX
  writer; this ART result was not rerun here and is separate from Sketchware's R8 path.
- APKC's [README](https://github.com/Leonisaurov/apkc/blob/e7bfd01bdd76f829fe6a714dabb0749298efb629/README.md)
  documents content-based incremental inputs and D8 dependency buckets keyed by API/JAR digests,
  atomically published to avoid partial-cache hits. This is an invalidation design reference, not
  an R8 cache: complete graph/keep-rule changes can alter global liveness and names.
- APKC's MIT build pipeline has content-based incremental checks and cached D8 dependency buckets,
  but explicitly has no R8/shrinking backend. APKC Web's ART fixture harness is a useful validation
  pattern only after its current static-value mismatch is fixed. APKC Emulator's isolated D8 proof
  is a runtime compatibility signal, not evidence that an embedded OpenJDK can run R8 on Android.
- No separate public Leonisaurov repository named `Termux Runtime` or `DroidLoom` was found;
  “Droidloom” appears as the ART test target name in APKC Web docs.

## Licensing boundary

The local `LICENSE.md` describes Sketchware Pro as source-available, not open-source. R8 is
BSD-style; Morphe manager and patcher are GPL-3.0; the `morphe-jvm` repository metadata says MIT,
but its OpenJDK runtime derives from GPL-2.0 with the Classpath Exception and its patches need
per-file review; `apkc`/`apkc-web` are MIT; `termux-nix` is GPL-3.0; `apkc-emulador` has no
declared license. No third-party implementation code was copied. New source here is original, and
the runtime is not being bundled.

## Environment and blockers

- Host: Linux x86-64, OpenJDK `21.0.12.1`, about 8 GiB RAM. The local SDK is `/data/workspace/android-sdk`
  (pass `ANDROID_HOME` and `ANDROID_SDK_ROOT` for each shell command); platform 37 and build tools
  36.0.0/37.0.0 are installed. SDK `adb` exists but is not on the default shell `PATH`; direct
  `adb devices -l` reports no devices. `/dev/kvm` and the local emulator binary are absent. No NDK
  change was necessary for the Java service.
- Foojay plugin and Gradle dependencies now resolve online. `:app:assembleDebug`,
  `:app:assembleDebugAndroidTest`, and `:app:testDebugUnitTest` finished successfully using the
  debug mock Google Services configuration. The release task is blocked at
  `processReleaseGoogleServices` by missing private `app/google-services.json`.
- Debug build and unit tests now pass locally without Firebase configuration; release assembly
  remains gated on a real Firebase configuration. The instrumentation APK compiles but has not yet
  run on an emulator or physical device. The repaired `.github/workflows/compiler-modernization.yml`
  runs on API 35 and uploads APKs/reports independently of the emulator job; the exhaustive R8
  workflow remains manual-only.
- No Internet dependency was added to Sketchware's build/runtime path. Gradle CI may download
  dependencies; builds initiated by Sketchware on-device remain offline.
- `.github/workflows/r8-memory-lab.yml` runs the host-only synthetic suite against pinned R8 JAR
  checksums. It uses Google Maven artifacts for `8.11.18`/`9.4.26` and the official R8 storage
  bucket for `9.5.35`; the first CI run caught that the raw GCS packages for the older versions
  differ from the Maven JARs in the baseline. The corrected [run `50755887438`](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/50755887438)
  passed all three version jobs at 1k/10k/50k classes and a fixed 512 MiB HotSpot heap. It downloads
  only test artifacts; it does not add a runtime/build-time server dependency to Sketchware. No
  Android compile/device workflow, compiler worker/backend, or R8 source patch has been added in
  this increment.

## Next validation gates

1. Publish the Android SDK/Firebase CI repair and record the new run ID. Require successful build,
   unit tests, emulator startup, and actual JUnit instrumentation output before calling Android CI
   green; if the runner lacks usable virtualization, keep that job failed and retain its APKs.
2. Run the instrumentation suite on API 35 (CI) and on the Samsung ARM64 / Android 13 device using
   `DEVICE_TESTING.md`; verify worker progress, cancellation, valid DEX, failure survival, and
   real-project equivalence to the in-process R8 control.
3. Build real small/medium Sketchware projects with AndroidX/Firebase, multiple JARs, multidex,
   reflection/annotations and removable classes; preserve all input hashes and options.
4. Index the post-GC HPROF with MAT and compare retained roots/dominators to the live dump. Only then
   implement/benchmark the `ProgramMethodSet` pre-sizing experiment in the separate R8 source tree.
5. Dispatch the 1/2/4/8-worker repeated matrix; add PSS/native sampling where available and do not
   infer a version winner from the existing single-run rows.
6. Build an independent HotSpot diagnostic app from a pinned, reproducible Morphe/Termux runtime;
   verify its Android child process, R8 9.4.26 DEX output, heap and process metrics before considering
   any integration. Keep R8 as default and the ART worker opt-in until device evidence supports a
   change.