"""Unit tests covering Dialbird G04 release scorecard validation and bypass prevention."""
from __future__ import annotations

import copy
import json
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import verify_release_scorecard as vrs  # noqa: E402


class VerifyReleaseScorecardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.schema = vrs.default_schema_path()
        self.valid = vrs._build_valid_sample_scorecard()

    def test_self_test_passes_with_jsonschema_and_semantic_only(self) -> None:
        self.assertEqual(vrs.run_self_test(schema_path=self.schema), 0)
        with mock.patch.dict(sys.modules, {"jsonschema": None}):
            # Without explicit opt-out, missing jsonschema MUST fail closed.
            errs = vrs.validate_scorecard(self.valid, schema_path=self.schema, require_all_passed=True)
            self.assertTrue(errs)
            self.assertIn("jsonschema", errs[0])
            # With explicit opt-out, semantic validator alone still catches every bypass.
            self.assertEqual(vrs.run_self_test(schema_path=self.schema, allow_missing_jsonschema=True), 0)

    def test_rejects_build_simulated_unavail_and_zero_passed_under_release_gate(self) -> None:
        cases = [
            ("env_build", lambda d: (d["environments"][0].__setitem__("status", "build"), d["environments"][0]["checks"][0].__setitem__("evidenceLevel", "build"))),
            ("env_simulated", lambda d: (d["environments"][1].__setitem__("status", "simulated"), d["environments"][1]["checks"][0].__setitem__("evidenceLevel", "simulated"))),
            ("demo_build", lambda d: d["releaseDemonstrations"][0].__setitem__("evidenceLevel", "build")),
            ("demo_simulated", lambda d: d["releaseDemonstrations"][1].__setitem__("evidenceLevel", "simulated")),
            ("demo_failed", lambda d: d["releaseDemonstrations"][2].__setitem__("passed", False)),
            ("mod_unavail", lambda d: d["automatedSuites"]["modules"]["core-data"].update({"evidenceLevel": "unavailable_env", "passed": 0, "skipped": 50})),
            ("mod_build", lambda d: d["automatedSuites"]["modules"]["core-data"].__setitem__("evidenceLevel", "build")),
            ("mod_zero_passed", lambda d: d["automatedSuites"]["modules"]["app"].update({"passed": 0, "skipped": 20})),
            ("mod_missing", lambda d: d["automatedSuites"]["modules"].pop("apple-iphone")),
        ]
        for name, mutate in cases:
            with self.subTest(name=name):
                doc = copy.deepcopy(self.valid)
                mutate(doc)
                self.assertTrue(vrs.validate_scorecard(doc, schema_path=self.schema, require_all_passed=True))

    def test_rejects_contradictory_unavailable_env_and_blank_text(self) -> None:
        doc = copy.deepcopy(self.valid)
        env0 = doc["environments"][0]
        env0["status"] = "unavailable_env"
        env0["limitations"] = "   "
        env0["checks"][0]["evidenceLevel"] = "physical_playback"
        env0["checks"][0]["passed"] = True
        errs = vrs.validate_scorecard(doc, schema_path=self.schema)
        self.assertTrue(errs)
        with mock.patch.dict(sys.modules, {"jsonschema": None}):
            sem_errs = vrs.validate_scorecard(doc, schema_path=self.schema, allow_missing_jsonschema=True)
            self.assertTrue(any("blank limitations" in e for e in sem_errs))
            self.assertTrue(any("contradicts parent status" in e for e in sem_errs))

        demo_doc = copy.deepcopy(self.valid)
        demo_doc["releaseDemonstrations"][0].update({"evidenceLevel": "unavailable_env", "passed": False, "notes": ""})
        self.assertTrue(vrs.validate_scorecard(demo_doc, schema_path=self.schema))
        demo_doc["releaseDemonstrations"][0].pop("notes")
        self.assertTrue(vrs.validate_scorecard(demo_doc, schema_path=self.schema))
        demo_doc["releaseDemonstrations"][0]["notes"] = "Hardware bench offline"
        self.assertEqual(vrs.validate_scorecard(demo_doc, schema_path=self.schema), [])

    def test_rejects_artifact_traversal_uris_drives_and_symlinks(self) -> None:
        bad_artifacts = [
            "../outside.log",
            "logs/../../secret.txt",
            "file:///C:/secret.txt",
            "https://example.invalid/log.txt",
            "C:/temp/log.txt",
            "logs\\win.txt",
            "/etc/passwd",
            "./logs/a.txt",
            "logs//a.txt",
            "logs/bad\x00.txt",
        ]
        for bad in bad_artifacts:
            with self.subTest(artifact=bad):
                doc = copy.deepcopy(self.valid)
                doc["releaseDemonstrations"][0]["artifacts"] = [bad]
                self.assertTrue(vrs.validate_scorecard(doc, schema_path=self.schema))

        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp) / "repo"
            outside = pathlib.Path(tmp) / "outside.txt"
            root.mkdir()
            outside.write_text("secret", encoding="utf-8")
            link = root / "escape.txt"
            try:
                link.symlink_to(outside)
            except OSError:
                self.skipTest("Symlinks require elevated privileges on this host")
            doc = copy.deepcopy(self.valid)
            doc["releaseDemonstrations"][0]["artifacts"] = ["escape.txt"]
            self.assertTrue(
                any("symlink" in e for e in vrs.validate_scorecard(doc, schema_path=self.schema, repo_root=root))
            )

    def test_rejects_non_finite_json_trailing_newline_bad_date_and_unhashable_ids(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = pathlib.Path(tmp) / "nan.json"
            p.write_text(json.dumps(self.valid).replace('"passed": 10', '"passed": NaN'), encoding="utf-8")
            with self.assertRaises(ValueError):
                vrs.load_scorecard_json(p)

        for field, bad_val in (
            ("appVersion", "3.11.0\n"),
            ("commitSha", "abcdef1\n"),
            ("mediaFixtureManifestSha256", "0" * 64 + "\n"),
            ("generatedAtUtc", "2026-99-99T99:99:99Z"),
            ("generatedAtUtc", "2026-12-30T20:00:00"),
            ("mediaFixtureVersion", "   "),
        ):
            with self.subTest(field=field, val=bad_val):
                doc = copy.deepcopy(self.valid)
                doc["release"][field] = bad_val
                self.assertTrue(vrs.validate_scorecard(doc, schema_path=self.schema))

        with mock.patch.dict(sys.modules, {"jsonschema": None}):
            doc = copy.deepcopy(self.valid)
            doc["environments"][0]["checks"][0]["findingIds"] = [{"a": 1}]
            errs = vrs.validate_scorecard(doc, schema_path=self.schema, allow_missing_jsonschema=True)
            self.assertTrue(any("findingIds" in e for e in errs))

            doc_dup = copy.deepcopy(self.valid)
            doc_dup["environments"][0]["checks"][0]["findingIds"] = ["G04", "G04"]
            errs_dup = vrs.validate_scorecard(doc_dup, schema_path=self.schema, allow_missing_jsonschema=True)
            self.assertTrue(any("duplicate" in e for e in errs_dup))


if __name__ == "__main__":
    unittest.main()
