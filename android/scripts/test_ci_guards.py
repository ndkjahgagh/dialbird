from contextlib import redirect_stdout
from io import StringIO
import pathlib
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile, ZipInfo

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import ci_guards  # noqa: E402
import release_media  # noqa: E402


def _write_xml(path: pathlib.Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n{body}\n</resources>\n', encoding="utf-8")


class CiGuardsTest(unittest.TestCase):
    def _build_valid_res_tree(self, res_root: pathlib.Path) -> None:
        base_strings = (
            '    <string name="hello">Hello %1$s</string>\n'
            '    <plurals name="items"><item quantity="one">%d item</item><item quantity="other">%d items</item></plurals>'
        )
        split_xml = (
            '    <string name="group_title">Group %1$s (%2$d)</string>\n'
            '    <plurals name="group_count"><item quantity="one">%d group</item><item quantity="other">%d groups</item></plurals>'
        )
        for loc in sorted(ci_guards.EXPECTED_LOCALE_DIRS):
            _write_xml(res_root / loc / "strings.xml", base_strings)
            _write_xml(res_root / loc / "channel_grouping.xml", split_xml)
        # Non-translatable resource XML in values/ only (like colors.xml / themes.xml) must be allowed.
        _write_xml(res_root / "values" / "colors.xml", '    <color name="bg">#000000</color>')

    def test_locale_xml_parity_passes_when_all_split_xmls_match(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            self.assertIsNone(ci_guards.check_locale_xml_parity(res_root))

    def test_locale_xml_parity_catches_missing_split_xml_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            (res_root / "values-fr" / "channel_grouping.xml").unlink()
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Locale XML file-set drift", err)
            self.assertIn("channel_grouping.xml", err)

    def test_locale_xml_parity_catches_missing_key_format_mismatch_and_libvlc_in_split_xml(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            # Missing key in split XML
            _write_xml(
                res_root / "values-es" / "channel_grouping.xml",
                '    <plurals name="group_count"><item quantity="one">%d grupo</item><item quantity="other">%d grupos</item></plurals>',
            )
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Missing keys", err)
            self.assertIn("group_title", err)

            # Printf format mismatch in split XML
            _write_xml(
                res_root / "values-es" / "channel_grouping.xml",
                '    <string name="group_title">Grupo %1$s</string>\n'
                '    <plurals name="group_count"><item quantity="one">%d grupo</item><item quantity="other">%d grupos</item></plurals>',
            )
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Format mismatch", err)

            # Banned obsolete engine name in split XML
            banned = "Lib" + "VLC"
            _write_xml(
                res_root / "values-es" / "channel_grouping.xml",
                f'    <string name="group_title">Grupo {banned} %1$s (%2$d)</string>\n'
                '    <plurals name="group_count"><item quantity="one">%d grupo</item><item quantity="other">%d grupos</item></plurals>',
            )
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Stale LibVLC string", err)

    def test_unused_shared_strings_ignore_tests_and_accept_enum_names(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            android = pathlib.Path(tmp)
            _write_xml(
                android / "shared-ui/src/commonMain/composeResources/values/strings.xml",
                "".join(f'    <string name="{key}">x</string>\n' for key in ("used", "err_enum", "only_test", "used_v2")),
            )
            for source_set, text in (
                ("commonMain", "Res.string.used\nVmStringKey.ERR_ENUM"),
                ("jvmTest", "Res.string.only_test"),
            ):
                source = android / "core-vm/src" / source_set / "A.kt"
                source.parent.mkdir(parents=True)
                source.write_text(text, encoding="utf-8")
            self.assertEqual(["only_test", "used_v2"], ci_guards.find_unused_shared_strings(android))

    def test_credentials_scans_repo_wide_and_supports_include_untracked(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "test@example.invalid"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)

            # Tracked file outside android/apple/windows (e.g. .github/workflows/) must be scanned (`VP1-OPS-09`).
            wf = repo / ".github" / "workflows" / "test.yml"
            wf.parent.mkdir(parents=True, exist_ok=True)
            leaked_url = "https://iptv.realprovider.net/" + "live/alice/s3cr3t/101.ts"
            wf.write_text(f"env:\n  STREAM: {leaked_url}\n", encoding="utf-8")
            subprocess.run(["git", "add", ".github/workflows/test.yml"], cwd=repo, check=True)

            # GitHub interprets a printed ::error:: as a live workflow annotation.
            # Assert the expected diagnostics locally for these synthetic failures.
            with redirect_stdout(StringIO()) as tracked:
                result = ci_guards.cmd_credentials(include_untracked=False, root=repo)
            self.assertEqual(result, 1)
            self.assertIn(".github/workflows/test.yml:2 [xtream_path]", tracked.getvalue())
            self.assertIn("::error::", tracked.getvalue())
            self.assertNotIn(leaked_url, tracked.getvalue())

            # Fix tracked file; add untracked file in docs/ containing a token.
            wf.write_text("env:\n  STREAM: https://example.invalid/live/u/p/1.ts\n", encoding="utf-8")
            self.assertEqual(ci_guards.cmd_credentials(include_untracked=False, root=repo), 0)

            doc = repo / "docs" / "notes.md"
            doc.parent.mkdir(parents=True, exist_ok=True)
            leaked_tok = "X-Plex-" + "Token: RealLeakedToken98765"
            doc.write_text(f"Example: {leaked_tok}\n", encoding="utf-8")

            # Tracked-only stays clean; --include-untracked catches it.
            self.assertEqual(ci_guards.cmd_credentials(include_untracked=False, root=repo), 0)
            with redirect_stdout(StringIO()) as untracked:
                result = ci_guards.cmd_credentials(include_untracked=True, root=repo)
            self.assertEqual(result, 1)
            self.assertIn("docs/notes.md:1 [plex_token]", untracked.getvalue())
            self.assertIn("::error::", untracked.getvalue())
            self.assertNotIn(leaked_tok, untracked.getvalue())

    def test_format_signature_captures_flags_width_precision_length_and_order(self) -> None:
        # Width/precision/flags/length modifiers must be captured (M-4).
        self.assertEqual(ci_guards.format_signature("%02d:%.1f %+d %,d %1$lld"), (
            ci_guards.MIXED_POSITIONAL_MARKER, "%02d", "%.1f", "%+d", "%,d", "%1$lld",
        ))
        self.assertEqual(ci_guards.format_signature("%02d:%.1f %+d %,d"), ("%02d", "%.1f", "%+d", "%,d"))
        # Unnumbered specifiers preserve positional order: swapped types must NOT match.
        self.assertNotEqual(ci_guards.format_signature("%s %d"), ci_guards.format_signature("%d %s"))
        # Numbered specifiers allow locale reordering by position index.
        self.assertEqual(ci_guards.format_signature("%1$d %2$s"), ci_guards.format_signature("%2$s %1$d"))
        self.assertEqual(ci_guards.format_signature("%1$.1f%%"), ("%1$.1f",))

        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            # Swapped unnumbered placeholders in a localized file must fail parity check.
            for loc in sorted(ci_guards.EXPECTED_LOCALE_DIRS):
                _write_xml(res_root / loc / "strings.xml", '    <string name="pair">%s %d</string>')
            _write_xml(res_root / "values-es" / "strings.xml", '    <string name="pair">%d %s</string>')
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Format mismatch", err)

            # Mixing numbered and unnumbered specifiers must fail even if both base & locale do it.
            for loc in sorted(ci_guards.EXPECTED_LOCALE_DIRS):
                _write_xml(res_root / loc / "strings.xml", '    <string name="pair">%1$s %d</string>')
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Mixed numbered and unnumbered", err)

    def test_find_forbidden_markers_checks_all_enabled_features_occurrences(self) -> None:
        # M-5: a second 'List of enabled features:' containing 'gpl' must be detected even after a clean first one.
        payload = (
            b"\x7fELFConfiguration: -Dgpl=false\n"
            b"List of enabled features: ffmpeg gl\n"
            b"List of enabled features: ffmpeg gpl\n"
        )
        self.assertIn("mpv-feature:gpl", ci_guards.find_forbidden_markers(payload, filename="libmpv.so"))

    def test_combined_native_and_resource_guard_reads_each_library_once(self) -> None:
        with tempfile.TemporaryDirectory() as temp:
            root = pathlib.Path(temp)
            jni = root / "android/app/src/main/jniLibs"
            jni.mkdir(parents=True)
            (jni / "libextra.so").write_bytes(b"fixture")
            aar = root / "fixture.aar"
            apk = root / "app.apk"
            with ZipFile(aar, "w") as z:
                z.writestr("jni/arm64-v8a/libexample.so", b"fixture")
            with ZipFile(apk, "w") as z:
                z.writestr("lib/arm64-v8a/libmpv.so", b"Configuration: -Dgpl=false\n")
                z.writestr("lib/arm64-v8a/libffmpegJNI.so", b"fixture")
                for name in ci_guards.REQUIRED_LICENSE_FILES + ci_guards.ANDROID_EXTRA_LICENSE_FILES:
                    z.writestr("assets/licenses/" + name, b"text")
                for locale in release_media.RELEASE_LOCALES:
                    z.writestr(f"com.dialbird.shared.ui.generated.resources/{locale}/strings.commonMain.cvr", b"version:0")
                z.writestr("resources.arsc", b"resources")
            reads = []
            original = ZipFile.open

            def counted_open(archive, name, *args, **kwargs):
                filename = name.filename if isinstance(name, ZipInfo) else name
                if filename.endswith(".so"):
                    reads.append(filename)
                return original(archive, name, *args, **kwargs)

            with patch.object(ci_guards, "resolve_android_libmpv_aar", return_value=aar), \
                    patch.object(ZipFile, "open", counted_open):
                with redirect_stdout(StringIO()):
                    self.assertEqual(0, ci_guards.cmd_post_build(".", ("arm64-v8a",), verify_media=True, root=root))
                    self.assertEqual(3, len(reads))
                    self.assertEqual(1, ci_guards.cmd_post_build(".", ("unused-abi",), verify_media=True, root=root))
                with ZipFile(aar, "w") as z:
                    z.writestr("jni/arm64-v8a/libexample.so", b"List of enabled features: gpl\n")
                with self.assertRaisesRegex(ValueError, "mpv-feature:gpl"):
                    ci_guards.cmd_post_build(".", ("arm64-v8a",), verify_media=True, root=root)

    def test_resolve_android_libmpv_aar_reads_inventory(self) -> None:
        repo_root = pathlib.Path(__file__).resolve().parents[2]
        aar_path = ci_guards.resolve_android_libmpv_aar(repo_root)
        self.assertEqual(aar_path.parent, repo_root / "android/app/libs")
        self.assertTrue(aar_path.name.startswith("libmpv-lgpl-") and aar_path.name.endswith(".aar"))

    def test_release_verification_matrix_links_fail_closed(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            matrix = root / "docs" / "RELEASE_VERIFICATION_MATRIX.md"
            target = root / "docs" / "verification" / "schema.json"
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text("{}", encoding="utf-8")

            matrix.write_text("See [schema](verification/schema.json)\n", encoding="utf-8")
            self.assertIsNone(ci_guards.check_release_verification_matrix_links(root, matrix))

            matrix.write_text("See [local](file://host/share/a.json)\n", encoding="utf-8")
            self.assertIn("file://", ci_guards.check_release_verification_matrix_links(root, matrix) or "")

            matrix.write_text("See [drive](C:/secret.json)\n", encoding="utf-8")
            self.assertIn("Windows drive-letter", ci_guards.check_release_verification_matrix_links(root, matrix) or "")

            matrix.write_text("See [escape](../../outside.json)\n", encoding="utf-8")
            self.assertIn("escapes repository root", ci_guards.check_release_verification_matrix_links(root, matrix) or "")

            matrix.write_text("See [missing](verification/nope.json)\n", encoding="utf-8")
            self.assertIn("broken relative link", ci_guards.check_release_verification_matrix_links(root, matrix) or "")

            matrix.unlink()
            self.assertIn("Missing required G04", ci_guards.check_release_verification_matrix_links(root, matrix) or "")

    def test_crash_logs_scrubber_skips_secret_logs_and_copies_clean_logs(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            out_dir = root / "android/build/crash-logs"
            clean = root / "android/hs_err_pid100.log"
            dirty = root / "android/app/hs_err_pid200.log"
            clean.parent.mkdir(parents=True, exist_ok=True)
            dirty.parent.mkdir(parents=True, exist_ok=True)
            clean.write_text("# A fatal error occurred in JVM\n", encoding="utf-8")
            dirty.write_text("Authorization: Bearer secretToken123456\n", encoding="utf-8")
            with redirect_stdout(StringIO()) as out:
                rc = ci_guards.cmd_crash_logs(out_dir, root=root)
            self.assertEqual(rc, 0)
            self.assertIn("Crash logs cleared for upload: 1", out.getvalue())
            self.assertIn("::warning::Skipping crash log", out.getvalue())
            self.assertTrue((out_dir / "android__hs_err_pid100.log").is_file())
            self.assertFalse((out_dir / "android__app__hs_err_pid200.log").exists())


if __name__ == "__main__":
    unittest.main()
