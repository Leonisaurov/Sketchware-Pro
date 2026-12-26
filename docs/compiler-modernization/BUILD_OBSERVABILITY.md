# Compiler build observability and frozen-project validation

## Build records

Each build attempts to write a version-1 JSON record to the app-private
`files/compiler-observability/<build-uuid>.json` directory. A failed telemetry
write is swallowed and does not change compilation or transaction outcomes.
The record contains no signing credentials, absolute paths, project IDs, or
source contents. The machine-readable contract is
`tools/compiler-validation/build-observability.schema.json`.

Metrics are snapshots at existing lifecycle boundaries, not a profiler:

- D8 records each class-to-DEX or DEX-merge call, its wall duration, input
  count, available class/dependency counts, and output DEX count/bytes. D8's
  effective internal worker count and input class count for directory inputs
  are null because those values are not exposed by the invocation API.
- R8 records its invocation duration and executor configuration. The observed
  maximum active worker tasks comes from the actual executor's task lifecycle,
  not from the configured thread count. Class count remains null when R8 does
  not expose it.
- HotSpot records the pinned R8/JDK versions, request and effective worker
  configuration, configured child heap budget, retry count, child elapsed time,
  exit status, and compact-header configuration. Compact-header activation and
  child RSS/heap/peak memory are null: there is no low-overhead child-process
  memory source in the current Android runner. Parent process RSS is read from
  `/proc/self/status` where available; parent PSS and ART GC counters use
  Android runtime APIs when available. Parent and child measurements are
  separate; RSS is never summed across processes.
- Cache hit/miss/reuse counts and key/lookup duration are recorded where the
  HotSpot result cache is attempted. Corrupt entries that are actually discarded
  count as invalidations; ordinary age/capacity pruning is not misreported as a
  build-key invalidation. Time spent compiling a result that was not reused is
  measured separately. Disabled cache counters remain null.
- Artifact SHA-256 values come from the existing transaction manifest digest
  pass. DEX inventory records the project D8/R8 output-set names and sizes;
  APK/AAB inventory separately lists packaged `classes*.dex` entry names and
  uncompressed sizes from the ZIP directory. Neither operation parses or hashes
  DEX contents a second time. APK/AAB, mapping, and project DEX-set hashes are
  keyed by artifact role; filesystem paths are omitted.
- Parent heap/RSS/PSS and GC values are sampled at build/compiler/phase
  boundaries only. They are not continuous peaks. `maxObservedBoundary*` is the
  maximum of those snapshots, not a claim about an unsampled peak.
- AAB module archive preparation and bundle-tool execution are separate phase
  records, so ZIP/archive time is not conflated with the bundle command.

Phase durations are wall-clock intervals; nested build-preparation and
dependency-resolution intervals can overlap and should not be added as if they
were disjoint. A JSON `null` means unavailable/not observed; a numeric zero is
reserved for a measured zero or a measured counter. Build output generation is
best-effort and does not participate in artifact publication.

## Frozen-project harness

`tools/compiler-validation/validate_snapshot.py` accepts a caller-supplied
snapshot and manifest. It never creates or labels a real Sketchware project.
Supported classifications are `small`, `medium`, `large`, and `synthetic`;
synthetic fixture results remain explicitly synthetic.

Manifest schema: `tools/compiler-validation/project-snapshot-manifest.schema.json`.
The manifest lists relative input paths and their expected SHA-256 values, plus
artifact roles/paths expected in the run output. Symlinks, traversal paths,
missing inputs, and hash mismatches are rejected. The runner fingerprints the
entire input tree before and after the build, refuses a result directory inside
the snapshot, and records the relevant manifest input hashes. If the build
modifies the snapshot, the result is a failure.

Example manifest shape (replace the digest with the actual input digest):

```json
{
  "schemaVersion": 1,
  "projectClassification": "small",
  "inputs": [
    {"path": "project.json", "sha256": "0000000000000000000000000000000000000000000000000000000000000000"}
  ],
  "artifacts": [
    {"role": "apk", "path": "artifacts/app.apk"},
    {"role": "dex_set", "path": "artifacts/dex"}
  ]
}
```

Example invocation for an authorized build wrapper that runs Sketchware's
existing build procedure and copies its app-private JSON record to
`$SKETCHWARE_BUILD_RESULT_DIR/instrumentation.json`:

```sh
python3 tools/compiler-validation/validate_snapshot.py \
  --manifest /private/snapshots/project.manifest.json \
  --snapshot /private/snapshots/project \
  --result-dir /private/results/project-baseline \
  --run-role baseline \
  --comparison-group project-2026-01 \
  -- /private/wrappers/build-sketchware-project
```

Run the candidate with the same snapshot and manifest, the same comparison
group, `--run-role candidate`, a separate result directory, and the candidate
build wrapper. The command is passed as an argument vector (not through a
shell). Its output directory is exposed through environment variables; command
text and absolute paths are not copied into the JSON result. Expected artifact
hashes and the instrumentation record are embedded in
`validation-result.json`; the result schema is
`tools/compiler-validation/validation-result.schema.json`.

The self-test's successful baseline result is classified `synthetic`, reports
`snapshotUnchanged: true`, and contains verified hashes for the synthetic APK
and instrumentation record. Its mutation test reports
`failureCategories: ["input_snapshot_modified"]`; its missing-artifact test
reports `failureCategories: ["expected_artifact_missing"]`. These are harness
correctness examples only and contain no compiler performance measurements.

The harness's own four host tests use an explicitly `synthetic` input and a
synthetic artifact writer. Their passing `baseline`/`candidate` records validate
manifest identity, artifact hashing, failure handling, and snapshot immutability
only; they are not Sketchware compilation or performance measurements. No real
project snapshots are present in this checkout, so no real-project baseline or
candidate result is claimed.