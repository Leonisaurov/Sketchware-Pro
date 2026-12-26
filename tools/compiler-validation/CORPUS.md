# External Sketchware project corpus

## Registry and acquisition policy

The machine-readable registry is `corpus-registry.json`. Project snapshots are
not copied into this repository. Before using an external input, acquire only
the pinned file, verify its SHA-256, read its license and asset terms, and keep
the original frozen. The validation harness accepts the snapshot as external
input; an authorized wrapper must import it into a disposable project/work area
and must not launch the generated application or call project services.

Current status: two external snapshots are pinned. OpenCore remains
**unclassified** because its project records and embedded asset rights are
unresolved. The Billing sample is conservatively **small** from its visible
inventory and has now passed the real BackupRestoreManager/DesignActivity/
ProjectBuilder path on an API 35 emulator. One initial ART baseline and three
additional ART plus three experimental HotSpot runs are recorded in
[`REAL_PROJECT_BASELINE.md`](../../docs/compiler-modernization/REAL_PROJECT_BASELINE.md).
No eligible medium-sized public project has been verified.

## Candidate: OpenCore 1.0.2

- Repository: <https://github.com/ragedriver/OpenCore>
- Pinned snapshot tree commit:
  `6d3ca44df4f474aea262429023627d78e1859971`
- Main branch head observed during lookup: `fd3badc30dec9db5bdd793550ba16333d1531b27`.
- Snapshot path: `source/sketchware-pro/OpenCore v1.0.2.swb`
- Pinned source: <https://github.com/ragedriver/OpenCore/blob/6d3ca44df4f474aea262429023627d78e1859971/source/sketchware-pro/OpenCore%20v1.0.2.swb>
- Git blob SHA-1: `79a7f39b50100ab3dffb86fc577fbf9948265825`
- Archive size: 225,809 bytes; archive CRC/integrity check passed.
- Input SHA-256: `420d403c12ad6ec9740528f57079eaea546d5aba74532b7fad0b208f26c8b21d`
- Repository license: root `LICENSE` at the pinned revision is AGPL-3.0; its
  tree blob SHA-1 is `0ad25db4bd1d86c452db3f9602ccdbe172438f52`. No binary is
  vendored. Individual image asset notices were not reviewed, and no binary is
  redistributed from this repository.
- The pinned README describes OpenCore as a library of Android app elements,
  tools, and components, lists API 21–33 support, and explicitly tells Sketchware
  Pro users to restore a backup from this directory. This is evidence that the
  repository intentionally publishes SWB inputs, not evidence that this backup
  has been successfully imported here.

Static inventory of the archive (no project code executed):

- 24 ZIP entries; 225,809 compressed bytes. The encrypted `project` map was
  decrypted in memory using the checked-in `BackupFactory` AES-CBC routine and
  yielded `sketchware_ver` `150`; only that non-sensitive metadata value was
  recorded.
- `data/file` (320 B), `data/view`
  (143,056 B), `data/logic` (6,496 B), `data/resource` (320 B), and
  `data/library` (736 B). Their activity/view/logic/dependency records were not
  decoded. The checked-in AES-CBC routine and AES-128-ECB with the raw
  `sketchwaresecure` key did not yield valid JSON; no matching record-format
  decoder was found in this checkout. Do not infer record counts or library
  names from their lengths.
- `data/custom_blocks` is JSON with four entries. `data/local_library` and
  `data/permission` are verified empty JSON arrays. The built-in library payload
  remains opaque, so an empty local-library list does not imply no dependencies.
- The decrypted opaque `data/library` bytes contain marker strings for `admob`,
  `compat`, `firebaseDB`, and `googleMap`; they are not a parsed dependency
  manifest and their enabled states are unknown.
- Archive paths contain one icon and four images; sound/font entries are only
  `.nomedia` markers. This is a filename inventory, not a decoded resource or
  license review.
- `data/project_config` and `data/build_config` are JSON maps. This pass read
  only non-sensitive build settings: project minSdk 21, targetSdk
  33, Java 11, and D8. These are project configuration, not the actual Android
  API/app/R8 versions used by a future build; those must be recorded per run.
- `data/java` is empty (0 bytes). This does not imply the generated project has
  no compiler work; the opaque view/logic payloads may produce source files.
