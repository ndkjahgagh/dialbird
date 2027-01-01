"""Validate Dialbird G04 release verification scorecards against the Draft 2020-12 schema."""
from __future__ import annotations

import argparse
from datetime import datetime
import json
import math
import pathlib
import re
import sys
from typing import Any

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

RELEASE_GATE_PASS_LEVELS = frozenset({"physical_playback", "failure_recovery"})
MODULE_PASS_LEVELS = frozenset({"simulated", "physical_playback", "failure_recovery"})
REQUIRED_ENV_TEXT_KEYS = (
    "deviceModel",
    "osVersion",
    "playerBackend",
    "displayChain",
    "audioReceiverChain",
)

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
    return (
        isinstance(value, str)
        and (value.startswith("https://") or value.startswith("http://"))
        and len(value) > 8
        and not CONTROL_CHAR_RE.search(value)
        and not any(ch.isspace() for ch in value)
    )


def _reject_non_finite_constant(token: str) -> Any:
    raise ValueError(f"Non-finite JSON constant is not allowed: {token!r}")


def load_scorecard_json(path: pathlib.Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"), parse_constant=_reject_non_finite_constant)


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


def _validate_semantic(
    scorecard: Any,
    require_all_passed: bool = False,
    repo_root: pathlib.Path | None = None,
) -> list[str]:
    """Enforce semantic invariants beyond JSON Schema (symlinks, calendar dates, URIs, NaN/Inf, blank text, gates)."""
    errors: list[str] = []
    if not isinstance(scorecard, dict):
        return errors

    release = scorecard.get("release")
    if isinstance(release, dict):
        # Python regex `$` in jsonschema matches before a trailing newline; enforce exact fullmatch.
        for field, pat, desc in (
            ("appVersion", SEMVER_RE, "X.Y.Z"),
            ("commitSha", SHA_RE, "7-40 char hex string"),
            ("mediaFixtureManifestSha256", SHA256_RE, "64-char lowercase hex SHA-256"),
        ):
            val = release.get(field)
            if isinstance(val, str) and not pat.fullmatch(val):
                errors.append(f"release.{field} must be a {desc}")
        if "generatedAtUtc" in release and not _is_valid_iso8601_datetime(release["generatedAtUtc"]):
            errors.append("release.generatedAtUtc must be a valid ISO-8601 timestamp with timezone")
        if "mediaFixtureVersion" in release and not _is_nonempty_str(release["mediaFixtureVersion"]):
            errors.append("release.mediaFixtureVersion must be a non-empty string")

    environments = scorecard.get("environments")
    if isinstance(environments, list):
        for idx, env in enumerate(environments):
            if not isinstance(env, dict):
                continue
            label = f"environments[{idx}]"
            eid = env.get("environmentId")
            for key in REQUIRED_ENV_TEXT_KEYS:
                if key in env and not _is_nonempty_str(env[key]):
                    errors.append(f"{label}.{key} must be a non-empty string")
            status = env.get("status")
            limitations = env.get("limitations")
            if status == "unavailable_env" and (not isinstance(limitations, str) or not limitations.strip()):
                errors.append(f"{label} ({eid}) has status=unavailable_env with blank limitations")
            if require_all_passed and status not in RELEASE_GATE_PASS_LEVELS:
                errors.append(
                    f"{label} ({eid}) status={status!r} does not satisfy --require-all-passed "
                    f"(must be one of {sorted(RELEASE_GATE_PASS_LEVELS)})"
                )
            disabled = env.get("disabledIntegrations")
            if isinstance(disabled, list):
                for didx, item in enumerate(disabled):
                    item_label = f"{label}.disabledIntegrations[{didx}]"
                    if isinstance(item, str) and not item.strip():
                        errors.append(f"{item_label} must be non-empty")
                    elif isinstance(item, dict):
                        for key in ("integration", "reason"):
                            if key in item and not _is_nonempty_str(item[key]):
                                errors.append(f"{item_label}.{key} must be a non-empty string")
            checks = env.get("checks")
            if not isinstance(checks, list):
                continue
            for cidx, chk in enumerate(checks):
                if not isinstance(chk, dict):
                    continue
                clabel = f"{label}.checks[{cidx}]"
                fids = chk.get("findingIds")
                if isinstance(fids, list):
                    if not all(isinstance(fid, str) and FINDING_ID_RE.fullmatch(fid) for fid in fids):
                        errors.append(f"{clabel}.findingIds contains invalid entry: {fids!r}")
                    elif len(set(fids)) != len(fids):
                        errors.append(f"{clabel}.findingIds contains duplicate entries: {fids!r}")
                if "scenario" in chk and not _is_nonempty_str(chk["scenario"]):
                    errors.append(f"{clabel}.scenario must be a non-empty string")
                lvl = chk.get("evidenceLevel")
                passed = chk.get("passed")
                notes = chk.get("notes")
                if lvl == "unavailable_env" and (not isinstance(notes, str) or not notes.strip()):
                    errors.append(f"{clabel} has evidenceLevel=unavailable_env with blank notes")
                if isinstance(passed, bool):
                    if status == "unavailable_env" and (lvl != "unavailable_env" or passed):
                        errors.append(f"{clabel} contradicts parent status=unavailable_env (level={lvl!r}, passed={passed})")
                    if lvl == "unavailable_env" and passed:
                        errors.append(f"{clabel} cannot be passed=true when evidenceLevel=unavailable_env")
                    if require_all_passed and (not passed or lvl not in RELEASE_GATE_PASS_LEVELS):
                        errors.append(f"{clabel} did not meet release gate (passed={passed}, level={lvl!r})")
                metrics = chk.get("metrics")
                if isinstance(metrics, dict):
                    for mkey, mval in metrics.items():
                        if isinstance(mval, float) and not math.isfinite(mval):
                            errors.append(f"{clabel}.metrics.{mkey} must be a finite number")

    demos = scorecard.get("releaseDemonstrations")
    if isinstance(demos, list):
        for idx, demo in enumerate(demos):
            if not isinstance(demo, dict):
                continue
            label = f"releaseDemonstrations[{idx}]"
            did = demo.get("demonstrationId")
            if "recordedBy" in demo and not _is_nonempty_str(demo["recordedBy"]):
                errors.append(f"{label}.recordedBy must be a non-empty string")
            if "recordedAtUtc" in demo and not _is_valid_iso8601_datetime(demo["recordedAtUtc"]):
                errors.append(f"{label}.recordedAtUtc must be a valid ISO-8601 timestamp with timezone")
            artifacts = demo.get("artifacts")
            if isinstance(artifacts, list):
                for aidx, artifact in enumerate(artifacts):
                    _validate_artifact_path(artifact, f"{label}.artifacts[{aidx}]", repo_root, errors)
            lvl = demo.get("evidenceLevel")
            passed = demo.get("passed")
            if lvl == "unavailable_env" and not _is_nonempty_str(demo.get("notes")):
                errors.append(f"{label} ({did}) has evidenceLevel=unavailable_env with blank notes")
            if isinstance(passed, bool):
                if lvl == "unavailable_env" and passed:
                    errors.append(f"{label} ({did}) cannot be passed=true when evidenceLevel=unavailable_env")
                elif require_all_passed and (not passed or lvl not in RELEASE_GATE_PASS_LEVELS):
                    errors.append(f"{label} ({did}) did not meet release gate (passed={passed}, level={lvl!r})")

    suites = scorecard.get("automatedSuites")
    if isinstance(suites, dict):
        for url_key in ("androidWorkflowRunUrl", "appleWorkflowRunUrl"):
            if url_key in suites and not _is_valid_http_uri(suites[url_key]):
                errors.append(f"automatedSuites.{url_key} must be a valid http(s) URI")
        if "additionalWorkflowRunUrls" in suites:
            extra_urls = suites["additionalWorkflowRunUrls"]
            if not isinstance(extra_urls, list) or not all(_is_valid_http_uri(u) for u in extra_urls):
                errors.append("automatedSuites.additionalWorkflowRunUrls must be an array of valid http(s) URIs")
        modules = suites.get("modules")
        if require_all_passed and isinstance(modules, dict):
            for mod_name, mod_res in modules.items():
                if not isinstance(mod_res, dict):
                    continue
                mlabel = f"automatedSuites.modules[{mod_name!r}]"
                lvl = mod_res.get("evidenceLevel")
                if lvl not in MODULE_PASS_LEVELS:
                    errors.append(f"{mlabel}.evidenceLevel={lvl!r} blocked by --require-all-passed")
                if _is_int(mod_res.get("failed")) and mod_res["failed"] > 0:
                    errors.append(f"{mlabel} has {mod_res['failed']} failed test(s)")
                if not _is_int(mod_res.get("passed")) or mod_res["passed"] <= 0:
                    errors.append(f"{mlabel} must execute and pass > 0 tests under --require-all-passed")
            missing_mods = [m for m in REQUIRED_AUTOMATED_MODULES if m not in modules]
            if missing_mods:
                errors.append(f"automatedSuites.modules missing required modules under --require-all-passed: {missing_mods}")

    return errors


def _load_schema_and_validator_cls(schema_path: pathlib.Path | None = None) -> tuple[pathlib.Path, Any, Any, str | None]:
    schema_file = schema_path or default_schema_path()
    try:
        schema = json.loads(schema_file.read_text(encoding="utf-8"))
    except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
        return schema_file, None, None, f"Failed to read schema {schema_file}: {exc}"
    try:
        import jsonschema  # type: ignore
    except ImportError:
        return (
            schema_file,
            None,
            None,
            "Required package 'jsonschema' is not installed. "
            "Install jsonschema (e.g. `uv run --with jsonschema ...`).",
        )
    return schema_file, schema, jsonschema, None


def validate_schema_file(schema_path: pathlib.Path | None = None) -> list[str]:
    """Verify the Draft 2020-12 JSON Schema document itself is well-formed and valid."""
    schema_file, schema, jsonschema, load_err = _load_schema_and_validator_cls(schema_path)
    if load_err is not None:
        return [load_err]
    try:
        jsonschema.Draft202012Validator.check_schema(schema)
    except jsonschema.exceptions.SchemaError as exc:
        return [f"Invalid JSON schema {schema_file}: {exc.message}"]
    return []


def validate_scorecard(
    scorecard: Any,
    schema_path: pathlib.Path | None = None,
    require_all_passed: bool = False,
    repo_root: pathlib.Path | None = None,
) -> list[str]:
    schema_file, schema, jsonschema, load_err = _load_schema_and_validator_cls(schema_path)
    if load_err is not None:
        return [load_err]

    validator = jsonschema.Draft202012Validator(schema, format_checker=jsonschema.FormatChecker())
    errors = [f"schema: {err.message}" for err in validator.iter_errors(scorecard)]
    resolved_root = repo_root if repo_root is not None else schema_file.resolve().parents[2]
    errors.extend(_validate_semantic(scorecard, require_all_passed=require_all_passed, repo_root=resolved_root))
    return errors


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--scorecard", type=pathlib.Path, required=True, help="Path to a release scorecard JSON file")
    parser.add_argument("--schema", type=pathlib.Path, default=default_schema_path(), help="Path to JSON Schema")
    parser.add_argument(
        "--require-all-passed",
        action="store_true",
        help="Fail if any env, check, demo, or required automated module fails, is skipped-only, or lacks required evidence",
    )
    args = parser.parse_args(argv)

    try:
        data = load_scorecard_json(args.scorecard)
    except (OSError, UnicodeDecodeError, json.JSONDecodeError, ValueError) as exc:
        print(f"ERROR: Failed to parse scorecard {args.scorecard}: {exc}")
        return 1

    errors = validate_scorecard(
        data,
        schema_path=args.schema,
        require_all_passed=args.require_all_passed,
    )
    if errors:
        for err in errors:
            print(f"ERROR: {err}")
        return 1
    print(f"Scorecard {args.scorecard} is valid.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
