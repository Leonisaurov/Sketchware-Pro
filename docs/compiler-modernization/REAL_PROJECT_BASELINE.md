# Real Sketchware project baseline

## Reproducible input and environment

- First successful workflow: [run 51934316243](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/51934316243), source commit `0ebb398cdec325954f0db53ab841f2c55a782138`.
- Repeat matrix: [run 51964373418](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/51964373418), source commit `e8935f60fdd8b2adf5eb614fdb0a950095f111aa`.
- Project: Google Play Billing v1.0, package `com.torun.hero`, classified **small**; source `torunbd/sketchware-pro-google-play-billing-v9.1` at immutable commit `2af606490f77daa40763504b251179dcf9b4741a`. The archive Git blob is `9ebcf8189bd6836c5c347735b0fd9186af640bba`. That repository declares MIT. The bundled Billing 9.1.0 library has its own SDK/third-party notices; complete transitive license closure was not established, so neither the snapshot nor dependency binaries are redistributed here.
- Frozen `.swb`: 790,976 bytes, SHA-256 `8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e`. Every execution rechecked this digest; the archive was not modified or included in workflow artifacts.
- First restored inventory: 42 files, 1,899,467 bytes, SHA-256 `21b17185f76857a4a03a4c902ef2a8c56133fe5820d2168d298d4815f1ce40dc`. The project restore allocated ID `601`. Later IDs `602` and `603` produce inventory digests `c82dec30f8b46cf9b0167088281ab74117f3a81b937a31cef530ad67fd8c5ecb` and `3e5d736a317c9066555f157d5937863c87edb696064d661a3a659ad300fb303b`; this expected difference is the rewritten project ID in restored metadata, not a changed frozen input.
- CI toolchain: app `v7.1.0`, parent runtime `0.9`, parent VM `2.1.0`, R8 `9.4.26`; GitHub-hosted Ubuntu runner with JDK 17, Android platform/build-tools 37, and API 35 `google_apis` x86_64 emulator (configured 6 GiB / 4 cores). The test invokes the normal DesignActivity Run action and ProjectBuilder; it inspects the generated APK but does not execute it.

## First ART baseline

Workflow 51934316243 completed successfully through restore, local Billing library copy, ProjectBuilder, R8, transactional publication, APK verification, and schema-version-1 export. The instrumentation suite reported `OK (8 tests)` with the HotSpot-specific case assumption-skipped in this runtime-disabled variant; there were no test failures. This run predates per-file DEX hashes and explicit dependency-path counts, which were added for the repeat matrix.

| Measurement | First run |
| --- | ---: |
| ProjectBuilder total | 100.172 s |
| R8 `R8.run` invocation | 59.748 s (59.6% of total) |
| Build preparation / dependency resolution / R8 input preparation | 8.450 / 8.067 / 1.725 s |
| Resource / Java compilation | 8.307 / 13.290 s |
| APK packaging / signing / artifact inventory | 2.633 / 0.669 / 0.024 s |
| Requested / configured / observed R8 workers | 4 / 2 / 2 |
| Program inputs / library classpath entries / program class count | 1 / 56 / unavailable |

The 56 count is `CompilationRequest.libraryFiles.size`, not 56 project program inputs or 56 resolved Maven artifacts. `ProjectBuilder.getProguardClasspath()` builds this list from the Android platform JAR, enabled built-in libraries, local-library JARs, optional Java/lambda and HTTP-legacy entries, and configured/project classpaths, excluding the compiled project program JAR. The V1 record intentionally contains no paths or per-entry class counts, so the exact 56-way category breakdown and class distribution are unavailable. The Billing library is one restored local dependency. Repeat records found 56 unique lexically normalized paths and 0 duplicate paths; content-identical files at distinct paths were not tested.

### First-run hashes and transaction

| Output | Size | SHA-256 |
| --- | ---: | --- |
| Published R8 DEX set | 2,922,492 B | `3989e6c0f2d8c07f1fe2325bfdd09efda52a731f0e4555aa7fce6823fb4f6721` |
| Mapping | 446,436 B | `df05e577ec5a47873ba9695cdcd6a14d341f9553c9e03300d5a38da2a7313278` |
| APK | 6,577,380 B | `feb495fa8992e04644543adf30181f4d9b7833889f436626de1e2082f50728d3` |

The APK inventory contained 57 sequential DEX entries totaling 14,281,000 uncompressed bytes. The 3-file committed R8 set had sizes 1,090,540, 1,090,748, and 741,204 bytes. The initial V1 transaction inventory did not serialize individual transaction-file hashes, so the first artifact alone could not prove the relationship from hashes; the build's transactional APK/DEX validation passed, and the repeat matrix below added and verified byte hashes.

Baseline transaction timings: lock wait 0; lock acquisition 3.273 ms; snapshot creation 63.895 ms; journal operations 64.487 ms; manifest preparation 99.730 ms; commit 103.736 ms; artifact publication 1.255 ms; recovery 125.068 ms. These intervals are nested and must not be summed as independent overhead.

## DEX provenance and repeat matrix