- Four AdMob unit-ID-shaped matches were found in decoded text; all four are the
  same known Google test unit ID. The value is not copied here. Selected Google
  API-key, AWS access-ID, and private-key-marker patterns had zero matches.
  These checks are heuristic and do not prove that the archive has no sensitive
  information. Do not launch the project or call services during validation.
- Classification is `unclassified`: activity/view/logic counts, built-in
  dependencies, compiled classes, and D8/R8 work are unknown. Archive size alone
  is not enough to label the project small, medium, or large.

Import compatibility is structurally plausible: the checked-in
`BackupFactory.restore()` consumes `.swb` ZIPs, decrypts the `project` map, and
copies `data`/`resources`. The code that decodes the activity/view/logic/library
payloads was not identified in this checkout; applying the `project` AES-CBC
routine to those records does not yield JSON. The restore path was not run on an
Android device. Metadata version `150` may require migration. The existing
importer does not accept an arbitrary Android Studio source ZIP or generic
`project.json` as a substitute for a Sketchware backup.

The project remains an **external-only, unclassified lead**, not a usable
measured workload: its view/logic and built-in dependency records remain
opaque, embedded image rights are unresolved, and device import was not tested.
The wrapper must read the `.swb` from an immutable snapshot and restore/build
from a separate disposable copy; it must not write migration output into the
frozen input.

## Candidate: Google Play Billing 9.1.0

- Repository: <https://github.com/torunbd/sketchware-pro-google-play-billing-v9.1>
- Pinned commit: `2af606490f77daa40763504b251179dcf9b4741a`.
- Snapshot path: `SWB/GooglePlayBilling v1.0 (com.torun.hero, 1) 2026-11-12T202109.swb`.
- Pinned source: <https://github.com/torunbd/sketchware-pro-google-play-billing-v9.1/blob/2af606490f77daa40763504b251179dcf9b4741a/SWB/GooglePlayBilling%20v1.0%20%28com.torun.hero%2C%201%29%202026-11-12T202109.swb>
- Git blob SHA-1: `9ebcf8189bd6836c5c347735b0fd9186af640bba`.
- Archive size: 790,976 bytes; 42 entries; ZIP integrity passed.
- Input SHA-256: `8ae42d3f7f81baff154222206e0a0c834915c0d0f9d370dcedd47ccea7fd703e`.
- The pinned repository `LICENSE` is MIT (license blob SHA-1
  `ac181997cef7978b0fc6ebc15e8ea488f651ba7d`). The Google Maven POM for
  `com.android.billingclient:billing:9.1.0` names the Android Software
  Development Kit License and lists nine direct compile dependencies. The
  bundled library has a 65-entry third-party notice map and 744,708 bytes of
  license text, including the SDK agreement. This does not prove complete
  transitive notice coverage or unrestricted redistribution; the `.swb` stays
  external-only and is not copied into this repository or CI artifacts.
- The pinned README calls the file a ready-to-import Sketchware Pro project and
  says its Google Play Billing Library 9.1.0 setup is included. Real purchases
  still require Google Play Console products/test configuration; no project
  code or purchase flow was executed.

Static inventory (no project code executed):

- The encrypted `project` map was decoded in memory with the checked-in
  `BackupFactory` routine. It identifies `Google Pay Billing`, package
  `com.torun.hero`, project version `1.0`/code `1`, and Sketchware version `150`.
- `data/view_root` is JSON with one root, `main.xml`. The `data/view` (47,072 B)
  and `data/logic` (480 B) payloads are encrypted and were not decoded, so widget
  and block counts remain unknown. Applying the checked-in AES-CBC routine and
  AES-128-ECB with the raw `sketchwaresecure` key did not yield valid JSON. The
  archive has one readable source asset, `data/files/java/MainActivity.java`
  (36,241 B); it is not evidence that the generated project contains only one
  compiled class.
- Five drawable XML files are included (3,032 B total). `resources/icons/icon.png`
  is a zero-byte entry; there are no non-placeholder image, sound, or font
  payloads. `data/file` (128 B), `data/resource` (32 B), and `data/library`
  (496 B) are also opaque encrypted records.
- `data/local_library` lists one bundled local library, `billing-v9.1.0`, package
  `com.android.billingclient`; it includes `classes.jar` (599,259 B),
  `classes.dex` (457,084 B), its manifest, resources, ProGuard file, and third-
  party notices. The README says no separate Billing dependency download is
  needed. The Maven POM still declares nine direct compile dependencies, while
  the project's built-in dependency record is opaque; its complete dependency
  and license closure is not established by the bundled notices.
