# R8 worker device test

This procedure validates the experimental ART worker on a regular Android app UID. It does not
install or invoke Termux, request root, or rely on Shizuku. The worker remains opt-in under the
project's Code Shrinking settings; leave the in-process backend selected for normal use.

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

## CI

`.github/workflows/compiler-modernization.yml` runs unit tests and builds both debug APKs on pushes
to `feat/compiler-modernization`. A separate API 35 emulator job installs the APKs and runs the
instrumentation suite; failures fail the workflow, while the build job uploads the APKs and test
reports independently. If a hosted runner has no usable virtualization, the emulator job is
expected to fail rather than report a skipped pass, and the uploaded APKs can still be tested on a
physical device using the steps above.