The repeat instrumentation hashes each committed transaction DEX and each uncompressed APK DEX entry, then consumes matches by SHA-256. All six builds proved that the final three APK entries, `classes55.dex`–`classes57.dex`, are the three committed ProjectBuilder R8 outputs. The preceding 54 entries are the existing dependency/library packaging set; `classes54.dex` is independently identified as the bundled Billing DEX (457,084 B, SHA-256 `641390819eb78f77e4ccbb0d1b771b9657519f3126c15dd21910e7a6c7e779e8`). Individual identities for the other 53 pre-existing DEX entries are not available in the path-free V1 inventory.

| R8 output | Size | ART SHA-256 (all 3 runs) | HotSpot SHA-256 (all 3 runs) |
| --- | ---: | --- | --- |
| `classes.dex` → APK `classes55.dex` | 1,090,540 B | `4ca911b45c4759ac69691fac7d0b9c9918c587c5d38082257823e5062985b419` | same |
| `classes2.dex` → APK `classes56.dex` | 1,090,748 B | `c3e4f1ee9102409d5af607a7e9966a6f22ebed4660cf3c56782d2a1b1e84007a` | same |
| `classes3.dex` → APK `classes57.dex` | 741,204 B | `367a546212816ad5929b0b8348b3498158179873e513941be328d7a8561b3c01` | `07cf1c5259f97a84e5cd12e390dd63be24f601cdd4fb0d4754aba1944bf4f34d` |

The mapping SHA-256 is `df05e577ec5a47873ba9695cdcd6a14d341f9553c9e03300d5a38da2a7313278` for the first baseline and all six repeats. ART's DEX-set hash matches the initial baseline and all ART runs (`3989e6c0…f6721`); HotSpot's set is internally stable but differs (`2e8efe6ba26ff39c514a91cdcc5e450e9690fea6045542c634791cb53d2fbd65`) because `classes3.dex` differs. Both backends produce valid indexed DEX sets, and each packaged entry matches its own transaction by content. The equal mapping and DEX sizes do not prove semantic equivalence; the generated app was not run, as required.

| Backend/run | Temperature | ProjectBuilder | R8 | Restore | Post-restore preparation |
| --- | --- | ---: | ---: | ---: | ---: |
| ART 1 | cold emulator/workspace | 85.914 s | 51.802 s | 1.841 s | 3.459 s |
| ART 2 | warm emulator, new project ID | 60.312 s | 45.648 s | 0.544 s | 1.815 s |
| ART 3 | warm emulator, new project ID | 60.307 s | 45.710 s | 0.825 s | 1.479 s |
| HotSpot 1 | cold emulator/workspace | 77.935 s | 16.441 s | 1.067 s | 3.737 s |
| HotSpot 2 | warm emulator, new project ID | 31.529 s | 16.340 s | 0.674 s | 1.783 s |
| HotSpot 3 | warm emulator, new project ID | 31.600 s | 16.656 s | 0.804 s | 1.571 s |

Warm statistics use only runs 2–3 and are not averaged with cold runs. For ART, warm total median/range/sample-CV is 60.310 s / 60.307–60.312 s / 0.0055%; warm R8 is 45.679 s / 45.648–45.710 s / 0.097%. For HotSpot, warm total is 31.564 s / 31.529–31.600 s / 0.158%; warm R8 is 16.498 s / 16.340–16.656 s / 1.36%. Each warm sample has only two observations; the CV is descriptive, not a stable variance estimate. Cold has one observation per backend, so no cold variability estimate is possible.

The cold-to-warm drop includes non-R8 work: ART dependency resolution was 6.927 s cold versus a 0.352 s warm median, and resource/Java compilation was 6.231/10.070 s cold versus 3.276/4.227 s warm medians. HotSpot's corresponding cold dependency/resource/Java times were 7.607/7.341/9.651 s, versus warm medians 0.287/3.149/4.210 s. APK packaging/signing remained similar: ART 2.791/0.628 s cold and 2.800/0.624 s warm medians; HotSpot 2.790/0.619 s cold and 2.805/0.617 s warm medians. R8 result-cache state was null/not applicable for ART. HotSpot's result cache was enabled, but every run recorded 0 hits and 1 miss; therefore warm HotSpot results are not cache reuses. The same project dependency snapshot was restored each time; Android SDK and built-in JARs were shared, but per-dependency reuse is not separately instrumented.

Each APK was 6,577,380 B with 57 DEX entries (14,281,000 B). APK SHA-256 values, in run order, were:

- ART: `f057bffcaef45d3d51eb98209ee0ee0b8e70d6d0024771fb7f0a8f0be6e86bdf`, `a0b9646334d523221527df4559809633e278a1d5a21b945a43406564d8106029`, `61304e14258d8cae75c08e5aad06411504d86961cac15132e7076cb79065b631`.
- HotSpot: `387e45cf6ccff4bccf89c5cbd0b154d16e558c85b2ebb9a62949f76250a35812`, `77b34871fc7743867010edb64c03ad12a9194edcf1c15eb3ad6d17abb113df74`, `15fbb917c11bd60b1dc0c399acd66ba61d535611b757d4a551b8a5a2b84e5d3d`.

DEX and mapping reproducibility is thus distinct from APK reproducibility. APK size is stable but its hash varies across runs; the records do not isolate whether ZIP metadata, signing, or another packaging input caused that variation. Restored inventory hashes vary only with the allocated project ID, while the `.swb` hash remains constant. APKs and snapshots were not uploaded or committed; the workflow artifact contains JSON, instrumentation/logcat, and run metadata only.

## Workers, memory, transactions, and limits

