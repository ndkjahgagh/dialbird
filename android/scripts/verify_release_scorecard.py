"""Validate Dialbird G04 release verification scorecards against the Draft 2020-12 schema."""
from __future__ import annotations

import argparse
import copy
from datetime import datetime
import json
import math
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

REQUIRED_AUTOMATED_MODULES = (
    "core-model",
    "core-player-api",
    "core-data",
    "core-vm",
    "shared-ui",
    "dvr-agent",
    "app-desktop",
    "app",
    "androidTest",
    "apple-iphone",
    "apple-ipad",
    "apple-tvos",
)

VALID_EVIDENCE_LEVELS = frozenset({
    "build",
    "simulated",
    "physical_playback",
    "failure_recovery",
    "unavailable_env",
})
RELEASE_GATE_PASS_LEVELS = frozenset({"physical_playback", "failure_recovery"})
MODULE_PASS_LEVELS = frozenset({"simulated", "physical_playback", "failure_recovery"})
VALID_METRIC_REGIMES = frozenset({
    "cold_start",
    "warm_retune",
    "transcoding",
    "recovery",
    "soak",
    "scale_benchmark",
})

EXPECTED_TOP_KEYS = frozenset({
    "schemaVersion",
    "release",
    "environments",
    "releaseDemonstrations",
    "automatedSuites",
})
EXPECTED_RELEASE_KEYS = frozenset({
    "appVersion",
    "versionCode",
    "commitSha",
    "generatedAtUtc",
    "mediaFixtureVersion",
    "mediaFixtureManifestSha256",
})
EXPECTED_ENV_KEYS = frozenset({
    "environmentId",
    "deviceModel",
    "osVersion",
    "playerBackend",
    "displayChain",
    "audioReceiverChain",
    "status",
    "disabledIntegrations",
    "checks",
    "limitations",
})
REQUIRED_ENV_TEXT_KEYS = (
    "deviceModel",
    "osVersion",
    "playerBackend",
    "displayChain",
    "audioReceiverChain",
)
EXPECTED_CHECK_KEYS = frozenset({
    "findingIds",
    "scenario",
    "evidenceLevel",
    "passed",
    "notes",
    "metrics",
})
REQUIRED_CHECK_KEYS = frozenset({"findingIds", "scenario", "evidenceLevel", "passed", "notes"})
EXPECTED_DEMO_KEYS = frozenset({
    "demonstrationId",
    "passed",
    "evidenceLevel",
    "recordedBy",
    "recordedAtUtc",
    "artifacts",
    "notes",
})
REQUIRED_DEMO_KEYS = frozenset({"demonstrationId", "passed", "evidenceLevel", "recordedBy"})
EXPECTED_SUITES_KEYS = frozenset({
    "androidWorkflowRunUrl",
    "appleWorkflowRunUrl",
    "additionalWorkflowRunUrls",
    "modules",
})
EXPECTED_MODULE_KEYS = frozenset({"passed", "failed", "skipped", "evidenceLevel", "notes"})
REQUIRED_MODULE_KEYS = frozenset({"passed", "failed", "skipped", "evidenceLevel"})
METRIC_INT_NONNEG_KEYS = frozenset({"sampleCount", "idleActiveLeases", "idleDecoderSlots", "idleTasksCount", "queryCount"})
METRIC_NUM_NONNEG_KEYS = frozenset({
    "commandToFirstFrameMsP50",
    "commandToFirstFrameMsP95",
    "firstAudibleSampleMsP50",
    "firstAudibleSampleMsP95",
    "stallsPerHour",
    "releaseToNextOpenMsP50",
    "releaseToNextOpenMsP95",
    "rssMemoryMb",
    "refreshDurationMs",
})
METRIC_ALLOWED_KEYS = METRIC_INT_NONNEG_KEYS | METRIC_NUM_NONNEG_KEYS | {"regime", "avSyncErrorMs"}

