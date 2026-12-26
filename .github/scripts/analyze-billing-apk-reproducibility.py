#!/usr/bin/env python3
"""Compare temporary Billing APKs without placing binaries in workflow artifacts."""

import argparse
import hashlib
import json
import re
import struct
import subprocess
import sys
import zipfile
from pathlib import Path


APK_SIGNATURE_MAGIC = b"APK Sig Block 42"
APK_SIGNATURE_ENTRY_SUFFIXES = {".DSA", ".EC", ".RSA", ".SF"}
METADATA_FIELDS = (
    "dateTime", "flagBits", "createSystem", "createVersion", "extractVersion",
    "internalAttributes", "externalAttributes", "volume", "centralExtraSha256",
    "commentSha256",
)
LOCAL_METADATA_FIELDS = (
    "versionNeeded", "flagBits", "dosTime", "dosDate", "filenameSha256", "extraSha256",
)
BUILD_METADATA_PREFIXES = ("META-INF/com/android/build/gradle/",)
MANIFEST_RESOURCE_PREFIXES = ("res/",)
MANIFEST_RESOURCE_NAMES = {"AndroidManifest.xml", "resources.arsc"}


class AnalysisError(Exception):
    pass


def sha256_bytes(value):
    return hashlib.sha256(value).hexdigest()