The first baseline reports NORMAL pressure, 4 requested / 2 configured / 2 observed R8 workers, and a 603,979,776-byte ART heap ceiling (576 MiB); it did not record the raw memory-budget snapshot. All three repeat ART runs again report 4/2/2. The first ART repeat's `R8Compiler` budget log makes the limiter explicit: 4 available processors; 4,105,265,152 B available system memory; 2,956,766,161 B physical heap budget; 603,979,776 B runtime heap limit and recommended ceiling; 402,350,496 B outside-heap estimate; 746,148,495 B system reserve; `limit=RUNTIME_HEAP`; recommended workers 2. The cap is the memory policy's runtime-heap tier, not evidence of low free system memory. No worker increase or scheduler change is justified by these measurements. HotSpot was configured for 4 workers, but observed concurrency is unavailable.

`memory.*` boundary data is not a continuous sampler. The first run's maximum **boundary-sampled** parent RSS/PSS was 825,073,664 B / 658,626 KiB, with 255,116,016 B maximum boundary heap use and a 603,979,776 B heap limit. Repeat ART parent boundary RSS ranged 784,048,128–822,886,400 B and PSS 609,478–656,446 KiB; HotSpot's ART parent ranged 614,936,576–638,922,752 B and 456,868–480,889 KiB. These are boundary maxima, not peak RSS; HotSpot child-JVM RSS/PSS/heap remain null, so the lower HotSpot parent readings are not a compiler-memory comparison. Parent ART GC deltas were 78/43,275 ms in the initial run, 72–75/30,947–36,646 ms in repeat ART runs, and 29–34/1,911–3,958 ms in HotSpot runs; HotSpot child GC is not observed.

Repeat transaction commit medians were 109.759 ms (ART, range 109.130–114.127 ms) and 109.797 ms (HotSpot, 107.488–110.013 ms); lock wait remained zero. Publication medians were 1.064 ms (ART) and 0.880 ms (HotSpot). Snapshot, journal, and manifest timings are separately reported but nested; they must not be added to commit time.

Remaining limits: class counts are null; the exact names/content hashes of the 56 library inputs and byte-identical duplicates at different paths are not recorded; child-compiler memory/GC and HotSpot observed concurrency are unavailable; original-run per-file transaction DEX hashes did not exist; APK hash variation is not attributed to one package/signing field; and no application behavior or physical-device performance is claimed.

## Workflow, validation, and next investigation

- The Billing emulator job runs only for a push whose commit message contains `[billing-real-project]` or `[billing-art-r8-profile]`, or an explicit `workflow_dispatch` boolean (default false). The ART profile marker selects only its four-run ART path; the historical marker continues to select the six-run ART/HotSpot baseline. The essential compiler modernization workflow remains active. GitHub's Actions workflow page says `android.yml` does not exist and the API returns 404; the YAML remains intact because there is no enabled workflow record/control to disable.
- Public corpus search found no eligible next medium project: `AttoDev77/Sketchware-Pro-Projects` and `djgamingvip/Sketchware-Projects` contain `.swb` files but have no declared repository license; `jataian/sketchware` declares GPL-3.0 but has no `.swb` at its pinned tree. No unauthorized snapshot was downloaded.
- Local checks: instrumentation-helper evidence-gate tests passed; shell syntax, JSON parsing, V1 JSON Schema validation against the repeat record, and `git diff --check` passed. Two superseded attempts were corrected: run 51959488860 stopped before compilation because the emulator action dropped multiline helper arguments; run 51960538467 compiled on HotSpot but its test assertion omitted the `hotspotR8` counter. Run 51962134571 and final run 51964373418 succeeded; the final run also records restore/preparation durations and completed the Android build/unit-test job plus all six API 35 ProjectBuilder runs.
- Validation scope: code/CI implementation and Android emulator validation completed. Desktop UI validation and real physical-device validation were not performed. The generated APK was never executed.
- The warm ART R8 profiling follow-up is documented below. R8 9.4.26 exposes only aggregate invocation time, so further subphase diagnosis would require separately validated tracing; no class-count or archive-entry instrumentation was added. There are 56 unique classpath paths and no duplicates, so path deduplication is not supported as an optimization; HotSpot's faster R8 result remains experimental because its third DEX hash differs and app behavior was not run.

## Follow-up: pinned warm ART R8 profiling

The focused profile was run on API 35 with the same frozen Billing archive and production in-process ART backend. The existing six-run baseline above is preserved as measured; this follow-up does not replace or reinterpret those results. Profile workflow: [run 51996099017](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/51996099017), source commit `bda18182302906ca4693aeffc7fbe2b794500931`; the profile-only trigger skipped HotSpot and optional emulator/corpus diagnostics. The snapshot remained SHA-256 `8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e`, toolchain remained R8 `9.4.26`, and each run used a new project ID/workspace.

| Profile run | Temperature | ProjectBuilder total | V1 `R8.run` | R8 9.4.26 `printtimes` |
| --- | --- | ---: | ---: | ---: |
| 1 (`601`) | Cold emulator/workspace | 49.823 s | 31.724 s | 31.701 s |
| 2 (`602`) | Warm emulator/new workspace | 38.207 s | 28.518 s | 28.495 s |
| 3 (`603`) | Warm emulator/new workspace | 40.879 s | 30.711 s | 30.687 s |
| 4 (`604`) | Warm emulator/new workspace | 36.898 s | 27.836 s | 27.813 s |

