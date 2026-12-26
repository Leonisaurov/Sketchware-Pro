#!/usr/bin/env python3
"""Validate and run an externally supplied, frozen Sketchware project snapshot."""

import argparse
import hashlib
import json
import os
import re
import stat
import subprocess
import sys
import uuid
import zipfile
from pathlib import Path, PurePosixPath


MANIFEST_VERSION = 1
RESULT_VERSION = 1
OBSERVABILITY_VERSION = 1
CLASSIFICATIONS = {"small", "medium", "large", "synthetic"}
ARTIFACT_ROLES = {"apk", "aab", "dex_set", "mapping"}
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
LABEL_RE = re.compile(r"^[A-Za-z0-9_.-]{1,64}$")
REQUIRED_OBSERVABILITY_FIELDS = {
    "schemaVersion", "buildIdentifier", "toolchainVersions", "backend",
    "projectClassification", "buildResult", "phaseTimings", "memory", "workers",
    "dependencyStatistics", "cacheStatistics", "dexInventory", "apkAabInventory",
    "compilerInvocationCounts", "publishedArtifactHashes", "transactionTimings",
    "retryInformation", "instrumentationOutputWriteFailures",
}


class ValidationError(Exception):
    pass


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def safe_relative_path(value):
    if not isinstance(value, str) or not value:
        raise ValidationError("Manifest paths must be non-empty relative strings")
    path = PurePosixPath(value)
    if path.is_absolute() or path.as_posix() == "." or ".." in path.parts \
            or "\\" in value or re.match(r"^[A-Za-z]:", value):
        raise ValidationError("Manifest paths must stay relative to their root")
    return path


def join_without_symlinks(root, relative):
    candidate = root
    for part in relative.parts:
        candidate = candidate / part
        if candidate.is_symlink():
            raise ValidationError("Manifest paths cannot traverse symlinks")
    try:
        candidate.resolve(strict=True).relative_to(root.resolve(strict=True))
    except (OSError, ValueError):
        raise ValidationError("Manifest paths must stay within their root") from None
    return candidate


def snapshot_inventory(snapshot):
    files = []
    for path in sorted(snapshot.rglob("*")):
        if path.is_symlink():
            raise ValidationError("Snapshot symlinks are not supported")
        if not path.is_file() and not path.is_dir():
            continue
        relative = path.relative_to(snapshot).as_posix()
        is_file = path.is_file()
        files.append({"path": relative, "kind": "file" if is_file else "directory",
                      "mode": stat.S_IMODE(path.stat().st_mode),
                      "sizeBytes": path.stat().st_size if is_file else 0,
                      "sha256": sha256_file(path) if is_file else hashlib.sha256().hexdigest()})
    return files


def inventory_digest(files):
    digest = hashlib.sha256()
    for entry in files:
        path_bytes = entry["path"].encode("utf-8")
        kind_bytes = entry.get("kind", "file").encode("ascii")
        digest.update(len(path_bytes).to_bytes(4, "big"))
        digest.update(path_bytes)
        digest.update(len(kind_bytes).to_bytes(1, "big"))
        digest.update(kind_bytes)
        digest.update(entry.get("mode", 0).to_bytes(4, "big"))
        digest.update(bytes.fromhex(entry["sha256"]))
        digest.update(entry["sizeBytes"].to_bytes(8, "big"))
    return digest.hexdigest()


