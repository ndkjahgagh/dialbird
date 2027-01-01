"""Shared CI guardrails for GitHub Actions."""
import argparse
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile
from urllib.parse import parse_qs, urlparse

from release_common import read_gradle_properties
from release_media import (
    ANDROID_EXTRA_LICENSE_FILES as _RELEASE_ANDROID_EXTRA_LICENSES,
    LICENSE_FILES as _RELEASE_LICENSE_FILES,
    RELEASE_LOCALES as EXPECTED_LOCALE_DIRS,
    find_forbidden_markers,
    verify_archive,
)
import verify_release_scorecard


CRED_PATTERNS = [
    (
        "xtream_query",
        re.compile(
            r'(?:https?://[^"\'\s]+/)?(?:get|player_api)\.php\?[^"\'\s]*'
            r'(?:username=[^&"\'\s$<>{}\\]+&[^"\'\s]*password=[^&"\'\s$<>{}\\]+|'
            r'password=[^&"\'\s$<>{}\\]+&[^"\'\s]*username=[^&"\'\s$<>{}\\]+)'
        ),
    ),
    (
        "xtream_path",
        re.compile(r'https?://[^"\'\s]+/(?:live|movie|series)/[^/"\'\s$<>{}\\]+/[^/"\'\s$<>{}\\]+/[^"\'\s$<>{}\\]*'),
    ),
    (
        "plex_token",
        re.compile(r'X-Plex-Token["\']?(?:\s*[=:]\s*["\']?[A-Za-z0-9._-]{6,}|,\s*["\'][A-Za-z0-9._-]{6,})'),
    ),
    (
        "emby_token",
        re.compile(r'MediaBrowser\s+[^"\'\n]*Token=["\']?[A-Za-z0-9._-]{6,}'),
    ),
    (
        "private_key",
        re.compile(r'BEGIN (?:RSA |EC |OPENSSH )?' + r'PRIVATE KEY'),
    ),
]

ALLOWED_HOSTS = {"example.invalid", "example.com", "localhost", "127.0.0.1"}
TEST_PATH_RE = re.compile(r'(?:^|/)(?:src/(?:test|jvmTest|commonTest|androidTest)|DialbirdTests)/')
TEST_ALLOWED_HOSTS = ALLOWED_HOSTS | {"example", "host"}
TEST_ALLOWED_LAN_IPS = {"192.168.1.50", "192.168.0.50"}
TEST_ALLOWED_TOKENS = {
    "plex-secret-token",
    "plex-secret-xyz",
    "tok-123",
    "tok123",
    "srv-tok",
    "secret",
    "secret-tok",
    "SuperSecretPlexTok99",
    "plexTokSecret11",
    "plexQuery55",
    "plexJson66",
    "plexMap99",
    "plexPipe12",
    "LEAKED_SECRET",
    "TOP_SECRET",
    "url-secret-888",
}

REQUIRED_LICENSE_FILES = tuple(sorted(_RELEASE_LICENSE_FILES))
ANDROID_EXTRA_LICENSE_FILES = tuple(sorted(_RELEASE_ANDROID_EXTRA_LICENSES))

CRASH_LOG_SECRET_RE = re.compile(
    r"(?:(?:X-Plex-Token|X-Emby-Token|X-MediaBrowser-Token|api_key|Authorization|Cookie|Set-Cookie|password|pass|token)\s*[=:]\s*[^\s,\"']{4,}"
    r"|\bBearer\s+[A-Za-z0-9._~+/=-]{6,}"
    r"|https?://[^/\s:@]+:[^/\s@]+@)",
    re.I,
)

PRINTF_SPECIFIER_RE = re.compile(
    r'%(?:(?P<pos>\d+)\$)?(?P<flags>[-+# 0,(]*)(?P<width>\d*)(?P<prec>\.\d+)?'
    r'(?P<length>hh|h|ll|l|j|z|t|L)?(?P<conv>[sScdoxXeEfgGaAtTbBhH])'
)
MIXED_POSITIONAL_MARKER = "<MIXED_POSITIONAL>"
ANDROID_INVENTORY_REL_PATH = pathlib.Path("android/app/src/main/assets/licenses/ANDROID-NATIVE-INVENTORY.json")


