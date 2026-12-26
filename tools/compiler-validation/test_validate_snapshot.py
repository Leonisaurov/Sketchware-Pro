import hashlib
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

import validate_snapshot


def sha256(data):
    return hashlib.sha256(data).hexdigest()


def instrumentation_record():
    return {
        "schemaVersion": 1,
        "buildIdentifier": "00000000-0000-4000-8000-000000000001",
        "toolchainVersions": {},
        "backend": "d8",
        "projectClassification": "unclassified",
        "buildResult": {"status": "success", "failureCategory": None},
        "phaseTimings": {"totalBuildDurationNanos": 1, "compilerInvocations": []},
        "memory": {
            "parentProcess": {"role": "parent_application_process"},
            "childCompilerProcess": {"role": "child_compiler_process"},
            "gc": {},
        },
        "workers": {},
        "dependencyStatistics": {},
        "cacheStatistics": {},
        "dexInventory": {},
        "apkAabInventory": {},
        "compilerInvocationCounts": {},
        "transactionTimings": {},
        "retryInformation": {},
        "publishedArtifactHashes": [],
        "instrumentationOutputWriteFailures": 0,
    }


def build_command(include_artifact=True, mutate_snapshot=False,
                  instrumentation_status="success", corrupt_instrumentation_hash=False,
                  exit_code=0, include_instrumentation=True):
    script = r"""
import hashlib, json, os, sys, zipfile
from pathlib import Path
output = Path(os.environ["SKETCHWARE_BUILD_RESULT_DIR"])
(output / "artifacts").mkdir(parents=True, exist_ok=True)
if %s:
    with zipfile.ZipFile(output / "artifacts" / "app.apk", "w") as archive:
        for name, content in (("AndroidManifest.xml", b"synthetic manifest"),
                              ("classes.dex", b"synthetic dex")):
            info = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
            info.compress_type = zipfile.ZIP_STORED
            archive.writestr(info, content)
if %s:
    (Path(os.environ["SKETCHWARE_PROJECT_SNAPSHOT_DIR"]) / "input.txt").write_text("changed")
record = %s
record["buildResult"]["status"] = %r
artifact = output / "artifacts" / "app.apk"
if artifact.is_file():
    artifact_hash = hashlib.sha256(artifact.read_bytes()).hexdigest()
    if %r:
        artifact_hash = "0" * 64
    artifact_size = artifact.stat().st_size
    record["publishedArtifactHashes"] = [{"role": "apk", "sizeBytes": artifact_size,
                                           "sha256": artifact_hash}]
    record["apkAabInventory"].update({"format": "apk", "sizeBytes": artifact_size,
        "sha256": artifact_hash, "dexCount": 1, "dexBytes": len(b"synthetic dex"),
        "dexEntries": [{"name": "classes.dex", "sizeBytes": len(b"synthetic dex")}]})
if %r:
    (output / "instrumentation.json").write_text(json.dumps(record), encoding="utf-8")
sys.exit(%d)
""" % (include_artifact, mutate_snapshot, repr(instrumentation_record()),
       instrumentation_status, corrupt_instrumentation_hash, include_instrumentation,
       exit_code)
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
        baseline_artifact = (self.root / "baseline" / "artifacts" / "app.apk").read_bytes()
        self.assertEqual(sha256(baseline_artifact), baseline["artifacts"][0]["sha256"])
        self.assertEqual(baseline["artifacts"][0]["sha256"],
                         candidate["artifacts"][0]["sha256"])
        self.assertTrue(baseline["publishedArtifactHashesMatch"])
        self.assertNotIn("performanceImprovement", baseline)
        self.assertTrue((self.root / "baseline" / "validation-result.json").is_file())

    def test_repeated_synthetic_runs_reproduce_input_and_artifact_fingerprints(self):
        first = self.run_harness("baseline", "repeat-01")
        second = self.run_harness("baseline", "repeat-02")

        self.assertEqual(first["inputManifestSha256"], second["inputManifestSha256"])
        self.assertEqual(first["inputHashes"], second["inputHashes"])
        self.assertEqual(first["artifacts"], second["artifacts"])
        self.assertTrue(first["publishedArtifactHashesMatch"])
        self.assertTrue(second["publishedArtifactHashesMatch"])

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

    def test_incomplete_or_failed_instrumentation_record_is_not_success(self):
        for status in ("running", "failed", "cancelled"):
            with self.subTest(status=status):
                result = self.run_harness(
                    "candidate", "status-" + status,
                    build_command(instrumentation_status=status))

                self.assertEqual("failure", result["buildResult"]["status"])
                self.assertIn("instrumentation_build_not_successful",
                              result["buildResult"]["failureCategories"])

    def test_nonzero_compiler_exit_and_published_hash_mismatch_are_failures(self):
        failed = self.run_harness(
            "candidate", "failed-compiler",
            build_command(instrumentation_status="failed", exit_code=23))
        self.assertEqual(23, failed["buildResult"]["exitCode"])
        self.assertIn("build_command_failed", failed["buildResult"]["failureCategories"])

        mismatched = self.run_harness(
            "candidate", "wrong-published-hash",
            build_command(corrupt_instrumentation_hash=True))
        self.assertFalse(mismatched["publishedArtifactHashesMatch"])
        self.assertIn("published_artifact_hash_mismatch",
                      mismatched["buildResult"]["failureCategories"])

    def test_missing_instrumentation_record_is_incomplete(self):
        result = self.run_harness(
            "baseline", "missing-instrumentation",
            build_command(include_instrumentation=False))

        self.assertEqual("failure", result["buildResult"]["status"])
        self.assertIn("instrumentation_missing_or_invalid",
                      result["buildResult"]["failureCategories"])

    def test_corrupt_apk_zip_is_not_a_verified_artifact(self):
        artifact = self.root / "corrupt.apk"
        artifact.write_bytes(b"not a zip")

        self.assertIsNone(validate_snapshot.artifact_hash(artifact, "apk"))

    def test_aab_hash_is_taken_from_valid_published_bundle_bytes(self):
        artifact = self.root / "app.aab"
        with zipfile.ZipFile(artifact, "w") as archive:
            for name, content in (("BundleConfig.pb", b"bundle config"),
                                  ("base/manifest/AndroidManifest.xml", b"manifest")):
                info = zipfile.ZipInfo(name, date_time=(2020, 1, 1, 0, 0, 0))
                info.compress_type = zipfile.ZIP_STORED
                archive.writestr(info, content)

        details = validate_snapshot.artifact_hash(artifact, "aab")
        self.assertEqual(artifact.stat().st_size, details["sizeBytes"])
        self.assertEqual(sha256(artifact.read_bytes()), details["sha256"])

    def test_unmanifested_published_artifact_prevents_hash_match(self):
        published = [
            {"role": "apk", "sizeBytes": 10, "sha256": "a" * 64},
            {"role": "mapping", "sizeBytes": 20, "sha256": "b" * 64},
        ]
        expected_results = [{"role": "apk", "verified": True,
                             "sizeBytes": 10, "sha256": "a" * 64}]

        self.assertFalse(validate_snapshot.published_artifact_hashes_match(
            published, expected_results))

    def test_dex_set_hash_matches_transaction_directory_hash(self):
        dex_directory = self.root / "dex"
        dex_directory.mkdir()
        contents = {"classes.dex": b"dex1", "classes2.dex": b"dex2",
                    "ignored.txt": b"tracked non-dex file",
                    "extra/data.bin": b"nested transaction file",
                    "\ue000-data.bin": b"private-use ordering",
                    "\U0001f600-data.bin": b"supplementary ordering"}
        for name, content in contents.items():
            path = dex_directory / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(content)

        expected = hashlib.sha256()
        for name, content in sorted(contents.items(),
                                    key=lambda item: item[0].encode("utf-16-be")):
            relative = name.encode("utf-8")
            expected.update(len(relative).to_bytes(8, "big"))
            expected.update(relative)
            expected.update(len(content).to_bytes(8, "big"))
            expected.update(content)

        actual = validate_snapshot.artifact_hash(dex_directory, "dex_set")
        self.assertEqual(expected.hexdigest(), actual["sha256"])
        self.assertEqual(len(contents["classes.dex"]) + len(contents["classes2.dex"]),
                         actual["sizeBytes"])

    def test_instrumentation_missing_required_fields_is_invalid(self):
        for field in ("backend", "compilerInvocationCounts", "publishedArtifactHashes",
                      "instrumentationOutputWriteFailures"):
            with self.subTest(field=field):
                result = instrumentation_record()
                del result[field]

                self.assertFalse(validate_snapshot.validate_instrumentation(result))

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