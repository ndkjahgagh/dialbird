"""Unit tests covering Dialbird G04 release scorecard validation and bypass prevention."""
from __future__ import annotations

import copy
import json
import pathlib
import sys
import tempfile
import unittest
from typing import Any
from unittest import mock

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import verify_release_scorecard as vrs  # noqa: E402

REQUIRED_ENVIRONMENT_IDS = (
    "android_tv",
    "android_mobile",
    "apple_ios_ipados",
    "apple_tvos",
    "windows_dvr_nas",
    "macos_linux_desktop",
    "controlled_plex_jellyfin",
)

REQUIRED_DEMONSTRATION_IDS = (
    "household_recovery",
    "movie_with_three_copies",
    "busy_evening_live_tv",
    "unattended_sport_recording",
    "tv_and_mobile_controls",
)


def _build_valid_sample_scorecard() -> dict[str, Any]:
    return {
        "schemaVersion": "1.0.0",
        "release": {
            "appVersion": "3.11.0",
            "versionCode": 396,
            "commitSha": "90a581ff4ed94097493318f825cb388aa99542bf",
            "generatedAtUtc": "2026-12-30T20:00:00Z",
            "mediaFixtureVersion": "2026.12.30-g04-v1",
            "mediaFixtureManifestSha256": "0" * 64,
        },
        "environments": [
            {
                "environmentId": eid,
                "deviceModel": f"Ref-{eid}",
                "osVersion": "1.0",
                "playerBackend": "Media3+libmpv",
                "displayChain": "HDMI",
                "audioReceiverChain": "PCM",
                "status": "physical_playback",
                "disabledIntegrations": [],
                "checks": [
                    {
                        "findingIds": ["G04"],
                        "scenario": f"Verification pass for {eid}",
                        "evidenceLevel": "physical_playback",
                        "passed": True,
                        "notes": "Verified",
                    }
                ],
                "limitations": "",
            }
            for eid in REQUIRED_ENVIRONMENT_IDS
        ],
        "releaseDemonstrations": [
            {
                "demonstrationId": did,
                "passed": True,
                "evidenceLevel": "failure_recovery",
                "recordedBy": "qa-engineer",
                "recordedAtUtc": "2026-12-30T20:00:00Z",
                "artifacts": [f"logs/{did}.txt"],
                "notes": "Passed",
            }
            for did in REQUIRED_DEMONSTRATION_IDS
        ],
        "automatedSuites": {
            "modules": {
                mod: {
                    "passed": 10,
                    "failed": 0,
                    "skipped": 0,
                    "evidenceLevel": "simulated",
                }
                for mod in vrs.REQUIRED_AUTOMATED_MODULES
            }
        },
    }