def resolve_android_libmpv_aar(root: pathlib.Path) -> pathlib.Path:
    inventory_path = root / ANDROID_INVENTORY_REL_PATH
    inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
    filename = str(inventory.get("aar_artifact", {}).get("filename", "")).strip()
    if (
        not filename
        or pathlib.Path(filename).name != filename
        or "/" in filename
        or "\\" in filename
        or not filename.startswith("libmpv-lgpl-")
        or not filename.endswith(".aar")
    ):
        raise ValueError(f"Invalid aar_artifact.filename {filename!r} in {inventory_path}")
    return root / "android/app/libs" / filename


def is_allowed_host(host: str, is_test: bool) -> bool:
    h = (host or "").strip().rstrip(".").lower()
    if not h:
        return False
    allowed = TEST_ALLOWED_HOSTS if is_test else ALLOWED_HOSTS
    if h in allowed:
        return True
    if any(h.endswith("." + d) for d in ("example.invalid", "example.com")):
        return True
    if is_test:
        if h == "example" or h.endswith(".example"):
            return True
        if h in TEST_ALLOWED_LAN_IPS:
            return True
        if h.endswith(".plex.direct") and (h.startswith("192-168-0-50.") or h.startswith("192-168-1-10.")):
            return True
    return False


def is_match_allowlisted(rule: str, match_text: str, rel_path: str) -> bool:
    is_test = bool(TEST_PATH_RE.search(rel_path))
    if rule == "xtream_query":
        if "://" in match_text:
            parsed = urlparse(match_text)
            if is_allowed_host(parsed.hostname or "", is_test):
                return True
            qs = parse_qs(parsed.query)
            return qs.get("username") == ["REDACTED"] and qs.get("password") == ["REDACTED"]
        if not is_test:
            return False
        parsed = urlparse("http://" + match_text.lstrip("/"))
        qs = parse_qs(parsed.query)
        return (
            (parsed.hostname == "192.168.1.50" and qs.get("username") == ["a"] and qs.get("password") == ["b"])
            or qs.get("username") == ["example"]
        )
    if rule == "xtream_path":
        return is_allowed_host(urlparse(match_text).hostname or "", is_test)
    if rule == "plex_token":
        m_val = re.search(r'[A-Za-z0-9._-]{6,}$', match_text.rstrip("\"'"))
        tok = m_val.group(0) if m_val else ""
        return tok == "REDACTED" or (is_test and tok in TEST_ALLOWED_TOKENS)
    if rule == "emby_token":
        m_val = re.search(r'Token=["\']?([A-Za-z0-9._-]{6,})', match_text)
        tok = m_val.group(1) if m_val else ""
        return tok == "REDACTED" or (is_test and tok in TEST_ALLOWED_TOKENS)
    if rule == "private_key":
        return (
            is_test
            and rel_path == "android/app-desktop/src/test/kotlin/com/dialbird/app/windows/desktop/Wave3BDesktopSecurityAndEglTest.kt"
        )
    return False


def cmd_credentials(include_untracked: bool = False, root: pathlib.Path | None = None) -> int:
    repo_root = root or pathlib.Path(".")
    res = subprocess.run(
        ["git", "ls-files", "-z"],
        cwd=repo_root,
        capture_output=True,
        check=False,
    )
    if res.returncode != 0:
        print(f"::error::git ls-files credential guard failed with exit code {res.returncode}")
        return res.returncode or 1

    raw_paths = list(res.stdout.split(b"\x00"))
    if include_untracked:
        untracked = subprocess.run(
            ["git", "ls-files", "-z", "--others", "--exclude-standard"],
            cwd=repo_root,
            capture_output=True,
            check=False,
        )
        if untracked.returncode != 0:
            print(f"::error::git ls-files --others credential guard failed with exit code {untracked.returncode}")
            return untracked.returncode or 1
        raw_paths.extend(untracked.stdout.split(b"\x00"))

    seen_paths: set[str] = set()
    findings = []
    for raw_rel in raw_paths:
        if not raw_rel:
            continue
        rel_path = raw_rel.decode("utf-8", errors="replace")
        if rel_path in seen_paths:
            continue
        seen_paths.add(rel_path)
        p = repo_root / rel_path
        if not p.is_file():
            continue
        raw_bytes = p.read_bytes()
        if b"\x00" in raw_bytes[:8192]:
            continue
        text = raw_bytes.decode("utf-8", errors="replace")
        for lineno, line in enumerate(text.splitlines(), start=1):
            for rule, pattern in CRED_PATTERNS:
                for m in pattern.finditer(line):
                    if not is_match_allowlisted(rule, m.group(0), rel_path):
                        findings.append(f"{rel_path}:{lineno} [{rule}]")

    if findings:
        for item in findings:
            print(item)
        print("::error::Potential hardcoded IPTV credential or private key detected in repository!")
        return 1
    scope_desc = "tracked + untracked" if include_untracked else "tracked repo-wide"
    print(f"Credential guard clean ({scope_desc}, {len(seen_paths)} files evaluated).")
    return 0


