# Build artifact transaction contract

## Published outputs and lifecycle

`DesignActivity.BuildTask` and `ExportProjectActivity.BuildProjectTask` start a
workspace transaction before clearing generated project output. The transaction
snapshots the previously published DEX directories, ProGuard/StringFog mapping
outputs, intermediate APKs, and the final APK/AAB path used by that build.
Existing output names remain unchanged for `ProjectBuilder` and external
consumers.

DEX and mapping outputs are useful independently to the compiler and to the
experimental HotSpot path, but they are not committed independently. They are
prepared and validated while the prior generation remains recoverable, then
committed together with the required APK or AAB. APKs are built at a
transaction-specific sibling path, checked for the exact expected indexed DEX
entries and byte contents, and atomically moved to their legacy path. Zipalign
and signing use the same staged-and-validated publication path. App bundles
retain their existing release path and signing policy.

The legacy paths are mutable storage, not lock-free snapshots. Every in-app
reader of those paths must use `BuildArtifactTransaction.withCommittedOutputs`
for the complete read, or use `snapshotCommittedFile` for asynchronous
consumers. The debug installer and signature viewer use immutable snapshots;
R8/D8, mapping, HotSpot cache, and bundle consumers execute inside the build
transaction. The snapshot API accepts an optional timing observer; the installer
and signature viewer attach their wait/copy timings to the corresponding
successful build record. Source export and the hidden temp-workspace cleanup use
a maintenance transaction and roll back after the workspace operation, so a
recursive delete cannot remove the prior committed artifacts. File-existence
checks do not read artifact contents. Readers that bypass the content-read API
are outside the consistency contract.

## Commit and recovery

The transaction lock is a `FileChannel` interprocess lock in a hidden sibling
directory derived from the canonical project-workspace path. A process-local
fair lock supplements it. Writers serialize for the transaction lifetime;
readers serialize with writers and with recovery. Both locks are released by
the operating system if the process terminates.

Before public outputs can be modified, a versioned journal and checksummed
backups are written and an active-generation marker containing the journal
version and checksum is atomically installed. Journal updates write a new
version before atomically updating that pointer, so a crash between those steps
leaves the previous journal authoritative. Commit is the atomic same-directory
rename of `committed-build.properties`; the manifest records a generation UUID
and SHA-256 for each output. Cancellation is honored up to that rename. Once it
succeeds the new generation is irreversible, and a later cancellation cannot
roll it back.

On the next transaction or committed-output read, an active marker triggers
recovery under the interprocess lock. A fully published manifest whose output
hashes match is accepted and cleanup is completed. Otherwise recovery validates
the journal and every prior-output backup before restoring any output. Missing,
corrupt, or inconsistent metadata fails closed; recovery never promotes
uncommitted artifacts. Repeating successful recovery is idempotent. A manifest
without an active marker is also checked against the referenced output hashes
before it is exposed to a reader.

Staged files and manifests are placed beside their destinations so publication
uses same-filesystem atomic rename. If Android storage does not support the
required file lock or atomic move, publication fails rather than falling back
to a non-atomic replacement. External release APK/AAB outputs are staged beside
their existing destination, while their build transaction lock is scoped to
the owning Sketchware project workspace.

## Validation

The unit suite covers complete commit, stale secondary DEX removal, injected
APK-packaging failure after DEX publication, cancellation, process-interruption
recovery, corrupt metadata, coordinated readers/writers, and a separate-JVM
publication-lock test. The actual APK test uses the app-pinned D8 and existing
`ApkBuilder`, then validates numeric DEX entry ordering, DEX integrity, and
exact entry bytes. The Android-capable
`.github/workflows/compiler-modernization.yml` workflow already runs
`:app:testDebugUnitTest`.

## Transaction timing data

Build records optionally include measured writer lock acquisition/wait,
snapshot creation, journal writes, manifest preparation, staged-file
publication, commit, and recovery durations. Reader wait and snapshot-copy
durations are recorded only when the reader supplies a timing observer; the
in-app APK snapshot consumer does so. A null value means that an operation did
not occur or the caller had no observer, while zero is a measured zero-duration
total. These metrics do not change lock scope, rollback, hashing, atomic rename,
or recovery behavior. See `BUILD_OBSERVABILITY.md` for the versioned schema and
the frozen-project harness.