SEMVER_RE = re.compile(r"\d+\.\d+\.\d+")
SHA_RE = re.compile(r"[0-9a-fA-F]{7,40}")
SHA256_RE = re.compile(r"[0-9a-f]{64}")
FINDING_ID_RE = re.compile(r"(?:[SPTDU]\d{2}|G0[1-4]|PERF-\d{2})")
ISO8601_RE = re.compile(r"\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})")
URI_SCHEME_RE = re.compile(r"[a-zA-Z][a-zA-Z0-9+.-]*:")
DRIVE_PREFIX_RE = re.compile(r"[a-zA-Z]:")
CONTROL_CHAR_RE = re.compile(r"[\x00-\x1f\x7f]")


def default_schema_path() -> pathlib.Path:
    return pathlib.Path(__file__).resolve().parents[2] / "docs" / "verification" / "release-verification-schema.json"


def _is_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _is_finite_number(value: Any) -> bool:
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(float(value))


def _is_nonempty_str(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip())


def _is_valid_iso8601_datetime(value: Any) -> bool:
    if not isinstance(value, str) or not ISO8601_RE.fullmatch(value):
        return False
    try:
        parsed = datetime.fromisoformat(value[:-1] + "+00:00" if value.endswith("Z") else value)
    except ValueError:
        return False
    return parsed.tzinfo is not None


def _is_valid_http_uri(value: Any) -> bool:
    return isinstance(value, str) and (value.startswith("https://") or value.startswith("http://")) and len(value) > 8 and not CONTROL_CHAR_RE.search(value) and not any(ch.isspace() for ch in value)


def _reject_non_finite_constant(token: str) -> Any:
    raise ValueError(f"Non-finite JSON constant is not allowed: {token!r}")


