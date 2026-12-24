# R8 worker device test

This procedure validates the experimental ART worker on a regular Android app UID. It does not
install or invoke Termux, request root, or rely on Shizuku. The worker remains opt-in under the
project's Code Shrinking settings; leave the in-process backend selected for normal use.

The separate production HotSpot/ProjectBuilder acceptance package, including large-project,
cache, cancellation, OOM-recovery, and generated-APK execution checks, is in
[`HOTSPOT_DEVICE_VALIDATION.md`](HOTSPOT_DEVICE_VALIDATION.md). Neither this document nor the
diagnostic-app procedure below is evidence of physical Samsung validation.

## Samsung ARM64 / Android 13

1. Enable Developer options and USB debugging on the Samsung device, connect it to the build host,
   and accept the debugging prompt.
2. From the repository root, build the debug app and instrumentation APK (the first build needs
   network access for Gradle dependencies, but no private Firebase file or credential):

   ```sh
   ./gradlew --no-daemon :app:testDebugUnitTest :app:assembleDebug :app:assembleDebugAndroidTest
   ```

3. Install both APKs and run the instrumented smoke tests:

   ```sh
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
   adb shell am instrument -w -r pro.sketchware.test/androidx.test.runner.AndroidJUnitRunner
   ```

   The test creates a tiny program JAR and library stubs on device, runs the app-pinned R8 version
   through `CompilerWorker`, checks that the worker returns a DEX magic header, and asks the worker
   to report a missing-input failure without killing the editor process.
4. To exercise the UI integration, open a disposable project, select R8 in Code Shrinking settings,
   enable **Run R8 in a separate process**, and build. The experimental switch is hidden for other
   shrinker modes and is off by default. Compare with the in-process control using the same project.
5. Capture diagnostics without clearing existing device logs:

   ```sh
   adb logcat -d -s CompilerWorker:I R8Compiler:I
   adb shell dumpsys meminfo pro.sketchware
   adb shell dumpsys meminfo pro.sketchware:r8_compiler
   ```

The instrumentation suite validates service IPC, the exact R8 artifact embedded in the app, and
DEX output. The CI runner additionally requires a non-empty successful JUnit summary and rejects
failure markers independently of ADB's exit code. This does not replace a real Sketchware project
build on the Samsung device; record the project inputs, settings, result, and logcat when running
that additional comparison. Release builds still require a real private Firebase configuration;
none is synthesized for debug tests.

## HotSpot diagnostic PoC

This separate experimental app packages a pinned OpenJDK runtime and R8 `9.4.26`; its app UI, not an
ADB shell or Termux, starts the JVM child. Build x86_64 for CI or ARM64 for a Samsung device:

```sh
./gradlew -p tools/hotspot-diagnostic :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew -p tools/hotspot-diagnostic -PhotspotAbi=arm64-v8a :app:assembleDebug :app:assembleDebugAndroidTest
```

Install the ARM64 APKs and run the instrumented app-level R8 checks:

```sh
adb install -r tools/hotspot-diagnostic/app/build/outputs/apk/debug/app-debug.apk
adb install -r tools/hotspot-diagnostic/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r pro.sketchware.hotspotdiagnostic.test/androidx.test.runner.AndroidJUnitRunner
```

This branch's workflow does not upload an ARM64 artifact for the standalone diagnostic app. The
separate one-day ARM64 artifact for the Sketchware production-path test is hard-disabled in this
branch. After legal approval and verification of Actions settings, an authorized maintainer must
explicitly enable the artifact job; see
[`HOTSPOT_DEVICE_VALIDATION.md`](HOTSPOT_DEVICE_VALIDATION.md). Do not treat it as a diagnostic-app
build or redistribute it before approval.

The build needs network access and substantial free disk for the runtime, R8, fixture, and APK. After
installation, the app's compiler inputs are bundled and the test runs offline. The 400k-class
512-MiB/1-GiB comparison only runs when Android reports at least 2 GiB free. A low-memory skip is
logged as `HOTSPOT_MEMORY_COMPARISON=SKIPPED` and is never evidence that either heap completed; CI
requires `HOTSPOT_MEMORY_COMPARISON=PASSED` in the emulator log before accepting the comparison.
Each completed test logs ABI, Android API/release, pinned runtime and R8 hashes, configured heap,
available memory, elapsed time, PSS/RSS (`unavailable` when sampling returned no value), exit
classification, and DEX validation. Instrumentation also cancels a child immediately after its PID
is reported and verifies the runner returns `CANCELLED` after the child exits. See
`tools/hotspot-diagnostic/README.md` for provenance, licensing, and limitations. CI x86_64 results
are not physical Samsung ARM64 results.

## CI

`.github/workflows/compiler-modernization.yml` runs unit tests and the normal Sketchware build on
pushes to `feat/compiler-modernization`; a separate API 35 x86_64 job exercises the runtime-enabled
Sketchware ProjectBuilder path. The standalone HotSpot diagnostic-app jobs are not run by this
feature-branch workflow. The ARM64 Sketchware production-path artifact job is hard-disabled in this
branch. After legal approval and verification of Actions settings, an authorized maintainer may
explicitly enable it; it is not produced by the ordinary branch workflow. The standalone diagnostic
ARM64 job does not upload its APK pair. The HotSpot CI job rejects a successful JUnit summary if the
400k memory comparison was skipped or its explicit pass marker is absent.
If a hosted runner has no usable virtualization, its emulator job fails and the uploaded APKs can
still be tested on a physical device using the steps above; those ordinary APKs do not contain the
experimental runtime. Physical HotSpot testing requires the separate, legally approved artifact job
to be explicitly enabled by an authorized maintainer.