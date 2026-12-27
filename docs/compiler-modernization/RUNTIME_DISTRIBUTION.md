# HotSpot runtime provenance and redistribution gate

## Pinned artifacts and known provenance

| Component | Pinned identity | Hash/license known in this checkout |
|---|---|---|
| OpenJDK runtime | MorpheApp `morphe-jvm` release `jdk-25.0.5.1-3`; Morphe source commit `eea3d096264aa21048329248e1ba45b771da3ec4` | x86_64 archive `openjdk-x86_64.tar.xz`, SHA-256 `909a4e87c7b7c1ac4b589a2765c623707f30182e6eef273ca8127d3604515303`; aarch64 archive `openjdk-aarch64.tar.xz`, SHA-256 `eb40bfc0f032fc2850c47d6d6dfeadd8aaa482ac67e0f20e65cc414596c4b5f3` |
| Termux package base | `termux/termux-packages` commit `03e9cd534fced86f571412e33e5865575db9566b` | Referenced by `tools/hotspot-diagnostic/README.md`; exact applied patch inventory has not been recovered |
| R8 ART control | Official Maven `9.4.26` | JAR SHA-256 `870354f719912241712d6773bfd7c66b1138b790a1ee547dc4726c6ddcf2c332`; BSD 3-Clause |
| R8 HotSpot child | Full source build from R8 commit `bf6e13e25526b25c119a16066d5ea88c53347cfb`, guarded `0004-taskcollection-in-place-filter.patch` | Source SHA-256 `151e285f256b2edb0b6251e80c7057622f53b78ef9d9555edde4939eac8fae38`; patch SHA-256 `09c0dff7163fd1eb8b19d8677f4012e7adeb7ed3d49235c8f907259e913038c0`; JAR SHA-256 `14c38eed2d4ead35a6c59c3515fefed826daa7d9b93e81fa1d0fef46f751fea6` / 59,611,385 B; applied-diff SHA-256 `83800b207b30293d8d546f29d068582ce6231baa2cb5a4d5487b975c1ddf5de9`; BSD 3-Clause |
| Runtime extractor dependencies | Apache Commons Compress `1.28.0`; XZ for Java `1.10` | Apache-2.0 and public-domain/0BSD respectively; notices are collected from dependency JAR metadata by `prepareHotspotLibraryNotices` |

The OpenJDK source and recipe are referenced at:

- `https://github.com/MorpheApp/morphe-jvm/tree/eea3d096264aa21048329248e1ba45b771da3ec4`
- `https://github.com/MorpheApp/morphe-jvm/releases/download/jdk-25.0.5.1-3/openjdk-source.tar.gz`
- `https://github.com/MorpheApp/morphe-jvm/releases/download/jdk-25.0.5.1-3/openjdk-recipe.tar.xz`
- OpenJDK base license: GPL version 2 with the Classpath Exception.

`app/build.gradle` requires the full source-built HotSpot R8 JAR and validates its sidecar version,
source commit/file hash, patch hash, applied-diff hash, and built-JAR SHA-256 before packaging it.
`runtime-metadata.properties` records that provenance; the original Maven R8 remains the ART control.
The separate `tools/hotspot-diagnostic` APK intentionally remains on the Maven R8 control artifact.
The earlier unguarded Candidate D artifact (`c6fd3d684b107f85b4eaf6c35dced7e902f97208c603034a2abcee07b94d34c8`, applied diff `4255c7f745dc61b02edc41fadc4fa9cfce13f8cba7018c2ed487407db136934a`) is historical and not the current HotSpot JAR.
The earlier experimental patch `0003` produced JAR SHA-256
`f74fae85e8428cb44b0bc6d8477ab8c4f212faee2083920761a4b1eb19a9fae8` in run `52067678809`; that
artifact is historical, not the current child candidate.
`HotSpotRuntimeInstaller` verifies the runtime archive before extraction and preserves its `LICENSE`,
`NOTICE`, and `legal/` files; the app also copies `THIRD_PARTY_NOTICES.txt`. The Morphe manager and
patcher are GPL-3.0 but are not copied into this project. The current notice file links to some
license texts instead of bundling every complete text.

## Unresolved legal and provenance questions

Do not treat this inventory as redistribution approval. Before publishing any runtime-bearing APK,
resolve and record all of the following:

- Fetch the exact source and recipe archives for `jdk-25.0.5.1-3`; record their SHA-256 values and
  verify that they correspond to both ABI-specific runtime artifacts.
- Identify every Morphe-specific patch and the exact Termux patch set in those archives, with the
  source file, origin, revision, and applicable license. The pinned base commit alone does not
  identify which patches were applied to each binary.
- Audit per-file OpenJDK, Termux, Morphe, R8, Commons Compress, and XZ notices. Confirm which full
  license texts and attribution notices must accompany each distribution format.
- Obtain legal review of GPL-2.0-with-Classpath-Exception corresponding-source obligations for the
  distributed runtime. Confirm that the upstream source/recipe archives satisfy the applicable
  offer/accessibility and version-matching requirements; do not assume that a URL in an APK is
  sufficient.
- Add a checksum manifest, exact source/patch/build recipe, and required full notices to the release
  package (or other legally approved distribution location). Verify what remains accessible to a
  recipient if the source host becomes unavailable.

## Reproducible release procedure after approval

1. Freeze the ABI-specific runtime archive, R8 JAR, dependency lock/versions, Morphe source commit,
   Termux commit, source archive, recipe archive, and all checksums in a release manifest.
2. Rebuild the runtime from the matching source and recipe in a clean environment; compare the
   output hash where the upstream build is reproducible and document any nondeterminism.
3. Package the complete required license texts and notices alongside the runtime, R8, and extractor
   dependencies. Test that the APK includes them and that runtime extraction retains its legal files.
4. Publish the exact corresponding source/patches and recipe with the same version/ABI identifiers
   and verify download/checksum availability before releasing any runtime-bearing APK.
5. Keep the runtime opt-in and unpublished until the owner/legal review signs off. Only then may an
   authorized maintainer enable the hard-disabled one-day ARM64 Actions test job and set
   `SKETCHWARE_HOTSPOT_ARM64_DEVICE_TEST_LEGAL_APPROVAL=true`; it is not a public release mechanism.
   The Sketchware Pro production default must not change as part of this licensing work.