Warm medians/ranges/sample-CV for this profile were 38.207 s / 36.898–40.879 s / 5.249% for total ProjectBuilder time, and 28.518 s / 27.836–30.711 s / 5.177% for `R8.run` (three samples). The prior two-sample ART baseline remains 60.310 s / 60.307–60.312 s / 0.0055% total and 45.679 s / 45.648–45.710 s / 0.097% R8. The lower follow-up median is an observation, not an attributable improvement: this change only adds timing instrumentation, the profile runs are from a separate hosted-runner invocation, and the three-sample profile has much higher spread than the historical two-sample baseline. No compiler setting, R8 semantics, or worker policy changed.

The Sketchware-side warm preparation measurements (median and range) were: project-JAR `inputPreparation` 0.484 s (0.470–0.494); `r8RequestPreparation` 0.050 s (0.049–0.050); nested `r8ClasspathPreparation` 0.0022 s (0.0021–0.0023); R8 memory-budget preparation 0.013 s (0.013–0.015); staging setup 0.0042 s (0.0042–0.0047); command construction 0.160 s (0.152–0.167); and post-R8 DEX publication 0.0096 s (0.0093–0.0097). Thus the dominant measured interval is `R8.run`, not Sketchware's input preparation, classpath normalization, staging, or publication. Each record saw one program input and 56 library paths, all 56 lexically unique with zero duplicate paths; the path-count inspection itself took 0.31–0.49 ms. Program class count remains unavailable.

With `com.android.tools.r8.printtimes` enabled, the pinned R8 version emitted only one line per run (`R8 9.4.26: <elapsed>ms`), agreeing with the V1 `R8.run` duration within about 30 ms. It exposed no separate archive/JAR traversal, class parsing/loading, classpath processing, metadata/resource, shrinking, optimization, obfuscation, or DEX-generation durations. Those operations remain inside R8's aggregate invocation timer; V1 separately measures only ProjectBuilder's DEX publication after `R8.run`. The observed data therefore identifies R8 execution as the dominant bottleneck but does not establish which internal R8 phase dominates it.

No cache was introduced. The records show repeated full R8 invocations but no reusable R8 intermediate representation or per-class/per-file dependency content hashes; path uniqueness alone cannot safely key cached parsing/analysis. Reusing project outputs would also require complete source, generated program-JAR, classpath content, R8/configuration, toolchain, and output-transaction dependencies, plus invalidation and concurrent-build isolation. These measurements do not justify that risk.

The four profile records all passed the V1 JSON Schema validator. All three project R8 DEX files were byte-identical across the four runs and match the six-run ART baseline: `classes.dex` 1,090,540 B (`4ca911b45c4759ac69691fac7d0b9c9918c587c5d38082257823e5062985b419`), `classes2.dex` 1,090,748 B (`c3e4f1ee9102409d5af607a7e9966a6f22ebed4660cf3c56782d2a1b1e84007a`), and `classes3.dex` 741,204 B (`367a546212816ad5929b0b8348b3498158179873e513941be328d7a8561b3c01`). The DEX-set digest remained `3989e6c0f2d8c07f1fe2325bfdd09efda52a731f0e4555aa7fce6823fb4f6721`; mapping remained 446,436 B with SHA-256 `df05e577ec5a47873ba9695cdcd6a14d341f9553c9e03300d5a38da2a7313278`.

All four APKs remained 6,577,380 B but had different SHA-256 values: run 1 `7bdaef0da814705ccc4b1656f80f2361387664bd18ee6204e60c841f3aab2e74`, run 2 `6ea8699a66a514da205edfbbfbc988b47b20d086b99788c25ef21366198a7b37`, run 3 `708f1dc430deae4d5a583d4191dc7cb2140f1425f928d3c6704fca218dc87cd7`, and run 4 `4fa0bb0174af9ac07f4336e31e1dd7b315868c16cbfe852653f43ef2739deb52`. As in the original baseline, the APK hash variation is not isolated to ZIP metadata, signing, or another input; no cause is claimed. The build/unit-test job, frozen snapshot verification, and all four Billing instrumentation builds succeeded. Only JSON/log/memory diagnostics were uploaded; APKs, `.swb`, JARs, and DEX files were not workflow artifacts.

## Follow-up: generated APK runtime and hash analysis

The focused validation was added to the existing API 35 ART profile workflow and completed in [run 52000416084](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/52000416084), using source commit `3a949088ab8537fe417d0d8b236253fbf7302e54` and the same frozen `.swb` digest `8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e`. It ran one cold and three warm ProjectBuilder builds on the API 35 `google_apis` x86_64 emulator. Android build/unit tests, existing Billing assertions, V1 schema checks, the R8 DEX assertions, the APK analysis, and the diagnostics-only upload all passed. Optional R8/HotSpot/corpus jobs were skipped; the six-run ART/HotSpot baseline was not repeated.

### Install and bounded startup smoke test

Each generated APK was copied only into runner-temporary storage, installed with `adb install -r -g`, checked against package-manager identity `com.torun.hero`, and launched as `com.torun.hero/.MainActivity`. `am start -W` returned `Status: ok`; for every run the same process ID remained present for the bounded eight-second interval, the main activity remained resumed, and the activity dump reported `reportedDrawn=true`, `firstWindowDrawn=true`, and `allDrawn=true`.

