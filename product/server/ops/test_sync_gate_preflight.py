import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import sync_gate_preflight as preflight


SCRIPT = Path(__file__).with_name("sync_gate_preflight.py")


def manifest():
    return {
        "schema_version": 1,
        "instances": [
            {"name": "api-a", "env": {"READER_SYNC_ENABLED": "false"},
             "property_overrides": {}},
            {"name": "api-b", "env": {"READER_SYNC_ENABLED": "false"},
             "property_overrides": {"reader.sync.enabled": "false"}},
        ],
    }


class SyncGatePreflightTest(unittest.TestCase):
    def test_disabled_instances_pass(self):
        self.assertEqual(preflight.validate(manifest()), 2)

    def test_missing_or_enabled_env_fails(self):
        for value in (None, "true", "FALSE", True, False, ""):
            with self.subTest(value=value):
                proposed = manifest()
                if value is None:
                    del proposed["instances"][0]["env"]["READER_SYNC_ENABLED"]
                else:
                    proposed["instances"][0]["env"]["READER_SYNC_ENABLED"] = value
                with self.assertRaises(preflight.PreflightError):
                    preflight.validate(proposed)

    def test_override_must_be_explicitly_disabled(self):
        for value in ("true", True, None, "FALSE"):
            with self.subTest(value=value):
                proposed = manifest()
                proposed["instances"][0]["property_overrides"]["reader.sync.enabled"] = value
                with self.assertRaises(preflight.PreflightError):
                    preflight.validate(proposed)

    def test_unknown_fields_and_incomplete_inventory_fail(self):
        for change in (
            lambda value: value.update({"READER_DB_PASSWORD": "synthetic-placeholder"}),
            lambda value: value["instances"][0]["env"].update({"OTHER": "value"}),
            lambda value: value["instances"][0].pop("property_overrides"),
            lambda value: value["instances"].clear(),
            lambda value: value["instances"][1].update({"name": "api-a"}),
        ):
            proposed = manifest()
            change(proposed)
            with self.assertRaises(preflight.PreflightError):
                preflight.validate(proposed)

    def test_cli_accepts_synthetic_file_and_rejects_duplicate_keys_without_echo(self):
        with tempfile.TemporaryDirectory() as directory:
            input_path = Path(directory) / "sanitized.json"
            input_path.write_text(json.dumps(manifest()), encoding="utf-8")
            passed = subprocess.run([sys.executable, "-B", str(SCRIPT), str(input_path)],
                                    capture_output=True, text=True, check=False)
            self.assertEqual(passed.returncode, 0, passed.stderr)
            self.assertIn("offline only, not deployment approval", passed.stdout)
            enabled = manifest()
            enabled["instances"][1]["env"]["READER_SYNC_ENABLED"] = "true"
            input_path.write_text(json.dumps(enabled), encoding="utf-8")
            blocked = subprocess.run([sys.executable, "-B", str(SCRIPT), str(input_path)],
                                     capture_output=True, text=True, check=False)
            self.assertEqual(blocked.returncode, 1)
            self.assertIn("must be the string 'false'", blocked.stderr)
            self.assertEqual(blocked.stdout, "")
            input_path.write_text('{"schema_version":1,"schema_version":1,"instances":[]}', encoding="utf-8")
            failed = subprocess.run([sys.executable, "-B", str(SCRIPT), str(input_path)],
                                    capture_output=True, text=True, check=False)
            self.assertEqual(failed.returncode, 1)
            self.assertIn("duplicate JSON key", failed.stderr)
            self.assertEqual(failed.stdout, "")

    def test_file_is_size_bounded_and_malformed_input_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            input_path = Path(directory) / "sanitized.json"
            input_path.write_bytes(b"x" * (preflight.MAX_BYTES + 1))
            with self.assertRaisesRegex(preflight.PreflightError, "exceeds"):
                preflight.check_file(input_path)
            input_path.write_bytes(b"not json")
            with self.assertRaisesRegex(preflight.PreflightError, "valid UTF-8 JSON"):
                preflight.check_file(input_path)


if __name__ == "__main__":
    unittest.main()