- `data/build_config` declares Java 11 and D8. The project metadata does not
  establish min/target SDK in the inspected fields. Selected raw-archive
  credential-pattern checks found no Google API-key, AWS access-ID, or private-
  key markers; encrypted payloads were not scanned, so this is not a full secret
  review.
- Classification is `small`, justified by one listed view root, one Java source
  asset, one bundled local library, and five small drawable XMLs. Encrypted
  view/logic payloads leave component and generated-class counts unknown; this
  is not classified as medium or large.
- Manifest: `manifests/google-play-billing-v9.1-small.json`. For validation,
  download only the pinned file into the disposable snapshot root as
  `GooglePlayBilling-v1.0.swb`, verify its SHA-256, and keep that snapshot
  immutable. The manifest expects the wrapper to publish `artifacts/app.apk`
  and `artifacts/dex/` under the result directory.
- The archive shape is compatible with the visible `BackupFactory.restore()`
  path (`project`, `data`, `resources`, and `local_libs` entries).
  `BackupRestoreManager` detects `local_libs` and offers an explicit copy choice;
  the real API 35 emulator test selected copy and verified the restored Billing
  JAR/DEX hashes, project inventory, and normal `DesignActivity` Run action.
  Restore, ProjectBuilder, R8, transactional DEX publication, APK integrity,
  and V1 observability are verified. The generated APK was not executed, and no
  physical-device behavior is claimed. See the baseline report for per-run
  timings, hashes, DEX provenance, and missing metrics.

## Search results and remaining corpus

- `djgamingvip/Sketchware-Projects` at commit
  `53de10a1bede24b9cef669ecc4c6460e84541586` contains five `.swb` files (about
  0.78–7.47 MB) in its pinned tree, but no repository `LICENSE` was present
  there. Its README says it is a Sketchware project; the artifacts were not
  downloaded or used because redistribution and embedded-asset rights are
  unverified.
- `AttoDev77/Sketchware-Pro-Projects` at commit
  `7b9c087d66af82493b0b57802f63986b82a5ca84` contains three `.swb` files and
  describes itself as an open-source project collection, but GitHub reports no
  repository license and no `LICENSE` file is present. The description alone
  is not a redistribution grant; none of its archives was downloaded. The tree
  names an iOS-dialog sample, an admin video-publishing sample, and a user
  video-publishing sample, but their contents/complexity were not inspected and
  file sizes alone are not used to classify them.
- `jataian/sketchware` at commit
  `182d159665b959889a9c9f537c3dc8cb6a219ce8` declares GPL-3.0 but has no `.swb`
  file in its tree, so it is not an importable project candidate.
- Search results for the official Sketchware Pro repository and its forks were
  application source/documentation, not an inspected project snapshot. The
  Billing sample is the only additional candidate here with an explicit root
  license and a pinned, hash-verified project input.
- GitHub discussion [#799](https://github.com/Sketchware-Pro/Sketchware-Pro/discussions/799)
  includes a maintainer reply that the `view` file is encrypted and decrypts to
  JSON with `sketchwaresecure`; it does not specify a cipher mode or record
  framing. The checked-in project-map CBC routine and direct-key AES-128-ECB
  did not decode the inspected view records; this supports the opaque-format
  limitation, not an import-failure claim.
- Issue [#2036](https://github.com/Sketchware-Pro/Sketchware-Pro/issues/2036)
  describes one user's dependency-model concern after restore. It is an
  anecdotal warning to verify dependencies, not evidence about this candidate.
- The searches did not verify an importable `project.json` or an authorized
  generic source ZIP. The checked-in importer accepts SWB backups, not generic
  JSON files.
- The search was not exhaustive. No next medium or large public snapshot with
  a verifiable `.swb`, explicit project/asset redistribution terms, dependency
  clarity, immutable revision, and no private resources was verified. Do not
  manufacture a workload from the synthetic 67,660-class fixture.

Medium/large submissions need an owner-authorized or clearly licensed snapshot,
an immutable origin/revision and SHA-256, import format and importer version,
inventory-based complexity justification, dependency and private-resource
review, toolchain settings, and permission to retain or redistribute the
snapshot. The validator core does not need modification to accept externally
supplied inputs.