def element_text(el: ET.Element) -> str:
    return "".join(el.itertext())


def format_signature(text: str) -> tuple[str, ...]:
    matches = list(PRINTF_SPECIFIER_RE.finditer(text.replace("%%", "")))
    if not matches:
        return ()
    numbered = [m for m in matches if m.group("pos") is not None]
    unnumbered = [m for m in matches if m.group("pos") is None]
    if numbered and unnumbered:
        return (MIXED_POSITIONAL_MARKER,) + tuple(m.group(0) for m in matches)
    if numbered:
        return tuple(
            m.group(0)
            for m in sorted(numbered, key=lambda m: (int(m.group("pos")), m.group(0)))
        )
    # Preserve exact positional order for unnumbered placeholders (e.g. "%s %d" != "%d %s").
    return tuple(m.group(0) for m in unnumbered)


def check_version_single_source(root: pathlib.Path) -> str | None:
    """Every release-version consumer must follow android/gradle.properties (D-33 version drift guard)."""
    props_path = root / "android/gradle.properties"
    props = read_gradle_properties(props_path)
    name = props.get("dialbirdVersionName", "")
    code = props.get("dialbirdVersionCode", "")
    if not re.fullmatch(r"\d+\.\d+\.\d+", name) or not re.fullmatch(r"[1-9]\d*", code):
        return f"{props_path}: dialbirdVersionName/dialbirdVersionCode missing or malformed ({name!r}, {code!r})"

    expectations = [
        ("apple/project.yml", r'MARKETING_VERSION:\s*"([^"]*)"', name),
        ("apple/project.yml", r'CURRENT_PROJECT_VERSION:\s*"([^"]*)"', code),
        ("windows/packaging/AppxManifest.xml", r'<Identity\b[^>]*?\sVersion="([^"]*)"', f"{name}.0"),
    ]
    for rel, pattern, expected in expectations:
        text = (root / rel).read_text(encoding="utf-8")
        match = re.search(pattern, text, re.DOTALL)
        if not match or match.group(1) != expected:
            found = match.group(1) if match else None
            return f"Version drift in {rel}: expected {expected!r} (android/gradle.properties), found {found!r}"

    apple_sources = root / "apple/Dialbird/Sources"
    if apple_sources.is_dir():
        for swift_file in sorted(apple_sources.rglob("*.swift")):
            rel = swift_file.relative_to(root).as_posix()
            text = swift_file.read_text(encoding="utf-8", errors="replace")
            for fallback in re.findall(r'CFBundleShortVersionString"\]\s*as\?\s*String\s*\?\?\s*"([^"]*)"', text):
                if fallback != name:
                    return f"Version drift in {rel}: CFBundleShortVersionString fallback {fallback!r} != {name!r}"

    hardcoded = re.compile(r'(?:const\s+val\s+\w*VERSION\w*|appVersionName\(\)\s*:\s*String|val\s+versionName\s*:\s*String)\s*=\s*"\d+\.\d+\.\d+"')
    kt_files: list[pathlib.Path] = []
    for dirpath, dirnames, filenames in os.walk(root / "android"):
        dirnames[:] = sorted(
            d for d in dirnames
            if d not in ("build", ".gradle", "test") and not d.endswith("Test")
        )
        for fn in sorted(filenames):
            if fn.endswith(".kt"):
                kt_files.append(pathlib.Path(dirpath) / fn)
    for kt in kt_files:
        hit = hardcoded.search(kt.read_text(encoding="utf-8", errors="replace"))
        if hit:
            return f"Hard-coded app version in {kt}: {hit.group(0)!r}; use DialbirdBuildConstants.VERSION_NAME"

    changelog_text = (root / "CHANGELOG.md").read_text(encoding="utf-8")
    version_heading = f"## [{name}]"
    heading_idx = changelog_text.find(version_heading)
    if heading_idx < 0:
        return f"CHANGELOG.md has no [{name}] entry for dialbirdVersionName"
    next_heading = changelog_text.find("\n## [", heading_idx + len(version_heading))
    active_changelog = changelog_text[:next_heading] if next_heading >= 0 else changelog_text
    if not re.search(rf"\b(?:versionCode|build)\s+{re.escape(code)}\b", active_changelog):
        return (
            f"CHANGELOG.md does not document dialbirdVersionCode {code} "
            f"under [Unreleased] or [{name}]"
        )
    return None