class VerifyReleaseScorecardTest(unittest.TestCase):
    def setUp(self) -> None:
        self.schema = vrs.default_schema_path()
        self.valid = _build_valid_sample_scorecard()

    def test_valid_scorecard_and_schema_file_pass_and_missing_jsonschema_fails_closed(self) -> None:
        self.assertEqual(vrs.validate_schema_file(self.schema), [])
        self.assertEqual(vrs.validate_scorecard(self.valid, schema_path=self.schema, require_all_passed=True), [])
        with mock.patch.dict(sys.modules, {"jsonschema": None}):
            errs = vrs.validate_scorecard(self.valid, schema_path=self.schema, require_all_passed=True)
            self.assertTrue(errs)
            self.assertIn("jsonschema", errs[0])
            schema_errs = vrs.validate_schema_file(self.schema)
            self.assertTrue(schema_errs)
            self.assertIn("jsonschema", schema_errs[0])

    def test_rejects_incomplete_duplicate_and_malformed_schema_structures(self) -> None:
        for env_count, demo_count in ((1, 1), (0, 0), (6, 5), (7, 4)):
            with self.subTest(env_count=env_count, demo_count=demo_count):
                bad = copy.deepcopy(self.valid)
                bad["environments"] = bad["environments"][:env_count]
                bad["releaseDemonstrations"] = bad["releaseDemonstrations"][:demo_count]
                self.assertTrue(vrs.validate_scorecard(bad, schema_path=self.schema))

        dup = copy.deepcopy(self.valid)
        dup["environments"] = [copy.deepcopy(self.valid["environments"][0]) for _ in range(7)]
        dup["releaseDemonstrations"] = [copy.deepcopy(self.valid["releaseDemonstrations"][0]) for _ in range(5)]
        self.assertTrue(vrs.validate_scorecard(dup, schema_path=self.schema))

        structural_mutations = [
            ("missing_fixture_version", lambda d: d["release"].pop("mediaFixtureVersion")),
            ("missing_device_model", lambda d: d["environments"][0].pop("deviceModel")),
            ("extra_top_key", lambda d: d.__setitem__("unexpected", True)),
            ("bad_workflow_uri", lambda d: d["automatedSuites"].__setitem__("androidWorkflowRunUrl", "ftp://example.invalid/run")),
            ("bad_additional_uri", lambda d: d["automatedSuites"].__setitem__("additionalWorkflowRunUrls", ["https://ok.invalid", "not-a-uri"])),
        ]
        for name, mutate in structural_mutations:
            with self.subTest(name=name):
                doc = copy.deepcopy(self.valid)
                mutate(doc)
                self.assertTrue(vrs.validate_scorecard(doc, schema_path=self.schema))

    def test_rejects_build_simulated_unavail_and_zero_passed_under_release_gate(self) -> None:
        cases = [
            ("env_build", lambda d: (d["environments"][0].__setitem__("status", "build"), d["environments"][0]["checks"][0].__setitem__("evidenceLevel", "build"))),
            ("env_simulated", lambda d: (d["environments"][1].__setitem__("status", "simulated"), d["environments"][1]["checks"][0].__setitem__("evidenceLevel", "simulated"))),
            ("demo_build", lambda d: d["releaseDemonstrations"][0].__setitem__("evidenceLevel", "build")),
            ("demo_simulated", lambda d: d["releaseDemonstrations"][1].__setitem__("evidenceLevel", "simulated")),
            ("demo_failed", lambda d: d["releaseDemonstrations"][2].__setitem__("passed", False)),
            ("mod_failed", lambda d: d["automatedSuites"]["modules"]["core-vm"].__setitem__("failed", 1)),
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

    def test_honest_unavailable_env_and_contradiction_checks(self) -> None:
        unavail = copy.deepcopy(self.valid)
        unavail["environments"][0]["status"] = "unavailable_env"
        unavail["environments"][0]["limitations"] = "Physical TV hardware unavailable in CI"
        unavail["environments"][0]["checks"][0]["evidenceLevel"] = "unavailable_env"
        unavail["environments"][0]["checks"][0]["passed"] = False
        unavail["environments"][0]["checks"][0]["notes"] = "Not attached"
        self.assertEqual(vrs.validate_scorecard(unavail, schema_path=self.schema), [])
        self.assertTrue(vrs.validate_scorecard(unavail, schema_path=self.schema, require_all_passed=True))

        contradiction_cases = [
            ("unavail_check_passed_true", lambda d: d["environments"][0]["checks"][0].__setitem__("passed", True)),
            ("unavail_blank_limitations", lambda d: d["environments"][0].__setitem__("limitations", "   ")),
            ("unavail_blank_check_notes", lambda d: d["environments"][0]["checks"][0].__setitem__("notes", "  ")),
            ("unavail_contradicts_phys_check", lambda d: (d["environments"][0]["checks"][0].__setitem__("evidenceLevel", "physical_playback"), d["environments"][0]["checks"][0].__setitem__("passed", True))),
        ]
        for name, mutate in contradiction_cases:
            with self.subTest(name=name):
                doc = copy.deepcopy(unavail)
                mutate(doc)
                self.assertTrue(vrs.validate_scorecard(doc, schema_path=self.schema))

        # Direct semantic checks verify blank limitations & contradictions independently of schema messages.
        doc = copy.deepcopy(self.valid)
        env0 = doc["environments"][0]
        env0["status"] = "unavailable_env"
        env0["limitations"] = "   "
        env0["checks"][0]["evidenceLevel"] = "physical_playback"
        env0["checks"][0]["passed"] = True
        errs = vrs.validate_scorecard(doc, schema_path=self.schema)
        self.assertTrue(any("blank limitations" in e for e in errs))
        self.assertTrue(any("contradicts parent status" in e for e in errs))

        demo_doc = copy.deepcopy(self.valid)
        demo_doc["releaseDemonstrations"][0].update({"evidenceLevel": "unavailable_env", "passed": True, "notes": "x"})
        self.assertTrue(vrs.validate_scorecard(demo_doc, schema_path=self.schema))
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

        for bad_float in (float("nan"), float("inf"), float("-inf")):
            with self.subTest(bad_float=bad_float):
                doc = copy.deepcopy(self.valid)
                doc["environments"][0]["checks"][0]["metrics"] = {"stallsPerHour": bad_float}
                errs = vrs.validate_scorecard(doc, schema_path=self.schema)
                self.assertTrue(any("finite number" in e for e in errs))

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

        doc = copy.deepcopy(self.valid)
        doc["environments"][0]["checks"][0]["findingIds"] = [{"a": 1}]
        errs = vrs.validate_scorecard(doc, schema_path=self.schema)
        self.assertTrue(any("findingIds" in e for e in errs))

        doc_dup = copy.deepcopy(self.valid)
        doc_dup["environments"][0]["checks"][0]["findingIds"] = ["G04", "G04"]
        errs_dup = vrs.validate_scorecard(doc_dup, schema_path=self.schema)
        self.assertTrue(any("duplicate" in e for e in errs_dup))


if __name__ == "__main__":
    unittest.main()