def validate_manifest(manifest, snapshot):
    if not isinstance(manifest, dict) or manifest.get("schemaVersion") != MANIFEST_VERSION:
        raise ValidationError("Unsupported project manifest schema")
    classification = manifest.get("projectClassification")
    if classification not in CLASSIFICATIONS:
        raise ValidationError("Classification must be small, medium, large, or synthetic")
    inputs = manifest.get("inputs")
    if not isinstance(inputs, list) or not inputs:
        raise ValidationError("Manifest must list at least one relevant input")
    checked_inputs = []
    seen_paths = set()
    for item in inputs:
        if not isinstance(item, dict):
            raise ValidationError("Each input entry must be an object")
        relative = safe_relative_path(item.get("path"))
        relative_name = relative.as_posix()
        if relative_name in seen_paths:
            raise ValidationError("Manifest input paths must be unique")
        seen_paths.add(relative_name)
        expected_hash = item.get("sha256")
        if not isinstance(expected_hash, str) or not SHA256_RE.fullmatch(expected_hash):
            raise ValidationError("Each input must include a lowercase SHA-256 digest")
        source = join_without_symlinks(snapshot, relative)
        if not source.is_file():
            raise ValidationError("Manifest input is missing or is not a regular file")
        actual_hash = sha256_file(source)
        if actual_hash != expected_hash:
            raise ValidationError("Input hash does not match the frozen project manifest")
        checked_inputs.append({"path": relative_name, "sizeBytes": source.stat().st_size,
                               "sha256": actual_hash})

    artifacts = manifest.get("artifacts")
    if not isinstance(artifacts, list) or not artifacts:
        raise ValidationError("Manifest must list at least one expected build artifact")
    checked_artifacts = []
    for item in artifacts:
        if not isinstance(item, dict) or item.get("role") not in ARTIFACT_ROLES:
            raise ValidationError("Artifact roles must be apk, aab, dex_set, or mapping")
        relative = safe_relative_path(item.get("path"))
        checked_artifacts.append({"role": item["role"], "path": relative.as_posix()})
    manifest_digest = hashlib.sha256(json.dumps(
        {"classification": classification, "inputs": checked_inputs,
         "artifacts": checked_artifacts}, sort_keys=True, separators=(",", ":")
    ).encode("utf-8")).hexdigest()
    return classification, checked_inputs, checked_artifacts, manifest_digest


def validate_instrumentation(record):
    if not isinstance(record, dict) or not REQUIRED_OBSERVABILITY_FIELDS.issubset(record):
        return False
    if type(record.get("schemaVersion")) is not int \
            or record["schemaVersion"] != OBSERVABILITY_VERSION:
        return False
    try:
        build_identifier = record["buildIdentifier"]
        if not isinstance(build_identifier, str) \
                or str(uuid.UUID(build_identifier)) != build_identifier:
            return False
    except (AttributeError, TypeError, ValueError):
        return False
    result = record.get("buildResult")
    phases = record.get("phaseTimings")
    memory = record.get("memory")
    object_fields = ("toolchainVersions", "workers", "dependencyStatistics",
                     "cacheStatistics", "dexInventory", "apkAabInventory",
                     "compilerInvocationCounts", "transactionTimings", "retryInformation")
    write_failures = record.get("instrumentationOutputWriteFailures")
    published_artifacts = record.get("publishedArtifactHashes")
    return (isinstance(result, dict)
            and result.get("status") in {"running", "success", "failed", "cancelled"}
            and "failureCategory" in result
            and (result["failureCategory"] is None
                 or isinstance(result["failureCategory"], str))
            and isinstance(phases, dict)
            and isinstance(phases.get("compilerInvocations"), list)
            and isinstance(memory, dict)
            and isinstance(memory.get("parentProcess"), dict)
            and memory["parentProcess"].get("role") == "parent_application_process"
            and isinstance(memory.get("childCompilerProcess"), dict)
            and memory["childCompilerProcess"].get("role") == "child_compiler_process"
            and isinstance(memory.get("gc"), dict)
            and all(isinstance(record.get(field), dict) for field in object_fields)
            and isinstance(record.get("backend"), str)
            and isinstance(record.get("projectClassification"), str)
            and isinstance(published_artifacts, list)
            and all(isinstance(item, dict)
                    and item.get("role") in ARTIFACT_ROLES
                    and isinstance(item.get("sizeBytes"), int)
                    and not isinstance(item.get("sizeBytes"), bool)
                    and item["sizeBytes"] >= 0
                    and isinstance(item.get("sha256"), str)
                    and SHA256_RE.fullmatch(item["sha256"])
                    for item in published_artifacts)
            and isinstance(write_failures, int) and not isinstance(write_failures, bool)
            and write_failures >= 0)