def check_locale_xml_parity(res_root: pathlib.Path) -> str | None:
    """Enforce 7-locale XML file-set, key/plural, printf-signature, and banned-string parity across ALL string XMLs."""
    night_dir = res_root / "values-night"
    if night_dir.is_dir() and (night_dir / "strings.xml").is_file():
        return f"Unexpected strings.xml inside UI-mode directory {night_dir}"
    dirs = {p.name for p in res_root.glob("values*") if p.is_dir() and p.name != "values-night"}
    if dirs != EXPECTED_LOCALE_DIRS:
        return f"Locale directory drift in {res_root}: got {sorted(dirs)}, expected {sorted(EXPECTED_LOCALE_DIRS)}"

    values_dir = res_root / "values"
    base_xml_paths = sorted(p for p in values_dir.glob("*.xml") if p.is_file())
    if not any(p.name == "strings.xml" for p in base_xml_paths):
        return f"Missing required base strings.xml in {values_dir}"

    translatable_bases: dict[str, tuple[set[str], set[str], dict[str, tuple[str, ...]], set[str], dict[str, dict[str, tuple[str, ...]]]]] = {}
    for base_xml in base_xml_paths:
        base_txt = base_xml.read_text(encoding="utf-8")
        if "libvlc" in base_txt.casefold():
            return f"Stale LibVLC string in {base_xml}"
        base_root = ET.parse(base_xml).getroot()
        base_strings = base_root.findall("string")
        base_plurals = base_root.findall("plurals")
        if base_xml.name != "strings.xml" and not base_strings and not base_plurals:
            # Non-localized Android resource XML (e.g. colors.xml, themes.xml).
            continue
        req_keys = {el.attrib["name"] for el in base_strings if el.attrib.get("translatable", "true") != "false"}
        all_base_keys = {el.attrib["name"] for el in base_strings}
        base_fmt = {el.attrib["name"]: format_signature(element_text(el)) for el in base_strings}
        for key, sig in base_fmt.items():
            if MIXED_POSITIONAL_MARKER in sig:
                return f"Mixed numbered and unnumbered format specifiers in {base_xml} key={key}: {sig}"
        req_plurals = {el.attrib["name"] for el in base_plurals}
        plural_fmt = {
            el.attrib["name"]: {item.attrib["quantity"]: format_signature(element_text(item)) for item in el.findall("item")}
            for el in base_plurals
        }
        for key, qmap in plural_fmt.items():
            for qty, sig in qmap.items():
                if MIXED_POSITIONAL_MARKER in sig:
                    return f"Mixed numbered and unnumbered plural format specifiers in {base_xml} key={key}[{qty}]: {sig}"
        translatable_bases[base_xml.name] = (req_keys, all_base_keys, base_fmt, req_plurals, plural_fmt)

    expected_xml_names = set(translatable_bases.keys())
    for loc_dir in sorted(EXPECTED_LOCALE_DIRS - {"values"}):
        loc_root = res_root / loc_dir
        loc_xml_names = {p.name for p in loc_root.glob("*.xml") if p.is_file()}
        if loc_xml_names != expected_xml_names:
            missing_files = sorted(expected_xml_names - loc_xml_names)
            extra_files = sorted(loc_xml_names - expected_xml_names)
            return (
                f"Locale XML file-set drift in {loc_root}: "
                f"missing={missing_files} extra={extra_files}"
            )
        for xml_name in sorted(expected_xml_names):
            req_keys, all_base_keys, base_fmt, req_plurals, plural_fmt = translatable_bases[xml_name]
            xml_path = loc_root / xml_name
            txt = xml_path.read_text(encoding="utf-8")
            if "libvlc" in txt.casefold():
                return f"Stale LibVLC string in {xml_path}"
            doc = ET.parse(xml_path).getroot()
            s_elems = doc.findall("string")
            p_elems = doc.findall("plurals")
            s_keys = {el.attrib["name"] for el in s_elems}
            p_keys = {el.attrib["name"] for el in p_elems}
            miss_s = sorted(req_keys - s_keys)
            miss_p = sorted(req_plurals - p_keys)
            extra_s = sorted(s_keys - all_base_keys)
            extra_p = sorted(p_keys - req_plurals)
            if miss_s or miss_p:
                return f"Missing keys in {xml_path}: strings={miss_s[:10]} plurals={miss_p[:10]}"
            if extra_s or extra_p:
                return f"Extra keys in {xml_path}: strings={extra_s[:10]} plurals={extra_p[:10]}"
            for el in s_elems:
                name = el.attrib["name"]
                loc_sig = format_signature(element_text(el))
                if MIXED_POSITIONAL_MARKER in loc_sig:
                    return f"Mixed numbered and unnumbered format specifiers in {xml_path} key={name}: {loc_sig}"
                if loc_sig != base_fmt.get(name, ()):
                    return f"Format mismatch in {xml_path} key={name}: base={base_fmt.get(name)} loc={loc_sig}"
            for el in p_elems:
                name = el.attrib["name"]
                base_p_map = plural_fmt.get(name, {})
                expected_sigs = set(base_p_map.values())
                for item in el.findall("item"):
                    loc_sig = format_signature(element_text(item))
                    if MIXED_POSITIONAL_MARKER in loc_sig:
                        return (
                            f"Mixed numbered and unnumbered plural format specifiers in {xml_path} "
                            f"key={name}[{item.attrib.get('quantity')}]: {loc_sig}"
                        )
                    if len(expected_sigs) == 1:
                        expected_sig = next(iter(expected_sigs))
                        if loc_sig != expected_sig:
                            return (
                                f"Plural format mismatch in {xml_path} "
                                f"key={name}[{item.attrib.get('quantity')}]: base={expected_sig} loc={loc_sig}"
                            )
    return None


