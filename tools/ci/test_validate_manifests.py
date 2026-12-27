"""Unit tests for tools/ci/validate-manifests.py."""

import copy
import importlib.util
import json
import pathlib
import tempfile
import unittest

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
SCRIPT_PATH = REPO_ROOT / "tools/ci/validate-manifests.py"
SCHEMA_PATH = REPO_ROOT / "core/model/src/main/resources/schema/model-manifest.schema.json"
VALID_FIXTURE = (
    REPO_ROOT / "core/inference/src/test/resources/manifests/valid/qwen-2.5-3b-abliterated-q4km.skein.json"
)


def _load_validator():
    spec = importlib.util.spec_from_file_location("validate_manifests", SCRIPT_PATH)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


class ValidateManifestsTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mod = _load_validator()
        cls.schema = json.loads(SCHEMA_PATH.read_text())
        cls.base_doc = json.loads(VALID_FIXTURE.read_text())

    def _validate_doc(self, doc, shipped=False):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "test.skein.json"
            path.write_text(json.dumps(doc))
            return self.mod.validate(path, self.schema, shipped=shipped)

    def test_valid_baseline_document_passes(self):
        self.assertEqual(self._validate_doc(copy.deepcopy(self.base_doc)), [])

    def test_rejects_sha256_with_trailing_newline(self):
        doc = copy.deepcopy(self.base_doc)
        doc["sha256"] = ("a" * 64) + "\n"
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected trailing newline in sha256 to be rejected")

    def test_rejects_blake3_with_trailing_newline(self):
        doc = copy.deepcopy(self.base_doc)
        doc["blake3"] = ("b" * 64) + "\n"
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected trailing newline in blake3 to be rejected")

    def test_rejects_id_with_trailing_newline(self):
        doc = copy.deepcopy(self.base_doc)
        doc["id"] = "valid-model-id\n"
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected trailing newline in id to be rejected")

    def test_rejects_float_manifest_version(self):
        doc = copy.deepcopy(self.base_doc)
        doc["manifest_version"] = 2.0
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected float manifest_version 2.0 to be rejected")

    def test_rejects_boolean_for_integer_fields(self):
        doc = copy.deepcopy(self.base_doc)
        doc["size_bytes"] = True
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected boolean size_bytes to be rejected")

    def test_rejects_float_for_integer_fields(self):
        doc = copy.deepcopy(self.base_doc)
        doc["context_length"] = 16384.0
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected float context_length to be rejected")

    def test_rejects_exponent_form_integers(self):
        raw = VALID_FIXTURE.read_text().replace('"manifest_version": 2', '"manifest_version": 2e0')
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "exp.skein.json"
            path.write_text(raw)
            errors = self.mod.validate(path, self.schema, shipped=False)
        self.assertTrue(errors, "expected exponent-form manifest_version 2e0 to be rejected")

    def test_rejects_context_length_above_int32_max(self):
        for bad_val in (2147483648, 4294967808):
            doc = copy.deepcopy(self.base_doc)
            doc["context_length"] = bad_val
            errors = self._validate_doc(doc)
            self.assertTrue(errors, f"expected context_length={bad_val} above int32 max to be rejected")
        ok_doc = copy.deepcopy(self.base_doc)
        ok_doc["context_length"] = 2147483647
        self.assertEqual(self._validate_doc(ok_doc), [])

    def test_rejects_root_size_bytes_above_int64_max(self):
        doc = copy.deepcopy(self.base_doc)
        doc["size_bytes"] = 9223372036854775808
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected root size_bytes above int64 max to be rejected")
        ok_doc = copy.deepcopy(self.base_doc)
        ok_doc["size_bytes"] = 9223372036854775807
        self.assertEqual(self._validate_doc(ok_doc), [])

    def test_rejects_companion_size_bytes_above_int64_max(self):
        doc = copy.deepcopy(self.base_doc)
        doc["companions"][0]["size_bytes"] = 9223372036854775808
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected companion size_bytes above int64 max to be rejected")
        ok_doc = copy.deepcopy(self.base_doc)
        ok_doc["companions"][0]["size_bytes"] = 9223372036854775807
        self.assertEqual(self._validate_doc(ok_doc), [])

    def test_rejects_manifest_version_above_int32_max(self):
        doc = copy.deepcopy(self.base_doc)
        doc["manifest_version"] = 4294967298
        errors = self._validate_doc(doc)
        self.assertTrue(errors, "expected manifest_version above int32 max to be rejected")

    def test_main_fixture_suite_passes(self):
        self.assertEqual(self.mod.main(), 0)


if __name__ == "__main__":
    unittest.main()
