#!/usr/bin/env python3
"""Tests for the API 35 Billing APK ZIP reproducibility analyzer."""

import hashlib
import importlib.util
import json
import re
import struct
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path


SCRIPT = Path(__file__).parents[2] / ".github/scripts/analyze-billing-apk-reproducibility.py"
UI_SCRIPT = Path(__file__).parents[2] / ".github/scripts/analyze-billing-ui.py"
SMOKE_SCRIPT = Path(__file__).parents[2] / ".github/scripts/smoke-test-generated-billing-apk.sh"
BASELINE_SCRIPT = Path(__file__).parents[2] / ".github/scripts/run-billing-real-project-baselines.sh"
SPEC = importlib.util.spec_from_file_location("billing_apk_reproducibility", SCRIPT)
ANALYZER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ANALYZER)
UI_SPEC = importlib.util.spec_from_file_location("billing_ui_analysis", UI_SCRIPT)
UI_ANALYZER = importlib.util.module_from_spec(UI_SPEC)
UI_SPEC.loader.exec_module(UI_ANALYZER)


def write_apk(path, entries, timestamp=(2026, 1, 2, 3, 4, 6), compression_level=6,
              compression_type=zipfile.ZIP_DEFLATED):
    with zipfile.ZipFile(path, "w", compression=compression_type,
                         compresslevel=compression_level) as archive:
        for name, content in entries:
            info = zipfile.ZipInfo(name, timestamp)
            info.compress_type = compression_type
            archive.writestr(info, content)


def run_record(label, apk):
    apk["signing"] = {"certificateSha256": ["a" * 64], "verifiedSchemes": {"v2": True}}
    return {
        "run": label,
        "apk": apk,
        "r8Dex": [{"name": "classes.dex", "sizeBytes": 8, "sha256": "b" * 64}],
        "dexSetSha256": "c" * 64,
        "mapping": {"sizeBytes": 4, "sha256": "d" * 64},
    }


