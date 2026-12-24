# HotSpot production device acceptance package

## Status and scope

This is a run package for the Samsung SM-G781U (ARM64, Android 13); it is not evidence that the
device tests have run. At the 2026-12-24 host check, the SDK `adb` reported no attached devices and
the emulator executable was absent. Host JUnit/benchmarks, emulator runs, and physical-device runs
must be reported separately. Do not publish or share a runtime-bearing APK while the licensing gate
in `RUNTIME_DISTRIBUTION.md` is unresolved.

The existing `HotSpotProjectBuilderInstrumentationTest` covers a tiny generated Sketchware project:
ART and HotSpot class-set/mapping equality, cold R8 runs, cache-hit restoration after deleting
DEX/mapping, misses after dependency/rule/source/compiler-configuration changes, APK generation/signing,
R8-stage timing logs, result-cache directory size, and a forced D8 fallback failure that must preserve
the previously published DEX/mapping plus a successful D8 fallback that removes the stale mapping.
Timings cover `ProjectBuilder.runR8()` only; Java
compilation, resource compilation, APK assembly/signing, and peak memory are not measured. The test
method itself does not install or launch its generated APKs; the CI workflow's follow-up script does.
GitHub Actions run `51119302523` (commit `90cb331fbbcbcb3248daec1eeb036ca5d8ad3178`) passed this
synthetic ProjectBuilder flow on an API 35 x86_64 emulator and installed/launched both generated
APKs. That commit predates the cache and D8 failure checks, so it is not evidence for them. No large
real project or physical-device editor recovery has been validated.

## Run without a local Android development environment

The ARM64 artifact job is hard-disabled in this branch. After the runtime redistribution/source review
in `RUNTIME_DISTRIBUTION.md` is complete, an authorized maintainer must verify repository and
organization Actions settings, then explicitly enable the job and set
`SKETCHWARE_HOTSPOT_ARM64_DEVICE_TEST_LEGAL_APPROVAL=true`. Only then will a qualifying push build
and upload `compiler-modernization-hotspot-arm64-apks-<commit>` for one day. No runtime-bearing
artifact is currently available from this branch; this is not a release or production-default change.

Download that artifact from the Actions run in a browser and extract the two APKs. On the host, install
only Android SDK Platform-Tools (`adb`); Android Studio, Gradle, a JDK, and the full Android SDK are not
needed. With USB debugging enabled on the SM-G781U, check whether Sketchware is already installed:

```sh
adb devices -l
adb shell pm path pro.sketchware
```

If `pm path` returns an installed package, stop and use a disposable Android user/profile or a device
without existing Sketchware data. The test APK is debug-signed and must not replace or uninstall a
production installation without a backup and explicit authorization. On an isolated profile/device:

```sh
adb install -r -g app-debug.apk
adb install -r -g app-debug-androidTest.apk
adb shell am instrument -w -r pro.sketchware.test/androidx.test.runner.AndroidJUnitRunner
adb logcat -d -s HotSpotProjectBuilderTest:I > device-logcat.txt
sed -n 's/^.*HOTSPOT_RESULT_CACHE_JSON=//p' device-logcat.txt | tail -n 1 > production-device-results.json
```

The JSON is an instrumented generated-project smoke result, not a representative user-project
baseline; [`results/production-device-run-template.json`](results/production-device-run-template.json)
is the template for separately recorded real-project runs. For a real project, open the debug
Sketchware app, use a disposable project copy, compare ART and HotSpot with the same project/settings,
and record the recovery and cache workflows below.

## Build and instrumentation

On a legally authorized local build host with sufficient disk and the Android SDK, create a private
ARM64 debug build with the runtime and cache explicitly enabled:

```sh
./gradlew --no-daemon --max-workers=2 \
  -PhotspotRuntimeEnabled=true \
  -PhotspotResultCacheEnabled=true \
  -PhotspotAbi=arm64-v8a \
  :app:assembleDebug :app:assembleDebugAndroidTest
```

Connect the SM-G781U with USB debugging enabled, record the Android build fingerprint, install the
debug and instrumentation APKs, and run the test:

```sh
adb devices -l
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell am instrument -w -r pro.sketchware.test/androidx.test.runner.AndroidJUnitRunner
```

Require the `HotSpotProjectBuilderInstrumentationTest` success marker, no skipped HotSpot/cache
assertions, a child PID distinct from the editor PID, nonempty DEX and mapping outputs, matching ART
and HotSpot DEX class sets, a cache hit with byte-identical DEX/mapping restoration, and cache misses
after each tested input change. Save the complete instrumentation output, logcat, generated APKs,
the extracted JSON, and DEX/mapping hashes. Interpret heap and PSS fields according to their labels:
completion snapshots and HotSpot heap ceilings are not peak measurements.

## Real-project and recovery matrix

Use disposable copies of real projects and preserve the original project before any intentional
ART-OOM test. For each project, record project/input hashes, program/library counts, rules, min API,
worker count, backend, cache setting, available memory, runtime/R8 hashes, elapsed time, heap limit,
child PID/exit category, PSS/RSS, DEX count/size, mapping hash, APK install result, and launch result.

1. **Small control:** build the same real project with default ART inline and ART worker; then select
   HotSpot explicitly. Compare successful DEX/mapping semantics and generated APK behavior.
2. **ART heap-limit case:** choose a sufficiently large real project with a previously reproducible
   ART heap failure. Reproduce on a disposable copy, capture the failure and editor state, then run
   the identical inputs under HotSpot. Do not describe a synthetic host corpus as this test.
3. **APK execution:** install the generated HotSpot APK and launch its logged package/activity.
   Require the app's expected UI/log marker, not merely a successful DEX file or APK signature.
4. **Cancellation:** cancel while the HotSpot child PID is active. Verify the child terminates, no
   partial DEX/mapping replaces the last successful output, the editor remains responsive, and a
   subsequent build succeeds.
5. **OOM recovery:** after the large-project ART failure, reopen/continue in the editor and build a
   small project. Repeat after a controlled HotSpot heap failure only if the disposable test setup
   can recover safely.
6. **Consecutive builds/cache:** run cold HotSpot, repeat for a cache hit, then change source, rules,
   dependency JAR, and compiler configuration separately and require misses. Record cold and hit
   timings, cache storage, and validate the restored DEX/mapping hashes. A cache-hit speedup is
   accepted only from measured device timings.
7. **Memory:** sample editor and child PSS during each run; preserve the budget log, process PID,
   configured `Xmx`, and peak/after-build memory. Do not infer native OOM solely from Java heap data.

Suggested collection commands (keep the original logs; do not clear them):

```sh
adb logcat -d > device-logcat.txt
adb shell dumpsys meminfo pro.sketchware > editor-meminfo.txt
adb shell dumpsys activity processes > activity-processes.txt
```

## Result classification

- **Physical device:** only an attached Samsung SM-G781U run qualifies.
- **Emulator:** report model/API/ABI separately; x86_64 CI is not ARM64 evidence.
- **Host benchmark:** report R8/JDK/OS/heap/worker settings and retained artifacts; it is not Android
  integration or editor-survival evidence.
- **Unexecuted:** mark all unavailable Android integration, generated-APK execution, OOM/cancel
  recovery, and device cache-speed checks as unexecuted. Never infer them from host tests.