def archive_is_valid(path, role):
    try:
        with zipfile.ZipFile(path) as archive:
            if archive.testzip() is not None:
                return False
            names = set(archive.namelist())
    except (OSError, RuntimeError, zipfile.BadZipFile):
        return False
    if role == "apk":
        return ("AndroidManifest.xml" in names
                and any(re.fullmatch(r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", name)
                        for name in names))
    if role == "aab":
        return ("BundleConfig.pb" in names
                and "base/manifest/AndroidManifest.xml" in names)
    return False


def artifact_hash(path, role):
    if path.is_symlink() or not path.exists():
        return None
    if path.is_file():
        if role == "apk" and (path.suffix.lower() != ".apk"
                               or not archive_is_valid(path, role)):
            return None
        if role == "aab" and (path.suffix.lower() != ".aab"
                               or not archive_is_valid(path, role)):
            return None
        if role == "dex_set":
            return None
        return {"sizeBytes": path.stat().st_size, "sha256": sha256_file(path)}
    if not path.is_dir():
        return None
    if role != "dex_set":
        return None
    entries = []
    dex_files = []
    for child in sorted(path.rglob("*"), key=lambda item:
                        item.relative_to(path).as_posix().encode("utf-16-be")):
        if child.is_symlink():
            return None
        if not child.is_file():
            continue
        entries.append(child)
        if child.parent == path and re.fullmatch(
                r"classes(?:[2-9]|[1-9][0-9]+)?\.dex", child.name):
            dex_files.append(child)
    if not dex_files:
        return None
    digest = hashlib.sha256()
    for child in entries:
        relative = child.relative_to(path).as_posix().encode("utf-8")
        size = child.stat().st_size
        digest.update(len(relative).to_bytes(8, "big"))
        digest.update(relative)
        digest.update(size.to_bytes(8, "big"))
        with child.open("rb") as source:
            for block in iter(lambda: source.read(1024 * 1024), b""):
                digest.update(block)
    return {"sizeBytes": sum(child.stat().st_size for child in dex_files),
            "sha256": digest.hexdigest()}


def published_artifact_hashes_match(published_artifacts, artifact_results):
    unmatched = list(published_artifacts)
    for artifact in artifact_results:
        if not artifact["verified"]:
            return False
        match = next((index for index, published in enumerate(unmatched)
                      if published["role"] == artifact["role"]
                      and published["sizeBytes"] == artifact["sizeBytes"]
                      and published["sha256"] == artifact["sha256"]), None)
        if match is None:
            return False
        unmatched.pop(match)
    return not unmatched


def atomic_write_json(path, value):
    temporary = path.with_name(path.name + ".tmp")
    temporary.write_text(json.dumps(value, sort_keys=True, indent=2) + "\n", encoding="utf-8")
    os.replace(temporary, path)


def run_validation(manifest_path, snapshot, result_dir, run_role, comparison_group,
                   timeout_seconds, command):
    snapshot = snapshot.resolve(strict=True)
    result_dir = result_dir.resolve()
    if not snapshot.is_dir():
        raise ValidationError("Snapshot root must be a directory")
    if result_dir == snapshot or snapshot in result_dir.parents:
        raise ValidationError("Result directory must not be inside the frozen snapshot")
    if run_role not in {"baseline", "candidate"}:
        raise ValidationError("Run role must be baseline or candidate")
    if not LABEL_RE.fullmatch(comparison_group):
        raise ValidationError("Comparison group must be a short path-free label")
    if timeout_seconds <= 0:
        raise ValidationError("Timeout must be a positive number of seconds")
    if not command:
        raise ValidationError("Supply the existing build procedure after --")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    classification, inputs, artifacts, manifest_digest = validate_manifest(manifest, snapshot)
    before_inventory = snapshot_inventory(snapshot)
    before_digest = inventory_digest(before_inventory)
    result_dir.mkdir(parents=True, exist_ok=True)

    command = [item.replace("{snapshot}", str(snapshot)).replace("{output}", str(result_dir))
               for item in command]
    environment = os.environ.copy()
    environment.update({
        "SKETCHWARE_PROJECT_SNAPSHOT_DIR": str(snapshot),
        "SKETCHWARE_BUILD_RESULT_DIR": str(result_dir),
        "SKETCHWARE_BUILD_ROLE": run_role,
        "SKETCHWARE_COMPARISON_GROUP": comparison_group,
    })
    exit_code = None
    launch_error = None
    try:
        completed = subprocess.run(command, cwd=result_dir, env=environment,
                                   timeout=timeout_seconds, check=False)
        exit_code = completed.returncode
    except subprocess.TimeoutExpired:
        launch_error = "timed_out"
    except OSError:
        launch_error = "command_launch_failed"

    try:
        after_inventory = snapshot_inventory(snapshot)
        after_digest = inventory_digest(after_inventory)
        snapshot_unchanged = before_digest == after_digest
    except (OSError, ValidationError):
        after_digest = None
        snapshot_unchanged = False
    result_instrumentation = result_dir / "instrumentation.json"
    instrumentation = None
    instrumentation_valid = False
    if result_instrumentation.is_file() and not result_instrumentation.is_symlink():
        try:
            instrumentation = json.loads(result_instrumentation.read_text(encoding="utf-8"))
            instrumentation_valid = validate_instrumentation(instrumentation)
        except (OSError, UnicodeDecodeError, json.JSONDecodeError):
            instrumentation = None

    artifact_results = []
    for expected in artifacts:
        try:
            artifact_path = join_without_symlinks(
                result_dir, PurePosixPath(expected["path"]))
            details = artifact_hash(artifact_path, expected["role"])
        except (OSError, ValidationError):
            details = None
        artifact_results.append({"role": expected["role"], "verified": details is not None,
                                 "sizeBytes": details["sizeBytes"] if details else None,
                                 "sha256": details["sha256"] if details else None})
    published_hashes_match = instrumentation_valid and published_artifact_hashes_match(
        instrumentation["publishedArtifactHashes"], artifact_results)

    failure_categories = []
    if launch_error:
        failure_categories.append(launch_error)
    if exit_code != 0:
        failure_categories.append("build_command_failed")
    if not snapshot_unchanged:
        failure_categories.append("input_snapshot_modified")
    if not instrumentation_valid:
        failure_categories.append("instrumentation_missing_or_invalid")
    elif instrumentation["buildResult"]["status"] != "success":
        failure_categories.append("instrumentation_build_not_successful")
    if any(not artifact["verified"] for artifact in artifact_results):
        failure_categories.append("expected_artifact_missing")
    if instrumentation_valid and not published_hashes_match:
        failure_categories.append("published_artifact_hash_mismatch")
    result = {
        "schemaVersion": RESULT_VERSION,
        "buildIdentifier": str(uuid.uuid4()),
        "comparisonGroup": comparison_group,
        "runRole": run_role,
        "projectClassification": classification,
        "inputManifestSha256": manifest_digest,
        "inputHashes": inputs,
        "snapshotFileCount": sum(entry["kind"] == "file" for entry in before_inventory),
        "snapshotFingerprintSha256Before": before_digest,
        "snapshotFingerprintSha256After": after_digest,
        "snapshotUnchanged": snapshot_unchanged,
        "buildResult": {"status": "success" if not failure_categories else "failure",
                         "exitCode": exit_code, "failureCategories": failure_categories},
        "artifacts": artifact_results,
        "publishedArtifactHashesMatch": bool(published_hashes_match),
        "instrumentation": instrumentation if instrumentation_valid else None,
    }
    atomic_write_json(result_dir / "validation-result.json", result)
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--manifest", required=True, type=Path)
    parser.add_argument("--snapshot", required=True, type=Path)
    parser.add_argument("--result-dir", required=True, type=Path)
    parser.add_argument("--run-role", required=True, choices=("baseline", "candidate"))
    parser.add_argument("--comparison-group", required=True)
    parser.add_argument("--timeout-seconds", type=int, default=3600)
    parser.add_argument("build_command", nargs=argparse.REMAINDER)
    args = parser.parse_args(argv)
    command = args.build_command
    if command and command[0] == "--":
        command = command[1:]
    try:
        result = run_validation(args.manifest, args.snapshot, args.result_dir,
                                args.run_role, args.comparison_group,
                                args.timeout_seconds, command)
    except (OSError, json.JSONDecodeError, ValidationError) as error:
        parser.error(str(error))
    print(json.dumps({"status": result["buildResult"]["status"],
                      "resultFile": "validation-result.json",
                      "inputManifestSha256": result["inputManifestSha256"]}, sort_keys=True))
    return 0 if result["buildResult"]["status"] == "success" else 1


if __name__ == "__main__":
    sys.exit(main())