def load_scorecard_json(path: pathlib.Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"), parse_constant=_reject_non_finite_constant)


def _check_object_keys(
    obj: Any,
    label: str,
    required: frozenset[str],
    allowed: frozenset[str],
    errors: list[str],
) -> bool:
    if not isinstance(obj, dict):
        errors.append(f"{label} must be an object")
        return False
    keys = set(obj.keys())
    extra = sorted(keys - allowed)
    missing = sorted(required - keys)
    if extra:
        errors.append(f"{label} has unexpected properties: {extra}")
    if missing:
        errors.append(f"{label} missing required properties: {missing}")
    return True


def _validate_artifact_path(entry: Any, label: str, repo_root: pathlib.Path | None, errors: list[str]) -> None:
    if not _is_nonempty_str(entry):
        errors.append(f"{label} must be a non-empty string")
        return
    if CONTROL_CHAR_RE.search(entry):
        errors.append(f"{label} contains control characters: {entry!r}")
        return
    if "\\" in entry:
        errors.append(f"{label} must use forward slashes (repo-relative path): {entry!r}")
        return
    if URI_SCHEME_RE.match(entry) or entry.startswith("/") or DRIVE_PREFIX_RE.match(entry):
        errors.append(f"{label} must be a repo-relative path (not absolute or URI): {entry!r}")
        return
    parts = entry.split("/")
    if any(p in ("", ".", "..") for p in parts):
        errors.append(f"{label} must be normalized without '.', '..', or empty segments: {entry!r}")
        return
    if repo_root is not None:
        base = repo_root.resolve()
        candidate = base
        for part in parts:
            candidate = candidate / part
            if candidate.is_symlink():
                errors.append(f"{label} traverses symlink: {entry!r}")
                return
        resolved = candidate.resolve(strict=False)
        if not resolved.is_relative_to(base):
            errors.append(f"{label} escapes repository root: {entry!r}")


def _validate_metrics(metrics: Any, label: str, errors: list[str]) -> None:
    if not _check_object_keys(metrics, label, frozenset(), METRIC_ALLOWED_KEYS, errors):
        return
    if "regime" in metrics and metrics["regime"] not in VALID_METRIC_REGIMES:
        errors.append(f"{label}.regime invalid: {metrics['regime']!r}")
    if "avSyncErrorMs" in metrics and not _is_finite_number(metrics["avSyncErrorMs"]):
        errors.append(f"{label}.avSyncErrorMs must be a finite number")
    for key in METRIC_INT_NONNEG_KEYS:
        if key in metrics and (not _is_int(metrics[key]) or metrics[key] < 0):
            errors.append(f"{label}.{key} must be an integer >= 0")
    for key in METRIC_NUM_NONNEG_KEYS:
        if key in metrics and (not _is_finite_number(metrics[key]) or metrics[key] < 0):
            errors.append(f"{label}.{key} must be a finite number >= 0")


def _validate_disabled_integrations(items: Any, label: str, errors: list[str]) -> None:
    if not isinstance(items, list):
        errors.append(f"{label} must be an array")
        return
    for idx, item in enumerate(items):
        item_label = f"{label}[{idx}]"
        if isinstance(item, str):
            if not item.strip():
                errors.append(f"{item_label} must be non-empty")
        elif _check_object_keys(item, item_label, frozenset({"integration", "reason"}), frozenset({"integration", "reason"}), errors):
            for key in ("integration", "reason"):
                if key in item and not _is_nonempty_str(item[key]):
                    errors.append(f"{item_label}.{key} must be a non-empty string")


def _validate_unique_id_section(
    entries: Any,
    section_name: str,
    id_field: str,
    required_ids: tuple[str, ...],
    validate_item: Any,
    errors: list[str],
) -> None:
    if not isinstance(entries, list):
        errors.append(f"{section_name} must be an array")
        return
    if len(entries) != len(required_ids):
        errors.append(f"{section_name} must contain exactly {len(required_ids)} entries, got {len(entries)}")
    counts: dict[str, int] = {}
    for idx, entry in enumerate(entries):
        label = f"{section_name}[{idx}]"
        if not isinstance(entry, dict):
            errors.append(f"{label} must be an object")
            continue
        eid = entry.get(id_field)
        if not isinstance(eid, str) or eid not in required_ids:
            errors.append(f"{label}.{id_field} invalid: {eid!r}")
        else:
            counts[eid] = counts.get(eid, 0) + 1
        validate_item(entry, label, eid)
    duplicates = sorted(k for k, v in counts.items() if v > 1)
    if duplicates:
        errors.append(f"Duplicate {id_field} entries: {duplicates}")
    missing = [k for k in required_ids if k not in counts]
    if missing:
        errors.append(f"Missing required {id_field} entries: {missing}")


def _validate_semantic(
    scorecard: Any,
    require_all_passed: bool = False,
    repo_root: pathlib.Path | None = None,
) -> list[str]:
    errors: list[str] = []
    if not _check_object_keys(scorecard, "Scorecard root", EXPECTED_TOP_KEYS, EXPECTED_TOP_KEYS, errors):
        return errors

    if scorecard.get("schemaVersion") != "1.0.0":
        errors.append(f"schemaVersion must be '1.0.0', got {scorecard.get('schemaVersion')!r}")

    release = scorecard.get("release")
    if _check_object_keys(release, "release", EXPECTED_RELEASE_KEYS, EXPECTED_RELEASE_KEYS, errors):
        regex_checks = (
            ("appVersion", SEMVER_RE, "X.Y.Z"),
            ("commitSha", SHA_RE, "7-40 char hex string"),
            ("mediaFixtureManifestSha256", SHA256_RE, "64-char lowercase hex SHA-256"),
        )
        for field, pat, desc in regex_checks:
            val = release.get(field)
            if not isinstance(val, str) or not pat.fullmatch(val):
                errors.append(f"release.{field} must be a {desc}")
        if not _is_int(release.get("versionCode")) or release["versionCode"] < 1:
            errors.append("release.versionCode must be an integer >= 1")
        if not _is_valid_iso8601_datetime(release.get("generatedAtUtc")):
            errors.append("release.generatedAtUtc must be a valid ISO-8601 timestamp with timezone")
        if not _is_nonempty_str(release.get("mediaFixtureVersion")):
            errors.append("release.mediaFixtureVersion must be a non-empty string")

    def validate_env(env: dict[str, Any], label: str, eid: Any) -> None:
        _check_object_keys(env, label, EXPECTED_ENV_KEYS, EXPECTED_ENV_KEYS, errors)
        for key in REQUIRED_ENV_TEXT_KEYS:
            if key in env and not _is_nonempty_str(env[key]):
                errors.append(f"{label}.{key} must be a non-empty string")
        status = env.get("status")
        if status not in VALID_EVIDENCE_LEVELS:
            errors.append(f"{label}.status invalid: {status!r}")
        limitations = env.get("limitations")
        if not isinstance(limitations, str):
            errors.append(f"{label}.limitations must be a string")
        elif status == "unavailable_env" and not limitations.strip():
            errors.append(f"{label} ({eid}) has status=unavailable_env with blank limitations")
        if require_all_passed and status not in RELEASE_GATE_PASS_LEVELS:
            errors.append(
                f"{label} ({eid}) status={status!r} does not satisfy --require-all-passed "
                f"(must be one of {sorted(RELEASE_GATE_PASS_LEVELS)})"
            )
        if "disabledIntegrations" in env:
            _validate_disabled_integrations(env["disabledIntegrations"], f"{label}.disabledIntegrations", errors)
        checks = env.get("checks")
        if not isinstance(checks, list) or not checks:
            errors.append(f"{label} ({eid}) must have at least one check")
            return
        for cidx, chk in enumerate(checks):
            clabel = f"{label}.checks[{cidx}]"
            if not _check_object_keys(chk, clabel, REQUIRED_CHECK_KEYS, EXPECTED_CHECK_KEYS, errors):
                continue
            fids = chk.get("findingIds")
            if not isinstance(fids, list) or not fids:
                errors.append(f"{clabel}.findingIds must be a non-empty unique list")
            elif not all(isinstance(fid, str) and FINDING_ID_RE.fullmatch(fid) for fid in fids):
                errors.append(f"{clabel}.findingIds contains invalid entry: {fids!r}")
            elif len(set(fids)) != len(fids):
                errors.append(f"{clabel}.findingIds contains duplicate entries: {fids!r}")
            if not _is_nonempty_str(chk.get("scenario")):
                errors.append(f"{clabel}.scenario must be a non-empty string")
            lvl = chk.get("evidenceLevel")
            passed = chk.get("passed")
            notes = chk.get("notes")
            if lvl not in VALID_EVIDENCE_LEVELS:
                errors.append(f"{clabel}.evidenceLevel invalid: {lvl!r}")
            if not isinstance(notes, str):
                errors.append(f"{clabel}.notes must be a string")
            elif lvl == "unavailable_env" and not notes.strip():
                errors.append(f"{clabel} has evidenceLevel=unavailable_env with blank notes")
            if not isinstance(passed, bool):
                errors.append(f"{clabel}.passed must be boolean")
            else:
                if status == "unavailable_env" and (lvl != "unavailable_env" or passed):
                    errors.append(f"{clabel} contradicts parent status=unavailable_env (level={lvl!r}, passed={passed})")
                if lvl == "unavailable_env" and passed:
                    errors.append(f"{clabel} cannot be passed=true when evidenceLevel=unavailable_env")
                if require_all_passed and (not passed or lvl not in RELEASE_GATE_PASS_LEVELS):
                    errors.append(
                        f"{clabel} did not meet release gate (passed={passed}, level={lvl!r})"
                    )
            if "metrics" in chk:
                _validate_metrics(chk["metrics"], f"{clabel}.metrics", errors)

    def validate_demo(demo: dict[str, Any], label: str, did: Any) -> None:
        _check_object_keys(demo, label, REQUIRED_DEMO_KEYS, EXPECTED_DEMO_KEYS, errors)
        if "recordedBy" in demo and not _is_nonempty_str(demo["recordedBy"]):
            errors.append(f"{label}.recordedBy must be a non-empty string")
        if "recordedAtUtc" in demo and not _is_valid_iso8601_datetime(demo["recordedAtUtc"]):
            errors.append(f"{label}.recordedAtUtc must be a valid ISO-8601 timestamp with timezone")
        if "artifacts" in demo:
            artifacts = demo["artifacts"]
            if not isinstance(artifacts, list):
                errors.append(f"{label}.artifacts must be an array")
            else:
                for aidx, artifact in enumerate(artifacts):
                    _validate_artifact_path(artifact, f"{label}.artifacts[{aidx}]", repo_root, errors)
        notes = demo.get("notes")
        if "notes" in demo and not isinstance(notes, str):
            errors.append(f"{label}.notes must be a string")
        lvl = demo.get("evidenceLevel")
        passed = demo.get("passed")
        if lvl not in VALID_EVIDENCE_LEVELS:
            errors.append(f"{label}.evidenceLevel invalid: {lvl!r}")
        if lvl == "unavailable_env" and not _is_nonempty_str(notes):
            errors.append(f"{label} ({did}) has evidenceLevel=unavailable_env with blank notes")
        if not isinstance(passed, bool):
            errors.append(f"{label}.passed must be boolean")
        elif lvl == "unavailable_env" and passed:
            errors.append(f"{label} ({did}) cannot be passed=true when evidenceLevel=unavailable_env")
        elif require_all_passed and (not passed or lvl not in RELEASE_GATE_PASS_LEVELS):
            errors.append(
                f"{label} ({did}) did not meet release gate (passed={passed}, level={lvl!r})"
            )

    _validate_unique_id_section(scorecard.get("environments"), "environments", "environmentId", REQUIRED_ENVIRONMENT_IDS, validate_env, errors)
    _validate_unique_id_section(scorecard.get("releaseDemonstrations"), "releaseDemonstrations", "demonstrationId", REQUIRED_DEMONSTRATION_IDS, validate_demo, errors)

    suites = scorecard.get("automatedSuites")
    if _check_object_keys(suites, "automatedSuites", frozenset({"modules"}), EXPECTED_SUITES_KEYS, errors):
        for url_key in ("androidWorkflowRunUrl", "appleWorkflowRunUrl"):
            if url_key in suites and not _is_valid_http_uri(suites[url_key]):
                errors.append(f"automatedSuites.{url_key} must be a valid http(s) URI")
        if "additionalWorkflowRunUrls" in suites:
            extra_urls = suites["additionalWorkflowRunUrls"]
            if not isinstance(extra_urls, list) or not all(_is_valid_http_uri(u) for u in extra_urls):
                errors.append("automatedSuites.additionalWorkflowRunUrls must be an array of valid http(s) URIs")
        modules = suites.get("modules")
        if not isinstance(modules, dict) or not modules:
            errors.append("automatedSuites.modules must be a non-empty object")
        else:
            for mod_name, mod_res in modules.items():
                mlabel = f"automatedSuites.modules[{mod_name!r}]"
                if not _check_object_keys(mod_res, mlabel, REQUIRED_MODULE_KEYS, EXPECTED_MODULE_KEYS, errors):
                    continue
                for field_name in ("passed", "failed", "skipped"):
                    val = mod_res.get(field_name)
                    if not _is_int(val) or val < 0:
                        errors.append(f"{mlabel}.{field_name} must be integer >= 0")
                lvl = mod_res.get("evidenceLevel")
                if lvl not in VALID_EVIDENCE_LEVELS:
                    errors.append(f"{mlabel}.evidenceLevel invalid: {lvl!r}")
                if "notes" in mod_res and not isinstance(mod_res["notes"], str):
                    errors.append(f"{mlabel}.notes must be a string")
                if require_all_passed:
                    if lvl not in MODULE_PASS_LEVELS:
                        errors.append(f"{mlabel}.evidenceLevel={lvl!r} blocked by --require-all-passed")
                    if _is_int(mod_res.get("failed")) and mod_res["failed"] > 0:
                        errors.append(f"{mlabel} has {mod_res['failed']} failed test(s)")
                    if not _is_int(mod_res.get("passed")) or mod_res["passed"] <= 0:
                        errors.append(f"{mlabel} must execute and pass > 0 tests under --require-all-passed")
            if require_all_passed:
                missing_mods = [m for m in REQUIRED_AUTOMATED_MODULES if m not in modules]
                if missing_mods:
                    errors.append(f"automatedSuites.modules missing required modules under --require-all-passed: {missing_mods}")

    return errors


def validate_scorecard(
    scorecard: Any,
    schema_path: pathlib.Path | None = None,
    require_all_passed: bool = False,
    allow_missing_jsonschema: bool = False,
    repo_root: pathlib.Path | None = None,
) -> list[str]:
    schema_file = schema_path or default_schema_path()
    try:
        schema = json.loads(schema_file.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        return [f"Failed to read schema {schema_file}: {exc}"]

    errors: list[str] = []
    try:
        import jsonschema  # type: ignore
    except ImportError:
        if not allow_missing_jsonschema:
            return [
                "Required package 'jsonschema' is not installed. "
                "Install jsonschema (e.g. `uv run --with jsonschema ...`) or pass --allow-missing-jsonschema."
            ]
    else:
        validator = jsonschema.Draft202012Validator(schema, format_checker=jsonschema.FormatChecker())
        for err in validator.iter_errors(scorecard):
            errors.append(f"schema: {err.message}")

    resolved_root = repo_root if repo_root is not None else schema_file.resolve().parents[2]
    errors.extend(_validate_semantic(scorecard, require_all_passed=require_all_passed, repo_root=resolved_root))
    return errors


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
                for mod in REQUIRED_AUTOMATED_MODULES
            }
        },
    }