| Run | APK SHA-256 | Size | Process ID | Install / launch / 8-second liveness |
| --- | --- | ---: | ---: | --- |
| 1 | `f75056c71523ba1c69f1bd80f1b09026d2944d80bf65299a5a7c41cf1bfc670c` | 6,577,380 B | 4500 | Passed |
| 2 | `8b5ca335358c1509b950e3e24c8dc2f60d0076980ee6e70810e8cb0fd139d0ba` | 6,577,380 B | 4963 | Passed |
| 3 | `a255b36117240a2fae12bab48a672db2d31fe50b66701083ba6f608b43d79183` | 6,577,380 B | 5348 | Passed |
| 4 | `df3ab5158f6316ca305be8aac7b2430f7d6881e1c9d62b98860b3c33f6ae61cb` | 6,577,380 B | 5746 | Passed |

No fatal exception, ANR, or process death was detected. Focused logcat recorded 33, 37, 36, and 34 warning lines respectively; this count includes system/emulator messages and stack-trace lines, not unique incidents. The repeated app warning was `BillingClient` reporting `IllegalArgumentException: Service not registered` while unbinding from `MainActivity.onResume`; it did not prevent launch or activity liveness. Other nonfatal messages included absent optional ART `base.dm` profiles, splash-screen input-channel teardown, and package-configuration lookup. This is startup validation only: no purchase flow, network-dependent Billing behavior, other screens, or physical-device behavior was tested. The evidence is textual activity/window state; no screenshot or interaction coverage is claimed.

### Exact APK differences and signing

The analyzer verified all 928 ZIP entries in each APK, their uncompressed SHA-256/size/CRC, compressed-byte hashes, local and central ZIP metadata, entry order and offsets, non-entry regions, central-directory hashes, EOCD, and APK Signing Block. Exactly 702 entry names have metadata differences; the complete names and each run's before/after fields are retained in the uploaded `apk-reproducibility.json` (`changedEntryDetails`) and `apk-reproducibility.txt`. For all changed entries the only differing fields are the central ZIP `dateTime` and local-header `dosTime`: entry content, CRC, size, compression method/stream, order, local offsets, and opaque ZIP regions are unchanged. No `AndroidManifest.xml`, `res/`, or `resources.arsc` content differs.

The `AndroidManifest.xml` entry time was 2026-12-26 20:03:56, 20:05:02, 20:06:10, and 20:07:16 for runs 1–4. In runs 1 and 3, the only within-run exceptions are the three current ProjectBuilder R8 outputs `classes55.dex`, `classes56.dex`, and `classes57.dex`, timestamped two seconds earlier (20:03:54 and 20:06:08); the other 699 changed entries share the manifest's timestamp. Runs 2 and 4 have one timestamp across all 702 changed entries. This matches the build packaging path, which adds the generated DEX files to the unsigned APK before signing; it is ZIP timestamp metadata, not changed DEX bytes. No timestamp normalization or APK rewriting was performed.

| Run | Central-directory SHA-256 | APK Signing Block SHA-256 |
| --- | --- | --- |
| 1 | `956749de183dfbba6e5b02b54e70758cf03e9fa12def3f302969adc241f156d6` | `28c7cd44558fdd8447497bcb75ad08e3924d08a8746c38089c9aa191dff7c387` |
| 2 | `ed025a3812e323380b58dd0681d396d9a0ebb4c84b714eb55ae6fbfdb1d4cd7c` | `6dee32c4cf1ba6670f0aefa237eb3802aeedc17999d9d644ceec497a1218679e` |
| 3 | `3a4526d1c3ad70de3208d3326ad508f8b44863dbf9bb1360b30aef29690f1d08` | `4fe12ddcb6f411c31e59704b525440e1b754437726eb8fa6313602a93f9fedd4` |
| 4 | `c48ad7fdc96181e2fc8bf9aae3da92cb68bfb27e121e8634a7082e0a566e5f0b` | `6cf8f235612195cb1a2a2eeda2869f93b8f10449ce7d4bb5fa3eb04371c59fe7` |

All four APKs have the same size, central-directory offset/size, EOCD record, and stable entry order. The v1, v2, and v3 signatures verify in every run; v3.1, v3.2, and v4 are absent. The signer certificate SHA-256 is stable at `a40da80a59d170caa950cf15c18c454d47a39b26989d8b640ecd745ba71bf5dc`; the v1 signature-entry contents are also unchanged. The v2/v3 APK Signing Block bytes differ, consistent with signing ZIP inputs whose timestamps differ. Since these four signing inputs are not identical, this run does not independently establish whether signing the exact same input produces identical signature bytes.

The R8 transaction DEX-set digest is `3989e6c0f2d8c07f1fe2325bfdd09efda52a731f0e4555aa7fce6823fb4f6721` in every run. `classes.dex`, `classes2.dex`, and `classes3.dex` remain byte-identical at 1,090,540 B / `4ca911b45c4759ac69691fac7d0b9c9918c587c5d38082257823e5062985b419`, 1,090,748 B / `c3e4f1ee9102409d5af607a7e9966a6f22ebed4660cf3c56782d2a1b1e84007a`, and 741,204 B / `367a546212816ad5929b0b8348b3498158179873e513941be328d7a8561b3c01`. Mapping remains 446,436 B with SHA-256 `df05e577ec5a47873ba9695cdcd6a14d341f9553c9e03300d5a38da2a7313278`. APK hashes therefore differ due to ZIP timestamp metadata and corresponding central-directory/signing-block bytes, not application payload, R8 DEX, mapping, compression, ordering, or equal-size coincidence.