def find_unused_shared_strings(android_root: pathlib.Path) -> list[str]:
    """List shared-ui strings that no app source names. Case is ignored: shared code uses lowercased enum names."""
    values = android_root / "shared-ui/src/commonMain/composeResources/values"
    keys = [el.attrib["name"] for path in values.glob("*.xml") for el in ET.parse(path).getroot() if "name" in el.attrib]
    named: set[str] = set()
    for source_set in android_root.glob("*/src/*"):
        if "test" in source_set.name.casefold():
            continue
        for path in source_set.rglob("*"):
            if path.suffix in {".kt", ".java", ".xml"} and "composeResources" not in path.parts:
                named.update(re.findall(r"\w+", path.read_text(encoding="utf-8").casefold()))
    return sorted(key for key in keys if key.casefold() not in named)


def cmd_static(root: pathlib.Path | None = None) -> int:
    root = root or pathlib.Path(".")
    gpl_files = []
    for dirpath, dirnames, filenames in os.walk(root):
        dirnames[:] = [d for d in dirnames if d not in {".git", ".gradle", "build"}]
        for fname in filenames:
            if fname.casefold() == "gpl-3.0.txt":
                gpl_files.append(pathlib.Path(dirpath) / fname)
    if gpl_files:
        print("Forbidden GPL-3.0.txt found:", [str(p) for p in sorted(gpl_files)])
        return 1

    for base in (root / "android/app/src/main/assets/licenses", root / "android/app-desktop/src/main/resources/licenses"):
        req_files = list(REQUIRED_LICENSE_FILES)
        if base.name == "licenses" and "assets" in base.parts:
            req_files.extend(ANDROID_EXTRA_LICENSE_FILES)
        for fname in req_files:
            fpath = base / fname
            if not fpath.is_file() or fpath.stat().st_size <= 0:
                print(f"Missing or empty required license file: {fpath}")
                return 1

    x86_so = root / "android/app/src/main/jniLibs/x86"
    if x86_so.exists():
        print(f"Unused x86 jniLibs directory must be removed: {x86_so}")
        return 1

    for so in sorted((root / "android/app/src/main/jniLibs").rglob("*.so")):
        hits = find_forbidden_markers(so.read_bytes())
        if hits:
            print(f"Forbidden GPL/nonfree marker(s) {hits} in {so}")
            return 1

    for res_root in (root / "android/shared-ui/src/commonMain/composeResources", root / "android/app/src/main/res"):
        locale_err = check_locale_xml_parity(res_root)
        if locale_err:
            print(locale_err)
            return 1

    unused_strings = find_unused_shared_strings(root / "android")
    if unused_strings:
        print(f"Shared strings no app source names: {unused_strings[:20]}")
        return 1

    manifest_path = root / "android/app/src/main/AndroidManifest.xml"
    manifest_root = ET.parse(manifest_path).getroot()
    android_ns = "{http://schemas.android.com/apk/res/android}"
    forbidden_query_data_attrs = ("port", "path", "pathPrefix", "pathPattern", "pathSuffix", "pathAdvancedPattern")
    for idx, intent_el in enumerate(manifest_root.findall("./queries/intent"), start=1):
        actions = intent_el.findall("action")
        if len(actions) != 1:
            print(f"{manifest_path}: <queries>/<intent> #{idx} must declare exactly 1 <action>, found {len(actions)}")
            return 1
        data_nodes = intent_el.findall("data")
        if len(data_nodes) > 1:
            print(
                f"{manifest_path}: <queries>/<intent> #{idx} declares {len(data_nodes)} <data> tags; "
                "Android PackageManager allows at most 1 <data> (one scheme/mimeType) per <queries>/<intent>"
            )
            return 1
        if data_nodes:
            for attr in forbidden_query_data_attrs:
                if f"{android_ns}{attr}" in data_nodes[0].attrib:
                    print(f"{manifest_path}: <queries>/<intent> #{idx} uses forbidden <data android:{attr}> attribute")
                    return 1

    version_error = check_version_single_source(root)
    if version_error:
        print(version_error)
        return 1

    db_close_hits = find_unawaited_test_db_closes(root / "android")
    if db_close_hits:
        print(f"Unawaited scope.cancel() before Room close() outside TestDbShutdown.kt: {db_close_hits[:20]}")
        return 1

    # G04: Enforce repo-relative links in release verification matrix and strict 7-env/5-demo schema completeness.
    matrix_doc = root / "docs/RELEASE_VERIFICATION_MATRIX.md"
    scorecard_script = root / "android/scripts/verify_release_scorecard.py"
    schema_file = root / "docs/verification/release-verification-schema.json"
    matrix_err = check_release_verification_matrix_links(root, matrix_doc)
    if matrix_err:
        print(matrix_err)
        return 1
    if not scorecard_script.is_file():
        print(f"Missing required G04 verifier script: {scorecard_script}")
        return 1
    if not schema_file.is_file():
        print(f"Missing required G04 scorecard schema: {schema_file}")
        return 1
    schema_errs = verify_release_scorecard.validate_schema_file(schema_file)
    if schema_errs:
        for err in schema_errs:
            print(err)
        print("Release verification scorecard schema validation failed.")
        return 1

    print("Static LGPL compliance & 7-locale parity guard passed.")
    return 0