class BillingApkReproducibilityTest(unittest.TestCase):
    def setUp(self):
        self.temporary_directory = tempfile.TemporaryDirectory()
        self.root = Path(self.temporary_directory.name)

    def tearDown(self):
        self.temporary_directory.cleanup()

    def test_billing_ui_requires_rendered_free_state_and_safe_back_control(self):
        hierarchy = self.root / "hierarchy.xml"
        screenshot = self.root / "screen.png"
        screenshot.write_bytes(b"\x89PNG\r\n\x1a\n" + b"\x00" * 8
                               + struct.pack(">II", 1080, 2400))
        hierarchy.write_text("""<hierarchy>
<node resource-id="com.torun.hero:id/backButton" clickable="true" enabled="true" bounds="[0,0][100,100]" />
<node resource-id="com.torun.hero:id/proStatusText" text="Free" bounds="[20,120][200,180]" />
<node resource-id="com.torun.hero:id/buy1Month" text="Subscribe" clickable="true" enabled="true" bounds="[20,200][300,260]" />
</hierarchy>""", encoding="utf-8")

        report = UI_ANALYZER.analyze_ui(hierarchy, screenshot, "com.torun.hero")

        self.assertEqual(3, report["visibleUiNodeCount"])
        self.assertEqual(["Free", "Subscribe"], report["visibleTextLabels"])
        self.assertEqual("com.torun.hero:id/backButton",
                         report["safeBackControl"]["resourceId"])
        self.assertEqual((50, 50), (report["safeBackControl"]["tapX"],
                                   report["safeBackControl"]["tapY"]))
        self.assertEqual(24, report["screenshotSizeBytes"])

        hierarchy.write_text("""<hierarchy>
<node resource-id="com.torun.hero:id/proStatusText" text="Free" bounds="[20,120][200,180]" />
<node resource-id="com.torun.hero:id/buy1Month" text="Subscribe" clickable="true" enabled="true" bounds="[20,200][300,260]" />
</hierarchy>""", encoding="utf-8")
        with self.assertRaises(UI_ANALYZER.AnalysisError):
            UI_ANALYZER.analyze_ui(hierarchy, screenshot, "com.torun.hero")

    def test_embedded_python_in_billing_scripts_compiles(self):
        for script_path in (SMOKE_SCRIPT, BASELINE_SCRIPT):
            script = script_path.read_text(encoding="utf-8")
            blocks = re.findall(r"<<'PY'\r?\n(.*?)\r?\nPY(?:\r?\n|$)", script, re.DOTALL)
            self.assertTrue(blocks, f"No embedded Python blocks found in {script_path.name}")
            for block_number, source in enumerate(blocks, start=1):
                with self.subTest(script=script_path.name, block=block_number):
                    compile(source, f"{script_path.name}:python-block-{block_number}", "exec")
            if script_path == SMOKE_SCRIPT:
                apk_path = self.root / "generated.apk"
                result_path = self.root / "runtime-smoke.json"
                apk_path.write_bytes(b"bounded smoke fixture")
                subprocess.run([
                    sys.executable, "-c", blocks[0], str(result_path), "run-1",
                    str(apk_path), "com.torun.hero", "com.torun.hero",
                    "com.torun.hero.MainActivity", "com.torun.hero/com.torun.hero.MainActivity",
                    "123", "123", "true", "true", "true", "true", "true", "false", "2", "",
                    "true", "3", "true", "true", "1080", "2400",
                ], check=True)
                result = json.loads(result_path.read_text(encoding="utf-8"))
                self.assertTrue(result["installSucceeded"])
                self.assertTrue(result["launchSucceeded"])
                self.assertTrue(result["uiHierarchyCaptured"])
                self.assertEqual(3, result["visibleUiNodeCount"])
                self.assertTrue(result["safeBackNavigationSucceeded"])
                self.assertTrue(result["relaunchSucceeded"])
                self.assertEqual(1080, result["screenWidth"])
                self.assertEqual(2400, result["screenHeight"])
                self.assertEqual(2, result["startupWarningCount"])
                self.assertEqual(apk_path.stat().st_size, result["apkSizeBytes"])

    def test_timestamps_and_order_are_distinguished_from_entry_content(self):
        contents = [
            ("AndroidManifest.xml", b"manifest"),
            ("res/layout/main.xml", b"<layout/>"),
            ("classes.dex", b"dex\n0000"),
        ]
        first_path = self.root / "first.apk"
        second_path = self.root / "second.apk"
        write_apk(first_path, contents)
        write_apk(second_path, list(reversed(contents)), timestamp=(2026, 1, 2, 3, 4, 8))

        report = ANALYZER.build_report([
            run_record("run-1", ANALYZER.inspect_zip(first_path)),
            run_record("run-2", ANALYZER.inspect_zip(second_path)),
        ])

        comparison = report["comparison"]
        self.assertFalse(comparison["apkHashesIdentical"])
        self.assertTrue(comparison["entryContentsIdentical"])
        self.assertTrue(comparison["applicationPayloadContentIdentical"])
        self.assertEqual([], comparison["manifestResourceContentChangedEntries"])
        self.assertEqual([], comparison["compressedDataChangedEntries"])
        self.assertTrue(comparison["zipMetadataChangedEntries"])
        self.assertEqual(1, len(comparison["entryOrderDifferences"]))

    def test_changed_resource_is_reported_as_content_not_metadata_only(self):
        first_path = self.root / "first.apk"
        second_path = self.root / "second.apk"
        write_apk(first_path, [("res/layout/main.xml", b"<layout/>"),
                               ("AndroidManifest.xml", b"manifest")])
        write_apk(second_path, [("res/layout/main.xml", b"<layout changed/>"),
                                ("AndroidManifest.xml", b"manifest")])

        report = ANALYZER.build_report([
            run_record("run-1", ANALYZER.inspect_zip(first_path)),
            run_record("run-2", ANALYZER.inspect_zip(second_path)),
        ])

        comparison = report["comparison"]
        self.assertEqual(["res/layout/main.xml"],
                         comparison["applicationPayloadContentChangedEntries"])
        self.assertEqual(["res/layout/main.xml"],
                         comparison["manifestResourceContentChangedEntries"])
        self.assertIn("application payload entry content", comparison["differenceCauses"])

    def test_compressed_stream_changes_are_detected_when_content_is_identical(self):
        content = b"billing screen resource " * 512
        first_path = self.root / "first.apk"
        second_path = self.root / "second.apk"
        write_apk(first_path, [("assets/sample.txt", content)],
                  compression_type=zipfile.ZIP_STORED)
        write_apk(second_path, [("assets/sample.txt", content)],
                  compression_type=zipfile.ZIP_DEFLATED)

        first = ANALYZER.inspect_zip(first_path)
        second = ANALYZER.inspect_zip(second_path)
        report = ANALYZER.build_report([
            run_record("run-1", first), run_record("run-2", second),
        ])

        self.assertEqual(first["entries"][0]["sha256"], second["entries"][0]["sha256"])
        self.assertNotEqual(first["entries"][0]["compressedDataSha256"],
                            second["entries"][0]["compressedDataSha256"])
        self.assertEqual(["assets/sample.txt"],
                         report["comparison"]["compressedDataChangedEntries"])
        self.assertEqual(["assets/sample.txt"],
                         report["comparison"]["compressionMethodChangedEntries"])
        self.assertEqual([], report["comparison"]["zipMetadataChangedEntries"])
        self.assertTrue(report["comparison"]["applicationPayloadContentIdentical"])

    def test_v1_signature_content_is_separate_from_application_payload(self):
        first_path = self.root / "first.apk"
        second_path = self.root / "second.apk"
        write_apk(first_path, [("META-INF/CERT.SF", b"signature one"),
                               ("res/layout/main.xml", b"<layout/>")])
        write_apk(second_path, [("META-INF/CERT.SF", b"signature two"),
                                ("res/layout/main.xml", b"<layout/>")])

        report = ANALYZER.build_report([
            run_record("run-1", ANALYZER.inspect_zip(first_path)),
            run_record("run-2", ANALYZER.inspect_zip(second_path)),
        ])

        comparison = report["comparison"]
        self.assertEqual(["META-INF/CERT.SF"],
                         comparison["signatureEntryContentChangedEntries"])
        self.assertTrue(comparison["applicationPayloadContentIdentical"])
        self.assertFalse(comparison["signingMaterialStable"])
        self.assertIn("APK v1 signature-entry content", comparison["differenceCauses"])

    def test_build_metadata_content_is_not_misclassified_as_runtime_payload(self):
        first_path = self.root / "first.apk"
        second_path = self.root / "second.apk"
        path = "META-INF/com/android/build/gradle/app-metadata.properties"
        write_apk(first_path, [(path, b"version=1"), ("classes.dex", b"dex\n0000")])
        write_apk(second_path, [(path, b"version=2"), ("classes.dex", b"dex\n0000")])

        report = ANALYZER.build_report([
            run_record("run-1", ANALYZER.inspect_zip(first_path)),
            run_record("run-2", ANALYZER.inspect_zip(second_path)),
        ])

        comparison = report["comparison"]
        self.assertEqual([path], comparison["buildMetadataContentChangedEntries"])
        self.assertEqual([], comparison["applicationPayloadContentChangedEntries"])
        self.assertTrue(comparison["applicationPayloadContentIdentical"])
        self.assertFalse(comparison["buildMetadataContentIdentical"])
        self.assertIn("APK build-metadata entry content", comparison["differenceCauses"])

    def test_apk_signing_block_footer_and_length_are_verified(self):
        value = b"signature data"
        pair = struct.pack("<Q", len(value) + 4) + struct.pack("<I", 0x7109871A) + value
        block_size = len(pair) + 24
        block = (struct.pack("<Q", block_size) + pair + struct.pack("<Q", block_size)
                 + ANALYZER.APK_SIGNATURE_MAGIC)
        path = self.root / "signed-block.bin"
        path.write_bytes(block)

        result = ANALYZER.inspect_signing_block(path, len(block))

        self.assertEqual({"sizeBytes": len(block), "startOffset": 0,
                          "endOffset": len(block),
                          "sha256": hashlib.sha256(block).hexdigest()}, result)

    def test_signing_block_offset_changes_do_not_imply_signature_bytes_changed(self):
        first_path = self.root / "first.apk"
        second_path = self.root / "second.apk"
        write_apk(first_path, [("classes.dex", b"dex\n0000")])
        write_apk(second_path, [("classes.dex", b"dex\n0001")])
        first = ANALYZER.inspect_zip(first_path)
        second = ANALYZER.inspect_zip(second_path)
        first["eocd"]["signingBlock"] = {
            "sizeBytes": 64, "startOffset": 100, "endOffset": 164, "sha256": "e" * 64,
        }
        second["eocd"]["signingBlock"] = {
            "sizeBytes": 64, "startOffset": 101, "endOffset": 165, "sha256": "e" * 64,
        }

        report = ANALYZER.build_report([
            run_record("run-1", first), run_record("run-2", second),
        ])

        self.assertTrue(report["comparison"]["signingMaterialStable"])
        self.assertNotIn("APK Signing Block bytes", report["comparison"]["differenceCauses"])


if __name__ == "__main__":
    unittest.main()