The artifact guard passed and only JSON results, hashes, logcat, and text diagnostics were uploaded; generated APKs, `.swb`, JAR, and DEX binaries stayed inside the emulator job/runner-temporary storage. The existing six-run baseline and all earlier hash records above are preserved. Remaining limits are the short startup-only smoke window, no interactive Billing/purchase test or physical-device run, no same-input signing repeat, and no claim that APK files themselves are bit-for-bit reproducible.

## Historical Candidate C: source-built R8 HotSpot Billing run

Workflow `52069555108` rebuilt the HotSpot child from pinned R8 source commit
`bf6e13e25526b25c119a16066d5ea88c53347cfb` with patch
`0003-taskcollection-exact-pending-capacity.patch` (SHA-256
`a44efb7efd5139325dd2d7262ed2ed0975281539cf84c2d7a0bb691a036dd60e`). The full source-built R8
JAR SHA-256 was `f74fae85e8428cb44b0bc6d8477ab8c4f212faee2083920761a4b1eb19a9fae8`; the applied-diff
SHA-256 was `50b04d9d01672f267589584ffe1683b983145cab513b6c10514431fb074435f9`. The pinned Maven
artifact remains the ART control; the child uses the source-built JAR.

The three normal builds used the same Billing project (416 program classes, 56 library paths) on an
API 35 x86_64 emulator. R8 invocation medians are from the three per-run `compilerInvocations`:

| Backend | Median R8 time (range) | R8 config | DEX output | Mapping | APK |
| --- | ---: | --- | --- | ---: | ---: |
| ART / Maven control | 42.514 s (41.072–44.386) | In-process ART; 4 requested / 2 configured workers | 3 / 2,917,980 B | 452,526 B | 6,573,284 B |
| HotSpot / source patch | 24.132 s (22.832–24.190) | `-Xmx384m`, Serial GC, compact headers configured, 4 requested / 2 configured workers | 3 / 2,918,608 B | 444,504 B | 6,573,284 B |

For normal HotSpot runs, median one-second sampled child maxima were RSS 556,511,232 B and PSS
541,050 KiB; synchronized process-tree (parent plus child) PSS was 958,005 KiB, and the parent's
sampled PSS maximum was 523,863 KiB. Median child GC was 29 collections / 1,640 ms total pause.
ART's sampled process PSS maximum median was 961,295 KiB. These are sampled measurements on an
emulator, not kernel/cgroup peaks; the small difference in aggregate sampled PSS is not evidence of
a memory reduction. The child native-memory split was unavailable.

The constrained HotSpot run used a 320 MiB instrumentation-process memory-pressure fixture on a
2,593,198,080-byte API 35 emulator. It still configured `-Xmx384m` and Serial GC, completed R8 in
25.877 s, and sampled child maxima of RSS 554,508,288 B / PSS 539,648 KiB with synchronized
parent-plus-child PSS 1,289,026 KiB. Minimum sampled available memory was 585,117,696 B; the child
recorded 102 GC events and 9,092 ms total pause time. The generated APK (6,573,284 B, SHA-256
`ef6f83047997d4712f4aac0998198ffd0e44d944380fd9f13c82fa80342774ff`) installed and launched as
`com.torun.hero`, survived safe back navigation, and relaunched without a fatal startup exception.

These are valid source-child Billing/DEX/APK runtime results, but they use rejected Candidate C
(`0003-taskcollection-exact-pending-capacity.patch`), not the current Candidate D. Candidate C's
matched 300k source-built comparison was 49.21 s versus 34.77 s baseline (+41.5%) with no RSS/heap
improvement; it is not accepted. The Billing table is not a matched before/after source optimization
comparison either: the earlier physical-device baseline used G1 with `-Xmx363m`, while this
emulator run used Serial with `-Xmx384m`. The ART-vs-HotSpot timing table is a same-emulator backend
comparison, not proof of the source patch's isolated effect. The JDK 25 corpus workflow is being
used to qualify Candidate D against source-baseline and Maven controls; no physical-device
capacity or aggregate-memory improvement is claimed from this follow-up.

## Historical Candidate D0: source-patched HotSpot Billing run

Workflow `52083025813` used source revision `bf6e13e25526b25c119a16066d5ea88c53347cfb` with
`0004-taskcollection-in-place-filter.patch` (SHA-256
`ec12e87e1414f4644d3a221fdf9ecbb4dea833872c2995de8631926a5695ab17`). The child JAR was 59,611,392 B
(SHA-256 `c6fd3d684b107f85b4eaf6c35dced7e902f97208c603034a2abcee07b94d34c8`); the applied-diff hash
was `4255c7f745dc61b02edc41fadc4fa9cfce13f8cba7018c2ed487407db136934a`. The API 35 x86_64 emulator
input remained 416 program classes with 56 library paths.

This is Candidate D0, before the guarded `ArrayList` trim in current patch `09c0…`. Its JAR and
Billing results are historical and do not qualify Candidate D1.