def check_release_verification_matrix_links(root: pathlib.Path, matrix_doc: pathlib.Path) -> str | None:
    """Fail closed if RELEASE_VERIFICATION_MATRIX.md is missing or uses non-repo-relative / broken links."""
    if not matrix_doc.is_file():
        return f"Missing required G04 release verification matrix: {matrix_doc}"
    matrix_text = matrix_doc.read_text(encoding="utf-8")
    lower = matrix_text.casefold()
    if "file://" in lower:
        return f"{matrix_doc}: contains machine-local file:// link; use repository-relative paths"
    if re.search(r"\]\([a-zA-Z]:[\\/]", matrix_text):
        return f"{matrix_doc}: contains Windows drive-letter link; use repository-relative paths"
    repo_root = root.resolve()
    doc_dir = matrix_doc.resolve().parent
    # Ignore fenced code blocks when validating Markdown links.
    in_fence = False
    for line_no, line in enumerate(matrix_text.splitlines(), start=1):
        if line.lstrip().startswith("```"):
            in_fence = not in_fence
            continue
        if in_fence:
            continue
        for match in re.finditer(r"\[[^\]]+\]\(([^)\s]+)\)", line):
            target = match.group(1).split("#", 1)[0]
            if not target or re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*:", target):
                continue
            if target.startswith("/") or target.startswith("\\") or re.match(r"^[a-zA-Z]:", target):
                return f"{matrix_doc}:{line_no}: non-relative link {target!r}"
            resolved = (doc_dir / target).resolve(strict=False)
            if not resolved.is_relative_to(repo_root):
                return f"{matrix_doc}:{line_no}: link escapes repository root: {target!r}"
            if not resolved.exists():
                return f"{matrix_doc}:{line_no}: broken relative link {target!r}"
    return None


