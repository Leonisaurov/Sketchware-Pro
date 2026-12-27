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

On a legally authorized local build host with sufficient disk and the Android SDK, first build the
pinned full R8 source artifact as documented in
[`tools/r8-memory-lab/README.md`](../../tools/r8-memory-lab/README.md). The HotSpot runtime variant
requires its JAR and adjacent metadata sidecar; the app build validates both before packaging. Then
create a private ARM64 debug build with the runtime and cache explicitly enabled:

```sh
./gradlew --no-daemon --max-workers=2 \
  -PhotspotRuntimeEnabled=true \
  -PhotspotResultCacheEnabled=true \
  -PhotspotAbi=arm64-v8a \
  -PhotspotR8PatchedJarPath=/path/to/r8-9.4.26-hotspot.jar \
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

## Small, medium, and large real-project workloads

Prepare three disposable snapshots of actual Sketchware projects; a generated instrumentation
fixture or synthetic R8 corpus does not count as a real-project tier:

1. **Small:** the smallest nontrivial project that exercises normal Sketchware source generation and
   DEX output.
2. **Medium:** a typical multi-screen project with the dependencies and rules normally used by the
   owner. Select it from the real project set, not by enlarging a synthetic fixture.
3. **Large:** the largest representative project available. Prefer the exact project/settings that
   previously reproduced an ART memory failure. If none is available, label it `largest_available`,
   not as an OOM reproduction.

Freeze a copy and record its input manifest/hash, program class count, ordered dependency JAR hashes,
rules hash, min API, and multidex state. Run the same snapshot with cache disabled through the
unmodified production baseline (record its exact commit and APK hash), current default ART inline,
ART worker, and experimental HotSpot only when its runtime is locally authorized. Keep the requested
workers and all other settings fixed where the backend permits; do not force undocumented ART heap
limits. Compare successful DEX class sets, mapping semantics, and generated APK behavior. Use separate
runs for cold compilation, an identical cache-hit repeat, and each source/dependency/rule/compiler
configuration cache invalidation. Repeat successful timing configurations at least three times;
preserve the project snapshot before any intentional OOM attempt.
If the exact baseline source commit and APK are unavailable, mark that comparison unmeasured rather
than treating the current build as its own baseline.

The ProjectBuilder instrumentation's `HOTSPOT_RESULT_CACHE_JSON` is for its generated fixture only.
For each real-project tier, copy
[`results/production-device-run-template.json`](results/production-device-run-template.json) to a
separate result file, fill its `workload` and `runs` fields from measured runs, and leave unsupported
or unmeasured values `null` (never use zero as a placeholder). Include the baseline/current APK
hashes and source commit. Do not copy fixture timings or completion-time memory snapshots into a
real-project record.

Start live log capture before a build and stop it after the run; do not clear the device log buffer:

```sh
adb logcat -b all -v epoch > device-logcat-live.txt
```

In a second terminal, sample editor, isolated ART worker, and (when known) HotSpot child PSS during
the build. Obtain the HotSpot PID from the `R8 HotSpot PID=` progress line; leave `HOTSPOT_PID` empty
for ART-only runs. Stop the loop with Ctrl-C after the build and retain the complete raw samples:

```sh
HOTSPOT_PID= # Set to the PID from the R8 HotSpot PID= progress line when available.
while :; do
  printf '\n=== %s ===\n' "$(date -u +%FT%TZ)"
  adb shell dumpsys meminfo pro.sketchware
  adb shell dumpsys meminfo pro.sketchware:r8_compiler
  if [ -n "$HOTSPOT_PID" ]; then adb shell dumpsys meminfo "$HOTSPOT_PID"; fi
  sleep 1
done > pss-samples.txt
```

Also save `adb shell dumpsys activity processes`, the compiler budget/worker diagnostics, and SHA-256
hashes for the APKs and outputs. Preserve logcat GC records only when the runtime actually emitted
them. The current ProjectBuilder JSON reports GC overhead and peak heap/PSS as `null`, and the
HotSpot child is not launched with explicit Java GC logging; do not infer GC frequency, pauses, or
peak memory from completion snapshots or heap ceilings. Keep unavailable metrics `null`.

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

After any failure or cancellation, wait for the worker/HotSpot child to exit and save logs, memory
samples, exit classification, and hashes before retrying. Do not clear app data/cache or manually
delete staged DEX, mapping, or transaction-marker files. Reopen the app and build the known-small
snapshot first; verify the last successful DEX/mapping hashes are unchanged after a failed compile.
If the small recovery build fails, stop and restore only the disposable project from its saved copy
before attempting another large workload.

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