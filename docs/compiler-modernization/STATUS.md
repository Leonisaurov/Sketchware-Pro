# Sketchware Pro compiler modernization — status

Research snapshot: 2026-12-27. This file is the hand-off record for the next implementation and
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
- The preceding status snapshot recorded checkpoint `eb528b0` (`docs: record HotSpot APK
  installation status`). The current follow-up started at `816137b` on
  `feat/compiler-modernization`, confirmed by `git rev-parse`; `origin` remains the Leonisaurov fork
  and `upstream` remains Sketchware-Pro. No upstream PR has been opened.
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

## M2 baseline and M3 progress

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
  Cancellation no longer falls back to D8; callbacks are request-scoped, IPC bundles are capped at
  512 KiB, DEX/mapping are staged and transactionally published, and a stable output lock supports
  interruption recovery while rejecting concurrent writes to the same paths. A fair cancelable
  client queue serializes concurrent projects; `BUSY` responses do not claim process ownership. The
  backend reports the worker PID and explicitly kills its process; emulator execution and post-build
  process metrics remain pending.
- **M3.2 HotSpot PoC:** the independent `tools/hotspot-diagnostic/` app pins Morphe OpenJDK
  `jdk-25.0.5.1-3` for x86_64/ARM64 and R8 `9.4.26`, verifies archive/JAR hashes, and launches the
  HotSpot child from an Activity. In run
  [`50933568910`](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/50933568910), the
  Sketchware build/unit job, both HotSpot APK builds, the ARM64 APK build, and both API 35 x86_64
  emulator jobs completed successfully. HotSpot instrumentation passed 2/2 tests, including the
  non-skipped 400k-class comparison: the 512-MiB run produced the expected HotSpot OOM; the same
  input completed at 1 GiB and ART `DexFile` found the kept fixture class. The 10k-class/1-GiB smoke
  also completed and its DEX was validated. This proves the diagnostic path on the API 35 x86_64
  emulator, not integration into Sketchware, physical ARM64 behavior, or a full project APK.
  Runtime archive SHA-256: x86_64
  `909a4e87c7b7c1ac4b589a2765c623707f30182e6eef273ca8127d3604515303`; ARM64
  `eb40bfc0f032fc2850c47d6d6dfeadd8aaa482ac67e0f20e65cc414596c4b5f3`. R8 `9.4.26` JAR SHA-256:
  `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`. The run's exact available
  memory, per-process PSS/RSS peaks, and elapsed times are not accessible from this checkout:
  GitHub API metadata is public, but downloading the run artifact logs returned HTTP 401. They are
  recorded as unavailable, not inferred from the passing result.
  [`50933926431`](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/50933926431), on
  `fadbc36`, has now completed successfully: all three build jobs and both API 35 emulator jobs are
  green. Its logs predate the new explicit `HOTSPOT_MEMORY_COMPARISON=PASSED` gate, so this workflow
  success does not independently prove whether the memory comparison skipped; artifact logs remain
  unavailable. The local instrumentation update
  now logs the architecture, Android version/API, pinned hashes, configured heap, available memory,
  peak PSS/RSS (`unavailable` if unsampled), duration, exit state, and DEX validation. CI additionally
  requires `HOTSPOT_MEMORY_COMPARISON=PASSED`, so a low-memory assumption skip cannot count as a
  successful 512-MiB/1-GiB demonstration. Run
  [`50937790635`](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/50937790635) was
  triggered by commit `501f667` and completed successfully: all three build jobs passed, ART
  instrumentation passed 6/6, and HotSpot passed 3/3 including the non-skipped 512-MiB/1-GiB
  comparison and child cancellation. Exact per-run memory and duration metrics remain unavailable
  because the run log artifact could not be retrieved.
- **HotSpot execution record:** run `50933568910` used x86_64 / Android API 35, OpenJDK release
  `jdk-25.0.5.1-3`, R8 `9.4.26` (JAR SHA-256
  `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`), and the x86_64 runtime
  archive SHA-256 `909a4e87c7b7c1ac4b589a2765c623707f30182e6eef273ca8127d3604515303`.

  | Run / case | Heap | Available memory | Peak RSS / PSS | Time | Compilation / DEX validation |
  |---|---:|---|---|---|---|
  | `50933568910`, 10k smoke | 1 GiB | Not available in accessible logs | Not available | Not available | R8 success; ART `DexFile` validation passed |
  | `50933568910`, 400k comparison | 512 MiB | At least 2 GiB at admission; exact value unavailable | Not available | Not available | Expected HotSpot OOM observed; no DEX expected |
  | `50933568910`, 400k comparison | 1 GiB | Exact value unavailable | Not available | Not available | R8 success; ART `DexFile` found kept `bench.C000000` |
  | `50933926431`, workflow | 1 GiB smoke; 512 MiB/1 GiB comparison config | Exact values unavailable | Not available | Not available | All five jobs succeeded; per-run DEX and skip evidence unavailable; predates explicit pass gate |
  | `50937790635`, workflow | 512 MiB/1 GiB comparison plus cancellation | Pass marker required; exact values unavailable | Not available | Not available | Three build jobs passed; ART 6/6 and HotSpot 3/3 passed, including the non-skipped comparison and cancellation |

  The artifact API returned HTTP 401 when retrieving the emulator log archive, so unavailable
  measurements are intentionally not estimated. The 400k comparison in `50933568910` was confirmed
  as executed, not skipped. Run `50937790635` confirmed the explicit comparison-pass marker and
  cancellation instrumentation. Its artifact log values could not be recovered in this checkout, so
  exact memory/time metrics remain unavailable.
- **M4.0 PoC lifecycle audit:** `HotSpotRuntimeInstaller` checks the ABI and pinned archive/R8
  hashes, extracts into a staging directory, and publishes the runtime marker only after extraction.
  `HotSpotDiagnosticRunner` launches the JVM through `/system/bin/sh`, obtains the child PID through
  a file, captures compiler output to a file, samples PSS/RSS, enforces a 20-minute timeout, and
  kills the child plus launcher on cancellation. It distinguishes HotSpot's textual
  `OutOfMemoryError` from exit 137 (`PROCESS_KILLED`), but cannot attribute an external kill to
  Android low-memory killing versus another signal; output is not streamed as structured R8 IPC.
  The new instrumentation cancellation case checks child termination, but it has not yet run in CI.
- **M2.4 retained memory:** the prior live-Hprof summary identifies retained call-graph/wave data.
  The post-GC HPROF referenced in the previous hand-off is not present at the recorded build path in
  this checkout; its dominators cannot be indexed here, so no overlap conclusion is claimed.
- **M2.5 benchmarks:** the existing single-run baselines remain exploratory. A separate
  manual-only workflow now runs repeated 100k-class cases with 1/2/4/8 workers and fixed JDK/heap/
  GC/input/fail-fast settings. It has not been run on GitHub, and no R8 version is declared faster.
- **M2.6 memory budget:** conservative, testable recommendations account for available/total RAM,
  pressure, outside-heap estimate, runtime heap, process architecture, and worker count. Seven unit
  tests cover 3/4/6/8/12-GB, high pressure, 32-bit, and physical-vs-runtime limits. The original ART
  path retains its existing recommendation behavior; the new experimental HotSpot path applies the
  policy to its independent `-Xmx` and rejects starts under insufficient memory pressure.
- **M2.7 / M3.0 Android CI repair:** runs `50900602904` and `50901160693` failed in “Set up Android
  SDK”; their logs identify the obsolete `sdkmanager tools` package requested by
  `android-actions/setup-android@v3`. Run `50901071806` was cancelled. R8 lab run `50900602733`
  completed successfully. The workflow now uses `setup-android@v4` and installs the exact project
  packages `platforms;android-37.0` and `build-tools;37.0.0` (plus `platform-tools`). Instrumentation
  output is captured and the step rejects failed JUnit markers, absent/empty `OK (N tests)` summaries,
  or missing completion codes even if ADB exits zero. Run `50911856484` failed resolving `com.github.*`
  dependencies from Maven Central with HTTP 429; that revision did not route those groups exclusively
  to JitPack, and its emulator job was skipped. Run `50925505464` at `7a74c61` fixed resolution:
  Sketchware build/unit tests (11 passed) and HotSpot APK build succeeded, but both emulator jobs
  failed before JUnit. The action split multiline shell commands, and the Sketchware APKs were nested
  in the artifact path; commit `385c22a` moves this logic into a single Bash helper and fixes the
  nested path. Run `50930825667` then executed JUnit: the ART worker had 5/6 tests pass (the remaining
  test expected an internal progress string), and HotSpot had 1 failure because PSS was zero; the
  large comparison was skipped. Later commits changed the worker assertion to the stable service
  progress event, added RSS measurement, and separated ARM64 builds from x86_64 execution. The later
  `50933568910` and `50933926431` runs passed the worker instrumentation job. The local host has no
  emulator.
- **M3.3 / M4.1 backend integration (implementation added; CI pending):** a shared `:hotspot-runtime`
  Android library now owns the pinned runtime installer and child-process launcher used by both the
  diagnostic app and Sketchware. `HotSpotCompilerBackend` consumes the production
  `CompilationRequest`, uses all program inputs, libraries, ProGuard configuration files, inline
  project rules, min API and thread count, asks R8 `9.4.26` for release DEX/mapping output, and
  publishes through `CompilationFileStaging`. HotSpot's `-Xmx` comes from `BuildMemoryBudgetPolicy`
  using system availability, ART-editor PSS outside the ART heap, a separate 256-MiB native runtime
  reserve, and the runtime ABI/address-space limit; an insufficient budget rejects the start, and an
  exit code 137 is not mislabeled as Java OOM. `ProjectBuilder` and `ProguardHandler` now select
  original ART (default), isolated ART, or experimental HotSpot; Settings exposes the HotSpot option
  only in a build that packages the runtime. The x86_64 CI integration instrumentation calls the
  real `ProjectBuilder` pipeline through AAPT2 resource linking, ECJ Java compilation, and
  `runR8()` in ART and HotSpot, comparing DEX class sets, mapping presence, kept classes, backend
  phase, and child PID. It then uses Sketchware's DEX packaging and test-key signing methods and
  exports both signed APKs for the emulator host to install and launch; a generated Activity log
  marker is required for each. At this point in the run history, no passing functional result had yet
  been recorded; the successful follow-up is documented below.
  The HotSpot CLI writes inline request rules before file-based configuration files, matching
  `R8Compiler`'s `addProguardConfiguration()` then `addProguardConfigurationFiles()` ordering.
  The first integration run, `50944357960` (`66cd273`), and the regular Android build both failed
  during Gradle configuration because the asset source set initially received a Gradle directory
  `Provider` instead of its resolved `File`; AGP's compatibility extension also did not expose the
  `onVariants` method attempted in the first correction. The current source set uses the resolved
  generated-directory `File`, and the emulator script now passes its arguments on one line. Neither
  correction has passed CI yet. Run `50947016718` compiled the shared diagnostic APKs for both
  x86_64 and ARM64, but its main app build exposed two more Gradle task issues: Groovy treated a
  newline-leading `+` as unary positive, and a generic task called the removed `javaexec()` method.
  Those are now changed to a single interpolated URL and typed `JavaExec` fixture task; the
  integration rerun is still pending. Run `50948285976` (commit `893588c`) was cancelled while the
  diagnostic build occupied the runner and both Sketchware jobs remained queued. The long diagnostic
  x86_64 regression and ARM64 packaging jobs are now manual-dispatch jobs; pushes prioritize the
  Sketchware build/unit tests, ART worker instrumentation, and full ProjectBuilder HotSpot test.
  Run `50953971924` completed the normal Android build/tests and packaged the fixture, but the
  ProjectBuilder instrumentation failed because the test read an `androidTest` asset using the
  target-app Context. It now reads that fixture from the instrumentation Context; the six existing
  ART worker tests passed in that run, but no ProjectBuilder build was yet completed. The ART
  worker job also failed because it ran the new HotSpot-only test against the default APK without
  the experimental runtime; the test now uses a JUnit assumption outside the dedicated variant, and
  the dedicated job still requires its explicit integration-pass marker.
  Run `50956110979` passed the normal build/unit tests and ART worker suite, but the ProjectBuilder
  job failed in AAPT2 link with `failed to open APK: I/O error` before Java compilation or R8. Its
  logcat shows `ziparchive: Unable to open .../files/libs/android.jar`. The source asset
  `app/src/main/assets/libs/android.jar.zip` in this checkout is a 133-byte Git LFS pointer, not a
  ZIP archive; the workflows previously used the default `lfs: false` checkout. Both Sketchware
  build jobs now request LFS objects. `maybeExtractAndroidJar()` also checks for a missing/empty
  extracted JAR, and the integration test asserts it exists before AAPT2. This LFS correction has not
  yet been validated by CI. The test project uses private `filesDir` paths and logs the AAPT2 call.
  Run `50962433172` passed the normal app build, test fixture ZIP check, and six existing ART tests.
  The ProjectBuilder test advanced through AAPT2, ECJ, ART DEX/mapping, APK creation, and test-key
  signing, but `UiAutomation.executeShellCommand()` returned empty output for installation and the
  test stopped before HotSpot. Run `50968325301` reproduced that install failure after otherwise
  successful builds; the worker ART suite passed. Run `50970261186` then completed six of seven
  ProjectBuilder/worker instrumentation tests. Its ProjectBuilder test successfully ran both ART and
  HotSpot R8, generated nonempty mappings, reported a separate HotSpot child PID, and matched DEX
  class sets; it failed only because `bench.C000000` was expected by name after the test wrote its
  `-keep` rule to `yq.proguardFilePath` rather than `ProguardHandler.getCustomProguardRules()`. The
  fixture now writes to Sketchware's actual configured custom-rules path, preserving the strict name
  assertion. The synthetic program classes are also injected after ECJ completes so compiler cleanup
  cannot remove them; both changes were verified by the passing integration test in `50971913755`.
  The instrumentation exports both signed APKs for a host-side `adb` script that saves install,
  launch, and app-log results; that host installation/launch still fails and remains pending.
  In run `50971913755`, the integration instrumentation passed all seven tests and logged
  `HOTSPOT_PROJECT_BUILDER_INTEGRATION=PASSED`: ART and HotSpot each emitted 65 classes, their DEX
  class sets matched, the mapping was 3,929 bytes, and HotSpot ran in child PID `4328` with
  `-Xmx2715811840`. Both generated APKs were signed and staged in `Downloads`. Host-side installation
  then failed because `system_server` could not read the FUSE-backed file, despite shell access; the
  helper now copies each file to `/data/local/tmp` before `pm install`. APK install and Activity
  execution were verified by follow-up run `50974472057` on `6970bb15e860e4bec392119b0cf6a8fdf09c6dd0`:
  the real ProjectBuilder integration passed 7/7 instrumentation tests, and both generated APKs
  installed and launched successfully on the API 35 x86_64 emulator. The Android build/unit job and
  the separate R8 worker instrumentation job also succeeded; the latter passed 7/7 tests. This closes
  the basic ProjectBuilder/HotSpot validation gate; it is not evidence about the experimental R8
  memory changes planned below.
  Run `50953033816` failed both Sketchware builds during configuration because Android Library
  projects do not create a generic `runtimeClasspath`; the notice collector now uses the module's
  `debugRuntimeClasspath`. No compilation or instrumentation ran in that attempt.
  Run `50953325277` was cancelled while queued after source review questioned the
  `ResolvedArtifact.moduleVersion.id` accessor, but that accessor was correct; the subsequent change
  to `moduleVersion.name` caused the failure in run `50953465565`. The collector now reads name and
  version from `moduleVersion.id` again. The Android build job failed before compilation, and the
  ProjectBuilder job remained queued.
  Run `50948812156` then assembled the app/runtime successfully but failed compiling the new
  instrumentation test: its `ProguardHandler` import was missing and Android's `DexFile` is not
  `AutoCloseable`. Both test-source errors are fixed locally; no emulator execution has succeeded yet.
  Run `50949815357` compiled both APKs and all tests, and six existing ART instrumentation tests
  passed, but the new ProjectBuilder test failed to find its generated JAR asset. CI showed the
  fixture generation ran after AGP's generated Android-test-assets task; the dependency now runs
  before that task, and the workflow checks the APK ZIP entry before emulator launch. This fix is
  awaiting CI. The same missing-fixture failure recurred in `50951685708`, showing that a dependency
  on the generated-assets task alone was too late; the generator is now also attached to `preBuild`
  for Android-test invocations. The workflow additionally verifies the Apache license and third-party
  notice assets in the default Sketchware APK; transitive Apache NOTICE files are copied into assets
  by a dedicated build task. These latest changes have not yet been validated by CI.
  Runtime-enabled x86_64 and
  ARM64 assets are downloaded only during controlled Gradle builds and SHA-256 verified; CI does not
  publish APKs containing the runtime while redistribution review is pending. No license approval or
  physical ARM64 validation is implied.