def find_unawaited_test_db_closes(android_root: pathlib.Path) -> list[str]:
    """Plan E / T1-05: forbid cancelling a scope and closing a Room DB without awaiting work first."""
    hits: list[str] = []
    close_re = re.compile(r"\b\w*(?:db|gui|agent)\.close\(\)", re.IGNORECASE)
    for kt in sorted(android_root.rglob("*.kt")):
        rel = kt.relative_to(android_root)
        if not any("test" in part.lower() for part in rel.parts) or kt.name == "TestDbShutdown.kt":
            continue
        lines = kt.read_text(encoding="utf-8", errors="replace").splitlines()
        for idx, line in enumerate(lines, start=1):
            if not close_re.search(line):
                continue
            window = "\n".join(lines[max(0, idx - 5) : idx])
            if (
                ".cancel()" in window
                and "cancelAndJoin" not in window
                and "closeDatabaseAfter" not in window
                and ".join()" not in window
            ):
                hits.append(f"{rel.as_posix()}:{idx}")
    return hits


def cmd_post_build(
    apk_dir_str: str, required_abis: tuple[str, ...],
    verify_media: bool = False, *, root: pathlib.Path | None = None,
) -> int:
    root = root or pathlib.Path(".")

    jnilibs_so = sorted((root / "android/app/src/main/jniLibs").rglob("*.so"))
    if not jnilibs_so:
        print("::error::Expected staged jniLibs .so binaries, found 0")
        return 1
    for so in jnilibs_so:
        hits = find_forbidden_markers(so.read_bytes())
        if hits:
            print(f"::error::Forbidden GPL/nonfree marker(s) {hits} in {so}")
            return 1

    aar = resolve_android_libmpv_aar(root)
    if not aar.is_file():
        print(f"::error::Resolved LGPL libmpv AAR missing after Gradle build: {aar}")
        return 1
    aar_so_count = 0
    with zipfile.ZipFile(aar) as zf:
        if verify_media:
            verify_archive(zf, aar)
        for name in sorted(zf.namelist()):
            if name.startswith("jni/") and name.endswith(".so"):
                aar_so_count += 1
                if not verify_media:
                    hits = find_forbidden_markers(zf.read(name), filename=pathlib.Path(name).name)
                    if hits:
                        print(f"::error::Forbidden GPL/nonfree marker(s) {hits} in {aar}:{name}")
                        return 1
    if aar_so_count == 0:
        print(f"::error::Zero .so libraries found inside {aar}")
        return 1

    apks = sorted((root / apk_dir_str).glob("*.apk"))
    if not apks:
        print(f"::error::Expected built APK(s) under {apk_dir_str}, found 0")
        return 1

    required_lic_set = set(REQUIRED_LICENSE_FILES) | set(ANDROID_EXTRA_LICENSE_FILES)
    apk_so_count = 0
    for apk in apks:
        with zipfile.ZipFile(apk) as zf:
            if verify_media:
                verify_archive(zf, apk)
            packaged_lics = set()
            packaged_abis: dict[str, set[str]] = {}
            for info in sorted(zf.infolist(), key=lambda e: e.filename):
                name = info.filename
                if not verify_media and name.startswith("assets/licenses/") and not info.is_dir():
                    lic_name = pathlib.Path(name).name
                    if lic_name.casefold() == "gpl-3.0.txt":
                        print(f"::error::Forbidden GPL-3.0.txt packaged in {apk}:{name}")
                        return 1
                    if info.file_size <= 0:
                        print(f"::error::Empty license asset packaged in {apk}:{name}")
                        return 1
                    packaged_lics.add(lic_name)
                if name.startswith("lib/x86/") and name.endswith(".so"):
                    print(f"::error::Unexpected x86 .so packaged in {apk}:{name}")
                    return 1
                if name.startswith("lib/") and name.endswith(".so"):
                    apk_so_count += 1
                    parts = name.split("/")
                    if len(parts) == 3:
                        packaged_abis.setdefault(parts[1], set()).add(parts[2])
                    if not verify_media:
                        hits = find_forbidden_markers(zf.read(name), filename=pathlib.Path(name).name)
                        if hits:
                            print(f"::error::Forbidden GPL/nonfree marker(s) {hits} in {apk}:{name}")
                            return 1
            if not verify_media:
                missing_lic = sorted(required_lic_set - packaged_lics)
                if missing_lic:
                    print(f"::error::Missing required license assets in {apk}: {missing_lic}")
                    return 1
            for abi in required_abis:
                libs = packaged_abis.get(abi, set())
                for req_so in ("libmpv.so", "libffmpegJNI.so"):
                    if req_so not in libs:
                        print(f"::error::Missing {req_so} for ABI {abi} in {apk}")
                        return 1

    scanned_so_count = len(jnilibs_so) + aar_so_count + apk_so_count
    if apk_so_count == 0:
        print(f"::error::Fail-closed native scan failed: apk_so_count={apk_so_count}, scanned_so_count={scanned_so_count}")
        return 1

    print(f"Post-build LGPL native ELF scan passed: jniLibs={len(jnilibs_so)}, aar={aar_so_count}, apk={apk_so_count}, total_scanned={scanned_so_count}.")
    return 0