The packaged Sketchware debug host APK was 328,908,128 B (SHA-256
`7f8e8b9cca45aab343162ea5ba581a2b61f00edd9252abff5b02277f68334273`); its embedded child R8 JAR
was 59,611,392 B. This is the runtime-enabled debug app artifact, distinct from the 6,573,284-byte
Billing project APK reported below.

Across three normal builds, ART R8 median time was 32.259 s (31.063–38.631) and source-patched
HotSpot R8 was 19.994 s (19.220–21.958), with 4 requested / 2 configured workers. ART output was
3 DEX / 2,917,980 B / SHA-256 `a9629bc3ba6e9866572a9d4ff850fb07978d0e96a6765a5394e253af5e80716e`,
with a 452,526 B mapping / SHA-256 `cef77d9cb4dd6aa942d36e6052785e3849b32ff889fe42ed661d56e9c1fb9437`;
HotSpot output was 3 DEX / 2,918,608 B / SHA-256
`e631475a78ccfe670564157ae8292c6ce8d80c8bebb94c7005e5802ad2ae7b4f`, with a 444,504 B mapping /
SHA-256 `fd5ded53602457a5d8341b727883e884581ac8f238b1a5d449150792577fc7af`. Both generated project
APKs were 6,573,284 B; their SHA-256 values were respectively
`ea0fede9b5d80977a51e1b74544c123cd8770be65d09a631105790aa3d2f028d` (ART) and
`ef6f83047997d4712f4aac0998198ffd0e44d944380fd9f13c82fa80342774ff` (HotSpot).

Each backend's DEX-set and mapping hashes were stable across its three normal runs; ART and HotSpot
produced different DEX/mapping bytes while preserving class-set/runtime validation. No
byte-for-byte ART/HotSpot mapping equivalence is claimed.

At each normal HotSpot run's maximum synchronized parent-plus-child PSS sample, median child/parent
PSS was 533,571 / 413,302 KiB and aggregate tree PSS was 953,370 KiB; the corresponding median child
RSS was 548,208,640 B. The child GC median was 61 collections / 7,442 ms pause. PSS was sourced from
`/proc/smaps_rollup`; these are sampled maxima, not kernel/cgroup peaks.

The constrained HotSpot run used a 320 MiB instrumentation-process pressure fixture on the same
2,593,198,080 B emulator, while the child retained `-Xmx384m` and Serial GC. R8 completed in
22.448 s; at the synchronized peak sample child PSS was 507,064 KiB, parent PSS 802,921 KiB, and
aggregate process-tree PSS 1,309,985 KiB. Child RSS at that sample was 521,478,144 B; the minimum
sampled available-memory value was 557,694,976 B. Over the full child interval its independent
sampled maxima were RSS 549,904,384 B and PSS 534,904 KiB (not to be summed with parent maxima).
The child had 102 GC events / 7,534 ms pause. The generated APK installed/launched, survived safe
back navigation, and relaunched with no fatal startup error.

Against Candidate C's same-emulator run, normal synchronized process-tree PSS medians were 958,005 KiB
(C) and 953,370 KiB (D), a 4,635 KiB / 0.48% decrease. The constrained one-run samples were
1,289,026 KiB (C) and 1,309,985 KiB (D), a 20,959 KiB / 1.63% increase. These are sampled values, not
repeated constrained measurements, and do not show a reliable aggregate-memory reduction. The
parent-buffer and streaming changes have allocated-byte measurements, but no matched parent-PSS
before/after run is available.

Candidate D0 verified Billing compilation and constrained runtime on an emulator. The 300k D0 corpus
comparison against the unmodified source JAR measured 35.83 s vs. 34.77 s (+3.05%) at the same tested
`640m` boundary, with slightly higher RSS and no peak-heap reduction. Its JFR allocation report is
still pending. Candidate D1 (`09c0…`) was later built/run for Billing in run `52090465326`; see the
following section. No physical-device or native-memory split was measured.

## Candidate D1: source-patched HotSpot Billing run

Workflow `52090465326` used R8 source commit `bf6e13e25526b25c119a16066d5ea88c53347cfb`, the guarded
`0004` patch SHA-256 `09c0dff7163fd1eb8b19d8677f4012e7adeb7ed3d49235c8f907259e913038c0`, and source
JAR SHA-256 `14c38eed2d4ead35a6c59c3515fefed826daa7d9b93e81fa1d0fef46f751fea6` (59,611,385 B); the
applied-diff SHA-256 was `83800b207b30293d8d546f29d068582ce6231baa2cb5a4d5487b975c1ddf5de9`. The Billing
input remained 416 program classes and 56 library paths on API 35 x86_64.

Across three normal builds, ART R8 median time was 59.064 s (58.443–64.414) and source-patched
HotSpot R8 was 26.292 s (26.089–26.624), with 4 requested / 2 configured workers. ART output was
3 DEX / 2,917,980 B (SHA-256 `a9629bc3ba6e9866572a9d4ff850fb07978d0e96a6765a5394e253af5e80716e`)
and a 452,526 B mapping (SHA-256 `cef77d9cb4dd6aa942d36e6052785e3849b32ff889fe42ed661d56e9c1fb9437`).
HotSpot output was 3 DEX / 2,918,608 B (SHA-256
`e631475a78ccfe670564157ae8292c6ce8d80c8bebb94c7005e5802ad2ae7b4f`) and a 444,504 B mapping
(SHA-256 `fd5ded53602457a5d8341b727883e884581ac8f238b1a5d449150792577fc7af`). Both generated project
APKs were 6,573,284 B; ART SHA-256 `ea0fede9b5d80977a51e1b74544c123cd8770be65d09a631105790aa3d2f028d`,
HotSpot SHA-256 `ef6f83047997d4712f4aac0998198ffd0e44d944380fd9f13c82fa80342774ff`.