def sha256_file(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for block in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def sha256_region(source, offset, length):
    source.seek(offset)
    digest = hashlib.sha256()
    remaining = length
    while remaining:
        block = source.read(min(1024 * 1024, remaining))
        if not block:
            raise AnalysisError("APK ended inside a ZIP entry")
        digest.update(block)
        remaining -= len(block)
    return digest.hexdigest()


def read_data_descriptor(source, offset, info):
    source.seek(offset)
    data = source.read(24)
    candidates = []
    for size_length in (4, 8):
        for signature_length in (0, 4):
            start = signature_length
            needed = start + 4 + size_length * 2
            if len(data) < needed:
                continue
            if signature_length and data[:4] != b"PK\x07\x08":
                continue
            crc = struct.unpack_from("<I", data, start)[0]
            if size_length == 4:
                compressed_size, uncompressed_size = struct.unpack_from(
                    "<II", data, start + 4)
            else:
                compressed_size, uncompressed_size = struct.unpack_from(
                    "<QQ", data, start + 4)
            if (crc, compressed_size, uncompressed_size) == (
                    info.CRC, info.compress_size, info.file_size):
                candidates.append(data[:needed])
    if not candidates:
        raise AnalysisError("Could not parse a ZIP data descriptor")
    return candidates[0]


def inspect_local_record(source, info):
    source.seek(info.header_offset)
    raw_header = source.read(30)
    if len(raw_header) != 30:
        raise AnalysisError("APK ended inside a ZIP local header")
    (signature, version, flags, compression, modified_time, modified_date,
     crc, compressed_size, uncompressed_size, filename_length,
     extra_length) = struct.unpack("<IHHHHHIIIHH", raw_header)
    if signature != 0x04034B50:
        raise AnalysisError("Invalid ZIP local-header signature")
    filename = source.read(filename_length)
    extra = source.read(extra_length)
    data_offset = info.header_offset + 30 + filename_length + extra_length
    compressed_sha256 = sha256_region(source, data_offset, info.compress_size)
    descriptor = b""
    if flags & 0x08:
        descriptor = read_data_descriptor(source, data_offset + info.compress_size, info)
    return {
        "headerOffset": info.header_offset,
        "localRecordEndOffset": data_offset + info.compress_size + len(descriptor),
        "localHeader": {
            "versionNeeded": version,
            "flagBits": flags,
            "compressionMethod": compression,
            "dosTime": modified_time,
            "dosDate": modified_date,
            "crc32": crc,
            "compressedSizeBytes": compressed_size,
            "sizeBytes": uncompressed_size,
            "filenameSha256": sha256_bytes(filename),
            "extraSha256": sha256_bytes(extra),
            "dataDescriptorSha256": sha256_bytes(descriptor),
            "dataDescriptorSizeBytes": len(descriptor),
        },
        "compressedDataSha256": compressed_sha256,
    }


def inspect_entry(archive, source, info):
    with archive.open(info, "r") as contents:
        content_digest = hashlib.sha256()
        while True:
            block = contents.read(1024 * 1024)
            if not block:
                break
            content_digest.update(block)
    local = inspect_local_record(source, info)
    return {
        "name": info.filename,
        "sizeBytes": info.file_size,
        "compressedSizeBytes": info.compress_size,
        "crc32": f"{info.CRC:08x}",
        "sha256": content_digest.hexdigest(),
        "compressedDataSha256": local["compressedDataSha256"],
        "compressionMethod": info.compress_type,
        "dateTime": list(info.date_time),
        "flagBits": info.flag_bits,
        "createSystem": info.create_system,
        "createVersion": info.create_version,
        "extractVersion": info.extract_version,
        "internalAttributes": info.internal_attr,
        "externalAttributes": info.external_attr,
        "volume": info.volume,
        "centralExtraSha256": sha256_bytes(info.extra),
        "commentSha256": sha256_bytes(info.comment),
        "headerOffset": local["headerOffset"],
        "localRecordEndOffset": local["localRecordEndOffset"],
        "localHeader": local["localHeader"],
    }


def inspect_signing_block(path, central_directory_offset):
    with path.open("rb") as source:
        source.seek(max(0, central_directory_offset - 24))
        footer = source.read(24)
        if len(footer) < 24 or footer[8:] != APK_SIGNATURE_MAGIC:
            return None
        block_size = struct.unpack_from("<Q", footer, 0)[0]
        block_start = central_directory_offset - block_size - 8
        if block_start < 0:
            raise AnalysisError("Invalid APK Signing Block size")
        source.seek(block_start)
        leading_size = source.read(8)
        if len(leading_size) != 8 or struct.unpack("<Q", leading_size)[0] != block_size:
            raise AnalysisError("APK Signing Block size fields disagree")
        return {
            "sizeBytes": block_size + 8,
            "startOffset": block_start,
            "endOffset": block_start + block_size + 8,
            "sha256": sha256_region(source, block_start, block_size + 8),
        }


def inspect_eocd(path):
    with path.open("rb") as source:
        source.seek(0, 2)
        file_size = source.tell()
        source.seek(max(0, file_size - 65_557))
        tail = source.read()
    eocd_offset_in_tail = tail.rfind(b"PK\x05\x06")
    if eocd_offset_in_tail < 0 or len(tail) - eocd_offset_in_tail < 22:
        raise AnalysisError("APK ZIP end-of-central-directory record is missing")
    eocd = tail[eocd_offset_in_tail:]
    (signature, disk, central_disk, disk_entries, total_entries, central_size,
     central_offset, comment_length) = struct.unpack_from("<IHHHHIIH", eocd, 0)
    if signature != 0x06054B50 or len(eocd) != 22 + comment_length:
        raise AnalysisError("APK ZIP end-of-central-directory record is invalid")
    comment = eocd[22:]
    with path.open("rb") as source:
        central_digest = sha256_region(source, central_offset, central_size)
    return {
        "offset": file_size - len(eocd),
        "disk": disk,
        "centralDirectoryDisk": central_disk,
        "entriesOnDisk": disk_entries,
        "entriesTotal": total_entries,
        "centralDirectorySizeBytes": central_size,
        "centralDirectoryOffset": central_offset,
        "commentSha256": sha256_bytes(comment),
        "centralDirectorySha256": central_digest,
        "recordSha256": sha256_bytes(eocd),
        "signingBlock": inspect_signing_block(path, central_offset),
    }


def inspect_zip(path):
    path = Path(path)
    with zipfile.ZipFile(path, "r") as archive, path.open("rb") as source:
        bad_entry = archive.testzip()
        if bad_entry is not None:
            raise AnalysisError(f"APK ZIP CRC check failed for {bad_entry}")
        names = [entry.filename for entry in archive.infolist()]
        if len(names) != len(set(names)):
            raise AnalysisError("APK ZIP contains duplicate entry names")
        entries = [inspect_entry(archive, source, entry) for entry in archive.infolist()]
    eocd = inspect_eocd(path)
    region_limit = (eocd["signingBlock"]["startOffset"]
                    if eocd["signingBlock"] else eocd["centralDirectoryOffset"])
    regions = []
    cursor = 0
    ordered_entries = sorted(entries, key=lambda item: item["headerOffset"])
    for index, entry in enumerate(ordered_entries):
        if entry["headerOffset"] < cursor:
            raise AnalysisError("ZIP local records overlap or are out of offset order")
        if entry["headerOffset"] > cursor:
            kind = "prefix" if index == 0 else "between-local-records"
            regions.append(inspect_opaque_region(path, kind, cursor, entry["headerOffset"]))
        cursor = entry["localRecordEndOffset"]
    if cursor > region_limit:
        raise AnalysisError("ZIP local records overlap the signing block or central directory")
    if cursor < region_limit:
        regions.append(inspect_opaque_region(path, "after-local-records", cursor, region_limit))
    central_directory_end = (eocd["centralDirectoryOffset"]
                             + eocd["centralDirectorySizeBytes"])
    if central_directory_end < eocd["offset"]:
        regions.append(inspect_opaque_region(
            path, "between-central-directory-and-eocd", central_directory_end, eocd["offset"]))
    return {
        "sizeBytes": path.stat().st_size,
        "sha256": sha256_file(path),
        "entryCount": len(entries),
        "entryOrder": names,
        "entries": entries,
        "eocd": eocd,
        "opaqueZipRegions": regions,
    }


def inspect_opaque_region(path, kind, start, end):
    with path.open("rb") as source:
        return {
            "kind": kind,
            "startOffset": start,
            "endOffset": end,
            "sizeBytes": end - start,
            "sha256": sha256_region(source, start, end - start),
        }


def is_signature_entry(name):
    upper = name.upper()
    if not upper.startswith("META-INF/"):
        return False
    base = upper.rsplit("/", 1)[-1]
    return (base == "MANIFEST.MF" or base.startswith("SIG-")
            or any(base.endswith(suffix) for suffix in APK_SIGNATURE_ENTRY_SUFFIXES))


def is_manifest_resource_entry(name):
    return name in MANIFEST_RESOURCE_NAMES or name.startswith(MANIFEST_RESOURCE_PREFIXES)


def is_build_metadata_entry(name):
    return name.startswith(BUILD_METADATA_PREFIXES)


def entry_metadata(entry):
    return ({field: entry.get(field) for field in METADATA_FIELDS}
            | {"localHeader": {field: entry["localHeader"].get(field)
                                for field in LOCAL_METADATA_FIELDS}})


def run_apksigner(apksigner, path):
    completed = subprocess.run(
        [str(apksigner), "verify", "--verbose", "--print-certs", str(path)],
        check=False, capture_output=True, text=True, timeout=60)
    output = completed.stdout + completed.stderr
    if completed.returncode:
        raise AnalysisError("apksigner rejected a generated APK")
    schemes = {}
    for line in output.splitlines():
        match = re.search(r"Verified using (.+): (true|false)$", line.strip())
        if match:
            schemes[match.group(1)] = match.group(2) == "true"
    fingerprints = [value.lower().replace(":", "") for value in re.findall(
        r"certificate SHA-256 digest:\s*([0-9a-fA-F:]+)", output)]
    if not fingerprints or not any(schemes.values()):
        raise AnalysisError("apksigner did not report a verified signer and certificate")
    return {
        "verified": True,
        "verifiedSchemes": schemes,
        "certificateSha256": fingerprints,
    }


def published_artifact(observability, role):
    for artifact in observability.get("publishedArtifactHashes", []):
        if artifact.get("role") == role:
            return artifact
    raise AnalysisError(f"V1 observability record omitted the {role} artifact")


def inspect_run(label, apk_path, result_path, apksigner):
    build_result = json.loads(Path(result_path).read_text(encoding="utf-8"))
    observability = build_result["observabilityRecord"]
    if build_result.get("buildStatus") != "success" \
            or observability.get("buildResult", {}).get("status") != "success":
        raise AnalysisError(f"{label} does not contain a successful ProjectBuilder result")
    apk = inspect_zip(apk_path)
    published_apk = published_artifact(observability, "apk")
    if (apk["sha256"], apk["sizeBytes"]) != (
            published_apk.get("sha256"), published_apk.get("sizeBytes")):
        raise AnalysisError(f"{label} APK does not match the V1 committed artifact hash")
    apk["signing"] = run_apksigner(apksigner, apk_path)
    if not apk["signing"]["verified"]:
        raise AnalysisError(f"{label} APK signature verification failed")

    dex_inventory = observability["dexInventory"]
    transaction_dex = sorted(
        [{"name": item["name"], "sizeBytes": item["sizeBytes"], "sha256": item["sha256"]}
         for item in dex_inventory["files"]], key=lambda item: item["name"])
    if len(transaction_dex) != dex_inventory.get("count"):
        raise AnalysisError(f"{label} V1 DEX file count is inconsistent")
    if len(transaction_dex) != 3 or not dex_inventory.get("sha256"):
        raise AnalysisError(f"{label} did not publish the three expected R8 DEX outputs")
    dex_set_artifact = published_artifact(observability, "dex_set")
    if (dex_inventory.get("sha256"), dex_inventory.get("totalBytes")) != (
            dex_set_artifact.get("sha256"), dex_set_artifact.get("sizeBytes")):
        raise AnalysisError(f"{label} DEX inventory disagrees with its published hash")
    packaged_dex = build_result["apk"]["dexFiles"]
    apk_entries = {entry["name"]: entry for entry in apk["entries"]}
    for dex in packaged_dex:
        packaged_entry = apk_entries.get(dex["name"])
        if packaged_entry is None or (packaged_entry["sha256"], packaged_entry["sizeBytes"]) != (
                dex["sha256"], dex["sizeBytes"]):
            raise AnalysisError(f"{label} APK ZIP inventory disagrees for {dex['name']}")
    transaction_names = {item["name"] for item in transaction_dex}
    packaged_transaction_dex = sorted(
        [{"name": item.get("transactionDexName"), "sizeBytes": item["sizeBytes"],
          "sha256": item["sha256"]}
         for item in packaged_dex
         if item.get("origin") == "current_project_build_transaction"],
        key=lambda item: item["name"])
    if packaged_transaction_dex != transaction_dex \
            or {item["name"] for item in packaged_transaction_dex} != transaction_names:
        raise AnalysisError(f"{label} packaged project DEX entries do not match the transaction")
    mapping = observability.get("mappingInventory")
    if not mapping or not mapping.get("sha256"):
        raise AnalysisError(f"{label} V1 mapping artifact hash is missing")
    mapping_artifact = published_artifact(observability, "mapping")
    if (mapping.get("sha256"), mapping.get("sizeBytes")) != (
            mapping_artifact.get("sha256"), mapping_artifact.get("sizeBytes")):
        raise AnalysisError(f"{label} mapping inventory disagrees with its published hash")
    return {
        "run": label,
        "apk": apk,
        "r8Dex": transaction_dex,
        "dexSetSha256": dex_inventory["sha256"],
        "mapping": {"sizeBytes": mapping["sizeBytes"], "sha256": mapping["sha256"]},
    }


def entry_maps(run):
    return {entry["name"]: entry for entry in run["apk"]["entries"]}


def compare_entries(runs):
    reference = runs[0]
    reference_entries = entry_maps(reference)
    details = []
    aggregate = {
        "entryContentChanged": set(),
        "signatureEntryContentChanged": set(),
        "buildMetadataContentChanged": set(),
        "applicationPayloadContentChanged": set(),
        "compressedDataChanged": set(),
        "compressionMethodChanged": set(),
        "zipMetadataChanged": set(),
        "entryLayoutChanged": set(),
        "manifestResourceContentChanged": set(),
    }
    order_differences = []
    opaque_region_differences = []
    central_directory_changes = []
    eocd_record_changes = []
    reference_order = reference["apk"]["entryOrder"]
    for run in runs[1:]:
        current_entries = entry_maps(run)
        names = sorted(set(reference_entries) | set(current_entries))
        for name in names:
            before = reference_entries.get(name)
            after = current_entries.get(name)
            if before is None or after is None:
                aggregate["entryContentChanged"].add(name)
                if is_signature_entry(name):
                    aggregate["signatureEntryContentChanged"].add(name)
                elif is_build_metadata_entry(name):
                    aggregate["buildMetadataContentChanged"].add(name)
                else:
                    aggregate["applicationPayloadContentChanged"].add(name)
                aggregate["compressedDataChanged"].add(name)
                if is_manifest_resource_entry(name):
                    aggregate["manifestResourceContentChanged"].add(name)
                details.append({"run": run["run"], "name": name,
                                "reference": before, "current": after})
                continue
            content_changed = before["sha256"] != after["sha256"]
            compressed_changed = (before["compressedDataSha256"]
                                  != after["compressedDataSha256"])
            compression_method_changed = (
                before["compressionMethod"] != after["compressionMethod"])
            metadata_changed = entry_metadata(before) != entry_metadata(after)
            layout_changed = before["headerOffset"] != after["headerOffset"]
            if content_changed:
                aggregate["entryContentChanged"].add(name)
                if is_signature_entry(name):
                    aggregate["signatureEntryContentChanged"].add(name)
                elif is_build_metadata_entry(name):
                    aggregate["buildMetadataContentChanged"].add(name)
                else:
                    aggregate["applicationPayloadContentChanged"].add(name)
                if is_manifest_resource_entry(name):
                    aggregate["manifestResourceContentChanged"].add(name)
            if compressed_changed:
                aggregate["compressedDataChanged"].add(name)
            if compression_method_changed:
                aggregate["compressionMethodChanged"].add(name)
            if metadata_changed:
                aggregate["zipMetadataChanged"].add(name)
            if layout_changed:
                aggregate["entryLayoutChanged"].add(name)
            if (content_changed or compressed_changed or compression_method_changed
                    or metadata_changed or layout_changed):
                details.append({"run": run["run"], "name": name,
                                "reference": before, "current": after})
        current_order = run["apk"]["entryOrder"]
        if current_order != reference_order:
            order_differences.append({"run": run["run"],
                                      "referenceOrder": reference_order,
                                      "currentOrder": current_order})
        reference_regions = reference["apk"]["opaqueZipRegions"]
        current_regions = run["apk"]["opaqueZipRegions"]
        reference_region_bytes = [(region["kind"], region["sizeBytes"], region["sha256"])
                                  for region in reference_regions]
        current_region_bytes = [(region["kind"], region["sizeBytes"], region["sha256"])
                                for region in current_regions]
        if current_region_bytes != reference_region_bytes:
            opaque_region_differences.append({
                "run": run["run"],
                "reference": reference_regions,
                "current": current_regions,
            })
        reference_eocd = reference["apk"]["eocd"]
        current_eocd = run["apk"]["eocd"]
        if current_eocd["centralDirectorySha256"] != reference_eocd[
                "centralDirectorySha256"]:
            central_directory_changes.append({
                "run": run["run"],
                "referenceSha256": reference_eocd["centralDirectorySha256"],
                "currentSha256": current_eocd["centralDirectorySha256"],
            })
        if current_eocd["recordSha256"] != reference_eocd["recordSha256"]:
            eocd_record_changes.append({
                "run": run["run"],
                "reference": reference_eocd,
                "current": current_eocd,
            })
    return {
        "changedEntryDetails": details,
        "entryContentChangedEntries": sorted(aggregate["entryContentChanged"]),
        "signatureEntryContentChangedEntries": sorted(
            aggregate["signatureEntryContentChanged"]),
        "buildMetadataContentChangedEntries": sorted(
            aggregate["buildMetadataContentChanged"]),
        "applicationPayloadContentChangedEntries": sorted(
            aggregate["applicationPayloadContentChanged"]),
        "compressedDataChangedEntries": sorted(aggregate["compressedDataChanged"]),
        "compressionMethodChangedEntries": sorted(aggregate["compressionMethodChanged"]),
        "zipMetadataChangedEntries": sorted(aggregate["zipMetadataChanged"]),
        "entryLayoutChangedEntries": sorted(aggregate["entryLayoutChanged"]),
        "manifestResourceContentChangedEntries": sorted(
            aggregate["manifestResourceContentChanged"]),
        "entryOrderDifferences": order_differences,
        "opaqueZipRegionDifferences": opaque_region_differences,
        "centralDirectoryChanges": central_directory_changes,
        "eocdRecordChanges": eocd_record_changes,
    }


def build_report(runs):
    if len(runs) < 2:
        raise AnalysisError("At least two Billing APKs are required for comparison")
    entry_comparison = compare_entries(runs)
    apk_hashes = [run["apk"]["sha256"] for run in runs]
    dex_sets = [run["r8Dex"] for run in runs]
    dex_set_hashes = [run["dexSetSha256"] for run in runs]
    mapping = [run["mapping"] for run in runs]
    signing_blocks = [run["apk"]["eocd"]["signingBlock"] for run in runs]
    signing_block_fingerprints = [
        (block["sizeBytes"], block["sha256"]) if block else None
        for block in signing_blocks]
    signature_entry_hashes = [
        {entry["name"]: entry["sha256"] for entry in run["apk"]["entries"]
         if is_signature_entry(entry["name"])}
        for run in runs]
    certificates = [run["apk"]["signing"]["certificateSha256"] for run in runs]
    dex_stable = (all(value == dex_sets[0] for value in dex_sets[1:])
                  and all(value == dex_set_hashes[0]
                          for value in dex_set_hashes[1:]))
    mapping_stable = all(value == mapping[0] for value in mapping[1:])
    signing_material_stable = (
        all(value == signing_block_fingerprints[0]
            for value in signing_block_fingerprints[1:])
        and all(value == signature_entry_hashes[0]
                for value in signature_entry_hashes[1:]))
    application_content_changed = entry_comparison[
        "applicationPayloadContentChangedEntries"]
    build_metadata_changed = entry_comparison["buildMetadataContentChangedEntries"]
    signature_content_changed = entry_comparison[
        "signatureEntryContentChangedEntries"]
    causes = []
    if application_content_changed:
        causes.append("application payload entry content")
    if build_metadata_changed:
        causes.append("APK build-metadata entry content")
    if signature_content_changed:
        causes.append("APK v1 signature-entry content")
    if any(value != signing_block_fingerprints[0]
           for value in signing_block_fingerprints[1:]):
        causes.append("APK Signing Block bytes")
    if entry_comparison["compressedDataChangedEntries"]:
        causes.append("compressed entry data")
    if entry_comparison["compressionMethodChangedEntries"]:
        causes.append("ZIP compression method")
    if entry_comparison["zipMetadataChangedEntries"]:
        causes.append("ZIP entry metadata")
    if entry_comparison["entryOrderDifferences"]:
        causes.append("ZIP entry order")
    if entry_comparison["entryLayoutChangedEntries"]:
        causes.append("ZIP local-entry offsets/layout")
    if entry_comparison["opaqueZipRegionDifferences"]:
        causes.append("opaque ZIP gap bytes")
    if entry_comparison["centralDirectoryChanges"]:
        causes.append("central-directory bytes")
    if entry_comparison["eocdRecordChanges"]:
        causes.append("ZIP end-of-central-directory record")
    if len(set(apk_hashes)) > 1 and not causes:
        causes.append("unclassified archive bytes")
    report = {
        "schemaVersion": 1,
        "runs": runs,
        "comparison": {
            "apkSha256Values": apk_hashes,
            "apkHashesIdentical": len(set(apk_hashes)) == 1,
            "apkSizesBytes": [run["apk"]["sizeBytes"] for run in runs],
            "dexStable": dex_stable,
            "mappingStable": mapping_stable,
            "r8DexFiles": dex_sets[0],
            "dexSetSha256Values": dex_set_hashes,
            "mapping": mapping[0],
            "signingCertificatesStable": all(
                value == certificates[0] for value in certificates[1:]),
            "signingSchemes": [run["apk"]["signing"]["verifiedSchemes"]
                               for run in runs],
            "signingBlockHashes": [
                block["sha256"] if block else None for block in signing_blocks],
            "signingMaterialStable": signing_material_stable,
            "entryContentsIdentical": not entry_comparison[
                "entryContentChangedEntries"],
            "applicationPayloadContentIdentical": not application_content_changed,
            "buildMetadataContentIdentical": not build_metadata_changed,
            "metadataOrPackagingOnlyForApplicationPayload":
                not application_content_changed,
            "differenceCauses": causes,
            **{key: value for key, value in entry_comparison.items()
               if key != "changedEntryDetails"},
        },
        "changedEntryDetails": entry_comparison["changedEntryDetails"],
    }
    return report


def parse_named_path(value, description):
    label, separator, path = value.partition("=")
    if not separator or not label or not path or not re.fullmatch(r"run-[1-9][0-9]*", label):
        raise argparse.ArgumentTypeError(
            f"{description} must use run-N=PATH")
    return label, Path(path)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", action="append", type=lambda value:
                        parse_named_path(value, "--apk"), required=True)
    parser.add_argument("--result", action="append", type=lambda value:
                        parse_named_path(value, "--result"), required=True)
    parser.add_argument("--apksigner", type=Path, required=True)
    parser.add_argument("--output-json", type=Path, required=True)
    parser.add_argument("--output-summary", type=Path, required=True)
    args = parser.parse_args(argv)
    try:
        apk_paths = dict(args.apk)
        result_paths = dict(args.result)
        if len(apk_paths) != len(args.apk) or len(result_paths) != len(args.result):
            raise AnalysisError("Run labels must be unique")
        if set(apk_paths) != set(result_paths):
            raise AnalysisError("APK and ProjectBuilder result run labels must match")
        run_labels = [label for label, _ in args.apk]
        runs = [inspect_run(label, apk_paths[label], result_paths[label], args.apksigner)
                for label in run_labels]
        report = build_report(runs)
        args.output_json.parent.mkdir(parents=True, exist_ok=True)
        args.output_json.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        comparison = report["comparison"]
        lines = [
            "Billing API 35 APK reproducibility analysis",
            f"APK SHA-256 values: {', '.join(comparison['apkSha256Values'])}",
            f"APK sizes (bytes): {', '.join(str(size) for size in comparison['apkSizesBytes'])}",
            f"APK hashes identical: {comparison['apkHashesIdentical']}",
            f"DEX stable: {comparison['dexStable']}",
            f"Mapping stable: {comparison['mappingStable']}",
            f"Signing certificates stable: {comparison['signingCertificatesStable']}",
            f"Signing material stable: {comparison['signingMaterialStable']}",
            "APK Signing Block SHA-256 values: " + ", ".join(
                value or "absent" for value in comparison["signingBlockHashes"]),
            f"Difference causes: {', '.join(comparison['differenceCauses']) or 'none'}",
            "Changed ZIP entries: " + (
                ", ".join(sorted({item["name"] for item in report["changedEntryDetails"]}))
                or "none"),
            "Application payload entries with changed uncompressed bytes: " + (
                ", ".join(comparison["applicationPayloadContentChangedEntries"]) or "none"),
            "Manifest/resource entries with changed uncompressed bytes: " + (
                ", ".join(comparison["manifestResourceContentChangedEntries"]) or "none"),
            "Signature entries with changed uncompressed bytes: " + (
                ", ".join(comparison["signatureEntryContentChangedEntries"]) or "none"),
            "Build-metadata entries with changed uncompressed bytes: " + (
                ", ".join(comparison["buildMetadataContentChangedEntries"]) or "none"),
            "ZIP metadata entries changed: " + (
                ", ".join(comparison["zipMetadataChangedEntries"]) or "none"),
            "ZIP compression methods changed: " + (
                ", ".join(comparison["compressionMethodChangedEntries"]) or "none"),
            "Compressed streams changed: " + (
                ", ".join(comparison["compressedDataChangedEntries"]) or "none"),
            "Opaque ZIP region differences: " + str(
                len(comparison["opaqueZipRegionDifferences"])),
        ]
        args.output_summary.write_text("\n".join(lines) + "\n", encoding="utf-8")
        print("\n".join(lines))
        if not comparison["dexStable"] or not comparison["mappingStable"]:
            return 1
    except (AnalysisError, KeyError, OSError, subprocess.SubprocessError,
            zipfile.BadZipFile, json.JSONDecodeError) as failure:
        print(f"Billing APK analysis failed: {failure}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())