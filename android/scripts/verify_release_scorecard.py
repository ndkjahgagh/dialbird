"""Validate Dialbird G04 release verification scorecards against the Draft 2020-12 schema."""
from __future__ import annotations

import argparse
import copy
import json
import pathlib
import re
import sys
from typing import Any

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

VALID_EVIDENCE_LEVELS = {
    "build",
    "simulated",
    "physical_playback",
    "failure_recovery",
    "unavailable_env",
}

SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")
SHA_RE = re.compile(r"^[0-9a-fA-F]{7,40}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
FINDING_ID_RE = re.compile(r"^(?:[SPTDU]\d{2}|G0[1-4]|PERF-\d{2})$")
ISO8601_UTC_RE = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$")


def default_schema_path() -> pathlib.Path:
    return pathlib.Path(__file__).resolve().parents[2] / "docs" / "verification" / "release-verification-schema.json"


def _validate_semantic(scorecard: Any, require_all_passed: bool = False) -> list[str]:
    errors: list[str] = []
    if not isinstance(scorecard, dict):
        return ["Scorecard root must be a JSON object"]

    expected_top = {"schemaVersion", "release", "environments", "releaseDemonstrations", "automatedSuites"}
    extra_top = set(scorecard.keys()) - expected_top
    if extra_top:
        errors.append(f"Unexpected top-level properties: {sorted(extra_top)}")
    missing_top = expected_top - set(scorecard.keys())
    if missing_top:
        errors.append(f"Missing required top-level properties: {sorted(missing_top)}")
        return errors

    if scorecard.get("schemaVersion") != "1.0.0":
        errors.append(f"schemaVersion must be '1.0.0', got {scorecard.get('schemaVersion')!r}")

    release = scorecard.get("release")
    if not isinstance(release, dict):
        errors.append("release must be an object")
    else:
        if not isinstance(release.get("appVersion"), str) or not SEMVER_RE.match(release["appVersion"]):
            errors.append("release.appVersion must match X.Y.Z")
        if not isinstance(release.get("versionCode"), int) or isinstance(release.get("versionCode"), bool) or release["versionCode"] < 1:
            errors.append("release.versionCode must be an integer >= 1")
        if not isinstance(release.get("commitSha"), str) or not SHA_RE.match(release["commitSha"]):
            errors.append("release.commitSha must be a 7-40 char hex string")
        if not isinstance(release.get("generatedAtUtc"), str) or not ISO8601_UTC_RE.match(release["generatedAtUtc"]):
            errors.append("release.generatedAtUtc must be an ISO-8601 timestamp")
        if not isinstance(release.get("mediaFixtureManifestSha256"), str) or not SHA256_RE.match(release["mediaFixtureManifestSha256"]):
            errors.append("release.mediaFixtureManifestSha256 must be a 64-char lowercase hex SHA-256")

    envs = scorecard.get("environments")
    if not isinstance(envs, list):
        errors.append("environments must be an array")
    else:
        if len(envs) != len(REQUIRED_ENVIRONMENT_IDS):
            errors.append(f"environments must contain exactly {len(REQUIRED_ENVIRONMENT_IDS)} entries, got {len(envs)}")
        seen_envs: list[str] = []
        for idx, env in enumerate(envs):
            if not isinstance(env, dict):
                errors.append(f"environments[{idx}] must be an object")
                continue
            eid = env.get("environmentId")
            if not isinstance(eid, str) or eid not in REQUIRED_ENVIRONMENT_IDS:
                errors.append(f"environments[{idx}].environmentId invalid: {eid!r}")
            else:
                seen_envs.append(eid)
            status = env.get("status")
            if status not in VALID_EVIDENCE_LEVELS:
                errors.append(f"environments[{idx}].status invalid: {status!r}")
            limitations = env.get("limitations")
            if not isinstance(limitations, str):
                errors.append(f"environments[{idx}].limitations must be a string")
            elif status == "unavailable_env" and not limitations.strip():
                errors.append(f"environments[{idx}] ({eid}) has status=unavailable_env with empty limitations")
            if require_all_passed and status == "unavailable_env":
                errors.append(f"environments[{idx}] ({eid}) is unavailable_env (blocked by --require-all-passed)")
            checks = env.get("checks")
            if not isinstance(checks, list) or not checks:
                errors.append(f"environments[{idx}] ({eid}) must have at least one check")
            else:
                for cidx, chk in enumerate(checks):
                    if not isinstance(chk, dict):
                        errors.append(f"environments[{idx}].checks[{cidx}] must be an object")
                        continue
                    fids = chk.get("findingIds")
                    if not isinstance(fids, list) or not fids or len(set(fids)) != len(fids):
                        errors.append(f"environments[{idx}].checks[{cidx}].findingIds must be non-empty unique list")
                    else:
                        for fid in fids:
                            if not isinstance(fid, str) or not FINDING_ID_RE.match(fid):
                                errors.append(f"environments[{idx}].checks[{cidx}] invalid findingId {fid!r}")
                    lvl = chk.get("evidenceLevel")
                    passed = chk.get("passed")
                    if lvl not in VALID_EVIDENCE_LEVELS:
                        errors.append(f"environments[{idx}].checks[{cidx}].evidenceLevel invalid: {lvl!r}")
                    if not isinstance(passed, bool):
                        errors.append(f"environments[{idx}].checks[{cidx}].passed must be boolean")
                    elif lvl == "unavailable_env" and passed:
                        errors.append(f"environments[{idx}].checks[{cidx}] cannot be passed=true when evidenceLevel=unavailable_env")
                    elif require_all_passed and (not passed or lvl == "unavailable_env"):
                        errors.append(f"environments[{idx}].checks[{cidx}] did not pass (passed={passed}, level={lvl})")
        duplicates = sorted({eid for eid in seen_envs if seen_envs.count(eid) > 1})
        if duplicates:
            errors.append(f"Duplicate environmentId entries: {duplicates}")
        missing_envs = [eid for eid in REQUIRED_ENVIRONMENT_IDS if eid not in seen_envs]
        if missing_envs:
            errors.append(f"Missing required environmentId entries: {missing_envs}")

    demos = scorecard.get("releaseDemonstrations")
    if not isinstance(demos, list):
        errors.append("releaseDemonstrations must be an array")
    else:
        if len(demos) != len(REQUIRED_DEMONSTRATION_IDS):
            errors.append(f"releaseDemonstrations must contain exactly {len(REQUIRED_DEMONSTRATION_IDS)} entries, got {len(demos)}")
        seen_demos: list[str] = []
        for idx, demo in enumerate(demos):
            if not isinstance(demo, dict):
                errors.append(f"releaseDemonstrations[{idx}] must be an object")
                continue
            did = demo.get("demonstrationId")
            if not isinstance(did, str) or did not in REQUIRED_DEMONSTRATION_IDS:
                errors.append(f"releaseDemonstrations[{idx}].demonstrationId invalid: {did!r}")
            else:
                seen_demos.append(did)
            lvl = demo.get("evidenceLevel")
            passed = demo.get("passed")
            if lvl not in VALID_EVIDENCE_LEVELS:
                errors.append(f"releaseDemonstrations[{idx}].evidenceLevel invalid: {lvl!r}")
            if not isinstance(passed, bool):
                errors.append(f"releaseDemonstrations[{idx}].passed must be boolean")
            elif lvl == "unavailable_env" and passed:
                errors.append(f"releaseDemonstrations[{idx}] ({did}) cannot be passed=true when evidenceLevel=unavailable_env")
            elif require_all_passed and (not passed or lvl == "unavailable_env"):
                errors.append(f"releaseDemonstrations[{idx}] ({did}) did not pass (passed={passed}, level={lvl})")
        dup_demos = sorted({did for did in seen_demos if seen_demos.count(did) > 1})
        if dup_demos:
            errors.append(f"Duplicate demonstrationId entries: {dup_demos}")
        missing_demos = [did for did in REQUIRED_DEMONSTRATION_IDS if did not in seen_demos]
        if missing_demos:
            errors.append(f"Missing required demonstrationId entries: {missing_demos}")

    suites = scorecard.get("automatedSuites")
    if not isinstance(suites, dict):
        errors.append("automatedSuites must be an object")
    else:
        modules = suites.get("modules")
        if not isinstance(modules, dict) or not modules:
            errors.append("automatedSuites.modules must be a non-empty object")
        else:
            for mod_name, mod_res in modules.items():
                if not isinstance(mod_res, dict):
                    errors.append(f"automatedSuites.modules[{mod_name!r}] must be an object")
                    continue
                failed = mod_res.get("failed")
                passed = mod_res.get("passed")
                skipped = mod_res.get("skipped")
                for field_name, val in (("passed", passed), ("failed", failed), ("skipped", skipped)):
                    if not isinstance(val, int) or isinstance(val, bool) or val < 0:
                        errors.append(f"automatedSuites.modules[{mod_name!r}].{field_name} must be integer >= 0")
                if require_all_passed and isinstance(failed, int) and failed > 0:
                    errors.append(f"automatedSuites.modules[{mod_name!r}] has {failed} failed test(s)")

    return errors


def validate_scorecard(
    scorecard: Any,
    schema_path: pathlib.Path | None = None,
    require_all_passed: bool = False,
) -> list[str]:
    schema_file = schema_path or default_schema_path()
    schema = json.loads(schema_file.read_text(encoding="utf-8"))
    errors: list[str] = []
    try:
        import jsonschema  # type: ignore

        validator = jsonschema.Draft202012Validator(schema, format_checker=jsonschema.FormatChecker())
        for err in validator.iter_errors(scorecard):
            errors.append(f"schema: {err.message}")
    except ImportError:
        pass
    errors.extend(_validate_semantic(scorecard, require_all_passed=require_all_passed))
    return errors


def _build_valid_sample_scorecard() -> dict[str, Any]:
    return {
        "schemaVersion": "1.0.0",
        "release": {
            "appVersion": "3.9.1",
            "versionCode": 394,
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
                "core-vm": {
                    "passed": 100,
                    "failed": 0,
                    "skipped": 0,
                    "evidenceLevel": "simulated",
                }
            }
        },
    }


