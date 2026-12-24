# HotSpot diagnostic application

This is an isolated, experimental Android application; it is not part of Sketchware Pro and does
not change the production compiler backend. It downloads pinned external build inputs, verifies
their SHA-256 digests, packages them into the diagnostic APK, and has an Activity launch the
OpenJDK child process and R8 `9.4.26` while offline. No Termux installation, root, Shizuku, or
ADB-launched shell is required at runtime.

## Build

The build requires the Android SDK platform `android-37.0`, Build Tools `37.0.0`, JDK 17+, network
access, and enough disk for both runtime archives, the 400,000-class fixture, APKs, and extraction
on a device. The feature-branch workflow does not run this standalone diagnostic app's x86_64 job or
publish its ARM64 APK. Build the physical-device variant locally, after the licensing review, with:

```sh
./gradlew -p tools/hotspot-diagnostic :app:assembleDebug :app:assembleDebugAndroidTest
./gradlew -p tools/hotspot-diagnostic -PhotspotAbi=arm64-v8a :app:assembleDebug :app:assembleDebugAndroidTest
```

The APK contains the verified Morphe/Termux OpenJDK runtime archive, R8 JAR, and generated program
and library fixtures. First launch expands the runtime into the app's private files directory.
All subsequent compiler inputs are local; no network access is needed to run tests.

The main screen launches a 1,000-class smoke compile. Instrumentation additionally runs a 10,000-
class memory-sampling smoke and the 400,000-class workload with `-Xmx512m` and, when the emulator
reports adequate available memory, with a 1-GiB heap. It records the child PID, configured HotSpot
heap, sampled process PSS/RSS, exit reason, and validates every emitted DEX through ART. This is
evidence for the diagnostic app/runtime only, not for Sketchware's production integration or a
physical Samsung device.

## Runtime and licensing

The external runtime is `MorpheApp/morphe-jvm` release `jdk-25.0.5.1-3`, built from Morphe commit
`eea3d096264aa21048329248e1ba45b771da3ec4` and `termux/termux-packages` commit
`03e9cd534fced86f571412e33e5865575db9566b`. The x86_64 and aarch64 archive hashes are pinned in
`app/build.gradle`; the upstream release also publishes the corresponding source and recipe
archives. The OpenJDK runtime is GPL-2.0 with the Classpath Exception and retains upstream notices;
the Morphe manager/patcher is GPL-3.0 and none of its source is copied here. R8 is BSD-3-Clause;
Apache Commons Compress is Apache-2.0 and XZ for Java is public domain/0BSD. Review the exact
upstream notices and source-offer obligations before redistributing any diagnostic APK. The runtime
is not approved or bundled for the Sketchware Pro production app.

## Physical device

Build the `arm64-v8a` variant above, install the resulting debug APK, launch **HotSpot Diagnostic**,
and tap **Run R8 smoke test**. For the memory experiment, run the instrumented suite on a device with
at least 2 GiB available to the app; the test refuses to claim a 512-MiB comparison if the device
cannot safely attempt the 1-GiB run. Save the on-screen summary and instrumentation log. A result on
CI x86_64 is not a Samsung ARM64 / Android 13 result.

The gated `compiler-modernization-hotspot-arm64-apks-<commit>` artifact described in
`docs/compiler-modernization/HOTSPOT_DEVICE_VALIDATION.md` is for the Sketchware production-path
instrumentation, not this standalone diagnostic application. No diagnostic-app ARM64 artifact is
currently uploaded by this branch's workflow.