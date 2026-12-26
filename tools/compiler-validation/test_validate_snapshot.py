import hashlib
import json
import sys
import tempfile
import unittest
from pathlib import Path

import validate_snapshot


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def instrumentation_record():
    return {
        "schemaVersion": 1,
        "buildIdentifier": "synthetic-test-build",
        "toolchainVersions": {},
        "backend": "d8",
        "projectClassification": "unclassified",
        "buildResult": {"status": "success", "failureCategory": None},
        "phaseTimings": {"totalBuildDurationNanos": 1, "compilerInvocations": []},
        "memory": {
            "parentProcess": {"role": "parent_application_process"},
            "childCompilerProcess": {"role": "child_compiler_process"},
        },
        "workers": {},
        "dependencyStatistics": {},
        "cacheStatistics": {},
        "dexInventory": {},
        "apkAabInventory": {},
        "transactionTimings": {},
        "retryInformation": {},
        "compilerInvocationCounts": {},
        "publishedArtifactHashes": [],
    }


def build_command(include_artifact=True, mutate_snapshot=False):
    script = r"""
import json, os
from pathlib import Path
output = Path(os.environ["SKETCHWARE_BUILD_RESULT_DIR"])
(output / "artifacts").mkdir(parents=True, exist_ok=True)
if %s:
    (output / "artifacts" / "app.apk").write_bytes(b"synthetic apk")
if %s:
    (Path(os.environ["SKETCHWARE_PROJECT_SNAPSHOT_DIR"]) / "input.txt").write_text("changed")
record = %s
(output / "instrumentation.json").write_text(json.dumps(record), encoding="utf-8")
""" % (include_artifact, mutate_snapshot, repr(instrumentation_record()))
    return [sys.executable, "-c", script]


class ValidateSnapshotTest(unittest.TestCase):
    def setUp(self):
        self.temporary = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary.name)
        self.snapshot = self.root / "frozen-project"
        self.snapshot.mkdir()
        content = b"explicitly synthetic fixture input"
        (self.snapshot / "input.txt").write_bytes(content)
        self.manifest = self.root / "manifest.json"
        self.manifest.write_text(json.dumps({
            "schemaVersion": 1,
            "projectClassification": "synthetic",
            "inputs": [{"path": "input.txt", "sha256": sha256(content)}],
            "artifacts": [{"role": "apk", "path": "artifacts/app.apk"}],
        }), encoding="utf-8")

    def tearDown(self):
        self.temporary.cleanup()

    def run_harness(self, role, output_name, command=None):
        return validate_snapshot.run_validation(
            self.manifest, self.snapshot, self.root / output_name, role,
            "synthetic-pair-01", 10, command or build_command())

    def test_baseline_and_candidate_share_identical_synthetic_input_manifest(self):
        baseline = self.run_harness("baseline", "baseline")
        candidate = self.run_harness("candidate", "candidate")

        self.assertEqual("success", baseline["buildResult"]["status"])
        self.assertEqual("success", candidate["buildResult"]["status"])
        self.assertEqual("synthetic", baseline["projectClassification"])
        self.assertEqual(baseline["inputManifestSha256"],
                         candidate["inputManifestSha256"])
        self.assertTrue(baseline["snapshotUnchanged"])
        self.assertEqual(sha256(b"synthetic apk"), baseline["artifacts"][0]["sha256"])
        self.assertTrue((self.root / "baseline" / "validation-result.json").is_file())

    def test_snapshot_mutation_is_reported_as_failure(self):
        result = self.run_harness("candidate", "mutating-run",
                                  build_command(mutate_snapshot=True))

        self.assertEqual("failure", result["buildResult"]["status"])
        self.assertFalse(result["snapshotUnchanged"])
        self.assertIn("input_snapshot_modified",
                      result["buildResult"]["failureCategories"])

    def test_missing_artifact_is_not_treated_as_a_successful_validation(self):
        result = self.run_harness("baseline", "missing-artifact",
                                  build_command(include_artifact=False))

        self.assertEqual("failure", result["buildResult"]["status"])
        self.assertIn("expected_artifact_missing",
                      result["buildResult"]["failureCategories"])

    def test_manifest_rejects_traversal_and_hash_mismatch(self):
        manifest = json.loads(self.manifest.read_text(encoding="utf-8"))
        manifest["inputs"][0]["path"] = "../outside.txt"
        with self.assertRaises(validate_snapshot.ValidationError):
            validate_snapshot.validate_manifest(manifest, self.snapshot)

        manifest["inputs"][0]["path"] = "input.txt"
        manifest["inputs"][0]["sha256"] = "0" * 64
        with self.assertRaises(validate_snapshot.ValidationError):
            validate_snapshot.validate_manifest(manifest, self.snapshot)


if __name__ == "__main__":
    unittest.main()