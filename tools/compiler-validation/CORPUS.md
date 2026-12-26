# External Sketchware project corpus

## Registry and acquisition policy

The machine-readable registry is `corpus-registry.json`. Project snapshots are
not copied into this repository. Before using an external input, acquire only
the pinned file, verify its SHA-256, read its license and asset terms, and keep
the original frozen. The validation harness accepts the snapshot as external
input; an authorized wrapper must import it into a disposable project/work area
and must not launch the generated application or call project services.

Current status: one **unclassified external candidate** is registered. It is
not yet a device-restored or compiled corpus baseline because this VM has no
Sketchware device runtime. Its status intentionally remains pending; no
performance result is attached.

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
  decoded. Applying the checked-in AES-CBC decryption routine to these entries
  did not yield JSON; no further record-format decoder was used. Do not infer
  record counts or library names from their lengths.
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
payloads is not present as readable source in this checkout, and the restore
path was not run on an Android device. Metadata version `150` may require
migration. The existing importer does not accept an arbitrary Android Studio
source ZIP or a generic `project.json` as a substitute for a Sketchware backup.

The project is suitable only as an **external candidate** after its license,
identifier, and payload-decoding reviews. It has not been restored, compiled,
or compared. It cannot yet be assigned a corpus classification or used as a
performance workload. The wrapper must read the `.swb` from an immutable
snapshot and restore/build from a separate disposable copy; it must not write
migration output into the frozen input.

## Search results and remaining corpus

- `ragedriver/OpenCore` is the only inspected public repository here with a
  tree-pinned, hash-verified `.swb` and a repository-level license. It remains
  external-only and unclassified pending asset/identifier review, payload
  decoding, and device import.
- GitHub discussion [#799](https://github.com/Sketchware-Pro/Sketchware-Pro/discussions/799)
  includes a maintainer reply that the `view` file is encrypted and decrypts to
  JSON with `sketchwaresecure`; this supports the format investigation but is
  not a project snapshot.
- Issue [#2036](https://github.com/Sketchware-Pro/Sketchware-Pro/issues/2036)
  describes one user's dependency-model concern after restore. It is an
  anecdotal warning to verify dependencies, not evidence about this candidate.
- Searches did not verify an importable `project.json` or arbitrary source ZIP.
  The checked-in importer accepts SWB backups, not generic JSON files.
- A final broad search for other licensed SWB/project-JSON repositories was
  rate-limited (HTTP 429); the corpus search is not exhaustive, and no absence
  claim is made beyond the candidates recorded above.
- No medium or large public snapshot with complete redistribution terms,
  dependency closure, immutable revision, and no private resources was verified.
  Do not manufacture a workload from the synthetic 67,660-class fixture.

Medium/large submissions need an owner-authorized or clearly licensed snapshot,
an immutable origin/revision and SHA-256, import format and importer version,
inventory-based complexity justification, dependency and private-resource
review, toolchain settings, and permission to retain or redistribute the
snapshot. The validator core does not need modification to accept externally
supplied inputs.