def run_self_test(schema_path: pathlib.Path | None = None) -> int:
    schema_file = schema_path or default_schema_path()
    valid = _build_valid_sample_scorecard()

    # 1. Valid complete 7-env / 5-demo scorecard must pass both normal and --require-all-passed.
    errs = validate_scorecard(valid, schema_path=schema_file, require_all_passed=True)
    if errs:
        print(f"FAIL: valid scorecard rejected: {errs}")
        return 1

    # 2. Missing environments/demos (1, 1) and (0, 0) must be rejected.
    for env_count, demo_count in ((1, 1), (0, 0), (6, 5), (7, 4)):
        bad = copy.deepcopy(valid)
        bad["environments"] = bad["environments"][:env_count]
        bad["releaseDemonstrations"] = bad["releaseDemonstrations"][:demo_count]
        if not validate_scorecard(bad, schema_path=schema_file):
            print(f"FAIL: incomplete scorecard ({env_count}, {demo_count}) was accepted")
            return 1

    # 3. Repeated single ID filling (7, 5) must be rejected.
    dup = copy.deepcopy(valid)
    dup["environments"] = [copy.deepcopy(valid["environments"][0]) for _ in range(7)]
    dup["releaseDemonstrations"] = [copy.deepcopy(valid["releaseDemonstrations"][0]) for _ in range(5)]
    if not validate_scorecard(dup, schema_path=schema_file):
        print("FAIL: duplicate-ID (7, 5) scorecard was accepted")
        return 1

    # 4. Honest unavailable_env with passed=false and non-empty limitations is schema-valid,
    #    but fails --require-all-passed.
    unavail = copy.deepcopy(valid)
    unavail["environments"][0]["status"] = "unavailable_env"
    unavail["environments"][0]["limitations"] = "Physical TV hardware unavailable in CI"
    unavail["environments"][0]["checks"][0]["evidenceLevel"] = "unavailable_env"
    unavail["environments"][0]["checks"][0]["passed"] = False
    if validate_scorecard(unavail, schema_path=schema_file, require_all_passed=False):
        print("FAIL: honest unavailable_env scorecard was rejected in base mode")
        return 1
    if not validate_scorecard(unavail, schema_path=schema_file, require_all_passed=True):
        print("FAIL: unavailable_env scorecard passed --require-all-passed")
        return 1

    # 5. Dishonest unavailable_env marked passed=true or with blank limitations must be rejected.
    bad_unavail_passed = copy.deepcopy(unavail)
    bad_unavail_passed["environments"][0]["checks"][0]["passed"] = True
    if not validate_scorecard(bad_unavail_passed, schema_path=schema_file):
        print("FAIL: unavailable_env check with passed=true was accepted")
        return 1

    bad_unavail_blank = copy.deepcopy(unavail)
    bad_unavail_blank["environments"][0]["limitations"] = ""
    if not validate_scorecard(bad_unavail_blank, schema_path=schema_file):
        print("FAIL: unavailable_env report with empty limitations was accepted")
        return 1

    # 6. Failed automated module or demo fails --require-all-passed.
    failed_mod = copy.deepcopy(valid)
    failed_mod["automatedSuites"]["modules"]["core-vm"]["failed"] = 1
    if not validate_scorecard(failed_mod, schema_path=schema_file, require_all_passed=True):
        print("FAIL: failed automated module passed --require-all-passed")
        return 1

    print("Release verification scorecard schema self-test passed (all 6 check groups verified).")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scorecard", type=pathlib.Path, help="Path to a release scorecard JSON file")
    parser.add_argument("--schema", type=pathlib.Path, default=default_schema_path(), help="Path to JSON Schema")
    parser.add_argument(
        "--require-all-passed",
        action="store_true",
        help="Fail if any environment, check, demonstration, or automated module failed or is unavailable_env",
    )
    parser.add_argument("--self-test", action="store_true", help="Run built-in positive and negative validation tests")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test(schema_path=args.schema)

    if not args.scorecard:
        parser.error("Provide --scorecard <path> or --self-test")

    data = json.loads(args.scorecard.read_text(encoding="utf-8"))
    errors = validate_scorecard(data, schema_path=args.schema, require_all_passed=args.require_all_passed)
    if errors:
        for err in errors:
            print(f"ERROR: {err}")
        return 1
    print(f"Scorecard {args.scorecard} is valid.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