def run_self_test(
    schema_path: pathlib.Path | None = None,
    allow_missing_jsonschema: bool = False,
) -> int:
    schema_file = schema_path or default_schema_path()
    valid = _build_valid_sample_scorecard()

    def check(label: str, doc: Any, *, require_all: bool, expect_valid: bool) -> bool:
        errs = validate_scorecard(
            doc,
            schema_path=schema_file,
            require_all_passed=require_all,
            allow_missing_jsonschema=allow_missing_jsonschema,
        )
        ok = (not errs) if expect_valid else bool(errs)
        if not ok:
            print(f"FAIL [{label}]: expected valid={expect_valid}, got errors={errs}")
        return ok

    checks: list[tuple[str, Any, bool, bool]] = [
        ("valid_all_passed", valid, True, True),
    ]

    for env_count, demo_count in ((1, 1), (0, 0), (6, 5), (7, 4)):
        bad = copy.deepcopy(valid)
        bad["environments"] = bad["environments"][:env_count]
        bad["releaseDemonstrations"] = bad["releaseDemonstrations"][:demo_count]
        checks.append((f"incomplete_{env_count}_{demo_count}", bad, False, False))

    dup = copy.deepcopy(valid)
    dup["environments"] = [copy.deepcopy(valid["environments"][0]) for _ in range(7)]
    dup["releaseDemonstrations"] = [copy.deepcopy(valid["releaseDemonstrations"][0]) for _ in range(5)]
    checks.append(("duplicate_ids", dup, False, False))

    unavail = copy.deepcopy(valid)
    unavail["environments"][0]["status"] = "unavailable_env"
    unavail["environments"][0]["limitations"] = "Physical TV hardware unavailable in CI"
    unavail["environments"][0]["checks"][0]["evidenceLevel"] = "unavailable_env"
    unavail["environments"][0]["checks"][0]["passed"] = False
    unavail["environments"][0]["checks"][0]["notes"] = "Not attached"
    checks.append(("honest_unavail_base", unavail, False, True))
    checks.append(("honest_unavail_gate", unavail, True, False))

    def mutate(src: dict[str, Any], fn: Any) -> dict[str, Any]:
        d = copy.deepcopy(src)
        fn(d)
        return d

    checks.extend([
        ("unavail_check_passed_true", mutate(unavail, lambda d: d["environments"][0]["checks"][0].__setitem__("passed", True)), False, False),
        ("unavail_blank_limitations", mutate(unavail, lambda d: d["environments"][0].__setitem__("limitations", "   ")), False, False),
        ("unavail_blank_check_notes", mutate(unavail, lambda d: d["environments"][0]["checks"][0].__setitem__("notes", "  ")), False, False),
        ("unavail_contradicts_phys_check", mutate(unavail, lambda d: (d["environments"][0]["checks"][0].__setitem__("evidenceLevel", "physical_playback"), d["environments"][0]["checks"][0].__setitem__("passed", True))), False, False),
        ("demo_unavail_passed_true", mutate(valid, lambda d: d["releaseDemonstrations"][0].update({"evidenceLevel": "unavailable_env", "passed": True, "notes": "x"})), False, False),
        ("demo_unavail_blank_notes", mutate(valid, lambda d: d["releaseDemonstrations"][0].update({"evidenceLevel": "unavailable_env", "passed": False, "notes": " "})), False, False),
        ("demo_failed_gate", mutate(valid, lambda d: d["releaseDemonstrations"][0].__setitem__("passed", False)), True, False),
        ("build_only_env_gate", mutate(valid, lambda d: (d["environments"][0].__setitem__("status", "build"), d["environments"][0]["checks"][0].__setitem__("evidenceLevel", "build"))), True, False),
        ("simulated_demo_gate", mutate(valid, lambda d: d["releaseDemonstrations"][0].__setitem__("evidenceLevel", "simulated")), True, False),
        ("failed_module_gate", mutate(valid, lambda d: d["automatedSuites"]["modules"]["core-vm"].__setitem__("failed", 1)), True, False),
        ("unavail_module_gate", mutate(valid, lambda d: d["automatedSuites"]["modules"]["core-vm"].update({"evidenceLevel": "unavailable_env", "passed": 0, "skipped": 99})), True, False),
        ("zero_passed_module_gate", mutate(valid, lambda d: d["automatedSuites"]["modules"]["core-vm"].update({"passed": 0, "skipped": 10})), True, False),
        ("missing_required_module_gate", mutate(valid, lambda d: d["automatedSuites"]["modules"].pop("apple-tvos")), True, False),
        ("artifact_traversal", mutate(valid, lambda d: d["releaseDemonstrations"][0].__setitem__("artifacts", ["../secret.txt"])), False, False),
        ("artifact_file_uri", mutate(valid, lambda d: d["releaseDemonstrations"][0].__setitem__("artifacts", ["file:///C:/secret.txt"])), False, False),
        ("artifact_drive_path", mutate(valid, lambda d: d["releaseDemonstrations"][0].__setitem__("artifacts", ["C:/temp/a.log"])), False, False),
        ("trailing_newline_semver", mutate(valid, lambda d: d["release"].__setitem__("appVersion", "3.11.0\n")), False, False),
        ("invalid_calendar_date", mutate(valid, lambda d: d["release"].__setitem__("generatedAtUtc", "2026-99-99T99:99:99Z")), False, False),
        ("missing_fixture_version", mutate(valid, lambda d: d["release"].pop("mediaFixtureVersion")), False, False),
        ("missing_device_model", mutate(valid, lambda d: d["environments"][0].pop("deviceModel")), False, False),
        ("extra_top_key", mutate(valid, lambda d: d.__setitem__("unexpected", True)), False, False),
        ("unhashable_finding_id", mutate(valid, lambda d: d["environments"][0]["checks"][0].__setitem__("findingIds", [{"a": 1}])), False, False),
        ("nan_metric", mutate(valid, lambda d: d["environments"][0]["checks"][0].__setitem__("metrics", {"stallsPerHour": float("nan")})), False, False),
    ])

    for label, doc, req_all, expect_valid in checks:
        if not check(label, doc, require_all=req_all, expect_valid=expect_valid):
            return 1

    print(f"Release verification scorecard schema self-test passed ({len(checks)} checks verified).")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scorecard", type=pathlib.Path, help="Path to a release scorecard JSON file")
    parser.add_argument("--schema", type=pathlib.Path, default=default_schema_path(), help="Path to JSON Schema")
    parser.add_argument(
        "--require-all-passed",
        action="store_true",
        help="Fail if any env, check, demo, or required automated module fails, is skipped-only, or lacks required evidence",
    )
    parser.add_argument(
        "--allow-missing-jsonschema",
        action="store_true",
        help="Explicit opt-out allowing semantic-only validation when jsonschema is unavailable locally",
    )
    parser.add_argument("--self-test", action="store_true", help="Run built-in positive and negative validation tests")
    args = parser.parse_args()

    if args.self_test:
        return run_self_test(schema_path=args.schema, allow_missing_jsonschema=args.allow_missing_jsonschema)

    if not args.scorecard:
        parser.error("Provide --scorecard <path> or --self-test")

    try:
        data = load_scorecard_json(args.scorecard)
    except (OSError, UnicodeDecodeError, json.JSONDecodeError, ValueError) as exc:
        print(f"ERROR: Failed to parse scorecard {args.scorecard}: {exc}")
        return 1

    errors = validate_scorecard(
        data,
        schema_path=args.schema,
        require_all_passed=args.require_all_passed,
        allow_missing_jsonschema=args.allow_missing_jsonschema,
    )
    if errors:
        for err in errors:
            print(f"ERROR: {err}")
        return 1
    print(f"Scorecard {args.scorecard} is valid.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