- **M3.4 R8 internals:** the lab generator now emits deterministic `binary`, `wide`, `deep`, and
  `mixed` graphs and records `graph_shape` in run metadata/CSV. Small 64-class JARs were parsed with
  `javap`; root child counts are 2/32/1/1 respectively (plus each root's log call). The default
  binary 100k fixture exactly reproduces prior SHA-256
  `f5bd11073ad831d0774037fb29454011f7177517af0c67511d65c0cdc349ec98`; 64-class `wide`, `deep`,
  and `mixed` fixture hashes are `4a72e85bdffa690d36165bcf3437e1bc9ee8aebaf58720a4afe7d9ee8b39335c`,
  `d52f4148e292d21322184a6c5d99b7f1e9111ef1779a7ff93dbfc1b30ee6facf`, and
  `eac077cb987293284fa8dcd35b871ab25aea3b9390e554cbcfcba617c2575fb3`. At this M3.4 checkpoint,
  no R8 pre-sizing/call-graph experiment or CPU/heap comparison had been run, and no R8 source had
  been changed.
- **M3.5 corpus / M3.6 cache:** real AndroidX/Firebase/reflection/multidex APK fixtures and a full
  R8-result cache have not been implemented. The only new workload here is the diagnostic app's
  generated 1k/400k fixture; it is not evidence for a real application corpus.

## Session commits and validation

- `c5aacf82b78c824752d41118c1c27899bf89a7ac` — add the opt-in isolated R8 worker and instrumentation
  smoke tests.
- `6a2ba1263cb5e1bd9ad23b3a37f45b7ae8617a70` — add the conservative memory-budget policy and five
  unit tests.
- `fa97e5c44e183ad3ca30281e78333ad0655e040e` — add Android CI, the manual exhaustive worker sweep,
  heap-dump tooling, and update this status/baseline.
- `70c2f14fa96a42b0fa2c378a097758c26d2c5edf` — record M2 implementation evidence and validation.
- `9a4ba060` — record the queued current-head workflow runs.
- `d0b3cdc` — repair current Android SDK setup and instrumentation result gating.
- `2802c1e` — harden isolated-worker lifecycle, cancellation, and staged output publication.
- `7a74c61` — add the separate experimental HotSpot diagnostic app and pinned build inputs.
- `385c22a` — run instrumentation in a single Bash helper and preserve nested APK artifact paths.
- `d0c8f8a` — add the ARM64 diagnostic APK variant.
- `4597dd5` — separate x86_64/ARM64 build jobs and extend app-level diagnostics.
- `fadbc36` — honor cancellation at the HotSpot child-launch boundary.
- `501f667` — log pinned HotSpot run evidence, reject skipped memory comparisons, and test Activity cancellation.
- `7a60f4c` — add the pinned R8 source candidate and controlled comparison/profile workflow.
- `2383957` — record successful baseline/candidate source builds and pending validation status.
- `583c140` — scope R8 tests to call-graph changes.
- `0c95fed` — skip the unavailable internal R8 test dependencies.
- `3b514b1` — invoke the source comparator through Bash.
- `bdf7b5f` — record the benchmark run and correct its script invocation.
- `535748e` — record the long-running deep-graph comparison and cancellation.
- `90cb331` — bound the default deep-graph workload and rerun the source comparison.
- `1bd2615` — record the bounded workflow run and current CI status.
- `a3a8b59` — record successful source builds/tests and active comparison status.
- `329b6e2` — record the six-hour timeout and partial paired results.
- `b98b31c` — reuse generated R8 benchmark inputs across paired repetitions.
- `0f9235f` — publish the independent list candidate, selectable source workflow, and measured results.
- Latest local command
  `ANDROID_HOME=/data/workspace/android-sdk ANDROID_SDK_ROOT=/data/workspace/android-sdk tcr -c 4 -m 4G -r 512M ./gradlew --no-daemon --max-workers=2 --rerun-tasks :app:testDebugUnitTest :app:assembleDebugAndroidTest`
  completed with `BUILD SUCCESSFUL`; JUnit XML records 12 tests, 0 failures, and 0 skipped.
  `:app:assembleDebugAndroidTest` also completed successfully; this only compiles/packages the
  instrumentation APK and is not an emulator run. Debug works without Google Services JSON; release
  assembly without real Firebase config fails with the intended explicit requirement.
- Latest HotSpot source command
  `ANDROID_HOME=/data/workspace/android-sdk ANDROID_SDK_ROOT=/data/workspace/android-sdk tcr -c 3 -m 2G -r 512M ./gradlew -p tools/hotspot-diagnostic --offline --no-daemon --max-workers=2 -x :app:prepareHotspotArtifacts :app:compileDebugJavaWithJavac :app:compileDebugAndroidTestJavaWithJavac`
  completed with `BUILD SUCCESSFUL`; it compiles the Activity and instrumentation sources. The `-x`
  deliberately skipped downloads and fixture/runtime generation, so this is not an APK build or
  runtime/device execution. `bash .github/scripts/test-run-android-instrumentation.sh` passed both
  the required-pass and rejected-skip cases; `bash -n` and `git diff --check` also passed.
- The new `R8HeapDumpHarness.java` compiled against the pinned R8 JAR SHA-256 and
  `heap_dump.sh` completed a 1k-class post-GC smoke dump. A prior hand-off separately reported 100k
  live/post-GC runs and MAT evidence; those HPROFs and their `baseline.csv` are absent here, so the
  old retained-size figures remain historical until regenerated. Dump-generation timing is not
  benchmark data.
- Local Android devices: direct SDK `adb devices -l` reports no devices; `/dev/kvm` and the emulator
  binary are absent. The latest free-space check reports 523 MiB, insufficient for a full HotSpot
  runtime/fixture/APK build. No local APK or physical ARM64 result was produced; CI run `50974472057`
  closed the basic ProjectBuilder/API 35 x86_64 gate as recorded above. Runtime-bearing APKs are not
  uploaded until redistribution obligations are cleared. No PR is open.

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

The previous hand-off reported a separate post-compilation run of the same input with two workers:
one DEX, 6,345,280 bytes used after two requested GCs, and a 536,870,912-byte max heap. It also
reported a 12,656,466-byte HPROF and a 142.23-second wrapper duration including dump generation.
That dump and its `baseline.csv`/run metadata are absent from this checkout, so the prior summary is
historical only; the post-GC dominators could not be indexed or compared in this pass.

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
- At the exact `9.4.26` source commit above, `CallGraph.extractNodes()` constructs a default
  `ProgramMethodSet` and fills it after testing each node. `ProgramMethodSet.create(int)` already
  supports capacity-aware identity sets. The isolated candidate in
  `tools/r8-memory-lab/patches/0001-programmethodset-presizing.patch` pre-counts selected nodes and
  passes that count as the initial set capacity. It may avoid backing-map growth/temporary arrays,
  but adds a graph traversal and cannot reduce final-wave retained memory by itself; it is not
  accepted until controlled binary/wide/deep/mixed runs establish net benefit without meaningful CPU
  regression. Lazy wave extraction remains rejected because it could retain graph edges while methods
  are processed.
- `.github/workflows/r8-source-memory-experiment.yml` clones the exact source tag and asserts commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`, pins `depot_tools` to
  `5aa429223a9311d10460e5e96947e68abb591119`, builds/tests with JDK 11, and measures both separately
  built JARs with JDK 21. It runs official `tools/test.py --no_internal CallGraph` tests on the candidate
  and pairs repeated workloads with identical inputs, heap, G1, and four workers. It also captures live/post-GC
  HPROFs for both JARs and 50k JFR profiles outside timed comparisons, then generates Eclipse MAT
  suspects/overview/top-components reports. The exact source patch, JAR hashes, run metadata, CSVs,
  profiles, and reports are retained as a CI artifact. Run `50987519421` on commit `7a60f4c`
  checked out the pinned source and successfully built both the unmodified baseline and patched
  candidate, but its all-tests `--no_internal` step ran for about 2.5 hours without completing. That
  broad run was canceled before benchmarks. Follow-up `51003092819` also built both JARs, but its
  test command omitted `--no_internal` and stopped before test execution while fetching the private
  AGSA archive; the log recommends Gradle property `-Pno_internal`. Run `51005473400` then passed
  both builds and official `--no_internal CallGraph` tests, but stopped before any workload because
  the comparator lacked its executable bit. The workflow now invokes it explicitly with `bash`;
  paired measurements and profiles are still pending. Manual run `51084325405` on commit `bdf7b5f`
  passed both source builds and official non-internal `CallGraph` tests, and has remained in the
  sequential benchmark step for over 2.5 hours; GitHub does not expose live step logs. Its matrix
  included a 100k `deep` graph, for which the pinned implementation rescans all remaining nodes per
  wave, so the run was canceled before any final CSV/profile artifact became available. The next
  workflow revision now caps `deep` at 50k by default while retaining 100k for the other shapes;
  `MAX_DEEP_SIZE` remains configurable. This revision was pushed as `90cb331`; run
  [`51119302357`](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/51119302357)
  checked out the pinned source, passed setup, built both source JARs, and passed the official
  non-internal `CallGraph` tests for the candidate. The comparison step hit GitHub's six-hour job
  limit; the 103-MB artifact (141 MiB extracted) has 36 complete successful invocations, covering
  three paired repetitions of `binary` and `wide` at 10k/50k/100k. Paired input hashes, DEX counts,
  and DEX byte sizes match exactly. JDK was `21.0.13.1`, G1, `-Xmx512m`, four R8 workers; baseline
  SHA-256 `82ffc88a96790715853a77d65a10c5246d69d2106700f6c80876cd3f47bd7761`, candidate SHA-256
  `87e667e9fd7201a77826656053d6bf4c589b9a845515a41c7f7e14c4e93f95a6`, patch SHA-256
  `59f61522acdb1502a22739be7b1c87d943fe047830268b72e32882b360729a55`.

  Median paired reduction (positive means the candidate metric is lower; MAD of the three paired
  reductions in percentage points):

  | Graph | Classes | Wall time | User CPU | Max process RSS | Final post-GC heap |
  |---|---:|---:|---:|---:|---:|
  | binary | 10k | -4.99% (0.66) | -2.49% (1.41) | -0.50% (4.31) | +0.00% (1.89) |
  | binary | 50k | +0.34% (1.23) | +0.72% (1.79) | -0.60% (0.51) | -10.89% (8.69) |
  | binary | 100k | +1.72% (1.28) | +1.10% (1.55) | -0.22% (0.51) | +2.63% (1.32) |
  | wide | 10k | +2.29% (2.43) | +2.51% (1.44) | +1.11% (0.47) | +2.13% (0.05) |
  | wide | 50k | +1.18% (0.90) | +0.62% (0.36) | +0.66% (0.80) | -10.37% (17.92) |
  | wide | 100k | -0.30% (1.54) | -0.21% (2.54) | -1.65% (0.89) | +5.00% (7.63) |

  These partial data do not show a consistent peak-RSS or CPU benefit; RSS reduction ranges from
  -1.65% to +1.11%, while final post-GC-heap deltas are noisy and sometimes reverse between paired
  runs. That heap snapshot is not a retained-size/dominator measurement.
- The authoritative local comparison used four order-balanced repetitions with the exact two source
  JARs, R8 `9.4.26` commit, `512m` G1 settings, four workers, and shared input/library files. It
  supersedes the earlier three-repeat local run, whose 50k timings were anomalously high and whose
  order was unbalanced. Environment: Debian JDK `21.0.12.1`, 4 available CPUs, 8.16 GiB RAM, `tcr`
  scope capped at 4 CPUs/3 GiB; keep these results separate from GitHub-hosted runs. All 24
  invocations (four pairs at 10k/50k/100k `mixed`) succeeded; input hashes and DEX counts/bytes match.
  Median paired reduction (positive means the candidate metric is lower; MAD of paired reductions in
  percentage points):

  | Classes | Wall time | User CPU | Max process RSS | GC pause time | Final post-GC heap |
  |---:|---:|---:|---:|---:|---:|
  | 10k | +2.44% (4.29) | +3.40% (3.69) | +5.01% (1.77) | -6.66% (4.01) | -1.06% (1.06) |
  | 50k | +2.88% (4.57) | +2.63% (2.69) | -3.77% (0.92) | +0.45% (7.51) | +3.50% (8.92) |
  | 100k | +2.56% (2.40) | +1.73% (0.32) | +0.74% (1.11) | +7.98% (7.89) | +9.69% (4.44) |

  Wall/CPU deltas are small and often within run-to-run MAD. Peak RSS only improves at 10k/100k,
  worsens at 50k, and is effectively unchanged for the 100k workload. Post-GC heap and GC-pause
  effects vary by size. Candidate A is therefore **not accepted as a memory optimization**; retain
  its isolated patch and results for attribution, but do not integrate it into Sketchware or replace
  official R8 on this evidence.
- Paired profiling was kept separate from normal timings. MAT 1.17.0 analyzed 100k `binary` live
  and post-GC dumps from both JARs. At 15 seconds, the live baseline was in graph-node removal while
  the candidate was creating an `IdentityHashMap`, so their retained sets are at different phases:
  baseline `DexProgramClass` retained 69.7 MB vs candidate 40.5 MB, but candidate `DexEncodedMethod`
  rose 18.7→36.6 MB, `Enqueuer` 10.5→21.6 MB, and `Object[]` shallow heap 13.2→19.5 MB; `DexItemFactory`
  was 17.0→18.1 MB and `JarApplicationReader` about 22.9 MB in both. These overlapping live values
  are diagnostic, not a valid before/after memory claim. Leak Suspects' live GC-root paths point to
  an `r8-compilation` thread-local `Enqueuer` at different code phases (baseline
  `applyMinimumKeepInfo`/method tracing; candidate `traceInvokeStatic`/application tracing), which
  explains the mismatch and means stage-matched dumps are still needed. After compilation and GC,
  both dumps report about 7.7 MB used: 110,007 baseline vs 109,733 candidate objects. MAT attributes
  3,995,640 bytes (49.67%/49.78%) to `ZipFile$Source`; its shortest root path is
  `byte[]` containing R8 class entries → `ZipFile$Source` → `HashMap`/`files` → static source →
  `ZipFile$CleanableResource`, with the JDK `Common-Cleaner` thread. This is host classloader/JAR
  bookkeeping shared by both runs, not a retained R8 call graph. The R8 graph structures are no
  longer retained after the forced GC snapshot; process-exit memory was not measured here.
- Separate single-run JFR `profile` recordings for `mixed` 50k took 13.10 s (baseline) and 14.48 s
  (candidate), with 3,565 vs 4,024 `ObjectAllocationSample` events. Relative sampled pressure:
  `Object[]` 40.81%→36.26%, `IdentityHashMap` 3.93%→2.33%; `IdentityHashMap.init(int)` was 24.73%→
  24.24% by site and baseline `IdentityHashMap.resize(int)` 1.91% (not a leading candidate site).
  A subsequent non-profile pair took 15.47 s/14.77 s, so the profile timing itself is not a
  performance comparison; an earlier local batch's 72–114 s values remain unexplained and are
  superseded. These are one profiled run per variant and relative sample shares, not allocated-byte
  totals. They suggest fewer map/array-copy samples, but do not establish lower total allocations or
  retained memory and do not justify accepting A.
### Experiment B — replace the removed-node identity set with a list

- Independent patch `tools/r8-memory-lab/patches/0002-callgraph-removed-node-list.patch` removes
  `Sets.newIdentityHashSet()` from `CallGraph.extractNodes()` and records removed nodes in an
  `ArrayList` until the existing deferred cleanup. The graph's `Map<DexMethod, Node>` already
  canonicalizes one node per method and `Node` has identity equality, so list membership is not used
  and deferred semantics are preserved. Patch SHA-256:
  `19d4a6e1285e256cadce709de35a3faf78dc5234655f54278b1278a42ceca3a3`.
- For a local controlled trial, the changed `CallGraph.java` was compiled with JDK 21
  `--release 8` against the exact R8 9.4.26 baseline JAR, then overlaid as its only changed class.
  Candidate JAR SHA-256: `080e68f83b6b455de4e4f5e29454a7abec0708a06b8710c5d104627c2d545676`.
  This overlay is a measurement artifact, not a full source build; official `CallGraph` tests for B
  have not run because repository Actions are disabled.
- Four order-balanced local repetitions on `mixed` 10k/50k/100k all completed (24 invocations),
  with identical input hashes and DEX counts/bytes. Same local host and limits as the A mixed run:
  JDK `21.0.12.1`, G1, `-Xmx512m`, four R8 workers, `tcr` capped at 4 CPUs/3 GiB. Median paired
  reduction (positive means lower candidate metric; MAD in percentage points):

  | Classes | Wall time | User CPU | Max process RSS | GC pause time | Final post-GC heap |
  |---:|---:|---:|---:|---:|---:|
  | 10k | -7.58% (6.49) | -1.66% (2.42) | +1.06% (4.55) | -12.81% (4.87) | +0.96% (4.35) |
  | 50k | -4.34% (2.86) | -3.31% (2.41) | +0.90% (2.48) | -5.51% (1.93) | -6.34% (19.77) |
  | 100k | -1.34% (2.37) | -2.84% (4.31) | +0.32% (0.33) | -5.25% (3.70) | +0.30% (2.99) |

  The tiny RSS reductions do not outweigh slower wall time and higher GC pause time; post-GC heap
  changes are small/inconsistent. JFR `profile` recordings at mixed 50k contained 4,320/4,302
  `ObjectAllocationSample` events and about 14.10/14.03 GB of estimated sample weight
  (baseline/candidate, not actual allocated-byte totals). Sampled `Object[]` weight fell 5.34→5.22
  GB, `ArrayList` 324→174 MB, but `IdentityHashMap` rose 343→559 MB. `CallGraph.extractNodes()` was
  only 4.5 MB (0.03%) of baseline and 1.8 MB (0.01%) of candidate sample weight; major
  `Maps.newIdentityHashMap` callers were other structures (`WorkList`, `AffectedValues`, and
  `ClassInitializationAnalysis`). The target is too small to explain/solve the observed memory
  pressure. Both R8 invocations succeeded; JDK linkage/JIT events were present in both recordings.
  **Reject B for integration**; retain the patch and negative measurements. The source workflow now
  has a `candidate_patch` choice for either isolated patch when Actions are re-enabled. This was
  published on `feat/compiler-modernization` at `0f9235f`; no upstream PR was opened.
- Two bounded local attempts used the exact CI JARs, JDK 21, G1, `-Xmx512m`, four workers, and a
  `tcr` limit of four CPUs/3 GiB. The first exceeded 30 minutes on the `deep` 10k baseline case; the
  second still exceeded 30 minutes at `deep` 1k. Its 1.8-MiB GC log records 6,227 young collections
  over 1,798 seconds, usually reducing heap use from about 316 to 118 MiB. Neither attempt produced
  a completed CSV row, so this is evidence of extreme allocation/GC for the synthetic depth shape,
  not a retained-size result. All `mixed` fixtures through 100k were generated and remain cached in
  session scratch for follow-up; the cached local `mixed` comparison is complete, while `deep` is
  excluded from default matrices after both 10k and 1k baseline attempts exceeded 30 minutes.
- The published workflow now defaults to `binary`, `wide`, and `mixed` only; `deep` requires an
  explicit positive `MAX_DEEP_SIZE`. The comparator can reuse `INPUT_CACHE_DIR`, avoiding repeat
  fixture generation. GitHub rejected manual dispatch with HTTP 422 (“Actions has been disabled for
  this repository”); I did not change repository permissions. New tests/profiling must run locally or
  wait for the owner to re-enable Actions.
- Current R8 `main` snapshot
  `91d1f92f6aa1026fbfaa61ebe6ef014bd2187f80` uses per-node `remainingDegree` counters and a
  `nextWave` list in `CallGraphBase.extractNodes()`. Unlike `9.4.26`, its node cleanup decrements
  neighbor counters rather than removing reciprocal edges as each wave is processed; the call graph
  therefore retains those edges until extraction completes, a possible CPU win but a memory-peak
  risk. Gitiles file-history pages require sign-in, and public GitHub mirrors stop before this change,
  so the introducing commit and its exact original tests could not be independently attributed in
  this session. No main-snapshot code has been ported; continue only with a documented adaptation,
  official leaf/root tests, and same-commit memory evidence.
- Earlier HPROFs are absent from this checkout; this session regenerated 100k `binary` live/post-GC
  dumps for both source JARs and analyzed them with MAT as summarized above. Raw HPROFs, JFR files,
  and MAT reports remain only in disposable session scratch, not committed artifacts. No production R8
  source or Sketchware compiler dependency changed, no experimental R8 is integrated into the app,
  and no upstream PR is open.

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
declared license. The separate diagnostic notices pin runtime source and recipe archive URLs and
retain upstream legal notices during extraction, but a complete review of every bundled OpenJDK
patch/file and a source-delivery offer for a Sketchware distribution have not been completed.
Sketchware Pro's source-available statement is not a grant to relicense its own code. No third-party
implementation code was copied. The diagnostic module remains independent; bundling the runtime
into Sketchware Pro is blocked until provenance, per-file obligations, and corresponding-source
delivery are confirmed. R8 (BSD-3-Clause), Commons Compress (Apache-2.0), and XZ for Java (0BSD /
public-domain) notices are present for the PoC.

## Environment and blockers

- Host: Linux x86-64, OpenJDK `21.0.12.1`, about 8 GiB RAM. The local SDK is `/data/workspace/android-sdk`
  (pass `ANDROID_HOME` and `ANDROID_SDK_ROOT` for each shell command); platform 37 and build tools
  36.0.0/37.0.0 are installed. SDK `adb` exists but is not on the default shell `PATH`; direct
  `adb devices -l` reports no devices. `/dev/kvm` and the local emulator binary are absent. No NDK
  change was necessary for the Java service.
- Foojay plugin and Gradle dependencies resolve online. Debug app/unit tests no longer need a
  `google-services.json`; Google Services/Crashlytics are applied only for real configuration, and
  release task graphs still require a real private file/secret. The 11-test unit suite passes with
  0 failures/skips. `:app:assembleDebug` succeeds at a 4-GiB local build limit, and
  `:app:assembleDebugAndroidTest` is built; its six worker regression tests compile but are not executed
  here.
- The standalone HotSpot app and instrumentation Java sources compile; APK/asset assembly remains
  unverified locally because of the current disk constraint. CI runs `50933568910` and `50933926431`
  provide earlier runtime evidence. Their emulator/install validation was superseded by successful
  run `50974472057`, recorded above; the basic ProjectBuilder/HotSpot gate is closed and is not being
  repeated for the R8 memory work.
- No Internet dependency was added to Sketchware's build/runtime path. Gradle CI may download
  dependencies; builds initiated by Sketchware on-device remain offline.
- `.github/workflows/r8-memory-lab.yml` runs the host-only synthetic suite against pinned R8 JAR
  checksums. It uses Google Maven artifacts for `8.11.18`/`9.4.26` and the official R8 storage
  bucket for `9.5.35`; the first CI run caught that the raw GCS packages for the older versions
  differ from the Maven JARs in the baseline. The corrected [run `50755887438`](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/50755887438)
  passed all three version jobs at 1k/10k/50k classes and a fixed 512 MiB HotSpot heap. It downloads
  only test artifacts; it does not add a runtime/build-time server dependency to Sketchware.

## Next validation gates

1. Keep A and B rejected; if revisiting either, run `tools/test.py --no_internal CallGraph` on the
   exact source patch first. B has only a local runtime overlay and lacks that official test result.
2. The corpus workflow's `workflow_dispatch` remains unavailable because its file is not on `main`;
   the matching feature-branch push still has no Actions run. A branch-local reusable-workflow
   caller is prepared in `compiler-modernization.yml`; execute it after publishing and preserve the
   branch without merging to `main`.
3. Keep the 2026-12-23 R8 9.4.26/OpenJDK 25 measurements as the first local baseline, not a CI or
   Android result. Follow up with CI after the next useful push; repeat only the unfinished
   multidex/configuration cases and retain all partial CSVs.
4. The scaled JFR profile points to `IdentityHashMap` allocation but has no R8 phase boundaries or
   source attribution. Do not patch `WorkList`, `AffectedValues`, or class initialization until a
   phase-aware profile identifies a justified candidate; A/B remain rejected.
5. Continue Android backend HotSpot measurements separately. Current Linux HotSpot results do not
   establish Android capacity or performance improvement; ART and official R8 remain the defaults.

## M4.3 follow-up — 2026-12-23

- Confirmed branch/checkpoint: `feat/compiler-modernization` at `816137b`; no earlier experiments or
  result files were replaced. The untracked `workspace/` directory was present before these edits
  and is intentionally untouched.
- Checked `GET /repos/Leonisaurov/Sketchware-Pro/actions/permissions` once; `enabled=true`. The
  available workflow list contains only active default-branch workflows, so the feature-branch R8
  workflows are not currently dispatchable. The legacy R8 source-candidate workflow is manual-only
  so ordinary edits cannot rerun rejected A/B across its old matrix. The Android app workflow no
  longer runs for changes limited to the R8 lab.
- Added `corpus/` sources for separate core/adapter JARs, AndroidX `annotation-jvm:1.9.1`, Apache
  Commons Text `1.12.0` and its resolved Maven JAR dependencies, reflection, inheritance, annotations,
  keep/obfuscation rules, and dead code. Added the existing-style mixed 10k tier and a separate
  66k-class binary tier intended to force multidex; `binary`, `wide`, `mixed`, and `deep` synthetic
  fixtures remain unchanged. The builder writes input SHA-256s and caps elapsed time, output bytes,
  per-file size, and required free space.
- `run.sh` now accepts ordered multi-JAR program/library inputs, hashes every input, records actual
  min API/initial+maximum heap/GC/header/thread settings, bounds each run, and can retain DEX only
  for structural checks.
  `heap-sweep.sh` checks at most five ascending heap points, three repetitions per point, a 30-minute
  total, 5-minute per-run ceiling, and 512-MiB result folder; it writes each attempt before continuing.
  The feature-branch workflow is configured for one corpus tier and runtime configuration, using
  pinned official R8 `9.4.26` (SHA-256
  `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`) on OpenJDK 25.
- A fresh numeric-tag query still finds `9.5.35` as the newest official stable R8 tag; its peeled
  source commit is `f581d8714500a4ea958184bb76ed0841eb452e3e`. Direct Gitiles reads of
  `CallGraphBase` and its source directory returned HTTP 400, so provenance/semantic analysis of
  `remainingDegree`/`nextWave` was not completed and no source change was copied.
- At this checkpoint, Gradle resolution, corpus generation, DEX checks, minimum heap, RSS, GC,
  HotSpot comparisons, and three-run measurements had not yet been executed because local free space
  was below the corpus builder's 1-GiB preflight and branch-specific CI was not dispatchable. The
  later M4.4 execution below supersedes this checkpoint without replacing its files or rejected
  candidates.
- No equivalent stage-boundary HPROF/JFR instrumentation has been added; the existing captures still
  cannot compare dominators across R8 stages. WorkList/AffectedValues/ClassInitializationAnalysis,
  later CallGraphBase attribution and semantics, and the complete-result R8 cache remain unmeasured
  and unimplemented. Official R8 remains the production dependency. These are explicit follow-ups,
  not inferred improvements.

## M4.3 follow-up — 2026-12-23 (corpus Actions push attempt)

- The fork `Leonisaurov/Sketchware-Pro` still has default branch `main`; the feature branch was at
  `7846e70` and advanced to `4d2318f` (`ci: capture effective HotSpot runtime flags`). The published
  commit changes `.github/workflows/r8-corpus-memory.yml`, a path explicitly included in that
  workflow's push filter. The branch and path conditions match.
- The authenticated account is `Leonisaurov`; `gh auth status` reports `repo` and `workflow` scopes.
  The repository Actions API reports `enabled=true` and `allowed_actions=all`. GitHub accepted the
  push, but there is no Actions run/check suite for `4d2318f`; only unrelated third-party check suites
  are present. The corpus workflow is absent from the default-branch workflow list.
- `gh workflow run r8-corpus-memory.yml --ref feat/compiler-modernization` returns HTTP 404 because
  the workflow is not on the default branch. This is expected for `workflow_dispatch`; GitHub's
  published event documentation says `push` workflows can run before merge, so the 404 does not
  explain why the matching push created no run. No evidence points to an incorrect branch/path
  filter, disabled repository Actions, or insufficient GitHub token scopes. The reason for the
  missing push run remains undetermined; do not make further trigger-only commits or change `main`.
- This was the initial Actions diagnosis at commit `4d2318f`; its push had no Actions run. The next
  execution and all results obtained afterward are recorded below.

## M4.4 follow-up — 2026-12-23 (corpus execution and cache experiment)

- **Actions:** Pushes for `4d2318f`, `f1a3371`, `b10f3e6` and `fb71413` produced no run; the latest
  feature-branch runs in `gh run list` are at `90cb331`. The fork is public and user-owned;
  `GET /repos/Leonisaurov/Sketchware-Pro/actions/permissions` reports `enabled=true` and
  `allowed_actions=all`, the registered caller workflow is `active`, and `gh auth status` reports
  `repo`/`workflow` scopes. Dispatching the registered `Compiler modernization Android` caller on
  `feat/compiler-modernization` returned HTTP 422: `Actions has been disabled for this repository`.
  Dispatching `r8-corpus-memory.yml` directly returns HTTP 404 because it is not registered from
  `main`. GitHub's fork documentation says workflows do not run in forks until Actions is enabled
  from the fork's Actions tab:
  [workflows in forked repositories](https://docs.github.com/actions/reference/workflows-and-actions/events-that-trigger-workflows#workflows-in-forked-repositories).
  **Owner action required:** open `Leonisaurov/Sketchware-Pro` → `Actions` and click the fork-level
  `Enable workflows` control/banner if shown; repository Settings already report Actions enabled.
  If the Actions tab is already enabled or offers no control and the 422 persists, contact GitHub
  Support with the repository, exact 422, permission API response, active workflow state, and
  missing runs for `fb71413`. Do not change the default branch or merge this feature branch to `main`.
- **Branch-local Actions route:** Added `workflow_call` to the existing corpus workflow and three
  sequential jobs in the already-registered Android workflow. A manual dispatch on the feature
  branch runs representative (`64m,96m`), then scaled (`64m,96m,128m`), then multidex
  (`128m,192m,256m,384m`); the dispatch skips unrelated emulator/ARM64 jobs but retains Android
  build/unit tests. The dispatch was attempted after publication and received the same HTTP 422
  before any job started; rerun it after the owner enables fork Actions.
- **Builder and dependencies:** Fixed `build-corpus.sh`'s invalid `df -PB1 --output=avail` invocation
  (`-P` is incompatible with GNU `df --output`). The follow-up validated the nine pre-existing
  program/dependency JARs against `corpus.sha256`; all are `OK`. A fresh Maven/Gradle corpus build
  was not run because only 395 MB remained, below the builder's 1-GiB preflight; the existing
  `/data/workspace/` corpus and `workspace/` repository data were not removed or overwritten.
- **Runtime and reproducibility:** Actual runs used official R8 9.4.26 (`870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`) and OpenJDK `25.0.5.1` on Android API 35 library inputs. The measured `tcr` scope was capped at 3 GiB; effective flags were `UseCompactObjectHeaders=false`, G1 on, Serial/Parallel off, initial heap 48 MiB, maximum heap 768 MiB, four online processors and four R8 workers. Runtime evidence is in `docs/compiler-modernization/results/r8-9.4.26-openjdk-25/runtime-defaults.txt`.
- **Corpus baseline:** `representative` (1,660 classes) completed three runs at 96 MiB after three OOMs at 64 MiB; `scaled` (11,660 classes) completed three at 128 MiB after three OOMs at both 64 and 96 MiB. `multidex` (67,660 classes) had three OOMs at 128/192/256 MiB and three successful 384-MiB runs (two from the preserved partial sweep and one follow-up); the lowest tested stable heap is 384 MiB. Each workload's DEX/mapping verifier passed, including keep preservation, dead-code removal, obfuscation and three DEX files for multidex. Detailed repeated rows are retained in the workload CSVs and `hotspot-comparison-summary.csv`.
- **HotSpot comparisons:** At fixed representative inputs, heap, G1 and four workers, compact headers enabled retained the 96-MiB minimum and lowered the median from 7.16 s / 261,852 KiB RSS / 1,027.063 ms GC to 3.90 s / 250,848 KiB / 648.943 ms; DEX stayed 121,135 bytes. Serial GC retained the same minimum and used less RSS (245,484 KiB) but was slower (8.88 s) with 5,388.292 ms GC. Reducing Xms from 48 to 32 MiB retained the 96-MiB minimum (4.71 s / 253,576 KiB); one worker retained the minimum with 6.53 s / 259,384 KiB. These are isolated preliminary comparisons, not Android results; no combined tuning was accepted.
- **JFR/profile:** Preserved the successful scaled run's 2,329,405-byte JFR at `scaled-jfr-profile.jfr` (SHA-256 `37fc1ff1a5bdfbe8c7fecf449e6c432487b4cd5690590fd03419a29645bae88f`). It contains 2,887 allocation samples and 545 execution samples; `IdentityHashMap.init(int)` accounts for 22.22% of sampled allocation pressure. GC pause view totals 1.16 s over 131 pauses. The CLI has no `--printmemoryuse`, the CPU-time-hot-methods view has no events, and the obfuscated stacks lack phase/source attribution; no internal R8 candidate is justified yet. This is whole-run profiling, not the requested phase profile.
- **Experimental cache:** The HotSpot-only result cache is already committed in `b10f3e6`; no duplicate implementation was added in this follow-up. It is gated by Gradle property `hotspotResultCacheEnabled` (default false). SHA-256 keys cover source/library/config contents, inline rules, min API, workers, R8 version/JAR, runtime release/hash and ABI; untracked file-valued ProGuard directives bypass caching. It stores all DEX files and mapping in a checksum-verified ZIP, publishes via atomic move, discards corrupt entries, removes stale temporary files and evicts least-recently-used entries above 128 MiB. Seven isolated OpenJDK 25 JUnit tests passed in this follow-up for hit/miss, key invalidation, corruption, cancellation, atomic publication, cleanup and the storage limit. Full Android Gradle integration tests were not run because of disk headroom; ART and official R8 behavior remain unchanged.
- **Current limits:** The corpus `push` workflow and branch-local dispatcher have not run on GitHub
  because Actions execution is blocked at the fork level. The exact Gradle corpus build,
  phase-specific R8 profile, Android HotSpot measurements, and internal R8 optimization experiment
  remain outstanding; no source candidate was integrated without evidence.

## M4.5 follow-up — 2026-12-23 (extended HotSpot matrix and cache audit)

- **Checkpoint and provenance:** Continued from `999c9fa` on `feat/compiler-modernization`. All
  measured inputs use official R8 9.4.26 (`870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`),
  OpenJDK `25.0.5.1`, and API 26 library inputs. The tracked summary is
  `results/r8-9.4.26-openjdk-25/hotspot-extended-comparison-2026-12-23.csv`; raw result directories
  and the original corpus under `/data/workspace/junie-r8-corpus-25.0.5/` were left intact.
- **Scaled matrix:** At 11,660 classes / 128 MiB / three samples, compact-header's strict paired
  comparison was slower by 2.52 s median, +13,760 KiB RSS, -7,168 KiB post-GC heap and -652 ms GC
  pause. Five separately blocked candidates compared `Xms32`, Serial, Serial+compact, and 1/2 workers;
  control position was rotated across blocks. Dispersion and order effects were large, so no
  combination was accepted. Rep-1 outputs for all seven configurations passed the scaled corpus
  verifier (one DEX, 360,603 bytes).
- **Multidex matrix:** At 67,660 classes / 384 MiB / three matched samples, compact headers reduced
  median time by 2.16 s and GC pause by 1.53 s, but increased median RSS by 2,124 KiB and did not
  change peak heap. Serial reduced RSS by 30,276 KiB but added 12.91 s of GC pauses; Serial+compact
  added 5.33 s of pauses. `Xms32` was near neutral, workers=1 was slower, and workers=2 had a highly
  dispersed control comparison. The separately preserved `functional-multidex-validated-2026-12-23`
  outputs for all seven configurations passed (three DEX, 8,812,967 bytes); the metrics-only matrix
  directory itself did not retain DEX/mapping files.
- **Large synthetic load:** At 200,000 classes / 512 MiB / three matched samples, compact headers
  lowered the paired GC-pause delta by 7.32 s but increased median RSS by 31,052 KiB. Candidate raw
  median time was 161.73 s versus 148.18 s for control, while the paired median delta was -6.45 s;
  this disagreement and its dispersion show order/load sensitivity. Both variants produced
  5,005,972 DEX bytes; no corpus-semantic validator exists for this synthetic input. Do not combine
  or generalize the small-corpus gains.
- **Minimum-heap sweep:** At 256 MiB, G1 control, compact headers, `Xms32`, Serial, workers=1 and
  workers=2 ended in `JAVA_OOM`; Serial+compact timed out at 300 s with 240,578 ms GC pauses. At
  288 MiB, G1 control and compact both succeeded (261.02 s and 162.62 s respectively); Serial,
  Serial+compact and `Xms32` also succeeded, while workers=1 OOMed. The workers=2 result is only one
  success at 324.02 s under a 600-s retry after an empty first result file. All variants succeeded
  in the single 320-MiB sweep. These are exploratory one-shot feasibility results with
  `PRESERVE_DEX_OUTPUT=0`, not repeated functional builds; 272 MiB was not tested. No configuration
  demonstrated a lower minimum than G1 at the tested points; the lowest repeated and functionally
  verified heap remains 384 MiB. Raw attempts are preserved under
  `/data/workspace/junie-r8-corpus-25.0.5/extended-minheap-{256,288,320}m-2026-12-23/`.
- **Runtime policy:** `HotSpotCompilerBackend` passes `-Xmx` but no GC, `-Xms`, or compact-header
  flags. Host OpenJDK 25 reports G1 enabled and compact headers disabled by default; the packaged
  Android runtime's effective flags have not been read on device. No adaptive policy was added, and
  ART, the original backend, and existing user controls remain unchanged.
- **Cache audit and tests:** `ProjectBuilder.runR8()` supplies program JARs, the effective classpath,
  rule/config files, min API and worker count. Cache keys hash ordered canonical paths and contents,
  R8 JAR/version, runtime release/hash and ABI; external file-valued ProGuard rules bypass reuse.
  ZIP checksums, cancellation, transactional output staging, size eviction and same-process writer
  serialization are covered. Cross-process lock behavior was not verified. Nine test cases are
  listed in the JUnit XML with zero failures/errors; Gradle reported the unit test and Android-test
  compile tasks `UP-TO-DATE` during this run, so they were not force-rebuilt here.
- **Real-builder integration:** `HotSpotProjectBuilderInstrumentationTest` now runs `ProjectBuilder`
  cold and repeated, deletes DEX/mapping before the cache-hit call to prove restoration, changes a
  classpath JAR/rule/source to require misses, and logs timings/fingerprints. The existing emulator
  job opts the cache in only for this integration test; the app default stays off. Instrumentation
  was not run locally; Actions remains blocked by the previously diagnosed HTTP 422, and no Samsung
  SM-G781U / Android 13 device was available.
- **R8 source profiling:** No R8 source checkout is present locally; repository searches found only
  the pinned binary and harness. The whole-run JFR still cannot attribute `IdentityHashMap` samples
  to phases/symbols. No phase markers, unminified source build, new internal candidate, or candidate
  patch was produced; rejected A/B were not revisited. Do not redistribute runtime binaries while
  licensing review is pending. Do not retry Actions or open an upstream PR until the owner resolves
  the restriction.

## M4.6 follow-up — 2026-12-24 (source blocker, cache, heap threshold, readiness)

- **Checkpoint:** Continued on `feat/compiler-modernization` from `8f68385`; existing
  benchmark/status evidence and rejected experiments remain preserved.
- **Pinned R8 source and environment:** The required source is official R8 `9.4.26`, commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`; no source checkout/build or phase instrumentation was
  attempted. The 20-GiB `/data` volume had 81,772,544 bytes free. The corpus builder's 1-GiB
  preflight alone needs 991,969,280 additional bytes. A safe isolated source/profile volume should
  have at least 10 GiB free (conservative, not measured minimum), plus JDK 11 for the source build,
  JDK 21 for profiling/MAT, and pinned `depot_tools` commit
  `5aa429223a9311d10460e5e96947e68abb591119`. Only JDK 21 is installed locally. Existing Gradle
  caches, build outputs, `/data/workspace/` corpus, and repository `workspace/` were inspected and
  preserved. Reproducible commands and phase-profile requirements are in
  `R8_SOURCE_PROFILING.md`; the current source workflow only offers the two rejected candidates and
  must not be dispatched as-is. No source-level evidence justifies a new R8 candidate; the old
  whole-run `IdentityHashMap` allocation sample is not phase attribution.
- **Minimum-heap evidence:** Added three 320-MiB runs of the same 67,660-class multidex input using
  the official R8 JAR SHA-256 `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`,
  OpenJDK `25.0.5.1`, G1, default initial heap, and four workers. All three succeeded in 229.88,
  235.78, and 248.27 seconds; each emitted three DEX files totaling 8,812,967 bytes. The existing
  corpus verifier passed separately for all three: reflection keep present, unused class removed,
  obfuscation applied. DEX and mapping SHA-256 values match across repetitions; tracked CSV,
  verification summary, and checksum manifest are in `results/r8-9.4.26-openjdk-25/`, with full
  outputs retained in `/data/workspace/junie-r8-corpus-25.0.5/functional-minheap-320m-verified-2026-12-24/`.
  This is the lowest repeatedly and functionally verified point from this follow-up, not a proven
  stable minimum; the earlier 288-MiB successes remain isolated. No broad GC/worker matrix was run.
- **Fresh cache tests:** Added a separate-JVM concurrent reader/writer regression test that requires
  overlap and byte-verifies restored DEX/mapping. The successful Gradle invocation compiled the
  changed test source and executed `:app:testDebugUnitTest` (not `UP-TO-DATE`); JUnit reports 10
  tests, zero skips/failures/errors. Existing tests cover cache hit/miss, ordered inputs, source/rule/
  dependency/version invalidation, external file-valued rules bypass, corruption, limits, cancellation,
  and atomic publication. A forced whole-task rerun was terminated by the host RAM guard before tests;
  the final successful run still executed the modified test task. Abrupt process-kill recovery and
  actual cold/cache-hit speed remain unmeasured. The Android `ProjectBuilder` integration is present
  but unexecuted; cache remains opt-in.
- **Production integration audit:** ART inline remains default; ART worker and HotSpot require
  explicit selection, and HotSpot also requires packaged runtime assets. HotSpot's budget uses
  available memory, system reserve, editor PSS outside the ART heap, configured heap, and address
  space to set `Xmx`; ART and HotSpot now cap workers to the recommendation and report requested vs.
  effective counts, with HotSpot's effective count included in cache identity and process arguments.
  Cancellation kills the reported child PID, Java OOM text is classified separately from exit 137
  (`SERVICE_DIED`), and DEX/mapping publication is staged with locking and rollback. The
  runtime archive is hash-checked on extraction, but an installed runtime tree is not fully rehashed;
  missing/corrupt runtime IO errors do not automatically select ART. These paths and editor survival
  have no physical-device evidence, so production defaults were not changed.
- **Runtime provenance and redistribution:** Pinned runtime is MorpheApp `jdk-25.0.5.1-3`, Morphe
  source commit `eea3d096264aa21048329248e1ba45b771da3ec4`, Termux package base
  `03e9cd534fced86f571412e33e5865575db9566b`; x86_64 and aarch64 binary hashes are listed in
  `RUNTIME_DISTRIBUTION.md`. OpenJDK is GPL-2.0 with the Classpath Exception; R8 is BSD-3-Clause;
  Commons Compress is Apache-2.0; XZ is public-domain/0BSD. Source/recipe archive hashes, the exact
  Morphe/Termux patch inventory, full per-file notice review, and legal confirmation of corresponding
  source obligations remain unresolved. Do not publish runtime-bearing APKs.
- **Previously successful API 35 emulator integration:** GitHub Actions run `51119302523` on
  2026-12-22 used commit `90cb331fbbcbcb3248daec1eeb036ca5d8ad3178`, before the cache implementation
  (`b10f3e6`) and expanded ProjectBuilder cache assertions (`8f68385`). Its x86_64 API 35 emulator
  run reported `OK (7 tests)`; the ProjectBuilder fixture compiled with ART and embedded HotSpot,
  produced matching 65-class DEX sets and a nonempty 3,929-byte mapping, and packaged, installed,
  and launched both generated APKs to the `HOTSPOT_PROJECT_APK_OK` marker. The reported
  `hotspotHeapBytes=2653945856` is the configured heap ceiling, not observed heap use or process
  memory. The retained artifact was `compiler-modernization-hotspot-project-builder-logs-90cb331...`
  (artifact ID `17574100750`). This is synthetic-project emulator evidence only; it does not validate
  cache behavior or speed, large-project ART OOM, ARM64, or a physical device.
- **Cache integration gate:** The current instrumentation sets the cache opt-in but conditionally
  skips its cache assertions if the build flag is false. The emulator wrapper previously required
  only the general ProjectBuilder marker. It now supports multiple required log markers and the
  workflow requires both `HOTSPOT_PROJECT_BUILDER_INTEGRATION=PASSED` and
  `HOTSPOT_RESULT_CACHE_INTEGRATION=PASSED`; the mocked-ADB regression test proves a missing cache
  marker fails. This change was pushed in `8943488`; a post-push API query showed no Actions run for
  that commit, so the change has only local regression-test verification.
- **Current Android/CI status:** As of this audit, no Actions run exists for `8acd82f`; the last
  successful ProjectBuilder emulator evidence is the earlier run above. The local SDK has no
  attached device and no emulator executable. `HOTSPOT_DEVICE_VALIDATION.md` retains the Samsung
  SM-G781U Android 13 package for real-project compilation/APK execution, ART-limit failure,
  cancellation, OOM recovery, cache invalidation, and memory capture. The normal APK workflow keeps
  `hotspotRuntimeEnabled=false`; the explicit runtime-enabled ProjectBuilder job uploads logs only.
  No runtime-bearing APK is published, and no upstream PR was opened. The prior owner-level
  `workflow_dispatch` HTTP 422 was not retried.
- **Remaining local source blocker:** The latest cross-mount check found 9,220,096 bytes free on the
  persistent `/data` volume; earlier samples during this session were 109,727,744 and 10,461,184
  bytes, so capacity is continuing to fluctuate downward. Reaching the conservative 10-GiB source /
  profile target on `/data` requires another 10,728,198,144 bytes. The alternate `/` filesystem has
  4,940,214,272 bytes free, still below that target; `/tmp` has 32,559,104 bytes and `/dev/shm` has
  4,175,638,528 bytes but is RAM-backed while only 1,740,148,736 bytes of system memory are
  currently available. Neither temporary mount is a safe durable build/profile location. The machine
  has OpenJDK 21 but not the JDK 11 source-build toolchain. Preserved caches, corpus, and build outputs
  were not removed. The pinned R8 source build, source-level profiles, and any new R8 candidate remain
  blocked; the 320-MiB host evidence above is not Android memory evidence. The six-component English
  contribution proposal is in `UPSTREAM_PROPOSAL.md`.

## M4.6 follow-up — 2026-12-24 (source profiling and fresh cache test)

- **Pinned R8 source:** Retrieved revision `bf6e13e25526b25c119a16066d5ea88c53347cfb`; the local
  source root tree matches Gitiles `b9d2f15613ce9ab5dee1c4c282d84f847643efee`. OpenJDK 11 build
  `11+28` compiled Java 11 class files (major version 55). The 51-MiB runnable source-classpath JAR
  reports `R8 9.4.26 (build engineering)` and has SHA-256
  `57dc840023d1500ce02be0bf9fafe06fdd63ec62e895f7fcc76d5c9b2be0ed7a`. The separate
  `r8-full-exclude-deps.jar` SHA-256 is `4f75e9cc83a47aa417805f68f6da859c1aea042b13024d58d573b7124920b56d`;
  it intentionally omits dependencies. Canonical full packaging and official R8 tests remain
  incomplete: the ART dependency archive (368.8 MiB) exceeded root free space (~326 MiB), and an
  offline probe later hit the host-memory guard at `:resourceshrinker:compileJava`.
- **Evidence-backed R8 candidate, rejected:** The retained patch lazily initializes the seven
  per-class identity sets in `IndexedItemTransaction`; JFR traced their map/wrapper allocation to
  source methods. On the 67,660-class multidex corpus (`-Xmx320m`, G1, four workers), baseline took
  246.50 s / 641,660 KiB peak RSS; two candidate runs took 272.95 and 269.91 s with 649,968 and
  661,180 KiB RSS. DEX verification passed, and all three DEX plus mapping hashes were byte-identical
  to baseline. Candidate median time was 10.1% slower and RSS 2.2% higher than the single baseline;
  reject it. JFR, per-stack allocation rows, CSV metrics, checksums, and the standalone patch are in
  `R8_SOURCE_PROFILING.md` and `results/r8-9.4.26-openjdk-25/`. At that candidate checkpoint, phase
  markers and retained-heap reports had not yet been collected; the later baseline phase/MAT work is
  recorded below and does not change the candidate rejection. Official R8 tests remain incomplete.
- **Fresh cache unit test:** Gradle `9.8.2` ran `:app:testDebugUnitTest --tests
  mod.pranav.build.HotSpotResultCacheTest` with an isolated tmpfs Gradle home/project cache and
  `ANDROID_HOME=/data/workspace/android-sdk`. The test task was forced to execute; JUnit XML reports
  10 tests, zero failures, errors, or skips (4.108 s). This is host unit-test evidence only; it does
  not validate ProjectBuilder integration or cache speed. Cache remains opt-in.
- **Remote CI diagnostics:** The remote branch was `a27b5cee60149e99fba67d84973fb08fb65fa121`.
  The workflow is active and the authenticated token has `repo`/`workflow` scopes; the repository
  permissions API reports `enabled=true`, `allowed_actions=all`. Its push filters include the files
  changed in `8943488`, but the newest branch runs are still the three runs for `90cb331` (two
  successes and one cancellation); no run appeared for `8943488` or later. The workflow file is
  absent from default branch `main` (contents API returned 404), so manual dispatch is not supported
  from this feature branch. No settings were changed, and no dispatch was attempted in this follow-up;
  the previously reported HTTP 422 remains unresolved.
- **Android/device status:** The SDK has `adb` but no emulator executable and no attached devices.
  No Android instrumentation, physical Samsung validation, or APK install/launch was performed.
  Existing `HOTSPOT_DEVICE_VALIDATION.md` remains the owner-run device package; production defaults
  and runtime distribution gates were not changed.

## M4.6.1–M4.6.2 follow-up — phase-level R8 memory evidence (2026-12-24)

- **Reproducible phase profile:** On pinned R8 source `bf6e13e25526b25c119a16066d5ea88c53347cfb`,
  a source-classpath control JAR (`57dc8400…`) and phase-instrumented JAR (`ec2470cc…`) ran the same
  67,660-class multidex corpus with OpenJDK `25.0.5.1`, `-Xmx320m`, G1 and four workers. Each group
  has three successful runs under the same custom JFR configuration; DEX output was 3 files /
  8,813,035 bytes and DEX/mapping files matched byte-for-byte. The custom phase observer samples
  heap/RSS every 100 ms, records GC deltas/class counts to CSV and JFR, and emits phase events. Its
  measured median overhead was +1.1% wall time and +1.7% max RSS; this is host-only. Full per-run
  data and method are in `R8_SOURCE_PROFILING.md` and
  `results/r8-9.4.26-openjdk-25/phase-memory-2026-12-24/REPORT.md`.
- **Phase ranking:** Median instrumented spans were `dex-output-write` 25.380 s / 575.1 MiB sampled
  peak RSS, graph/method preparation 14.956 s / 537.3 MiB, initial tree shaking 12.522 s / 506.8
  MiB, initial enqueuer 10.213 s / 504.6 MiB, and IR optimization 10.359 s / 537.2 MiB. Phase spans
  are nested and sampled peaks can miss short spikes; do not sum overlapping durations or treat the
  heap ceiling as total RSS. This corpus has no resource-shrinking workload, and method counts were
  not measured.
- **Retained heap:** Eclipse MAT live-Hprof reports at initial enqueuer and after IR show the system
  class loader retaining 97% and 95%, respectively. Its retained sets were 6,434,357 objects /
  227,598,552 bytes shallow initially, and 4,710,524 / 162,706,408 bytes after IR. At both
  checkpoints, 330,023 `KeepAnnotationCollectionInfo.Builder` and 330,023
  `IntermediateKeepAnnotationCollectionInfo` objects remained (7,920,552 bytes shallow each);
  about 132,211 `HashSet`s and 132,367–132,368 `HashMap`s remained. The 287,337,851-byte post-IR
  HPROF is gzip-preserved in `/data/workspace/junie-r8-deep-memory-2026-12-24/`, and both compact MAT
  reports are retained in the phase-memory result directory. The captures used distinct instrumented
  JAR hashes (`9c51dc8b…` and `b64caa2b…`) in separate runs; identical source/input/JVM settings do
  not establish same-binary object-release behavior. Survival across these checkpoints is not a leak
  finding; dominator/root paths for the annotation objects remain a follow-up.
- **Allocation attribution:** Separate baseline JFR SHA `7894ba8d…` attributed 35.581% of sampled
  weight to `Object[]`; `TaskCollection.removeCompletedFutures` was 5.106% and
  `IndexedItemTransaction.setupForTracing` 4.332%. `KeepInfo.Joiner` constructor stacks also
  sampled `HashMap`/`HashSet` creation, making empty per-joiner reason collections a narrow candidate
  to test. JFR weights are sampling estimates, not exact allocated or retained bytes.
- **KeepInfo candidate — exploratory, not accepted:** Candidate JAR SHA `7065bba1…` completed one
  full-corpus run (75.81 s, 548,852 KiB max RSS, 11,367.656 ms GC pause), compared with 65.86 s,
  579,712 KiB and 10,006.988 ms control medians. That single run was 15.1% slower, 5.3% lower RSS,
  and 13.6% higher GC pause; all three DEX files and mapping were byte-identical and corpus
  verification passed. It is insufficient to claim benefit or regression. The source/JAR transformer
  and isolated candidate-test init script are retained, but a fresh build after finalizing the recipe
  was blocked by the `tcr` memory reserve. A second attempt ended without a result row; its empty JFR,
  header-only results, and partial GC log are preserved at
  `/data/workspace/junie-r8-deep-memory-2026-12-24/keepinfo-lazy-candidate-r2-incomplete/`, with
  termination cause unknown. The focused official `WhyAreYouKeepingTest` did not execute:
  `:testbase:assembleDepsJar` could not resolve the missing `jdwp-tests` archive. No official R8 test
  passed in this follow-up, and the candidate is not proposed upstream.
- **Remaining blockers / preservation:** A post-write HPROF was generated but its MAT analysis did
  not complete; the initial-enqueuer raw HPROF was not preserved, though its report was. After
  preserving the 108-KiB incomplete attempt, `/data` had 40 MiB free; no further build or large
  artifact copy is safe. The successful candidate run and compressed HPROF remain outside Git under
  `/data/workspace`; no Android device, new Actions run, R8 upstream PR, production-default change,
  or runtime-bearing APK is claimed.

## M4.7 follow-up — production failure safety and reproducible device evidence (2026-12-24)

- **Checkpoint and preservation:** Local and remote `feat/compiler-modernization` both resolve to
  `e0946bf34dc7aa6f0fe58e38f78c17d7a9e0c084`. The worktree also contains unrelated
  `workspace/`, `hotspot-runtime/build/`, and `tools/r8-memory-lab/corpus/build/` artifacts; they are
  preserved and excluded from this change.
- **Production reliability fix:** `CompilationFileStaging.cleanupFailedOutputs()` now recovers an
  interrupted publish and deletes only staged output, rather than deleting the last successfully
  published DEX and mapping. D8 now also writes into the transaction's staged directory and publishes
  only after successful compilation; a failed shrinker fallback leaves the prior DEX/mapping intact.
  The ProjectBuilder emulator test forces a D8 error with a malformed class and verifies both prior
  outputs. This is a distinct failure-safety change, not the completed staging-concurrency fix; it is
  awaiting remote execution.
- **Production worker adaptation:** ART inline, isolated ART, and HotSpot now clamp R8 worker counts
  to the existing memory recommendation while preserving the configured count as an upper bound.
  Requested/effective counts cross worker IPC, appear in diagnostics/JSON, and HotSpot uses the
  effective count in both R8 arguments and cache identity. This is a production candidate, not a
  measured memory/runtime win; matched device timing and pressure tests remain required.
- **ProjectBuilder evidence setup:** The Android integration test now places the same dependency JAR
  on the classpath before both ART and HotSpot runs. It records R8-stage cold/repeat timings, requested
  and effective workers, output fingerprints, cache misses for dependency/rule/min-API/source changes,
  D8 fallback failure preservation, and result-cache directory bytes, then emits JSON. This remains a
  generated fixture, not a representative user-project benchmark; peak heap, compiler/application/
  combined PSS, and GC overhead are explicitly null, while completion snapshots and heap ceilings are
  labeled separately. `results/production-device-run-template.json` keeps all not-yet-measured
  real-device values null.
- **Actions gate and budget:** `origin` is the public fork `Leonisaurov/Sketchware-Pro`; the latest
  visible Compiler Modernization run (ID `51119302523`) took 8m10s, while the separate R8 memory
  experiment was cancelled after 6h. Repository lookup for the new artifact-specific variable
  `SKETCHWARE_HOTSPOT_ARM64_DEVICE_TEST_LEGAL_APPROVAL` returned 404. Actions-policy access returned
  403 and the usage endpoint 404, so available minute/concurrency quotas and allowed-action policy
  could not be verified. Organization-level variable inspection also returned 403 (`admin:org`
  required), so the combined `vars` context is not fully known. The ARM64 upload job is hard-disabled
  in this branch; an authorized maintainer must finish legal review and verify settings before
  explicitly enabling it. No scope escalation or large campaign was requested/launched. Any eventual
  artifact is one-day retention and requires approval.
- **Current validation:** The instrumentation-wrapper regression test, Bash syntax checks, JSON/YAML
  parsing, and `git diff --check` passed locally. No Gradle build was attempted because only 93 MiB
  remained on `/data`. The implementation is pushed, but no run was created: GitHub does not register
  the feature-branch compiler workflow because it is absent from `main`, and dispatching its
  historical workflow ID `463036908` against the feature branch returned HTTP 404. The only
  registered Android CI workflow is main-only and contains a `host`-branch push step, so it was not
  dispatched; a safe feature-branch Android test remains blocked until an authorized maintainer
  exposes a suitable workflow. Physical Samsung validation, real-project capacity/cache results,
  peak memory, and production baseline rows remain unmeasured.
- **Related source research:** Fixed-revision Morphe identity, process-isolation architecture,
  non-equivalent APK-patching workload, and license caution are documented in
  `UPSTREAM_PROPOSAL.md`. No Morphe code was copied, no physical result is claimed, and no production
  default or runtime distribution was changed.

## M4.8 follow-up — host validation and device package (2026-12-24)

- **Checkpoint:** Code validation ran on exact commit `767a02788326b4f20f35f34405573fb04940b751`.
  The device-package/status-only follow-up was committed and pushed as `4e4869eecf132c2bf2c1fd5fb20115bc5d792f6f`;
  `origin/feat/compiler-modernization` resolves to that SHA, with no production code changes after
  the tested commit. Existing untracked `workspace/`, `hotspot-runtime/build/`, and
  `tools/r8-memory-lab/corpus/build/` contents were preserved.
- **Safe CI investigation:** In the pushed fork `Leonisaurov/Sketchware-Pro`, Compiler modernization
  workflow ID `463036908` is active and its feature-branch file has scoped push,
  `pull_request` to `main`, and `workflow_dispatch` triggers; the default-branch contents API returns
  404 for that file. Direct dispatch to `feat/compiler-modernization` returned HTTP 422,
  `Actions has been disabled for this repository`, while the same fork's permissions API reported
  `enabled=true`, `allowed_actions=all`, and the account had repository admin permission. The
  contradiction remains unresolved. The documentation-only push does not match the workflow's
  code-path filters; the most recent listed run remains ID `51119302523` on old commit `90cb331`.
  No new run ID exists and no settings changed. The workflow and its reusable R8 corpus job contain
  no branch-push/release step; the HotSpot ARM64 runtime artifact job remains hard-disabled pending
  legal review.
- **Unit tests:** With Gradle `9.8.2` and host JDK `21.0.12.1`,
  `:app:testDebugUnitTest` passed on the checkpoint: 29 tests, 0 failures, 0 skips. This includes
  9 `CompilationFileStagingTest` cases (transaction recovery, prior-output preservation, and
  concurrency), 8 `BuildMemoryBudgetPolicyTest` cases (pressure and worker limits), 10
  `HotSpotResultCacheTest` cases (identity, integrity, cancellation, and publication), and 2
  cancellation-policy cases. The Gradle report is under `app/build/reports/tests/testDebugUnitTest/`.
  The repository's 4-GiB Gradle heap exceeded the local test cgroup; a command-line 1.5-GiB heap,
  512-MiB metaspace cap, one worker, and in-process Kotlin compilation allowed the real task to pass
  without changing project build settings.
- **Android integration compile:** `:app:assembleDebugAndroidTest` passed in 53 seconds and compiled
  `HotSpotProjectBuilderInstrumentationTest` plus its generated fixture. It was not installed or
  executed. `adb` is absent, no emulator executable is installed, and no physical device is attached;
  therefore no current IPC, D8 fallback, generated APK execution, cache integration, or Samsung
  instrumentation result is claimed. The wrapper regression test, Bash syntax checks, and
  `git diff --check` also passed.
- **Memory evidence boundary:** Existing host-only evidence remains in
  `results/r8-9.4.26-openjdk-25/`: three repeated 67,660-class multidex runs at `-Xmx320m` passed
  functional verification, and the 2026-12-23 comparisons exercise multiple heaps/workers on
  OpenJDK 25. The phase profile is also host-only. These are CLI R8/corpus measurements, not matched
  complete Sketchware production-baseline versus memory-aware ART/HotSpot tests; no new capacity
  result or accepted optimization was produced in this follow-up. The previously rejected and
  inconclusive candidates were not rerun.
- **Device package:** `HOTSPOT_DEVICE_VALIDATION.md` now specifies real small/medium/large workload
  selection, fixed-input backend comparisons, per-tier JSON from the existing unmeasured template,
  live PSS/logcat collection, honest null GC/peak fields, and failed-build recovery. It remains an
  owner-run procedure, not a physical measurement. ART remains the production default, HotSpot stays
  experimental, and runtime-bearing APK distribution remains disabled.
- **Disk and artifacts:** To create bounded test headroom, only the ignored project-generated JDK 17
  and JDK 25 downloads under `build/r8-test-toolchains-20261224/` were removed; they are replaceable
  toolchains, not benchmark outputs. `/data/workspace` profiles/corpora and other untracked trees were
  not touched. 785 MiB remained on `/data` after the test builds.

## M4.9 follow-up — runtime flag guard and current CI validation (2026-12-24)

- **Starting checkpoint and preservation:** Work began at `6701dcd1225d66c11aeac9dc99c58fe68196e56d`
  on `feat/compiler-modernization`; `origin/feat/compiler-modernization` matched that SHA. The
  tracked tree was clean. Existing untracked `hotspot-runtime/build/`,
  `tools/r8-memory-lab/corpus/build/`, and `workspace/` were preserved.
- **JDK-specific runtime arguments:** `HotSpotCompilerBackend.buildArguments()` already gated
  `-XX:+UseCompactObjectHeaders` on runtime-release metadata beginning `jdk-25.` and passes the
  resulting arguments to `HotSpotProcessRunner`; ART uses a separate backend. The condition is now
  extracted as `shouldEnableCompactObjectHeaders()` and covered for the pinned `jdk-25.0.5.1-3`,
  another JDK 25 string, JDK 24/26, unknown, and null metadata. This verifies the selection rule, not
  that an Android JVM accepted the flag. No backend default, runtime packaging, or APK distribution
  changed.
- **Focused host tests:** Gradle `9.8.2` / host JDK `21.0.12.1` command
  `ANDROID_HOME=/data/workspace/android-sdk ANDROID_SDK_ROOT=/data/workspace/android-sdk tcr -c 4 -m 2G -r 512M ./gradlew --no-daemon --max-workers=1 -Dorg.gradle.jvmargs='-Xmx768m -XX:MaxMetaspaceSize=384m' -Dkotlin.compiler.execution.strategy=in-process :app:testDebugUnitTest --tests mod.pranav.build.HotSpotCompilerBackendTest --tests mod.pranav.build.HotSpotRetryPolicyTest --tests mod.pranav.build.CompilationFileStagingTest`
  passed: 13 tests, 0 failures, 0 errors, 0 skipped (1 backend-flag, 2 retry-policy, 10 staging).
  One earlier, broader task attempt was terminated by `tcr` after system available memory crossed its
  configured reserve before JUnit started; the successful incremental run is the reported result.
- **Current Actions state:** The workflow file is present on the feature branch but the GitHub
  default-branch contents API returns 404 for
  `.github/workflows/compiler-modernization.yml` on `main`. Workflow ID `463036908` is listed as
  active and the repository permissions API reports `enabled=true` / `allowed_actions=all`, but a
  direct dispatch to `feat/compiler-modernization` still returns HTTP 422:
  `Actions has been disabled for this repository`. GitHub reports no run or check for
  `6701dcd1225d66c11aeac9dc99c58fe68196e56d`; the latest completed Compiler Modernization run remains
  `51119302523` on `90cb331fbbcbcb3248daec1eeb036ca5d8ad3178`. No workflow settings, default branch,
  or repository security controls were changed. An authorized owner must reconcile effective
  repository/organization Actions policy before a feature-branch push or dispatch can provide CI
  evidence.
- **Unverified integration:** This host has JDK `21.0.12.1`, no `adb`, no emulator executable, and
  no attached device. No Android execution of the pinned JDK 25 runtime, command-line acceptance,
  HotSpot OOM retry, retry failure, signal/cancellation guard, generated APK behavior, or physical
  device behavior was run. Existing emulator results predate `6701dcd` and are not evidence for its
  retry path. No new performance or real-project measurements were made.
- **Next priorities:** After Actions is restored without changing `main`, run the existing API 35
  ProjectBuilder integration workflow on the feature branch and add a controlled end-to-end child
  OOM/retry fixture covering staged-output reset, one-worker retry, retry failure, cancellation, and
  preservation of published DEX/mapping. Then run the small/medium/large real-project matrix and
  physical ARM64 checks only with authorized runtime artifacts.

## M4.10 follow-up — controlled desktop child OOM and retry lifecycle (2026-12-25)

- **Checkpoint and preservation:** Work started at `1fde1201ebf1a9c86dda506380f59fa26fb1ba49` on
  `feat/compiler-modernization`; `origin/feat/compiler-modernization` matched that SHA. Existing
  untracked `workspace/`, `hotspot-runtime/build/`, and `tools/r8-memory-lab/corpus/build/` artifacts
  were preserved.
- **Production failure classification:** `HotSpotRetryPolicy` now requires a positive, non-signal
  child exit and both an `OutOfMemoryError` diagnostic and an eligible `Java heap space` or `GC
  overhead limit exceeded` message. Metaspace, unrelated errors, bare heap-space text, and signal
  exits are excluded. The extracted `HotSpotRetryExecutor` is the retry loop used by
  `HotSpotCompilerBackend`; it checks cancellation, invokes the production classifier/policy, resets
  staging, limits retry count to one, and returns the final child result for backend diagnostics.
- **Genuine child-process OOM evidence:** The new desktop-JVM fixture runs separately with
  `-Xms8m -Xmx32m -XX:+UseSerialGC`, reports its actual `Runtime.maxMemory()`, writes partial staged
  files, then attempts a 64-MiB byte array. The integration test observed exit status `1`, a heap
  maximum no greater than 33,554,432 bytes, and the JVM diagnostic
  `java.lang.OutOfMemoryError: Java heap space`; it passed those values through the production
  classifier and retry policy. This is a genuine child JVM heap failure, not a parent-JVM OOM or a
  mocked OOM message.
- **Lifecycle and output integrity:** Four host integration tests cover the first eligible failure,
  production-loop staging reset, one-worker fixture retry and publication of two
  checksum/signature-validated minimal DEX fixtures plus mapping; a second genuine child OOM stopping
  after one retry and cleaning staged files; signal cancellation with child termination and staged
  cleanup; and syntax-error-style, missing-dependency-style, and invalid-configuration child exits
  that do not retry. Previously published DEX/mapping bytes remain unchanged on initial failure,
  retry failure, and cancellation.
  The fixture receives worker-count metadata `4` then `1`; it does not run R8 or create actual parallel
  compiler workers. Existing `CompilationFileStagingTest` also passes its ten transaction,
  consistency, preservation, interruption-recovery, and concurrency cases. Fixture success output is
  not an R8 compilation.
- **Validation:** Gradle `9.8.2` / host JDK `21.0.12.1` command
  `ANDROID_HOME=/data/workspace/android-sdk ANDROID_SDK_ROOT=/data/workspace/android-sdk tcr -c 4 -m 2G -r 512M ./gradlew --no-daemon --max-workers=1 -Dorg.gradle.jvmargs='-Xmx768m -XX:MaxMetaspaceSize=384m' -Dkotlin.compiler.execution.strategy=in-process :app:testDebugUnitTest --tests mod.pranav.build.HotSpotCompilerBackendTest --tests mod.pranav.build.HotSpotRetryPolicyTest --tests mod.pranav.build.HotSpotRetryLifecycleIntegrationTest --tests mod.pranav.build.CompilationFileStagingTest`
  passed **18 tests, 0 failures, 0 errors, 0 skipped** (1 backend metadata, 3 policy, 4 child
  lifecycle, and 10 staging). `git diff --check` also passed. This is host JDK integration evidence,
  not Android runtime or bundled HotSpot backend evidence: the production process runner requires
  Android `/system/bin/sh` and its packaged runtime, so the test invokes the host JVM through the
  exact `HotSpotRetryExecutor` used by the backend, but does not invoke
  `HotSpotCompilerBackend.compile()` or `HotSpotProcessRunner`.
- **Backlog and next measurement:** D8 still compiles into `CompilationFileStaging` and publishes only
  on success; the existing cache suite covers key identity/order, complete restore, corruption,
  cancellation, cross-process/concurrent publication, and eviction. The worker recommendation
  remains a memory-budget heuristic without matched real-project pressure data. The pinned synthetic
  67,660-class R8 profile ranked `dex-output-write` highest at 25.380 seconds, but does not establish
  a Sketchware project bottleneck; prior device evidence also shows fewer workers are not universally
  faster or lower-memory. Next, run the documented small/medium/large real-project matrix on an
  authorized device, measuring effective workers, available/peak memory, R8/D8 phase times, cold/hit
  cache correctness, dependency counts, and output hashes before proposing changes for worker
  allocation, duplicate processing, or large dependency graphs.
- **External validation blockers:** No Actions dispatch was repeated; the documented effective
  repository/organization Actions policy failure still requires an authorized owner to resolve. No
  `adb`, emulator, or authorized physical Android device is available here, so production runner
  cancellation, packaged-JDK OOM recovery, D8/HotSpot instrumentation, generated APK behavior, ARM64,
  and real-project tiers remain unvalidated. ART remains the production default, HotSpot remains
  experimental, and runtime distribution is unchanged.

## M4.11 follow-up — transactional D8 merge output (2026-12-25)

- **Checkpoint and inputs:** Work started at `869ccf5a401dd2aa8c84a043414b1289e0591d58` on
  `feat/compiler-modernization`. No `.swb` or `.sws` projects are present in the repository; the
  repository `workspace/` contains only Eclipse metadata. `/data/workspace` contains the Android SDK
  and R8 source/corpus profiling artifacts, not Sketchware project snapshots. The documented
  small/medium/large real-project tiers and JSON template exist, but no tier has a measured real
  project result.
- **D8 publication fix:** `ProjectBuilder.dexLibraries()` previously deleted the current DEX files
  before running D8 directly in the published output directory. It now compiles into the existing
  `CompilationFileStaging` transaction and publishes only a nonempty, ordered indexed DEX set after
  success. The Android API 21+ fallback passes ordered R8/library DEX inputs directly to APK
  packaging rather than deleting/copying over root-level outputs. `buildApk()` remembers whether its
  DEX list was explicit before removing the primary path, preventing a one-file staged result from
  triggering legacy root-directory enumeration. ART remains the default; HotSpot and runtime APK
  distribution are unchanged.
- **Executable tests:** `StagedDexCompilationTest` runs the app-pinned D8 library on the desktop JDK
  against a compiled test class, verifies the published `dex\n` header, then supplies malformed DEX
  input and verifies the D8 failure preserves the previous output byte-for-byte. Its other cases
  cover successful replacement/order, empty output, staging reset/cleanup, and prior-output
  preservation. `HotSpotProjectBuilderInstrumentationTest` now also contains actual D8 success and
  malformed-input preservation checks against its generated project fixture; this test source was
  compiled but not executed on Android.
- **Validation:** Gradle `9.8.2` / OpenJDK `21.0.12.1` ran
  `:app:testDebugUnitTest --tests mod.pranav.build.StagedDexCompilationTest --tests mod.pranav.build.CompilationFileStagingTest`
  and `:app:assembleDebugAndroidTest`: **14 tests passed, 0 failures, 0 errors, 0 skipped** (4 D8
  staging, 10 shared staging); Android-test APK assembly succeeded. This is host-D8 and Android
  source-compilation evidence, not Android execution or a real Sketchware project build.
- **Measurements and backlog:** No performance comparison was run because there is no real project
  input and this change is a reliability correction, not a claimed optimization. The existing pinned
  synthetic 67,660-class R8 profile (OpenJDK 25, `-Xmx320m`, four workers) measured DEX output write
  as its longest phase at `25.380 s` of `65.86 s` total; it is not evidence that real Sketchware
  projects are DEX-write-bound. ART receives `ProguardHandler.getR8Threads()` (all available cores
  unless configured), while HotSpot applies the memory-budget worker cap; no matched project
  measurements justify tuning either. Next priority is to obtain frozen small/medium/large real
  project snapshots and an authorized ARM64 device, then capture matched backend, phase, worker,
  peak-memory, cache, dependency, and output-hash data before selecting a performance change.
- **Remaining blockers:** `adb` is unavailable and no emulator or authorized device is connected;
  Android instrumentation and generated APK installation/launch remain unverified. The previously
  documented effective GitHub Actions policy block remains unresolved; no new dispatch was attempted.

## M4.12 — compiler observability and frozen-project harness (2026-12-26)

- **Checkpoint and preservation:** Work started at `3c3eafc121c4c7106ad6570f7e5154d7411986eb` on
  `feat/compiler-modernization`, matching the reported checkpoint. Existing untracked
  `hotspot-runtime/build/`, `tools/r8-memory-lab/corpus/build/`, and `workspace/` were preserved.
- **Published-output consumers:** Debug APK installation and signature inspection both use
  `DesignActivity.snapshotCommittedApk()`, which now records reader-wait and snapshot timings against
  the last successful build. D8/R8/HotSpot, mapping use during bundle assembly, and APK/AAB packaging
  run while the build transaction is held. Source export and hidden workspace cleanup now take a
  maintenance transaction before recursive deletion and restore the prior committed generation;
  no remaining raw published-artifact content reader was found. Existence-only checks do not read
  artifact contents.
- **Instrumentation:** Added best-effort per-build JSON records with schema version 1, build UUID,
  toolchain/backend/result metadata, lifecycle and compiler invocation durations/counts, parent
  process RSS/PSS/heap/ART-GC boundary samples, D8/R8 input/dependency/output counts where exposed,
  observed R8 executor concurrency, HotSpot requested/effective workers, heap budget, retry and child
  exit data, cache hit/miss/reuse/invalidation timings, transaction lock/wait/snapshot/journal/
  manifest/publication/commit/recovery timings, project D8/R8 DEX output inventory, packaged APK/AAB
  DEX-entry inventory, and APK/AAB/mapping/DEX-set hashes.
  D8 internal worker count, R8 class count, HotSpot compact-header activation, child JVM RSS/PSS/heap,
  and unsampled peak memory remain explicitly null. Android-only PSS/ART GC values degrade to null
  when the runtime API does not expose them. No credentials, source contents, or absolute paths are
  written.
- **Validation harness:** Added the externally supplied frozen-project manifest and runner under
  `tools/compiler-validation/`. It verifies input SHA-256 values, rejects traversal/symlinks, checks
  snapshot fingerprints before/after, executes a caller-provided build wrapper, validates the
  instrumentation schema, and records artifact hashes. Baseline/candidate runs share a manifest
  digest and comparison-group label. Four harness tests use only explicitly `synthetic` fixtures;
  no real Sketchware project snapshots are present or claimed.
- **Fresh host validation:** Gradle `9.8.2` / host JDK `21.0.12.1` command
  `ANDROID_HOME=/data/workspace/android-sdk ANDROID_SDK_ROOT=/data/workspace/android-sdk tcr -c 3 -m 2G -r 256M ./gradlew --no-daemon --max-workers=1 -Dorg.gradle.jvmargs='-Xmx768m -XX:MaxMetaspaceSize=384m' -Dkotlin.compiler.execution.strategy=in-process :app:testDebugUnitTest --tests 'mod.pranav.build.*Test'`
  passed **72 tests, 0 failures, 0 errors, 0 skipped** across ten suites. The HotSpot
  `HotSpotCompilerBackendTest`, `HotSpotResultCacheTest`, and
  `HotSpotRetryLifecycleIntegrationTest` subset passed again after the final HotSpot timing change.
  The harness command
  `PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s tools/compiler-validation -p 'test_*.py' -v`
  passed **4 tests**; all three JSON schema files parsed successfully and `git diff --check` passed.
- **Device, CI, and performance evidence:** The one device check found `adb` unavailable; no Android
  device/instrumentation run was possible. No GitHub Actions dispatch was attempted. There are no
  real-project baseline/candidate results, no quantitative production instrumentation-overhead
  comparison, and no performance improvement claim. Next bottleneck priorities remain actual D8/R8
  phase costs and worker use, child/parent memory pressure, cache reuse, dependency work, and
  transaction/packaging costs from matched real-project snapshots on an authorized ARM64 device.

## M4.13 — observability validation and corpus discovery (2026-12-26)

- **Checkpoint and preservation:** Work started at
  `037882a170d59d00936cc77b155fcb39e0a83ff3` on `feat/compiler-modernization`. The pre-existing
  untracked `hotspot-runtime/build/`, `tools/r8-memory-lab/corpus/build/`, and `workspace/` paths
  remain untouched.
- **Measurement corrections:** R8 invocation timing now starts after its telemetry-start callback;
  total build duration stops after the final memory boundary. Dependency counts identify the latest
  non-merge compiler invocation. HotSpot's R8 `--thread-count` is `configuredWorkers`, not effective
  or observed concurrency; the R8 fixed pool capacity is separate from task-lifecycle-observed
  concurrency, and top-level values identify their compiler. HotSpot cache state stays null when a
  lookup was skipped/failed; unknown hit/miss/invalidation outcomes are counted separately and do
  not become zero. Confirmed-miss process duration is no longer labeled input-processing time.
  Parent RSS/PSS/ART heap remain separate from child-JVM memory; unsampled peaks stay null.
- **Transaction and artifact validation:** Lock wait records a measured zero when acquisition does
  not block. The external harness now requires complete successful instrumentation, unchanged input,
  valid APK/AAB ZIP integrity, exact SHA/size agreement with every expected and reported published
  artifact, and transaction-compatible DEX-directory hashing. Unmanifested published outputs make a
  run inconclusive/failing instead of being silently ignored.
- **Synthetic harness evidence:**
  `PYTHONDONTWRITEBYTECODE=1 tcr python3 -m unittest -v test_validate_snapshot.py` passed **13/13**
  host tests. The synthetic APK/AAB are archive-shaped fixtures only. Registry, result, manifest, and
  observability JSON documents parsed; `git diff --check` passed. No automatic speedup field is
  produced; repeated tests compare immutable input/artifact fingerprints only.
- **Public input candidate:** The pinned upstream tree at commit
  `6d3ca44df4f474aea262429023627d78e1859971` contains `source/sketchware-pro/OpenCore v1.0.2.swb`
  (Git blob SHA-1 `79a7f39b50100ab3dffb86fc577fbf9948265825`). The in-memory streamed archive was
  225,809 bytes, SHA-256
  `420d403c12ad6ec9740528f57079eaea546d5aba74532b7fad0b208f26c8b21d`, and passed ZIP CRC
  validation. Root `LICENSE` is AGPL-3.0 (blob SHA-1
  `0ad25db4bd1d86c452db3f9602ccdbe172438f52`). Four custom blocks, empty local-library/permission
  arrays, minSdk 21, targetSdk 33, Java 11, and D8 were decoded. Four AdMob-pattern matches were
  the same standard test ID; selected Google API-key/AWS/private-key patterns had no matches.
  Activity/view/logic records and dependency activation states remain opaque, so this is an
  **unclassified external-only candidate**, not a small-tier benchmark. No binary was stored here;
  no medium/large licensed project was verified.
- **Overhead and bottleneck evidence:** A pre-existing desktop R8 profiler study reports control vs
  profiler medians of 65.86 vs 66.58 s wall time (+1.1%), 579,712 vs 589,528 KiB sampled max RSS
  (+1.7%), and 10,006.988 vs 10,549.268 ms GC pause (+5.4%) over three runs per condition. This is
  synthetic 67,660-class/JFR profiler evidence, not `BuildObservability` or Android telemetry. A
  deterministic 5-warm-up/20-pair host overhead test and independent `/proc/self/status` RSS test
  were added but not executed; no instrumentation-neutrality or allocation claim is made. With no
  decoded/imported real project, no next compiler bottleneck is evidenced; the next priority remains
  a safe payload decoder/device import and an authorized medium/large corpus, not optimization from
  the synthetic class benchmark.
- **Executable checks and limitations:** Compiled `CompilerInvocationMetrics.java` and
  `BuildDiagnostics.java` against API 35 `android.jar` with `javac -source 8 -target 8` (success;
  obsolete source/target warnings only). Android unit/instrumentation tests and the overhead test
  were not run: `ANDROID_HOME`, `ANDROID_SDK_ROOT`, and project `local.properties` are unset, and
  available memory was about 1.8 GiB, leaving under 0.8 GiB above the documented 1 GiB `tcr` reserve.
  No Android-device, CI, or real-project build evidence is claimed.

## M4.14 — sampled build memory and constrained D8 fallback path (2026-12-26)

- **Checkpoint and preservation:** Work started at `d9eac52a6106df69a4e5c26dd3cedd4145e78017` on
  `feat/compiler-modernization`. Existing untracked `workspace/`, `hotspot-runtime/build/`, and
  `tools/r8-memory-lab/corpus/build/` contents were preserved.
- **Memory measurement:** `BuildObservability` now starts one shared, daemon-backed sampler after
  the project artifact transaction is acquired and stops it during build finalization. At a nominal
  one-second cadence it samples parent-process RSS/PSS, ART/JVM heap used, and allocated native
  heap, retaining bounded scalar maxima, count, timestamps, and last build boundary rather than a
  per-sample history. These are sampled maxima, not continuous peaks; brief spikes may be missed.
  HotSpot child-process RSS/PSS/heap and cgroup counters remain unavailable, so ART and HotSpot
  memory use still cannot be compared meaningfully from this instrumentation.
- **Fallback assertions:** The existing API 35 Billing `ProjectBuilder` instrumentation now has an
  opt-in constrained mode that enables the R8 shrinker in the Billing fixture, records the actual
  ProjectBuilder pre-JAR and R8Compiler budget decisions, requires the app-process pre-JAR gate to
  reject R8 and D8-only execution, verifies the saved rejection diagnostic and absence of
  `classes.jar`, checks sampler completion and transaction DEX contents, then uses the existing
  APK install/launch/UI smoke path. The instrumentation process's own budget is retained only as
  context, not admission evidence. Enabling R8 is fixture setup only; the memory budget and compiler
  decision are not forced. The workflow captures guest `/proc/meminfo` and preserves the prior 6-GiB
  ART and HotSpot baselines.
- **Artifact semantics:** Packaged DEX matched to the active build transaction is now labeled
  compiler-neutrally as `project_build_transaction`; the observed compiler backend and invocation
  counts distinguish R8 from D8 fallback. Legacy R8-specific V1 labels remain accepted for older
  records. This prevents a successful D8 fallback from being misreported as R8 output.
- **Validation:** Bash syntax, instrumentation-evidence wrapper tests, the nine Billing APK analyzer
  tests, JSON parsing, workflow YAML parsing, and `git diff --check` passed. The remote dispatch
  `52016800828` passed Android build/unit tests and APK assembly, but its Billing test used a fixture
  with shrinking disabled; the compiler ran R8 (`r8=1`, `d8=0`) and therefore did not exercise the
  fallback. It sampled 86 parent-process intervals over an 88-second build: sampled PSS peaked at
  about 992 MB and sampled heap at about 604 MB; R8 ran for about 51.6 seconds. These are sampled
  maxima, not continuous peaks. The instrumentation-process budget snapshot showed about 988 MB
  available and `mayStartCompilation=false`, but is not the app-process decision. `dumpsys meminfo`
  ran after the app exited and returned “No process found”; actual guest `MemTotal` was not retained,
  so that run is not accepted as proof of a 1-GiB emulator. R8 fixture setup, process-specific
  decision telemetry, guest memory capture, and failure-record capture are corrected; another
  Android run is required. No local Gradle build ran: this VM has no configured Android SDK, about
  1.3 GiB available memory, and about 996 MiB disk space. The fork's prior run for the starting SHA
  was successful (`52012958975`).
- **Prioritized continuation:** (1) execute and retain evidence from the 1-GiB end-to-end fallback
  run; (2) add parent/child/cgroup peak counters where Android exposes them and measure the sampler's
  overhead; (3) investigate shared reservations/overcommit for concurrent builds and add changing-
  memory, cancellation, stale-staging, and reservation-release coverage; (4) tune worker or admission
  policy only after matched device measurements. No worker count or admission threshold was relaxed.

## M4.15 — admission decision telemetry and guest-memory verification (2026-12-26)

- **Checkpoint:** Continues from pushed `87a69a0915f9d68350b030e875f27a981f29c855` on
  `feat/compiler-modernization`; the earlier sampling/fallback commits are already present on
  `origin`. No user workspace or existing untracked build artifacts were changed.
- **Decision observability:** The build record now includes the full relevant budget inputs and
  result (`lowMemory`, threshold, available/total memory, process outside-heap estimate, reserves,
  ART/HotSpot heap limits, address-space cap, architecture, processors, worker recommendation, and
  admission outcome) for both the ProjectBuilder pre-JAR gate and the R8 compiler-backend gate.
  The gates remain separate, time-specific estimates and are not reservations.
- **Constrained test reliability:** The Billing experiment no longer treats a budget snapshot from
  the instrumentation runner as the app's decision. It requires the recorded app-process pre-JAR
  gate to reject R8, D8-only invocation, no generated `classes.jar`, rejection diagnostics, and a
  valid transaction/APK/install/launch path. The wrapper captures guest `/proc/meminfo` and refuses
  the “1.5-GiB” label if guest `MemTotal` exceeds 1792 MiB; available memory is retained when the
  guest exposes `MemAvailable`.
- **Validation:** Shell syntax, the instrumentation-evidence wrapper tests, all 9 Billing APK
  analyzer tests, JSON parsing, workflow YAML parsing, and `git diff --check` pass. The local Android
  Gradle build remains unrun because this VM has no configured SDK and limited RAM/disk. This latest
  commit's Android build/unit tests, R8 worker instrumentation, and ART/HotSpot integration passed.
  API 35 and 29 constrained attempts stopped at the strict RAM guard after their guests raised the
  1024-MiB request to 2560 and 2048 MiB. API 26 booted at 1536 MiB, with `/proc/meminfo` reporting
  `MemTotal=1530892 KiB` and `MemAvailable=971532 KiB`; the RAM guard passed and the Billing build
  ran. Resource compilation completed, but Java compilation failed with 62 unresolved
  `com.torun.hero.R` references; no budget decisions or compiler invocations were observed, so this
  is not fallback evidence. The test now reports its compile error before asserting a compiler path
  and records whether the package-specific AAPT `R.java` was generated. API 35 Billing baselines
  remain intact.
- **Next:** Push the diagnostic-test correction and determine whether API 26's AAPT output is absent
  or misplaced. Do not infer D8 fallback from the failed build. Once Java compilation succeeds,
  verify the production pre-JAR budget decision, D8-only invocation, transaction/APK validity, and
  install/launch result; then continue with child/cgroup sampling, sampler overhead, and
  concurrency/reservation lifecycle evidence.

## M4.16 — preserve AAPT2 subprocess status and validate resource symbols (2026-12-26)

- **Failure evidence:** API 26/1536-MiB guest RAM was verified, but Billing failed in Java
  compilation with 62 missing `R` references before either production memory gate. The source
  process-log accessor drains stderr and stdout but previously discarded `Process.waitFor()`'s
  exit value; `ResourceCompiler.link()` only checked returned stderr and assumed `R.java` existed.
- **Implementation:** `BinaryExecutor` now retains the process exit code and appends nonzero status
  to its returned error. `ResourceCompiler.link()` checks both error output and exit status, then
  validates the app package's `R.java` exists before Java compilation. This should report a direct
  AAPT2/link output failure rather than a cascade of unresolved resource symbols.
- **Remote evidence:** Run `52031304069` passed Android build/unit tests, R8 worker instrumentation,
  and ART/HotSpot ProjectBuilder integration. Its API 26 constrained run reported AAPT2 exit code
  `159` with no stderr, no package `R.java`, no policy decisions, and no compiler invocations. The
  backend tests now confirm API 26 AAPT2 is incompatible in this environment; it produced no memory
  fallback evidence. No signal-cause guess is claimed.
- **Regression:** Added a local unit test where a child shell exits nonzero without stderr. The next
  constrained run moves back to API 35 and allocates/touches 256 MiB in the instrumentation process,
  requiring measured PSS growth, measured guest `MemAvailable` reduction, ProjectBuilder pre-JAR
  admission rejection, and the normal D8/APK product checks. This is measured injected system
  pressure, distinct from a low-RAM physical device.
- **Next:** Push and run compiler-modernization CI. If the API 35 pressure test cannot reserve the
  measured memory, adjust only its bounded allocation after reviewing process PSS/guest availability;
  do not alter policy thresholds. Then verify end-to-end D8 output and continue with
  child/cgroup telemetry, sampler overhead, and concurrency/reservation lifecycle evidence.

## M4.17 — account for occupied ART heap in admission (2026-12-26)

- **Measured cause:** The earlier API 35 pressure run for `d88e830` verified 256 MiB allocated and
  touched, a 268-MiB instrumentation-process PSS increase, and a 186-MiB guest available-memory
  drop. At ProjectBuilder's pre-JAR check, 297 MiB of a 604-MiB ART heap was used; physical budget
  was 378 MiB, so the old policy admitted one R8 worker. R8 later sampled almost the full heap and
  completed; that run was pressure/R8 evidence, not fallback.
- **Policy improvement:** ART's effective incremental heap ceiling now also includes
  `maxMemory - currentHeapUsed`, so already-occupied managed heap cannot be offered again as
  compiler headroom. This leaves the existing 256-MiB minimum and all worker thresholds unchanged.
  HotSpot keeps its configured child-heap cap because parent ART occupancy is not child heap usage.
- **Constrained end-to-end result:** CI run `52035041332` passed Android build/unit tests, ART and
  HotSpot ProjectBuilder integration, Billing project build/smoke tests, and R8 worker
  instrumentation. On the API 35 pressure run, the instrumentation process touched 320 MiB;
  measured PSS rose from 424,636,416 to 762,262,528 bytes (+337,626,112), while guest
  `MemAvailable` fell from 947,154,944 to 749,862,912 bytes (-197,292,032). These are direct before/
  after pressure observations, not synthetic policy inputs.
- **Admission and fallback:** The actual ProjectBuilder pre-JAR decision recorded 2.59-GB total
  memory, 1,118,056,448 bytes available, 353,269,008 bytes used in a 603,979,776-byte ART heap,
  250,710,768 bytes remaining heap headroom, and 320,780,560 bytes physical heap budget. The
  runtime-headroom cap produced a 250,710,768-byte recommendation and `mayStartCompilation=false`;
  R8 input-JAR generation was skipped. The final backend was `d8_fallback`, with one D8 invocation
  and no R8/HotSpot invocation; rejection diagnostics were saved.
- **Outputs and memory evidence:** The artifact transaction committed three D8 DEX files (3,044,812
  bytes; SHA-256 `a5cf08845da085607c4853733703b2304e00078df0edfec34c28dfad8946e158`). The APK
  inventory contains 57 DEX entries, with the three transaction DEXes matched by SHA-256 and 54
  dependency DEXes identified as outside the current transaction. The 6,606,052-byte APK
  (SHA-256 `5684742d24bd4340e2b820864563e4bac852b7c7c4665f279eb0d6efd193d9b4`) installed; its
  manifest package and launcher identity matched, the app launched and remained alive, safe back
  navigation and relaunch passed, and no fatal startup exception was detected. The build-scoped
  parent sampler collected 46 samples over 48.1 seconds: maximum sampled RSS 782,774,272 bytes,
  PSS 906,500 KiB, ART heap used 525,085,296 bytes, and native heap allocated 31,678,304 bytes.
  These are one-second sampled maxima, not continuous peaks. No cgroup or HotSpot child-process
  memory is available yet.
- **Continuation:** The ART admission regression and product fallback are now demonstrated under
  measured constrained conditions; no performance gain is claimed. Next priorities remain child/
  cgroup counters, sampler overhead, cancellation/stale-artifact recovery, and a process-wide
  reservation mechanism or evidence that build concurrency is serialized. Do not alter admission
  thresholds or worker counts without further matched measurements.

## M4.18 — isolated R8 production path and child memory accounting (2026-12-27)

- **Checkpoint and provenance:** Started from local and remote `feat/compiler-modernization` HEAD
  `da40c7b108754346d0b4cd6b162716c1b31afac3`; the reported implementation commit `1ad7360` and
  status checkpoint `da40c7b` are present. `origin/feat/compiler-modernization` resolves to the same
  starting SHA; `upstream` has no feature-branch ref. No branch reset, rebase, merge, or changes to
  `main` were made. Existing `workspace/`, `hotspot-runtime/build/`, and
  `tools/r8-memory-lab/corpus/build/` artifacts were preserved.
- **Measured heap/GC optimization:** The preserved 67,660-class multidex corpus matrix at 384 MiB
  found Serial GC used 30,276 KiB less median RSS than G1, while adding 12.91 seconds of GC pauses;
  every preserved configuration passed DEX/mapping verification (three DEX files, 8,812,967
  bytes). The repeated/functionally verified corpus floor is 320 MiB with G1; Serial is only
  selected at the exact measured 384-MiB point, not at unmeasured heap sizes. Unconfigured HotSpot
  heap is bounded at 384 MiB, and the physical-memory admission rule may lower or reject it. No R8
  source patch or unmeasured worker/GC policy was introduced.
- **Execution and admission:** ART remains the requested/default backend. If the measured ART
  headroom rejects R8 and the pinned HotSpot runtime is actually packaged, `ProjectBuilder` makes a
  second, independent HotSpot budget decision and selects the child JVM only when that budget also
  passes. ART still rejects when its own heap is inadequate, and system-wide pressure, reserves,
  minimum runnable heap, D8 compatibility behavior, and transactional publication remain enforced.
  ART's resident PSS is no longer subtracted from `ActivityManager.availMem` a second time. A fair
  process-wide lease serializes R8 builds; waiting-request cancellation and pre-JAR interruption
  are guarded.
- **Child/runtime evidence path:** The isolated runner records verified PID/start-time identities,
  one-second sampled child RSS/PSS and device `MemAvailable`, parent PSS, parent-plus-child PSS
  aggregation, explicit unavailable reasons, and observed process exit status. It uses
  `ActivityManager.getProcessMemoryInfo` only as a PSS fallback after PID identity checks; RSS is
  never summed. JDK unified GC logs record event-sampled pre-GC heap occupancy, collection count,
  pause time, and configured collector; sampling/observer callback duration is recorded separately.
  Native memory remains explicitly unavailable through this process sampler. Child peaks are
  sampled, not kernel/cgroup continuous peaks. R8 uses `HotSpotProcessRunner`, not
  `BinaryExecutor`; `BinaryExecutor` remains on the resource-compilation path.
- **Billing qualification path:** The Billing instrumentation now enables R8 shrinking,
  obfuscation, and optimization for all baselines. It distinguishes ART rejection plus D8 fallback
  from successful isolated R8, checks the independent admission decisions, R8 class count, child
  identity/lifecycle/GC/PSS samples, mapping output, DEX transaction provenance, APK SHA-256, and
  install/launch/back/relaunch. CI has separate pressure legs for D8 compatibility and automatic
  HotSpot R8 selection, alongside the normal ART/HotSpot baselines. The status schema remains
  version 1 with additive optional fields.
- **Validation and remaining acceptance gap:** The instrumentation-evidence wrapper tests passed;
  all 9 Billing APK analyzer tests passed; the updated Bash script, JSON schema, workflow YAML, and
  all 13 snapshot validator tests and `git diff --check` passed. The resource-capped Gradle test
  command (`tcr -v ./gradlew --no-daemon --max-workers=2 :app:testDebugUnitTest
  :app:compileDebugAndroidTestJavaWithJavac`) exited 137 after free RAM crossed `tcr`'s 1-GiB
  reserve while the Gradle daemon was starting, before compilation. The Android SDK is absent at
  `/data/home/Android/Sdk` and no local emulator is available. Consequently this checkpoint does
  **not** claim a Billing isolated-R8 success,
  constrained HotSpot memory result, APK runtime result, Android build/unit-test pass, or completed
  ART-versus-HotSpot comparison. Those acceptance criteria require the workflow/device execution;
  previous fork Actions runs were blocked at the repository level as documented above.
- **Next:** Push this implementation on the existing feature branch with both Billing workflow
  markers (`[billing-real-project] [billing-memory-fallback]`) so CI requests the normal baselines,
  measured-pressure D8 path, and measured-pressure HotSpot path. Retain all run JSON/log/APK evidence;
  if Actions remain disabled, request owner enablement rather than weakening checks or claiming the
  unrun acceptance criteria.

## M4.19 — API 35 Billing isolated-R8 qualification (2026-12-27)

- **Remote evidence:** Fork workflow run `52048205060` completed successfully on
  `d09c42f6e1c9a612e3767e2f156732dbaefbb59a`. The Android build/unit-test, Billing API 35, and
  ProjectBuilder HotSpot integration jobs passed. The full artifacts are preserved in
  `.ci-artifacts/compiler-modernization/52048205060/`; the reported status run itself was checked
  through the fork's Actions API.
- **A — normal ART R8:** Three Billing builds used R8 `9.4.26`, with 416 project program classes
  and 56 library inputs. R8 durations were 57.790, 57.087, and 57.033 seconds (median 57.087 s);
  parent-process sampled PSS maxima were 857,312, 858,340, and 800,327 KiB (median 857,312 KiB).
  All produced the same APK SHA-256
  `ea0fede9b5d80977a51e1b74544c123cd8770be65d09a631105790aa3d2f028d`.
- **Normal isolated HotSpot comparison:** Three direct HotSpot runs also processed 416 project
  classes with 56 library inputs. Median R8 time was 24.576 s; median sampled child PSS was
  537,419 KiB, median child RSS 552,448,000 bytes, median parent PSS 539,342 KiB, and median
  sampled parent-plus-child PSS 952,440 KiB. Each configured a 384-MiB child heap with Serial GC;
  these runs produced APK SHA-256
  `13c1e331d5796d3a48914006a0e7555defc1a279b1eb5dcd04a2d0a565b4a6bb`.
- **B/C/D — constrained ART rejection, isolated R8, and D8 compatibility:** The matched API 35
  pressure injector allocated 335,544,320 bytes (320 MiB); instrument PSS rose 330,658,816 bytes
  and device `MemAvailable` fell 184,774,656 bytes in the HotSpot run. ART's pre-JAR decision
  rejected R8 at 244,635,024 bytes of recommended heap headroom. The independent HotSpot decision
  passed at a 402,653,184-byte pre-JAR ceiling; after JAR preparation, the device-constrained child
  ran with `-Xmx363m` (380,633,088 bytes) and G1. R8 completed successfully in 29.333 s, with 416
  project classes, 56 library inputs, one configured worker, exit code 0, and 3 DEX files totaling
  2,918,544 bytes. The child had 29 one-second samples: max RSS 536,928,256 bytes, max PSS
  522,312 KiB, and max sampled parent-plus-child PSS 1,293,207 KiB; minimum device available memory
  was 471,236,608 bytes on a 2,593,202,176-byte device. Parent sampled PSS peaked at 904,201 KiB,
  ART heap at 477,243,408 bytes, and native heap allocation at 32,781,056 bytes. Child GC event
  logs reported 157 collections, 3,717 ms total pauses, and 381,681,664 bytes maximum observed
  pre-collection heap occupancy. Sampling overhead was 323,817,353 ns of `/proc` reads and
  635,788,718 ns in observer callbacks over 29 samples. These are sampled maxima, not cgroup or
  continuous kernel peaks; child native memory was not separately attributable.
- **DEX, mapping, APK, and runtime verification:** HotSpot mapping was 444,475 bytes with SHA-256
  `628c22767d36320c482758997300f6b01dd995e8b26f3edd1823ba3f5cf9c018`. The three DEX checksums
  and transaction set hash are in the preserved run JSON; the set SHA-256 is
  `34e0fd43ab77e1a6959b9cb27a02359a53ebd3d5a0578d93424a38c751bdfadc`. The HotSpot APK was
  6,573,284 bytes with SHA-256
  `13c1e331d5796d3a48914006a0e7555defc1a279b1eb5dcd04a2d0a565b4a6bb`; it installed, launched,
  survived safe back navigation, relaunched, and had no fatal startup exception. The ART-rejected
  D8 fallback run also completed with 3 DEX files (3,044,812 bytes), transaction set SHA-256
  `a5cf08845da085607c4853733703b2304e00078df0edfec34c28dfad8946e158`, APK SHA-256
  `5684742d24bd4340e2b820864563e4bac852b7c7c4665f279eb0d6efd193d9b4`, and the same successful
  install/launch/back/relaunch smoke checks. The D8 artifact is explicitly labeled
  `d8_fallback`; it is not counted as an R8 success.
- **Current change and validation:** This checkpoint adds per-invocation GC-event heap
  peak/count/pause/sample fields to `BuildObservability` and a regression assertion that the fields
  are serialized. The local resource-capped `BuildObservabilityTest` attempt exited 137 when free
  RAM crossed the 1-GiB `tcr` guard; the VM has no Android SDK/emulator. The committed change was
  then verified by fork workflow run `52051324075` on `e8578d1e542cad790a41293108e4f18ec0120a66`:
  all four main jobs passed, including Android build/unit tests, API 35 Billing qualification, and
  ProjectBuilder HotSpot integration. The constrained D8 and isolated-R8 scenarios reran on this
  commit and the invocation telemetry regression passed. No unrelated untracked artifacts were
  staged or removed.

## M4.20 — Candidate C and initial source-pipeline record (historical snapshot)

This checkpoint is preserved for run IDs and negative results. Its pending/status lines below reflect
the early Candidate C phase; see M4.21 for later measurements and the current Candidate D state.

- **Checkpoint:** Candidate C (`0003-taskcollection-exact-pending-capacity.patch`, SHA-256
  `a44efb7e…`) remains rejected. The current change is Candidate D
  (`0004-taskcollection-in-place-filter.patch`, SHA-256
  `ec12e87e1414f4644d3a221fdf9ecbb4dea833872c2995de8631926a5695ab17`) with a focused semantic
  harness. Its full source build, official R8 suite, paired 300k benchmark, and HotSpot packaging
  have not yet run on this patch hash; earlier run IDs in this checkpoint refer to Candidate C.
- **Maven 300k baseline:** Run `52077228460` had 301,660 program inputs (300k generated), 80k
  reachable and 220k tree-shaken classes. R8 OOMed at `320m`, `384m`, and `512m`, then succeeded three
  times at `640m`; it emitted one valid DEX (2,003,675 B), a 32,760,492-byte mapping, and took a
  41.18 s median. Sampled max RSS median was 894,492 KiB and peak post-GC heap reached 655,360 KiB.
  This is a genuine >512-MiB R8 process result on CI, not a physical-device result. The matched
  source-baseline result follows; the source-patched comparison is still pending.
- **Unmodified source-baseline 300k run:** `52077109308` used the same input SHA and heap/runtime
  settings as the Maven control. It OOMed at `320m`, `384m`, and `512m`, then succeeded three times
  at `640m` with one valid DEX (2,003,699 B) and identical 32,760,521-byte mappings (SHA-256
  `2cc766bf93383548996bb5efa790a25f0356c753d6beacd15a00581c507fda5d`). Median R8 time was 34.77 s,
  sampled max RSS median 900,984 KiB, and peak post-GC heap 655,360 KiB. This isolates source-build
  packaging from Maven; source-baseline JAR SHA-256 was
  `82ffc88a96790715853a77d65a10c5246d69d2106700f6c80876cd3f47bd7761`. The source-patched
  candidate still must be compared against it.
- **Completed CI slices:** Baseline Maven-child run `52060713185` passed ten instrumentation tests,
  including the real-child cancellation/serialization test. On b5db, Android run `52066109720` failed
  compiling `trimToSize()` because the local was typed as `List`; b5ba source-patched runs were
  canceled. On c965, ProjectBuilder run `52067678809` passed with source-built R8 JAR SHA-256
  `f74fae85e8428cb44b0bc6d8477ab8c4f212faee2083920761a4b1eb19a9fae8` and applied-diff SHA-256
  `50b04d9d01672f267589584ffe1683b983145cab513b6c10514431fb074435f9`. Its ADB post-build connection
  helper could not connect, so that ProjectBuilder APK was not installed there. Separate Billing
  run `52069555108` completed normal and constrained source-built HotSpot builds; its constrained APK
  installed, launched, survived back navigation, and relaunched. Corrected source tests and capacity
  sweeps remain active; no physical-device run was performed.
- **Candidate D harness:** R8 corpus run `52081768088` built the full source JAR successfully but
  stopped before any heap sweep because the first harness draft imported relocated Guava `Futures`
  and omitted `CountDownLatch`. The harness now uses `Future.get()` and imports the latch; rerun is
  pending, and this attempt yields no R8/Dex capacity measurement.
- **Baseline Maven-child ProjectBuilder fixture:** Run `52060713185` reports 65 classes,
  ART/HotSpot cold R8 times of 26,221/34,937 ms, and a 717 ms identical-input cache hit.
  ART/HotSpot DEX class validation and the cached mapping fingerprint passed; the final log's
  `mappingBytes=0` is after D8 fallback intentionally removed the stale mapping, so this does not
  report a final mapping size or meaningful obfuscation workload. HotSpot completion PSS was unavailable.
  The child-cancellation test stopped PID 4310 after two samples (`exitCode=143`), preserved sentinel
  DEX/mapping, removed staged files, and released a waiting compilation lease. These integration
  results use the Maven child, not the source-patched candidate; the small fixture does not establish
  large-workload performance or memory improvement.
- **Invalid DEX capacity attempts:** Maven binary run `52069222464` used 151,660 total input classes.
  All three `320m`, `384m`, and `512m` runs ended `JAVA_OOM`; all three `640m` R8 processes exited
  successfully in 138.90–142.70 s, producing 5 DEX totaling 20,453,823 bytes. Max RSS was
  913,356–936,348 KiB and peak post-GC occupancy reached 655,360 KiB, but DEX verification rejected
  `classes3.dex` at 65,536 type IDs. The source-patched 150k run `52069026693` used the same invalid
  type-ID boundary. The first 200k-input/60k-reachable corpus run `52073070839` failed before R8
  because `rules-multidex-capacity.pro` was absent from the branch; its source-patched counterpart
  `52073059937` was canceled. The missing rules file is now committed in `744f31a`; corrected
  source-patched run `52074085562` and Maven run `52075176571` later completed the same 200k-input
  capacity workload; see the matched result below. The earlier claim that a 201,660-class
  all-reachable workload OOMed at `768m` was incorrect. No 200k all-reachable mixed stress run has
  completed.
- **Valid 200k-input capacity pair:** Source-patched run `52074085562` and Maven control
  `52075176571` used the same `input_sha256=2259943dd98373183f17af2a75ec381b73cdd12660a4206be772696fe4f32e4c`
  (201,660 total program inputs; 200k generated, 60k reachable, 140k tree-shaken), JDK 25, G1, four
  workers, default initial heap, and default compact headers. Both OOMed at `320m`/`384m` and passed
  three times at `512m`, with one valid DEX: 1,512,015 B source-patched versus 1,511,991 B Maven.
  Mapping files were 24,564,770 B and 24,564,741 B respectively; both mapping/dead-sentinel checks
  passed. The source-patched median was 37.34 s versus 33.54 s Maven (+11.3%); median max RSS was
  753,028 vs. 750,940 KiB, and peak post-GC occupancy 524,288 vs. 523,264 KiB. This confirms a
  tested successful heap of 512m, not beyond 512m, and does not show a memory reduction. Because
  Maven packaging may differ from the source build, the matched 300k `source-baseline` and
  `source-patched` variants are running in `52077109308` and `52077013173` before drawing an R8 patch
  performance conclusion.
- **300k capacity scale (Maven R8):** Run `52077228460` used 301,660 total input classes, including
  300,000 generated classes with 80,000 reachable and 220,000 tree-shaken. R8 OOMed at `320m`,
  `384m`, and `512m`, then completed all three runs at `640m` in 40.68–42.11 s (median 41.18 s).
  JVM-reported peak post-GC heap was 655,360 KiB; sampled process max RSS was 884,440–895,692 KiB
  (median 894,492 KiB). It emitted one valid DEX (2,003,675 B) and a 32,760,492-byte mapping; the
  capacity verifier confirmed the root remained and dead sentinel was absent. This is the first
  valid CI-host R8 workload with lowest tested success above 512 MiB. It is not physical-device
  evidence; native PSS was not separately measured.
- **Measured parent-side allocation:** `JarBuilderTest` in run `52060081282` measured a three-run
  median of 10,255,640 allocated bytes for the prior per-class buffered copy versus 1,898,616 bytes
  with one invocation-local 64 KiB buffer for 1,000 class files: 8,357,024 fewer allocated bytes
  (81.5%). This is thread-allocation volume, not parent PSS or aggregate peak memory. The test also
  verifies deterministic JAR bytes, class counts, and large/small entry integrity.
- **Telemetry serialization:** `BuildObservability.flush()` now streams the existing JSON record to
  a buffered UTF-8 writer rather than materializing a report-sized `String` and byte array. In
  Android CI run `52062702821`, the three-repeat 1,024-sample test measured 2,588,752 allocated bytes
  for legacy serialization versus 530,336 for streaming: 2,058,416 fewer bytes (79.5%) for a
  453,774-byte valid JSON record. Median streamed flush time was 8.995 ms. These are JVM allocation
  measurements, not parent PSS or aggregate peak-memory results.
- **R8 source provenance and candidate history:** Source is R8 commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`; `TaskCollection.java` SHA-256 is
  `151e285f256b2edb0b6251e80c7057622f53b78ef9d9555edde4939eac8fae38`. Candidate C (`0003`, patch
  SHA `a44efb7e…`) pre-counted and pre-sized pending futures but was slower in the paired 300k run
  without a memory benefit; the earlier `bbce…` draft also failed compilation because it called
  `trimToSize()` through a `List`. Current Candidate D (`0004-taskcollection-in-place-filter.patch`)
  has patch SHA-256 `ec12e87e1414f4644d3a221fdf9ecbb4dea833872c2995de8631926a5695ab17`; it synchronizes
  cleanup only for `SynchronizedTaskCollection`, filters the existing `ArrayList` in place, trims
  after removals, and wraps `ExecutionException` so predicate failure preserves the original list.
  `TaskCollectionSemanticsTest.java` checks order, exception atomicity, and the synchronized monitor.
  `build-patched-r8.sh` verifies source/depot/patch hashes, builds the full JAR, and runs that harness.
  Candidate D source tests and large-workload measurements remain pending. The prior JFR identified
  this method as 5.106% of sampled `Object[]` allocation weight; this is not retained-heap or PSS evidence.
- **Cache invalidation:** `HotSpotResultCache.keyFor()` hashes the R8 JAR contents, and
  `HotSpotResultCacheTest` changes the JAR bytes and verifies the cache key changes. Source-patched
  R8 therefore cannot reuse Maven-R8 cache entries without changing the existing cache format.
- **Large-workload correction:** Corpus run `52059480109` used 176,660 total program inputs. R8
  exited successfully at `640m` (about 197–205 seconds; sampled RSS about 1.04–1.07 GiB), but DEX
  verification rejected `classes3.dex` at 65,536 type IDs. The 174k-generated Maven run
  `52064503672` and 150k binary Maven run `52069222464` also crossed that limit, so none is valid
  compilation qualification or a minimum stable heap. The earlier statement that a 201,660-class
  all-reachable workload OOMed at `768m` was incorrect. A 200k-input/60k-reachable capacity pair did
  complete valid DEX at `512m` (documented below). The 200k all-reachable mixed stress tier has not
  yet been heap-swept. Setup-only attempt `52073070839` failed before R8 because its capacity rules
  file was absent; the file was added in commit `744f31a`.
- **Local limits and safeguards:** `tcr ./gradlew help --offline --no-daemon` was terminated with
  exit 137 after free RAM fell below its 1 GiB reserve; it produced no build-script diagnostic. No
  local test result is inferred from that attempt. Existing untracked `workspace/`, `.ci-artifacts/`,
  `hotspot-runtime/build/`, and corpus cache/build files remain untouched.
- **Fixture smoke test:** The JDK 21 generator build produced a 1,000-class binary JAR with 600
  reachable `bench.C*` classes and 400 unreferenced `bench.unused.U*` classes; `javap` confirmed the
  root-to-child edge and no outgoing graph edge from the dead sentinel. This does not substitute for
  the JDK 25 corpus build or R8/DEX verification.
- **Open acceptance items:** Valid DEX output and sentinel pruning for the 300k-input/80k-reachable
  capacity graph; source-vs-Maven minimum heap and memory/time deltas; final source-suite results; synchronized
  parent-plus-child PSS; matched Billing tests using the corrected child JAR; and APK install/runtime
  verification. The 200k all-reachable mixed stress tier has not yet been heap-swept.

## M4.21 — Candidate D0 pre-guard qualification (historical)

This section records the `ec12…` implementation, whose 300k results are useful preliminary evidence
but whose array-type assumption was subsequently guarded. The current Candidate D1 uses patch
`09c0…`; its full source/app qualification is tracked in the next checkpoint.

- **Current checkpoint:** Candidate D code is commit `c00f35f242bf1bb738b3ad1e28bf22d2f285a51f` on
  `feat/compiler-modernization`; current docs-only HEAD is `96943db`. Candidate D is
  `0004-taskcollection-in-place-filter.patch` (SHA-256
  `ec12e87e1414f4644d3a221fdf9ecbb4dea833872c2995de8631926a5695ab17`) against R8
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`. Its source file SHA-256 is
  `151e285f256b2edb0b6251e80c7057622f53b78ef9d9555edde4939eac8fae38`; ART remains on the Maven
  control artifact.
- **Candidate D implementation:** `removeCompletedFutures()` uses in-place `ArrayList.removeIf`,
  preserves `ExecutionException` rollback with a private wrapper, and shares the collection monitor
  only for `SynchronizedTaskCollection`. `TaskCollectionSemanticsTest.java` checks pending order,
  failure atomicity, and the synchronized monitor. Source-patched capacity run `52083025770` built
  JAR SHA-256 `c6fd3d684b107f85b4eaf6c35dced7e902f97208c603034a2abcee07b94d34c8` and passed the focused
  harness. A final harness hardening adds a start latch to distinguish monitor blocking from scheduler
  delay; that exact test file is pending a fresh CI run. Full official non-internal tests remain in
  source run `52083025800`.
- **Candidate C disposition:** Patch `0003` remains rejected: at 300k input its source-built
  candidate took 49.21 s versus 34.77 s baseline (+41.5%) at the same `640m` tested heap boundary,
  with no RSS reduction. Its compile-only `List.trimToSize()` draft failed before the corrected
  `ArrayList` version. Do not treat Candidate C's Billing/source-JAR results as Candidate D results.
- **Candidate D 300k comparison:** Source-patched run `52083025770` (JAR SHA-256
  `c6fd3d684b107f85b4eaf6c35dced7e902f97208c603034a2abcee07b94d34c8`) passed the focused harness and
  strict DEX/mapping checks. Against source-baseline run `52077109308`, both first succeeded at
  `640m`, produced one 2,003,699-byte DEX and identical mapping hash; Candidate D median R8 time was
  35.83 s vs. 34.77 s (+3.05%), sampled RSS 903,564 vs. 900,984 KiB (+2.6 MiB), and post-GC heap was
  identical at 655,360 KiB. No peak/minimum-heap reduction was measured; JFR allocation results are
  pending.
- **GC comparison:** Serial run `52087895597` was canceled as a stale pre-Candidate-D comparison;
  it produced no accepted runtime data. A matched Serial-vs-G1 comparison for Candidate D still
  needs to be dispatched.
- **Parent-side measured reductions:** The JAR copy buffer reduced host-JVM allocated bytes by
  8,357,024 / 1,000 class files (81.5%, three-run median). Streaming a 453,774-byte 1,024-sample JSON
  record reduced serialization allocations by 2,058,416 bytes (79.5%, three-run median), with an
  8.995 ms median flush. These are allocation metrics, not PSS peaks. The observer microbenchmark
  shows +64.43% on its tiny 4-MiB hash task and +20.81% on its short transaction task; no
  instrumentation-neutrality or aggregate-PSS improvement is claimed.
- **Valid 200k capacity workload (Maven vs Candidate C):** Both used input SHA-256
  `2259943dd98373183f17af2a75ec381b73cdd12660a4206be772696fe4f32e4c` (201,660 total inputs;
  200k generated, 60k reachable, 140k tree-shaken), G1, four workers, and default compact headers.
  The first tested success was `512m` after OOM at `320m` and `384m`, with one valid DEX (~1.512 MB)
  and a mapping (~24.565 MB). Candidate C was 37.34 s vs. Maven 33.54 s (+11.3%), with no
  measured memory improvement; this does not isolate a final source patch.
- **300k capacity controls:** Maven run `52077228460` and unmodified source-baseline run
  `52077109308` used 301,660 input classes (300k generated; 80k reachable; 220k tree-shaken). Both
  OOMed at `320m`, `384m`, and `512m`, then succeeded three times at `640m` with one valid DEX. The
  Maven median was 41.18 s / 894,492 KiB sampled max RSS; source-baseline median was 34.77 s /
  900,984 KiB. Candidate D's matched 300k run is still pending.
- **DEX boundary history:** Fully retained 150k graphs produced `classes3.dex` with 65,536 type IDs
  and failed the strict verifier. The current capacity fixture uses 300k input classes, 80k reachable
  `bench.C*`, and 220k unreferenced `bench.unused.U*`; only the root and app sentinels are kept, dead
  sentinel absence is checked in DEX/mapping, and R8 shrinking remains enabled. The strict verifier
  permits one valid DEX for this capacity workload; the existing 66k tier remains the multidex
  regression case. The separate 200k all-reachable mixed stress tier is not yet measured.
- **Current CI:** Candidate D source-suite run `52088588428` and manual source-patch comparison
  `52089502134` are in progress; capacity run `52088588386` and Android follow-up `52088588441` are
  also active. Manual run `52089502134` is still building the unmodified source reference, before
  candidate tests/timings. Candidate D Billing run `52083025813` passed DEX/APK smoke, and memory lab
  `52088588368` succeeded. Serial comparison `52087895597` was canceled as stale; no physical-device
  PSS/heap run is available.
- **Unclassified manual run:** `52089502134` is a `workflow_dispatch` on `96943db`; its
  `candidate_patch` input is not exposed by the run API. It is still building the unmodified source
  reference, so do not attribute any later result to Candidate D until its `PATCH_FILE` metadata is
  checked.
- **Device/system limitations:** The 300k host CLI runs report RSS and JVM heap, not PSS; native
  memory is not separately attributable. No physical target device is attached. The prior 2.59-GiB
  device sample had only ~471 MiB minimum available memory, so no >512-MiB on-device heap test has
  been attempted; admission safeguards and the release/legal gate remain unchanged.

## M4.22 — Candidate D1 in-place filter (historical results)

This checkpoint records the completed large D1 comparison; its follow-up source-suite and APK
qualification remained pending. Candidate D1 did not demonstrate a memory or minimum-heap improvement.

- **Current source:** Patch `0004-taskcollection-in-place-filter.patch` SHA-256
  `09c0dff7163fd1eb8b19d8677f4012e7adeb7ed3d49235c8f907259e913038c0` replaces Candidate D0's
  unguarded cast with an `instanceof ArrayList` guard before trimming. The underlying filtering and
  exception-atomic `removeIf` behavior is unchanged; the focused harness now also waits for the
  cleanup thread to enter `BLOCKED` state while the synchronized collection monitor is held.
- **Candidate D0 evidence, not D1 qualification:** The source-built JAR `c6fd3d684b107f85b4eaf6c35dced7e902f97208c603034a2abcee07b94d34c8` was built with patch `ec12…`. Its 300k CLI run was valid at `640m`, but was 3.05% slower than the source baseline and had 2.6 MiB higher sampled max RSS; no peak heap reduction was measured. Candidate D1's new guarded JAR hash is pending.
- **Candidate D1 artifact and 300k capacity result:** Run `52090465309` built source JAR SHA-256
  `14c38eed2d4ead35a6c59c3515fefed826daa7d9b93e81fa1d0fef46f751fea6` (59,611,385 B) with applied-diff
  SHA-256 `83800b207b30293d8d546f29d068582ce6231baa2cb5a4d5487b975c1ddf5de9`. On 301,660 input
  classes, it passed the focused harness and strict DEX/dead-sentinel checks with one DEX (2,003,699 B).
  Three runs OOMed at `320m`, `384m`, and `512m`; three succeeded at `640m`. Median R8 time was
  42.28 s versus 34.77 s for source-baseline (+21.6%); sampled max RSS median was 902,388 vs. 900,984
  KiB, and peak post-GC heap was 655,360 KiB for both. This is not a memory/capacity gain; JFR
  allocation evidence remains pending.
- **Current CI:** Candidate D1 capacity run `52090465309` completed its 300k strict DEX/mapping
  sweep. Source comparison/full tests `52090465338` and Android HotSpot/Billing `52090465326` remain
  in progress; packaging rerun `52091607651` is pending. Memory lab `52090465302` succeeded. Manual
  run `52089502134` remains in the baseline build step with its candidate selector unverified.
  Candidate D1 is not accepted until full R8 tests, JFR allocation results, matched runtime comparisons,
  and APK install/runtime qualification complete without a material regression. The 300k Maven/source-baseline
  controls show a tested successful heap at `640m` after OOMs through `512m`; CI-host only.

## M4.23 — Candidate E bounded presizing experiment (in progress)

- **Patch:** `0005-taskcollection-bounded-presizing.patch`, SHA-256
  `502d2ab24262b16f4cd9f57f576f139429ab5e5bc42441239d55bf3874589d8f`, uses a single pass and the
  original exception-atomic list assignment. It preallocates 64 slots only when `futures.size() > 64`,
  and preserves the synchronized-subtype monitor. `TaskCollectionSemanticsTest.java` covers completed
  removal/order, exceptional-future rollback, and monitor blocking.
- **Validation state:** The diff parses (21 additions / 10 removals); shell/Python/YAML checks pass.
  Source run `52093543959` built the unmodified reference and Candidate E JAR; the focused
  `TaskCollectionSemanticsTest` passed, and the official non-internal suite is in progress. Paired
  timings/JFR are pending. Android run `52093543988` is pending and still packages Candidate D1; R8
  memory lab `52093543994` succeeded as a generic harness check. Manual JDK 25 Candidate D1 preflight
  run `52096298323` is in progress; it does not validate Candidate E. Candidate E is not integrated
  into the app.