def cmd_crash_logs(output_dir: pathlib.Path, root: pathlib.Path | None = None) -> int:
    repo_root = root or pathlib.Path(".")
    copied = 0
    for p in sorted(repo_root.rglob("hs_err_pid*.log")):
        if not p.is_file():
            continue
        text = p.read_text(encoding="utf-8", errors="replace")
        if CRASH_LOG_SECRET_RE.search(text):
            print(f"::warning::Skipping crash log {p} (potential credential pattern matched)")
            continue
        output_dir.mkdir(parents=True, exist_ok=True)
        rel_name = "__".join(p.relative_to(repo_root).parts)
        shutil.copy2(p, output_dir / rel_name)
        copied += 1
    print(f"Crash logs cleared for upload: {copied}")
    return 0


def cmd_android_test_results(results_dir_str: str) -> int:
    xmls = sorted(pathlib.Path(results_dir_str).rglob("TEST-*.xml"))
    if not xmls:
        print(f"::error::No androidTest XML results found under {results_dir_str}/")
        return 1

    total_tests = 0
    total_failures = 0
    total_errors = 0
    total_skipped = 0
    executed_cases = set()
    for xf in xmls:
        root = ET.parse(xf).getroot()
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        for suite in suites:
            total_tests += int(suite.attrib.get("tests", "0"))
            total_failures += int(suite.attrib.get("failures", "0"))
            total_errors += int(suite.attrib.get("errors", "0"))
            total_skipped += int(suite.attrib.get("skipped", "0"))
        for tc in root.iter("testcase"):
            if tc.find("skipped") is not None:
                continue
            cls = tc.attrib.get("classname", "")
            if cls:
                executed_cases.add(cls.rsplit(".", 1)[-1])

    executed_tests = total_tests - total_skipped
    print(
        f"androidTest summary: files={len(xmls)} tests={total_tests} executed={executed_tests} "
        f"failures={total_failures} errors={total_errors} skipped={total_skipped} classes={sorted(executed_cases)}"
    )
    if total_tests == 0 or executed_tests <= 0 or total_failures > 0 or total_errors > 0:
        print("::error::Android instrumentation run failed or executed zero non-skipped tests")
        return 1
    for required_suite in (
        "DialbirdMigrationTest",
        "OnDemandTvFocusTest",
        "WholeFramePlaybackDeviceTest",
        "ZapDecoderReuseDeviceTest",
        "RecorderDeviceTest",
    ):
        if required_suite not in executed_cases:
            print(f"::error::Required instrumentation suite did not execute: {required_suite}")
            return 1
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="cmd", required=True)
    cred = sub.add_parser("credentials")
    cred.add_argument(
        "--include-untracked",
        action="store_true",
        help="Also scan untracked non-ignored files in the working tree",
    )
    sub.add_parser("static")
    pb = sub.add_parser("post-build")
    pb.add_argument("--apk-dir", default="android/app/build/outputs/apk/debug")
    pb.add_argument("--abis", default="arm64-v8a,armeabi-v7a,x86_64")
    pb.add_argument("--verify-media", action="store_true", help="Also validate resources, locales and release metadata")
    at = sub.add_parser("android-test-results")
    at.add_argument("--results-dir", default="android/app/build/outputs/androidTest-results/connected")
    cl = sub.add_parser("crash-logs")
    cl.add_argument("--output-dir", type=pathlib.Path, default=pathlib.Path("android/build/crash-logs"))

    args = parser.parse_args()
    if args.cmd == "credentials":
        return cmd_credentials(include_untracked=args.include_untracked)
    if args.cmd == "static":
        return cmd_static()
    if args.cmd == "post-build":
        abis = tuple(a.strip() for a in args.abis.split(",") if a.strip())
        try:
            return cmd_post_build(args.apk_dir, abis, args.verify_media)
        except (OSError, ValueError, zipfile.BadZipFile) as exc:
            print(f"::error::{exc}")
            return 1
    if args.cmd == "android-test-results":
        return cmd_android_test_results(args.results_dir)
    if args.cmd == "crash-logs":
        return cmd_crash_logs(args.output_dir)
    return 2


if __name__ == "__main__":
    sys.exit(main())
