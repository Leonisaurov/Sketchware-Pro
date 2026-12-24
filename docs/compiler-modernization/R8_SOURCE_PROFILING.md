# R8 source checkout and profiling runbook

## Pinned source and current blocker

- Official repository: `https://r8.googlesource.com/r8/`.
- Required release and revision: `9.4.26`, commit
  `bf6e13e25526b25c119a16066d5ea88c53347cfb`.
- The official Gitiles page resolves that revision to root tree
  `b9d2f15613ce9ab5dee1c4c282d84f847643efee`:
  `https://r8.googlesource.com/r8/+/bf6e13e25526b25c119a16066d5ea88c53347cfb/`.
- The local checkout contains the pinned R8 binary and benchmark harness, not an R8 source checkout.
  No source build, phase instrumentation, source-symbol profile, or new internal optimization was
  performed. Do not substitute another R8 revision or repeat the rejected ProgramMethodSet and
  removed-node-list experiments.
- The `/data` volume is 20 GiB with 81,772,544 bytes free at inspection. Reaching the existing
  corpus builder's 1-GiB free-space preflight alone requires another 991,969,280 bytes. A safe
  isolated source/profile run should be provisioned on a persistent volume with at least 10 GiB
  free; this is a conservative capacity target, not a measured minimum for the R8 checkout.
- A later 2026-12-24 cross-mount recheck found only 9,220,096 bytes free on `/data` (the value
  fluctuated during the session). The alternate `/` filesystem had 4,940,214,272 bytes free, below
  the 10-GiB target; `/tmp` had 32,559,104 bytes, and `/dev/shm` had 4,175,638,528 bytes but is
  RAM-backed with only 1,740,148,736 bytes of system memory available at the time. Reaching the
  persistent-volume target requires an additional 10,728,198,144 bytes on `/data`.
- Existing data was inspected and left untouched: Gradle caches (1.3 GiB), Gradle distributions
  (310 MiB), `~/.cache` (810 MiB), `app/build` (468 MiB), the shared corpus workspace (1.3 GiB), and
  repository `workspace/`. No cache or build directory should be removed to create room.
- The host has OpenJDK 21 but not the JDK 11 source-build environment. The existing pinned workflow
  installs JDK 11 for R8 compilation, JDK 21 for measurements/MAT, and `depot_tools` commit
  `5aa429223a9311d10460e5e96947e68abb591119`. GitHub Actions is still blocked by the recorded
  fork-level HTTP 422; do not retry activation or trigger-only commits.

## Reproducible pinned source build

Use a new, empty source directory on the provisioned volume. Keep the official R8 checkout separate
from both the preserved corpus and candidate patches.

```sh
R8_SOURCE_COMMIT=bf6e13e25526b25c119a16066d5ea88c53347cfb
DEPOT_TOOLS_COMMIT=5aa429223a9311d10460e5e96947e68abb591119
R8_SOURCE_DIR=/path/on/provisioned-volume/r8-9.4.26
DEPOT_TOOLS_DIR=/path/on/provisioned-volume/depot_tools

git clone --depth 1 --branch 9.4.26 https://r8.googlesource.com/r8 "$R8_SOURCE_DIR"
test "$(git -C "$R8_SOURCE_DIR" rev-parse HEAD)" = "$R8_SOURCE_COMMIT"

git init "$DEPOT_TOOLS_DIR"
git -C "$DEPOT_TOOLS_DIR" remote add origin \
  https://chromium.googlesource.com/chromium/tools/depot_tools.git
git -C "$DEPOT_TOOLS_DIR" fetch --depth 1 origin "$DEPOT_TOOLS_COMMIT"
git -C "$DEPOT_TOOLS_DIR" checkout --detach FETCH_HEAD
test "$(git -C "$DEPOT_TOOLS_DIR" rev-parse HEAD)" = "$DEPOT_TOOLS_COMMIT"

export DEPOT_TOOLS_UPDATE=0
export PATH="$DEPOT_TOOLS_DIR:$PATH"
export JAVA_HOME=/path/to/pinned-jdk-11
export PATH="$JAVA_HOME/bin:$PATH"
(cd "$R8_SOURCE_DIR" && ./tools/gradle.py r8)
test -s "$R8_SOURCE_DIR/build/libs/r8.jar"
sha256sum "$R8_SOURCE_DIR/build/libs/r8.jar"
```

Record the source commit, depot_tools commit, JDK vendor/version, build command, source-built JAR
hash, and any patch hash. The existing `.github/workflows/r8-source-memory-experiment.yml` contains
the same pins, but its candidate selector only offers the two rejected experiments; do not dispatch
that workflow as-is for a new candidate evaluation.

## Required profiling and candidate decision

The current whole-run JFR is not phase evidence: its allocation samples lack source-level R8
attribution. First build the unmodified pinned source with usable class/method debug information.
Add lightweight source markers only after locating the relevant code in that exact checkout. Mark
entry/exit and elapsed time for application reading, tree shaking, call-graph construction, method
processing, IR optimization, and DEX emission; do not infer phase names or ownership from obfuscated
stacks. Emit matching JFR phase events and capture allocation profiles plus live and post-GC HPROFs
at the same phase boundaries.

Use the existing `tools/r8-memory-lab/heap_dump.sh`, `run.sh`, and MAT steps in the source workflow
as the harness, not as evidence that phase profiling is already implemented. Preserve baseline
JFR/HPROF files and summaries beside their source hash. Analyze top allocating stacks and dominators
within each phase; select one narrowly scoped candidate only if the profile identifies a concrete
avoidable allocation or retained reference. Then compare a clean baseline build and one isolated
patch using identical R8 source, inputs, JDK, GC, `Xmx`, initial heap, worker count, and repetitions.

Run relevant official R8 tests (the existing workflow includes
`./tools/test.py --no_internal CallGraph`), plus shrinking/obfuscation/mapping/DEX verification on
the same corpus. Require repeated reductions in minimum successful heap or peak/retained memory and
semantic equality before accepting a candidate. Otherwise preserve the patch and evidence as
rejected. No candidate is currently justified by source-level evidence.