Normal HotSpot used `-Xmx384m`, Serial GC, and compact headers configured. At the maximum synchronized
parent-plus-child PSS sample per run, median child/parent PSS was 530,895 / 416,014 KiB and aggregate
tree PSS 954,599 KiB; the child RSS at that sample was 545,427,456 B. These are one-second sampled
PSS values, not kernel/cgroup peaks; native memory was unavailable separately.

The constrained HotSpot run used a 320 MiB instrumentation-process memory-pressure fixture on a
2,593,202,176 B emulator. R8 completed in 27.851 s with the same 384 MiB Serial child. At the
synchronized peak, child/parent PSS was 489,003/803,424 KiB and aggregate process-tree PSS was
1,292,427 KiB; child max sampled RSS/PSS over its interval were 546,746,368 B / 531,795 KiB. Minimum
sampled available memory was 581,246,976 B, with 97 GC events and 8,144 ms total pause. The generated
Billing APK installed, launched, survived back navigation, and relaunched successfully.

The Sketchware debug host APK containing the runtime was 328,908,128 B (SHA-256
`7f8e8b9cca45aab343162ea5ba581a2b61f00edd9252abff5b02277f68334273`); the embedded child JAR size
and checksum are listed above. This is a valid Candidate D1 Billing integration result. It does not
establish a physical-device heap limit or a 15% memory reduction; the 300k CLI comparison showed
slightly higher sampled RSS and unchanged heap boundary against the source baseline.

## Follow-up: normalized APK timestamps and rendered Billing UI

Workflow [run 52005115666](https://github.com/Leonisaurov/Sketchware-Pro/actions/runs/52005115666), source commit `3d989613fd3fb6e45916272a58a648d1a3b52ee3`, reran the existing cold-plus-three-warm API 35 ART Billing profile against the same immutable `.swb` SHA-256 `8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e`. This follow-up resolves the earlier attribution gap: the previous run found that 702 of 928 entries differed only in the local DOS timestamp and central-directory `dateTime`, while payloads and DEX were stable.

`ProjectBuilder` now normalizes those two timestamp fields in the sealed **unsigned staged APK**, before DEX validation and transactional publication; `signDebugApk()` subsequently signs that normalized artifact. The normalizer validates ZIP32 structure and all local/central entry headers before writing, rejects unsupported ZIP64/multi-disk inputs without partial edits, and reports the number of entries it changed. Production ART, R8 settings, compiler semantics, transaction publication, and signing configuration were not changed.

All four resulting APKs are 6,577,380 bytes and have the same SHA-256, `2d98ea43470c15e438a41edba07589c9b1462346d28208b85588b74f4e2eb041`. The reproducibility analyzer reports identical entry contents, order, compressed streams, signing material, and certificates; there are no changed ZIP metadata entries, central-directory changes, EOCD changes, opaque-region differences, or difference causes. The four installed APKs therefore demonstrate byte-for-byte reproducibility for this pinned Billing project and testkey configuration; this is not a general claim for arbitrary projects or user-provided signing keys. The R8 DEX-set digest remains `3989e6c0f2d8c07f1fe2325bfdd09efda52a731f0e4555aa7fce6823fb4f6721`, with the same three DEX hashes listed above, and mapping remains 446,436 B / `df05e577ec5a47873ba9695cdcd6a14d341f9553c9e03300d5a38da2a7313278` in all runs. No performance improvement is claimed; this change adds archive scanning and has no comparable before/after packaging timing measurement.

The generated APK passed PackageManager installation, `am start -W`, the bounded eight-second process check, and resumed-activity checks in every run. The API 35 UIAutomator hierarchy had 21 on-screen nodes at 320×640 and displayed the expected `Free` state. The smoke selected only `com.torun.hero:id/backButton` (whose pinned source handler calls `finish()`), verified that the Billing activity left the foreground, and relaunched it successfully; it never activated a purchase button or subscription-management control. A screenshot was captured and checked for PNG dimensions, but both it and the raw hierarchy remained in runner-temporary storage; the uploaded report contains only the sanitized rendering summary and screenshot digest.

No fatal exception or process death occurred. Startup warning-line counts were 90–93 per run and include system/emulator messages; focused logcat still shows the sample's repeated Billing 9.1.0 `IllegalArgumentException: Service not registered` while unbinding during `MainActivity.onResume()` / `onDestroy()`. It is nonfatal in this workflow and belongs to the immutable external sample, which was not modified. The diagnostics binary guard passed; no APK, `.swb`, JAR, DEX, screenshot, or raw UI hierarchy was uploaded. The Android build/unit-test job, Billing APK analysis, all four API 35 ART builds, install/UI assertions, and artifact guard passed in run 52005115666. The earlier startup-only/no-interaction and APK-nonreproducibility statements above remain historical records and are superseded by this follow-up for the stated pinned fixture and signing configuration.